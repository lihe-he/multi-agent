package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.SourceCaptureFiles;
import dev.agentworkbench.runtime.SourceObjectStore;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 完整根账本夹具验证局部捕获；不替代真实 Engine、私有 Worker claim 与数据库公布端到端证明。
 */
class SourceSnapshotCaptureRoundtrip {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String INPUT = "a".repeat(64), POLICY = "1.1/" + WorkbenchVersion.CURRENT;
    private static final Instant NOW = Instant.parse("2026-11-30T04:00:00Z");
    private static SourceSnapshotCapture.TrustedLibraries libraries;
    @TempDir Path temporary;

    @BeforeAll
    static void trustedDistribution() {
        libraries = SourceSnapshotCapture.TrustedLibraries.load(Path.of(System.getProperty("workbench.capture.trustedLibraries")));
        assertEquals(95, libraries.size());
    }

    private final class Fixture implements AutoCloseable {
        final Path data = Files.createDirectories(temporary.resolve(UUID.randomUUID().toString())).toRealPath();
        final Path source = Files.createDirectories(data.resolve("source")).toRealPath();
        final Path workspace = Files.createDirectories(data.resolve("workspaces/task/work")).toRealPath();
        final ExecutionStore store = new ExecutionStore(JSON, data.toString());
        final WorkspaceRuntime runtime = new WorkspaceRuntime(JSON, data.toString()) {
            @Override public String fingerprint(String value) { return INPUT; }
        };
        final ExecutionNodes nodes = new ExecutionNodes(store, runtime);
        final WorkerLedger ledger = new WorkerLedger(store, nodes);
        final Map<String, Object> worker = ledger.start(NOW);
        final SourceObjectStore objects = new SourceObjectStore(data);
        final String snapshotId = id();
        final String operationId;
        final SourceAuthorityResolver resolver;
        final SourceAuthorityResolver.Envelope envelope;

        Fixture() throws Exception {
            Files.createDirectories(workspace.resolve(".git"));
            Files.writeString(workspace.getParent().resolve("preparation.json"), JSON.writeValueAsString(obj("taskId", "task", "source", source.toString(), "baseline", "1".repeat(40), "state", "READY", "version", INPUT)));
            nodes.bindImportedProject(obj("id", "project", "name", "fixture", "path", source.toString()));
            Map<String, Object> execution = nodes.snapshot("project", obj(), 1);
            Map<String, Object> route = store.put("route", obj("id", "route", "version", 1, "engine", "API", "model", "fixture", "provider", "", "enabled", true));
            Map<String, Object> stage = obj("id", "analysis", "kind", "INVESTIGATE", "title", "fixture", "role", "lead", "readOnly", true, "permissions", List.of("read", "search"), "state", "RUNNING");
            store.put("session", obj("id", "session", "projectId", "project", "version", 1, "isOpen", true));
            store.createTask(obj("id", "task", "projectId", "project", "sessionId", "session", "state", "DRAFT", "outcome", "UNDETERMINED", "workspace", workspace.toString(), "version", INPUT, "baseline", "1".repeat(40),
                "execution", execution, "contract", obj("id", "contract", "version", 1, "confirmed", true, "permissions", List.of("read", "search", "write", "verify"), "scope", List.of("src/**")),
                "routeId", "route", "routeSnapshot", route, "profileSnapshot", List.of(obj("id", "lead", "role", "lead", "version", 1, "capabilities", List.of("read", "search"))),
                "policyVersion", POLICY, "collaboration", CollaborationPolicy.snapshot(store, "project", route, obj(), obj("enabled", false)), "mcpAuthorization", obj("version", 1, "bindings", List.of()),
                "locks", obj(), "budget", obj("maxCalls", 12, "reserveCalls", 4, "usedCalls", 0), "plan", List.of(stage), "evidence", new ArrayList<>()));
            TaskDispatchQueue queue = new TaskDispatchQueue(store);
            String action = str(queue.enqueue("task", "USER_APPROVAL", ignored -> { }), "id"); queue.claim(action, 1, ignored -> { });
            store.editTask("task", task -> task.put("state", "RUNNING"), null, "");
            String run = str(store.queueAgentRun("task", stage, workspace.toString(), INPUT, false), "id");
            operationId = str(store.beginOperation("task", "analysis", "MODEL", workspace.toString(), run), "id");
            ledger.claim(worker, "operation", operationId, workspace.toString(), "private-claim", obj("routeId", "route", "routeVersion", 1), NOW);
            resolver = new SourceAuthorityResolver(store, ignored -> new SourceAuthorityResolver.HostClaim(worker, SourceSnapshotMetadata.digest("private-claim")),
                SourceAuthorityResolver.physicalVerifier(runtime), Clock.fixed(NOW, ZoneOffset.UTC), POLICY,
                new SourceAuthorityResolver.View(2, "b".repeat(64), TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256));
            envelope = resolver.resolve(operationId);
        }

        Path file(String path, byte[] bytes) throws IOException {
            Path file = workspace.resolve(path); Files.createDirectories(file.getParent()); Files.write(file, bytes); return file;
        }

        SourceSnapshotCapture capture() { return new SourceSnapshotCapture(store, objects, libraries); }
        SourceSnapshotCapture.Captured run() { return capture().capture(envelope, id(), snapshotId); }

        @Override public void close() throws Exception { store.close(); }
    }

    @Test
    void projectMetadataAndPinnedLibrariesProduceStrictNamespacedManifest2() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.file("src/value.ts", "export const value = 1;\n".getBytes(StandardCharsets.UTF_8));
            fixture.file("package.json", "{\"type\":\"module\"}".getBytes(StandardCharsets.UTF_8));
            var captured = fixture.run(); Map<String, Object> manifest = manifest(captured); List<Map<String, Object>> files = objects(manifest.get("files"));
            assertEquals(2, manifest.get("schemaVersion")); assertEquals(2, map(manifest, "view").get("protocolVersion"));
            assertEquals(97, files.size()); assertEquals(95, files.stream().filter(file -> "LIB".equals(file.get("namespace"))).count());
            assertEquals("RESOLUTION_METADATA", file(files, "PROJECT", "package.json").get("role"));
            assertEquals("CAPTURED", file(files, "PROJECT", "src/value.ts").get("state"));
            assertEquals(97, objects(manifest.get("lookups")).size());
            var coverage = map(manifest, "coverage"); assertEquals("PARTIAL", coverage.get("status")); assertEquals(true, coverage.get("sourceSetComplete")); assertEquals(false, coverage.get("dependencyClosureComplete"));
            assertTrue(objects(coverage.get("gaps")).stream().anyMatch(gap -> "DEPENDENCY_CLOSURE_UNPROVEN".equals(gap.get("reason"))));
            assertTrue(fixture.store.list("sourceCapture").isEmpty());
            assertFalse(captured.manifestJson().contains("export const"));
            Map<String, Object> row = file(files, "PROJECT", "src/value.ts");
            assertArrayEquals("export const value = 1;\n".getBytes(StandardCharsets.UTF_8), fixture.objects.readVerified(captured.snapshotId(), str(row, "contentSha256"), ((Number) row.get("byteLength")).longValue()));
        }
    }

    @Test
    void projectLibraryNamedSourceDoesNotCollideWithTrustedLibraryRoot() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.file("lib.es5.d.ts", "declare const localOnly: unique symbol;".getBytes(StandardCharsets.UTF_8));
            List<Map<String, Object>> files = objects(manifest(fixture.run()).get("files"));
            assertEquals("SOURCE", file(files, "PROJECT", "lib.es5.d.ts").get("role"));
            assertEquals("LIB", file(files, "LIB", "lib.es5.d.ts").get("role"));
            assertNotEquals(file(files, "PROJECT", "lib.es5.d.ts").get("sourceId"), file(files, "LIB", "lib.es5.d.ts").get("sourceId"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {".env", ".env.json", ".env.production", "nested/auth.json", "nested/credentials", "x.pem", "x.key", "id_rsa", "id_ed25519", ".aws/config.ts", ".codex/rules.ts"})
    void sensitivePathsAreNeverOpened(String path) throws Exception {
        try (var fixture = new Fixture()) {
            fixture.file(path, "synthetic-private-content".getBytes(StandardCharsets.UTF_8)); AtomicInteger reads = new AtomicInteger();
            var capture = new SourceSnapshotCapture(fixture.store, fixture.objects, libraries, SourceSnapshotCapture.Limits.defaults(), new SourceSnapshotCapture.Observation() {
                @Override public void beforeOpen(String relative) { reads.incrementAndGet(); }
            });
            Map<String, Object> manifest = manifest(capture.capture(fixture.envelope, id(), fixture.snapshotId));
            assertEquals(0, reads.get()); assertFalse(manifest.toString().contains("synthetic-private-content"));
            boolean omitted = objects(manifest.get("files")).stream().anyMatch(file -> "EXCLUDED_SENSITIVE".equals(file.get("reason")));
            boolean gap = objects(map(manifest, "coverage").get("gaps")).stream().anyMatch(item -> "EXCLUDED_SENSITIVE".equals(item.get("reason")));
            assertTrue(omitted || gap);
        }
    }

    @Test
    void invalidUtf8IsOmittedAndValidUtf8IsPreservedWithoutNormalization() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.file("bad.ts", new byte[] {(byte) 0xc3, 0x28});
            byte[] good = "\ufeffexport const 名称 = '值';\r\n".getBytes(StandardCharsets.UTF_8); fixture.file("good.ts", good);
            var captured = fixture.run(); List<Map<String, Object>> files = objects(manifest(captured).get("files"));
            assertEquals("UNSUPPORTED_ENCODING", file(files, "PROJECT", "bad.ts").get("reason"));
            Map<String, Object> row = file(files, "PROJECT", "good.ts");
            assertArrayEquals(good, fixture.objects.readVerified(captured.snapshotId(), str(row, "contentSha256"), ((Number) row.get("byteLength")).longValue()));
        }
    }

    @Test
    void fileByteTotalByteAndCountLimitsKeepExplicitOmissions() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.file("a.ts", new byte[9]); fixture.file("b.ts", new byte[4]); fixture.file("c.ts", new byte[4]); fixture.file("d.ts", new byte[1]);
            var capture = new SourceSnapshotCapture(fixture.store, fixture.objects, libraries, new SourceSnapshotCapture.Limits(3, 8, 5, 10, 10), new SourceSnapshotCapture.Observation() { });
            Map<String, Object> manifest = manifest(capture.capture(fixture.envelope, id(), fixture.snapshotId));
            List<Map<String, Object>> files = objects(manifest.get("files"));
            assertEquals("BYTE_LIMIT", file(files, "PROJECT", "a.ts").get("reason"));
            assertEquals("CAPTURED", file(files, "PROJECT", "b.ts").get("state"));
            assertEquals("BYTE_LIMIT", file(files, "PROJECT", "c.ts").get("reason"));
            assertFalse(files.stream().anyMatch(row -> "d.ts".equals(row.get("path"))));
            assertTrue(objects(map(manifest, "coverage").get("gaps")).stream().anyMatch(gap -> "FILE_LIMIT".equals(gap.get("reason"))));
        }
    }

    @Test
    void modificationAfterReadIsOmittedBeforeObjectPublication() throws Exception {
        try (var fixture = new Fixture()) {
            Path file = fixture.file("changed.ts", "const oldValue = 1;".getBytes(StandardCharsets.UTF_8));
            var capture = new SourceSnapshotCapture(fixture.store, fixture.objects, libraries, SourceSnapshotCapture.Limits.defaults(), new SourceSnapshotCapture.Observation() {
                @Override public void afterRead(String name) throws IOException { Files.writeString(file, "const changedValue = 222;"); }
            });
            Map<String, Object> manifest = manifest(capture.capture(fixture.envelope, id(), fixture.snapshotId));
            assertEquals("CHANGED_DURING_CAPTURE", file(objects(manifest.get("files")), "PROJECT", "changed.ts").get("reason"));
        }
    }

    @Test
    void deniedScopesAndGitPathsAreNotOpenedOrAddedToManifest() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.file("src/allowed.ts", "const ok = 1;".getBytes(StandardCharsets.UTF_8)); fixture.file("outside/secret.ts", "scope-secret".getBytes(StandardCharsets.UTF_8));
            fixture.file(".git/hidden.ts", "git-secret".getBytes(StandardCharsets.UTF_8));
            SourceAuthorityResolver.Envelope restricted = narrowedFixtureEnvelope(fixture.envelope, List.of(List.of("src/**")));
            List<String> opened = new ArrayList<>();
            var capture = new SourceSnapshotCapture(fixture.store, fixture.objects, libraries, SourceSnapshotCapture.Limits.defaults(), new SourceSnapshotCapture.Observation() {
                @Override public void beforeOpen(String name) { opened.add(name); }
            });
            Map<String, Object> manifest = manifest(capture.capture(restricted, id(), fixture.snapshotId));
            assertEquals(List.of("src/allowed.ts"), opened);
            assertFalse(manifest.toString().contains("secret.ts")); assertFalse(manifest.toString().contains("hidden.ts"));
        }
    }

    @Test
    void unsupportedFilesAndExcludedDirectoriesCannotClaimCompleteSourceSet() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.file("plain.js", "const value = 1;".getBytes(StandardCharsets.UTF_8)); fixture.file("node_modules/pkg/types.d.ts", "declare const ignored: number;".getBytes(StandardCharsets.UTF_8));
            Map<String, Object> manifest = manifest(fixture.run());
            assertEquals("UNSUPPORTED_FILE_TYPE", file(objects(manifest.get("files")), "PROJECT", "plain.js").get("reason"));
            assertEquals(false, map(manifest, "coverage").get("enumerationComplete")); assertEquals(false, map(manifest, "coverage").get("sourceSetComplete"));
        }
    }

    @Test
    void depthLimitIsAnExplicitDirectoryGap() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.file("a/b/c/deep.ts", "const deep = 1;".getBytes(StandardCharsets.UTF_8));
            var capture = new SourceSnapshotCapture(fixture.store, fixture.objects, libraries, new SourceSnapshotCapture.Limits(100, 1024, 4096, 100, 1), new SourceSnapshotCapture.Observation() { });
            Map<String, Object> manifest = manifest(capture.capture(fixture.envelope, id(), fixture.snapshotId));
            assertTrue(objects(map(manifest, "coverage").get("gaps")).stream().anyMatch(gap -> "a/b".equals(gap.get("path")) && "FILE_LIMIT".equals(gap.get("reason"))));
        }
    }

    @Test
    void directoryReadFailureProducesExplicitGapWithoutOpeningProjectFiles() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.file("value.ts", "const visible = 1;".getBytes(StandardCharsets.UTF_8));
            AtomicInteger reads = new AtomicInteger();
            var capture = new SourceSnapshotCapture(fixture.store, fixture.objects, libraries, SourceSnapshotCapture.Limits.defaults(), new SourceSnapshotCapture.Observation() {
                @Override public void beforeList(String name) throws IOException { throw new IOException("injected directory failure"); }
                @Override public void beforeOpen(String name) { reads.incrementAndGet(); }
            });
            Map<String, Object> manifest = manifest(capture.capture(fixture.envelope, id(), fixture.snapshotId));
            assertEquals(0, reads.get());
            assertTrue(objects(map(manifest, "coverage").get("gaps")).stream().anyMatch(gap -> "capture-root".equals(gap.get("path")) && "DIRECTORY_UNREADABLE".equals(gap.get("reason"))));
            assertEquals(false, map(manifest, "coverage").get("sourceSetComplete"));
        }
    }

    @Test
    void hardLinksAreActuallyCreatedAndRejectedBeforeReading() throws Exception {
        try (var fixture = new Fixture()) {
            Path outside = Files.writeString(fixture.data.resolve("outside.ts"), "synthetic-outside-hardlink");
            Files.createLink(fixture.workspace.resolve("hard.ts"), outside);
            AtomicInteger reads = new AtomicInteger();
            var capture = new SourceSnapshotCapture(fixture.store, fixture.objects, libraries, SourceSnapshotCapture.Limits.defaults(), new SourceSnapshotCapture.Observation() {
                @Override public void beforeOpen(String name) { reads.incrementAndGet(); }
            });
            Map<String, Object> manifest = manifest(capture.capture(fixture.envelope, id(), fixture.snapshotId));
            assertEquals(0, reads.get()); assertEquals("UNSUPPORTED_FILE_TYPE", file(objects(manifest.get("files")), "PROJECT", "hard.ts").get("reason"));
        }
    }

    @Test
    void windowsJunctionIsActuallyCreatedAndCannotExposeExternalSource() throws Exception {
        assumeTrue(System.getProperty("os.name", "").startsWith("Windows"));
        try (var fixture = new Fixture()) {
            Path outside = Files.createDirectories(fixture.data.resolve("outside")); Files.writeString(outside.resolve("secret.ts"), "synthetic-junction-secret");
            Path junction = fixture.workspace.resolve("linked");
            Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", junction.toString(), outside.toString()).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8); assertEquals(0, process.waitFor(), output);
            try {
                assertEquals(SourceCaptureFiles.Kind.LINK, SourceCaptureFiles.kind(junction));
                AtomicInteger reads = new AtomicInteger();
                var capture = new SourceSnapshotCapture(fixture.store, fixture.objects, libraries, SourceSnapshotCapture.Limits.defaults(), new SourceSnapshotCapture.Observation() {
                    @Override public void beforeOpen(String name) { reads.incrementAndGet(); }
                });
                Map<String, Object> manifest = manifest(capture.capture(fixture.envelope, id(), fixture.snapshotId));
                assertEquals(0, reads.get());
                assertTrue(objects(map(manifest, "coverage").get("gaps")).stream().anyMatch(gap -> "linked".equals(gap.get("path")) && "SYMLINK_OR_REPARSE".equals(gap.get("reason"))), manifest::toString);
                assertEquals(false, map(manifest, "coverage").get("enumerationComplete"));
                assertFalse(manifest.toString().contains("secret.ts"));
                SourceAuthorityResolver.Envelope restricted = narrowedFixtureEnvelope(fixture.envelope, List.of(List.of("linked/**")));
                assertFalse(restricted.permitsRead("linked"));
                Map<String, Object> scoped = manifest(capture.capture(restricted, id(), id()));
                assertEquals(0, reads.get());
                assertTrue(objects(map(scoped, "coverage").get("gaps")).stream().anyMatch(gap -> "linked".equals(gap.get("path")) && "SYMLINK_OR_REPARSE".equals(gap.get("reason"))));
                assertEquals(false, map(scoped, "coverage").get("sourceSetComplete"));
                assertFalse(scoped.toString().contains("secret.ts"));
            } finally { Files.deleteIfExists(junction); }
        }
    }

    @Test
    void invalidIdsLocksAndUntrustedLibrariesFailBeforeWriterReservation() throws Exception {
        try (var fixture = new Fixture()) {
            assertThrows(ApiException.class, () -> fixture.capture().capture(fixture.envelope, "wrong", fixture.snapshotId));
            synchronized (fixture.store) { assertThrows(ApiException.class, () -> fixture.run()); }
            assertFalse(Files.exists(fixture.data.resolve("source-snapshots").resolve(fixture.snapshotId)));
            Path bad = Files.createDirectories(fixture.data.resolve("bad-libraries"));
            assertThrows(ApiException.class, () -> SourceSnapshotCapture.TrustedLibraries.load(bad));
        }
    }

    @Test
    void registeredObjectReadDoesNotFallBackToLaterWorkspaceBytes() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.file("value.ts", "const capturedValue = 1;".getBytes(StandardCharsets.UTF_8));
            var captured = fixture.run(); Map<String, Object> row = file(objects(manifest(captured).get("files")), "PROJECT", "value.ts");
            fixture.file("value.ts", "const differentValue = 2;".getBytes(StandardCharsets.UTF_8));
            assertEquals("const capturedValue = 1;", new String(fixture.objects.readVerified(captured.snapshotId(), str(row, "contentSha256"), ((Number) row.get("byteLength")).longValue()), StandardCharsets.UTF_8));
            Files.delete(fixture.data.resolve("source-snapshots").resolve(captured.snapshotId()).resolve("objects").resolve(str(row, "contentSha256")));
            assertThrows(SourceObjectStore.StorageException.class, () -> fixture.objects.readVerified(captured.snapshotId(), str(row, "contentSha256"), ((Number) row.get("byteLength")).longValue()));
        }
    }

    private static Map<String, Object> manifest(SourceSnapshotCapture.Captured captured) throws Exception {
        SourceSnapshotMetadata.Validated validated = SourceSnapshotMetadata.validate(captured.captureId(), captured.taskId(), captured.authorityDigest(), captured.snapshotId(), captured.manifestJson(), captured.coverageJson(), captured.manifestDigest());
        assertEquals(captured.manifestJson(), validated.manifestJson());
        return JSON.readValue(captured.manifestJson(), new TypeReference<>() { });
    }

    private static Map<String, Object> file(List<Map<String, Object>> rows, String namespace, String name) {
        return rows.stream().filter(row -> namespace.equals(row.get("namespace")) && name.equals(row.get("path"))).findFirst().orElseThrow();
    }

    /**
     * 仅用于单元证明 capture 遵从更窄 envelope；真实 resolver 当前根 readScope 固定 **，此反射不属于生产 API。
     */
    private static SourceAuthorityResolver.Envelope narrowedFixtureEnvelope(SourceAuthorityResolver.Envelope original, List<List<String>> read) throws Exception {
        Map<String, Object> copy = JSON.readValue(original.canonicalJson(), new TypeReference<>() { });
        Map<String, Object> scope = map(copy, "scope"); scope.put("readScopeLayers", read);
        copy.put("scopeDigest", SourceSnapshotMetadata.digest(SourceSnapshotMetadata.canonicalJson(JSON.writeValueAsString(scope))));
        Constructor<SourceAuthorityResolver.Envelope> constructor = SourceAuthorityResolver.Envelope.class.getDeclaredConstructor(Map.class); constructor.setAccessible(true);
        return constructor.newInstance(copy);
    }
}
