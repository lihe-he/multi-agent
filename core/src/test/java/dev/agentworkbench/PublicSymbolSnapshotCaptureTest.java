package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TaskQueryPolicy;
import dev.agentworkbench.runtime.SourceObjectStore;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 公共捕获复用固定协议测试资产；任务物理核验夹具不替代 Registry 的当前授权及发布门禁。
 */
class PublicSymbolSnapshotCaptureTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir static Path libraryDirectory;
    @TempDir Path temporary;
    private static SourceSnapshotCapture.TrustedLibraries libraries;

    @BeforeAll
    static void pinnedFixtureLibraries() throws Exception {
        libraryDirectory = libraryDirectory.toRealPath();
        try (var input = PublicSymbolSnapshotCaptureTest.class.getResourceAsStream("/symbols/launcher-v2/symbols.input.json")) {
            assertNotNull(input);
            Map<String, Object> fixture = JSON.readValue(input, new TypeReference<>() { });
            for (Map<String, Object> file : objects(fixture.get("files"))) {
                if ("LIB".equals(file.get("namespace"))) Files.writeString(libraryDirectory.resolve(str(file, "path")), str(file, "content"), StandardCharsets.UTF_8);
            }
        }
        libraries = SourceSnapshotCapture.TrustedLibraries.load(libraryDirectory);
        assertEquals(95, libraries.size());
    }

    private final class Fixture implements AutoCloseable {
        final Path data = Files.createDirectories(temporary.resolve(UUID.randomUUID().toString())).toRealPath();
        final Path source = Files.createDirectories(data.resolve("project")).toRealPath();
        final Path workspace = Files.createDirectories(data.resolve("workspaces/task/work")).toRealPath();
        final ExecutionStore store = new ExecutionStore(JSON, data.toString());
        final SourceObjectStore objects = new SourceObjectStore(data);
        final QueryAuthorityResolver resolver;

        Fixture(List<String> scope) throws Exception {
            store.put("executionNode", obj("id", "node", "version", 1, "enabled", true));
            store.put("repositoryBinding", obj("id", "binding", "version", 1, "projectId", "project", "executionNodeId", "node", "path", source.toString(), "enabled", true));
            store.put("project", obj("id", "project", "path", source.toString(), "repositoryBindingId", "binding", "enabled", true));
            Map<String, Object> contract = obj("id", "contract", "version", 1, "confirmed", true, "permissions", List.of("read", "search", "write"), "scope", scope);
            Map<String, Object> execution = obj("version", 1, "repositoryBindingId", "binding", "bindingVersion", 1, "executionNodeId", "node", "nodeVersion", 1,
                "sourcePath", source.toString(), "queryPermissions", TaskQueryPolicy.snapshot(contract, 1));
            store.put("task", obj("id", "task", "projectId", "project", "workspace", workspace.toString(), "version", "a".repeat(64), "contract", contract, "execution", execution));
            QueryAuthorityResolver.Facts facts = new QueryAuthorityResolver.Facts() {
                @Override public Map<String, Object> project(String id) { return store.get("project", id); }
                @Override public Map<String, Object> task(String id) { return store.get("task", id); }
                @Override public Map<String, Object> binding(String id) { return store.get("repositoryBinding", id); }
                @Override public Map<String, Object> node(String id) { return store.get("executionNode", id); }
                @Override public Object monitor() { return store; }
            };
            resolver = new QueryAuthorityResolver(facts, value -> {
                try { return Path.of(value).toRealPath().toString(); }
                catch (IOException failure) { throw new UncheckedIOException(failure); }
            }, request -> {
                assertEquals("task", request.taskId()); assertEquals(workspace.toString(), request.workspace());
                return obj("taskId", "task", "sourcePath", source.toString(), "path", workspace.toString(), "fixtureIdentity", "ready-directory");
            });
        }

        QuerySubject project() { return resolver.resolveProjectUser("project"); }
        QuerySubject task() { return resolver.resolveTaskUser("task"); }
        SourceSnapshotCapture capture() { return new SourceSnapshotCapture(store, objects, libraries); }
        Path file(Path root, String name, String content) throws IOException {
            Path file = root.resolve(name); Files.createDirectories(file.getParent()); return Files.writeString(file, content, StandardCharsets.UTF_8);
        }
        @Override public void close() throws Exception { store.close(); }
    }

    @Test
    void projectManifestPreservesQueryActorPhysicalIdentityAndPinnedLibraryNamespaces() throws Exception {
        try (var fixture = new Fixture(List.of("src/**"))) {
            fixture.file(fixture.source, "src/名称😀.ts", "export const 名称 = 1;\n");
            fixture.file(fixture.source, "package.json", "{\"type\":\"module\"}");
            fixture.file(fixture.source, "lib.es5.d.ts", "declare const localOnly: unique symbol;");
            String queryId = id(); QuerySubject subject = fixture.project();
            var captured = fixture.capture().capturePublic(subject, queryId, id(), id()); Map<String, Object> manifest = manifest(captured);
            assertEquals("PUBLIC_TYPESCRIPT_CAPTURE_V1", manifest.get("kind")); assertEquals(queryId, manifest.get("queryId"));
            assertEquals("PROJECT_USER", manifest.get("actorKind")); assertEquals("project", manifest.get("projectId"));
            assertEquals("", manifest.get("taskId")); assertEquals("", captured.taskId());
            assertEquals(subject.authorityDigest(), manifest.get("subjectAuthorityDigest")); assertEquals(subject.authorityDigest(), captured.authorityDigest());
            assertFalse(manifest.containsKey("operationId")); assertFalse(manifest.containsKey("authorityDigest"));
            assertEquals("REPOSITORY_BINDING", map(manifest, "workspace").get("kind"));
            assertEquals(fixture.source.toString(), map(manifest, "workspaceIdentity").get("path"));
            assertFalse(str(map(manifest, "workspaceIdentity"), "fileKey").isBlank());
            assertFalse(str(map(manifest, "workspaceIdentity"), "nativeKey").isBlank());
            assertEquals(subject.captureScope().digest(), manifest.get("scopeDigest"));
            assertEquals(2, map(manifest, "view").get("protocolVersion"));
            assertEquals(SourceAnalysisService.optionsDigest(JSON), map(manifest, "view").get("optionsDigest"));
            List<Map<String, Object>> files = objects(manifest.get("files"));
            assertEquals(98, files.size()); assertEquals(95, files.stream().filter(file -> "LIB".equals(file.get("namespace"))).count());
            assertEquals("SOURCE", file(files, "PROJECT", "lib.es5.d.ts").get("role"));
            assertNotEquals(file(files, "PROJECT", "lib.es5.d.ts").get("sourceId"), file(files, "LIB", "lib.es5.d.ts").get("sourceId"));
            assertEquals("RESOLUTION_METADATA", file(files, "PROJECT", "package.json").get("role"));
            assertEquals("PARTIAL", map(manifest, "coverage").get("status")); assertEquals(false, map(manifest, "coverage").get("dependencyClosureComplete"));
            assertTrue(fixture.store.list("agentRun").isEmpty()); assertTrue(fixture.store.list("modelRequest").isEmpty()); assertTrue(fixture.store.list("operation").isEmpty());
            assertThrows(ApiException.class, () -> SourceSnapshotMetadata.validate(captured.captureId(), captured.taskId(), captured.authorityDigest(), captured.snapshotId(), captured.manifestJson(), captured.coverageJson(), captured.manifestDigest()));
        }
    }

    @Test
    void taskScopeFiltersBeforeDirectoryAttributesCountsAndOpeningAnyProjectFile() throws Exception {
        try (var fixture = new Fixture(List.of("src/allowed.ts"))) {
            fixture.file(fixture.source, "src/allowed.ts", "export const wrongWorkspace = 1;");
            fixture.file(fixture.workspace, "src/allowed.ts", "export const allowed = 2;");
            for (int index = 0; index < 80; index++) {
                fixture.file(fixture.workspace, "denied-" + index + "/private.ts", "synthetic-private-source");
                fixture.file(fixture.workspace, "src/denied-" + index + ".ts", "synthetic-private-source");
            }
            List<String> listed = new ArrayList<>(), opened = new ArrayList<>();
            var capture = new SourceSnapshotCapture(fixture.store, fixture.objects, libraries, new SourceSnapshotCapture.Limits(1, 512, 512, 2, 2), new SourceSnapshotCapture.Observation() {
                @Override public void beforeList(String name) { listed.add(name); }
                @Override public void beforeOpen(String name) { opened.add(name); }
            });
            QuerySubject subject = fixture.task(); assertFalse(subject.captureScope().permits("src/denied-0.ts"));
            var captured = capture.capturePublic(subject, id(), id(), id()); Map<String, Object> manifest = manifest(captured);
            assertEquals(List.of("", "src"), listed); assertEquals(List.of("src/allowed.ts"), opened);
            assertFalse(captured.manifestJson().contains("denied-")); assertFalse(captured.manifestJson().contains("synthetic-private-source"));
            assertEquals("TASK_USER", manifest.get("actorKind")); assertEquals("task", captured.taskId());
            assertEquals(fixture.workspace.toString(), map(manifest, "workspaceIdentity").get("path"));
            assertEquals(96, num(map(manifest, "coverage"), "candidateCount", -1));
            assertEquals(true, map(manifest, "coverage").get("enumerationComplete"));
            Map<String, Object> selected = file(objects(manifest.get("files")), "PROJECT", "src/allowed.ts");
            assertEquals("export const allowed = 2;", new String(fixture.objects.readVerified(captured.snapshotId(), str(selected, "contentSha256"), ((Number) selected.get("byteLength")).longValue()), StandardCharsets.UTF_8));
        }
    }

    @Test
    void unresolvedAndGrantActorsInvalidIdsAndStoreLockFailBeforeObjectReservation() throws Exception {
        try (var fixture = new Fixture(List.of("src/**"))) {
            for (QuerySubject actor : List.of(QuerySubject.localOwner(), QuerySubject.projectGrant("project", "grant"), fixture.resolver.resolveProjectGrant("grant", ignored -> "project"))) {
                String snapshot = id(); assertThrows(ApiException.class, () -> fixture.capture().capturePublic(actor, id(), id(), snapshot));
                assertFalse(Files.exists(fixture.data.resolve("source-snapshots").resolve(snapshot)));
            }
            QuerySubject subject = fixture.project();
            assertThrows(ApiException.class, () -> fixture.capture().capturePublic(subject, "invalid", id(), id()));
            String snapshot = id(); assertThrows(ApiException.class, () -> fixture.capture().capturePublic(subject, id(), snapshot, snapshot));
            synchronized (fixture.store) { assertThrows(ApiException.class, () -> fixture.capture().capturePublic(subject, id(), id(), snapshot)); }
            assertFalse(Files.exists(fixture.data.resolve("source-snapshots").resolve(snapshot)));
            Map<String, Object> task = fixture.store.get("task", "task"); map(task, "contract").put("permissions", List.of("read")); fixture.store.put("task", task);
            assertThrows(ApiException.class, fixture::task);
        }
    }

    @Test
    void publicSensitivePathsAndHardlinksCannotDeliverProjectBytes() throws Exception {
        try (var fixture = new Fixture(List.of("**"))) {
            fixture.file(fixture.source, ".aws/private.ts", "synthetic-sensitive-source"); fixture.file(fixture.source, "secrets.key", "synthetic-sensitive-source");
            Path outside = Files.writeString(fixture.data.resolve("outside.ts"), "synthetic-hardlink-source");
            Files.createLink(fixture.source.resolve("hard.ts"), outside);
            AtomicInteger opened = new AtomicInteger();
            var capture = new SourceSnapshotCapture(fixture.store, fixture.objects, libraries, SourceSnapshotCapture.Limits.defaults(), new SourceSnapshotCapture.Observation() {
                @Override public void beforeOpen(String name) { opened.incrementAndGet(); }
            });
            Map<String, Object> manifest = manifest(capture.capturePublic(fixture.project(), id(), id(), id()));
            assertEquals(0, opened.get()); assertFalse(manifest.toString().contains("synthetic-"));
            assertEquals("UNSUPPORTED_FILE_TYPE", file(objects(manifest.get("files")), "PROJECT", "hard.ts").get("reason"));
            assertEquals("EXCLUDED_SENSITIVE", file(objects(manifest.get("files")), "PROJECT", "secrets.key").get("reason"));
            assertFalse(manifest.toString().contains("private.ts")); assertEquals(false, map(manifest, "coverage").get("sourceSetComplete"));
        }
    }

    @Test
    void invalidEncodingChangedFilesAndUnsupportedTypesKeepExplicitCoverage() throws Exception {
        try (var fixture = new Fixture(List.of("**"))) {
            Path changed = fixture.file(fixture.source, "changed.ts", "export const old = 1;");
            fixture.file(fixture.source, "other.java", "class Other {}");
            Files.write(fixture.source.resolve("bad.ts"), new byte[] {(byte) 0xc3, 0x28});
            var capture = new SourceSnapshotCapture(fixture.store, fixture.objects, libraries, SourceSnapshotCapture.Limits.defaults(), new SourceSnapshotCapture.Observation() {
                @Override public void afterRead(String name) throws IOException { if (name.equals("changed.ts")) Files.writeString(changed, "export const changed = 222;"); }
            });
            Map<String, Object> manifest = manifest(capture.capturePublic(fixture.project(), id(), id(), id())); List<Map<String, Object>> files = objects(manifest.get("files"));
            assertEquals("UNSUPPORTED_ENCODING", file(files, "PROJECT", "bad.ts").get("reason"));
            assertEquals("CHANGED_DURING_CAPTURE", file(files, "PROJECT", "changed.ts").get("reason"));
            assertEquals("UNSUPPORTED_FILE_TYPE", file(files, "PROJECT", "other.java").get("reason"));
            assertEquals(false, map(manifest, "coverage").get("sourceSetComplete"));
        }
    }

    @Test
    void capturedObjectsNeverReadLaterWorkspaceBytesOrFallbackAfterTampering() throws Exception {
        try (var fixture = new Fixture(List.of("**"))) {
            fixture.file(fixture.source, "value.ts", "export const original = 1;");
            var captured = fixture.capture().capturePublic(fixture.project(), id(), id(), id());
            Map<String, Object> row = file(objects(manifest(captured).get("files")), "PROJECT", "value.ts");
            fixture.file(fixture.source, "value.ts", "export const replacement = 2;");
            assertEquals("export const original = 1;", new String(fixture.objects.readVerified(captured.snapshotId(), str(row, "contentSha256"), ((Number) row.get("byteLength")).longValue()), StandardCharsets.UTF_8));
            Files.delete(fixture.data.resolve("source-snapshots").resolve(captured.snapshotId()).resolve("objects").resolve(str(row, "contentSha256")));
            assertThrows(SourceObjectStore.StorageException.class, () -> fixture.objects.readVerified(captured.snapshotId(), str(row, "contentSha256"), ((Number) row.get("byteLength")).longValue()));
        }
    }

    @Test
    void publicCaptureCoverageAndObjectProjectionValidateWithoutWorkerProtocolChanges() throws Exception {
        try (var fixture = new Fixture(List.of("**"))) {
            fixture.file(fixture.source, "src/value.ts", "export const value = 1;"); fixture.file(fixture.source, "package.json", "{\"type\":\"commonjs\"}");
            var captured = fixture.capture().capturePublic(fixture.project(), id(), id(), id()); Map<String, Object> manifest = manifest(captured);
            List<Map<String, Object>> files = new ArrayList<>();
            for (Map<String, Object> file : objects(manifest.get("files"))) {
                if (!"CAPTURED".equals(file.get("state"))) continue;
                String sha = str(file, "contentSha256");
                String content = new String(fixture.objects.readVerified(captured.snapshotId(), sha, ((Number) file.get("byteLength")).longValue()), StandardCharsets.UTF_8);
                files.add(obj("sourceId", file.get("sourceId"), "namespace", file.get("namespace"), "path", file.get("path"), "kind", file.get("role"), "version", "sha256:" + sha, "sha256", sha, "content", content));
            }
            String request = id(), generation = id();
            Map<String, Object> wire = obj("schemaVersion", 2, "requestId", request, "snapshotId", captured.snapshotId(), "generationId", generation,
                "libraryManifestSha256", TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256, "files", files, "options", SourceAnalysisService.defaultOptions(),
                "captureCoverage", manifest.get("coverage"), "query", obj("operation", "symbols", "name", "value", "limit", 100));
            TypeScriptAnalysisProtocolV2 protocol = new TypeScriptAnalysisProtocolV2(JSON); wire.put("analysisViewId", protocol.analysisViewId(wire));
            assertDoesNotThrow(() -> protocol.validateInput(new LanguageAnalysisSupervisor.CapturedRequest(request, captured.snapshotId(), generation, JSON.writeValueAsBytes(wire))));
        }
    }

    private static Map<String, Object> manifest(SourceSnapshotCapture.Captured captured) throws Exception {
        assertEquals(captured.manifestJson(), SourceSnapshotMetadata.canonicalJson(captured.manifestJson()));
        assertEquals(captured.manifestDigest(), SourceSnapshotMetadata.digest(captured.manifestJson()));
        Map<String, Object> manifest = JSON.readValue(captured.manifestJson(), new TypeReference<>() { });
        assertEquals(JSON.readTree(captured.coverageJson()), JSON.valueToTree(manifest.get("coverage")));
        return manifest;
    }

    private static Map<String, Object> file(List<Map<String, Object>> files, String namespace, String path) {
        return files.stream().filter(row -> namespace.equals(row.get("namespace")) && path.equals(row.get("path"))).findFirst().orElseThrow();
    }
}
