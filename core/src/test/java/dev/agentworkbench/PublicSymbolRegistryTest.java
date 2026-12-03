package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QueryCondition;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实公共捕获与私有登记互证；协议资产只提供固定库文本，不启动 Node 或伪造 ROOT 来源。
 */
class PublicSymbolRegistryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir static Path libraryDirectory;
    @TempDir Path temporary;
    private static SourceSnapshotCapture.TrustedLibraries libraries;

    @BeforeAll
    static void pinnedLibraries() throws Exception {
        libraryDirectory = libraryDirectory.toRealPath();
        try (var input = PublicSymbolRegistryTest.class.getResourceAsStream("/symbols/launcher-v2/symbols.input.json")) {
            assertNotNull(input);
            for (Map<String, Object> file : objects(JSON.readValue(input, new TypeReference<Map<String, Object>>() { }).get("files"))) {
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
        ExecutionStore store = new ExecutionStore(JSON, data.toString());
        final SourceObjectStore objects = new SourceObjectStore(data);
        final TypeScriptAnalysisLauncher launcher = new TypeScriptAnalysisLauncher(JSON, null);
        final QueryAuthorityResolver authorities;

        Fixture(List<String> scope) throws Exception {
            store.put("executionNode", obj("id", "node", "version", 1, "enabled", true));
            store.put("repositoryBinding", obj("id", "binding", "version", 1, "projectId", "project", "executionNodeId", "node", "path", source.toString(), "enabled", true));
            store.put("project", obj("id", "project", "path", source.toString(), "repositoryBindingId", "binding", "enabled", true));
            Map<String, Object> contract = obj("id", "contract", "version", 1, "confirmed", true, "permissions", List.of("read", "search", "write"), "scope", scope);
            Map<String, Object> execution = obj("version", 1, "repositoryBindingId", "binding", "bindingVersion", 1, "executionNodeId", "node", "nodeVersion", 1,
                "sourcePath", source.toString(), "queryPermissions", TaskQueryPolicy.snapshot(contract, 1));
            store.put("task", obj("id", "task", "projectId", "project", "workspace", workspace.toString(), "version", "a".repeat(64), "contract", contract, "execution", execution));
            var facts = new QueryAuthorityResolver.Facts() {
                @Override public Map<String, Object> project(String value) { return store.get("project", value); }
                @Override public Map<String, Object> task(String value) { return store.get("task", value); }
                @Override public Map<String, Object> binding(String value) { return store.get("repositoryBinding", value); }
                @Override public Map<String, Object> node(String value) { return store.get("executionNode", value); }
                @Override public Object monitor() { return store; }
            };
            authorities = new QueryAuthorityResolver(facts, value -> {
                assertFalse(Thread.holdsLock(store), "directory checks must run outside the store monitor");
                try { return Path.of(value).toRealPath().toString(); }
                catch (IOException failure) { throw new UncheckedIOException(failure); }
            }, request -> {
                assertFalse(Thread.holdsLock(store), "workspace checks must run outside the store monitor");
                return obj("taskId", "task", "sourcePath", source.toString(), "path", workspace.toString(), "fixtureIdentity", "ready-directory");
            });
        }

        QuerySubject project() { return authorities.resolveProjectUser("project"); }
        QuerySubject task() { return authorities.resolveTaskUser("task"); }
        PublicSymbolRegistry registry() { return new PublicSymbolRegistry(store, authorities, objects, launcher); }
        SourceSnapshotCapture.Captured capture(QuerySubject subject, String query) {
            return new SourceSnapshotCapture(store, objects, libraries).capturePublic(subject, query, id(), id());
        }
        void query(QuerySubject subject, String query, QueryCondition condition, boolean claim) {
            assertTrue(store.beginRetrievalQuery(query, "request-" + query, subject, condition, Map.of(),
                RetrievalLedger.digest(subject.sourcePath() + "\n" + subject.captureScope().digest()), "ASYNC_QUERY_ENQUEUED").created());
            if (claim) assertTrue(store.claimRetrievalQuery(query, 0, subject.authorityDigest()));
        }
        void file(Path root, String name, String text) throws IOException {
            Path file = root.resolve(name); Files.createDirectories(file.getParent()); Files.writeString(file, text, StandardCharsets.UTF_8);
        }
        void reopen() throws Exception { store.close(); store = new ExecutionStore(JSON, data.toString()); }
        @Override public void close() throws Exception { store.close(); }
    }

    @Test
    void projectRegistrationBindsRealObjectsViewQueryAndDurableProofWithoutRootRecords() throws Exception {
        try (var fixture = new Fixture(List.of("**"))) {
            fixture.file(fixture.source, "src/名称😀.ts", "export const 名称 = 1;\n");
            fixture.file(fixture.source, "lib.es5.d.ts", "export declare const projectLibrary: string;\n");
            fixture.file(fixture.source, "package.json", "{\"type\":\"module\"}");
            QuerySubject subject = fixture.project(); String query = id(); QueryCondition condition = condition(subject, "名称", 17);
            fixture.query(subject, query, condition, true);
            var captured = fixture.capture(subject, query); var prepared = fixture.registry().register(subject, query, condition, 1, captured);
            var record = prepared.record(); var owner = prepared.owner(); var request = prepared.request(id(), id(), 30_000); var wire = object(request.input());
            assertEquals(98, prepared.files().size()); assertEquals(95, prepared.files().stream().filter(file -> "LIB".equals(file.namespace())).count());
            assertEquals(obj("operation", "symbols", "name", "名称", "limit", 17), wire.get("query"));
            assertEquals(2, wire.get("schemaVersion")); assertEquals(captured.snapshotId(), request.snapshotId());
            assertEquals(record.get("analysisViewId"), new TypeScriptAnalysisProtocolV2(JSON).analysisViewId(wire));
            assertDoesNotThrow(() -> new TypeScriptAnalysisProtocolV2(JSON).validateInput(request));
            assertEquals("sha256:" + RetrievalLedger.digest(str(record, "descriptorJson")), record.get("analysisViewId"));
            assertEquals(RetrievalLedger.digest(RetrievalLedger.json(wire.get("query"))), record.get("queryDigest"));
            String proof = str(record, "proofDigest"); record.remove("proofDigest");
            assertEquals(RetrievalLedger.digest(RetrievalLedger.json(record)), proof);
            assertEquals("PUBLIC_SYMBOL_QUERY", owner.identity().get("ownerKind")); assertEquals(query, owner.queryId());
            assertEquals("", owner.taskId()); assertEquals(subject.authorityDigest(), owner.authorityDigest());
            assertEquals(proof, owner.identity().get("proofDigest")); assertDoesNotThrow(owner::requireCurrent);
            assertEquals(prepared.record(), fixture.store.find("publicSymbolAnalysis", query));
            assertTrue(fixture.store.list("sourceAuthority").isEmpty()); assertTrue(fixture.store.list("agentRun").isEmpty());
            assertTrue(fixture.store.list("modelRequest").isEmpty()); assertTrue(fixture.store.list("operation").isEmpty());
            assertTrue(fixture.store.list("processSession").isEmpty());
            assertNull(fixture.store.sourceSnapshot(captured.snapshotId()));
        }
    }

    @Test
    void taskRegistrationUsesOnlyFrozenTaskScopeAndOriginalCapturedWorkspaceText() throws Exception {
        try (var fixture = new Fixture(List.of("src/allowed.ts"))) {
            fixture.file(fixture.source, "src/allowed.ts", "export const repositoryOnly = 0;");
            fixture.file(fixture.workspace, "src/allowed.ts", "export const capturedValue = 1;");
            fixture.file(fixture.workspace, "private.ts", "export const privateValue = 2;");
            QuerySubject subject = fixture.task(); String query = id(); var condition = condition(subject, "capturedValue", 500);
            fixture.query(subject, query, condition, true); var captured = fixture.capture(subject, query);
            fixture.file(fixture.workspace, "src/allowed.ts", "export const laterValue = 3;");
            var prepared = fixture.registry().register(subject, query, condition, 1, captured);
            Map<String, Object> wire = object(prepared.request(id(), id(), 1_000).input());
            List<Map<String, Object>> projectFiles = objects(wire.get("files")).stream().filter(file -> "PROJECT".equals(file.get("namespace"))).toList();
            assertEquals(1, projectFiles.size()); assertEquals("src/allowed.ts", projectFiles.getFirst().get("path"));
            assertEquals("export const capturedValue = 1;", projectFiles.getFirst().get("content"));
            assertFalse(RetrievalLedger.json(wire).contains("privateValue")); assertFalse(RetrievalLedger.json(wire).contains("laterValue"));
            assertEquals("task", prepared.owner().taskId()); assertEquals(subject.asMap(), prepared.record().get("subject"));
            assertEquals(500, map(wire, "query").get("limit")); assertDoesNotThrow(() -> fixture.launcher.validateInput(prepared.request(id(), id(), 1_000)));
            synchronized (fixture.store) { assertDoesNotThrow(prepared.owner()::requireCurrentFacts); }
            assertTrue(fixture.store.list("agentRun").isEmpty()); assertTrue(fixture.store.list("modelRequest").isEmpty());
        }
    }

    @Test
    void unclaimedMissingAndDifferentConditionsCannotRegisterTheSameCapture() throws Exception {
        try (var fixture = new Fixture(List.of("**"))) {
            fixture.file(fixture.source, "value.ts", "export const value = 1;");
            QuerySubject subject = fixture.project(); String query = id(); var condition = condition(subject, "value", 2);
            var captured = fixture.capture(subject, query); var registry = fixture.registry();
            assertThrows(ApiException.class, () -> registry.register(subject, query, condition, 1, captured));
            fixture.query(subject, query, condition, false);
            assertThrows(ApiException.class, () -> registry.register(subject, query, condition, 0, captured));
            assertTrue(fixture.store.claimRetrievalQuery(query, 0, subject.authorityDigest()));
            for (QueryCondition changed : List.of(condition(subject, "other", 2), condition(subject, "value", 3),
                    QueryCondition.keyword("value", Set.of(QueryCondition.SourceKind.PROJECT_FILES), 2))) {
                assertThrows(ApiException.class, () -> registry.register(subject, query, changed, 1, captured));
                assertNull(fixture.store.find("publicSymbolAnalysis", query));
            }
            assertThrows(ApiException.class, () -> registry.register(subject, query, condition, 2, captured));
            assertNotNull(registry.register(subject, query, condition, 1, captured));
        }
    }

    @Test
    void registrationIsSingleWinnerAndNeverOverwritesTheFirstProof() throws Exception {
        try (var fixture = new Fixture(List.of("**"))) {
            fixture.file(fixture.source, "value.ts", "export const value = 1;");
            QuerySubject subject = fixture.project(); String query = id(); var condition = condition(subject, "value", 5);
            fixture.query(subject, query, condition, true); var captured = fixture.capture(subject, query);
            var registry = fixture.registry(); AtomicInteger accepted = new AtomicInteger(), rejected = new AtomicInteger();
            CountDownLatch release = new CountDownLatch(1); var executor = Executors.newFixedThreadPool(2);
            try {
                List<java.util.concurrent.Future<?>> registrations = new ArrayList<>();
                for (int index = 0; index < 2; index++) registrations.add(executor.submit(() -> {
                    try {
                        assertTrue(release.await(5, TimeUnit.SECONDS)); registry.register(subject, query, condition, 1, captured); accepted.incrementAndGet();
                    } catch (ApiException denied) { rejected.incrementAndGet(); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
                }));
                release.countDown(); for (var registration : registrations) registration.get(15, TimeUnit.SECONDS);
                assertEquals(1, accepted.get()); assertEquals(1, rejected.get());
                var first = fixture.store.find("publicSymbolAnalysis", query);
                assertThrows(ApiException.class, () -> registry.register(subject, query, condition, 1, captured));
                assertEquals(first, fixture.store.find("publicSymbolAnalysis", query));
            } finally { release.countDown(); executor.shutdownNow(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)); }
        }
    }

    @Test
    void returnedCopiesCannotRewriteTheOwnerAndSupervisorRejectsReboundNameOrLimit() throws Exception {
        try (var fixture = new Fixture(List.of("**"))) {
            fixture.file(fixture.source, "value.ts", "export const value = 1;");
            QuerySubject subject = fixture.project(); String query = id(); var condition = condition(subject, "value", 5);
            fixture.query(subject, query, condition, true);
            var prepared = fixture.registry().register(subject, query, condition, 1, fixture.capture(subject, query));
            map(prepared.record(), "wireQuery").put("name", "tampered-copy"); prepared.owner().identity().put("queryDigest", "0".repeat(64));
            var request = prepared.request(id(), id(), 1_000); Map<String, Object> original = object(request.input());
            assertEquals("value", map(original, "query").get("name")); assertDoesNotThrow(prepared::requireCurrent);
            AtomicInteger starts = new AtomicInteger(); ResourceManager resources = new ResourceManager();
            try (var supervisor = new LanguageAnalysisSupervisor(fixture.store, null, new ManagedProcessLedger(fixture.store), resources, JSON, builder -> {
                starts.incrementAndGet(); throw new AssertionError("changed query must never reach process start");
            })) {
                for (Consumer<Map<String, Object>> change : List.<Consumer<Map<String, Object>>>of(
                        value -> map(value, "query").put("name", "other"), value -> map(value, "query").put("limit", 6))) {
                    Map<String, Object> changed = object(request.input()); change.accept(changed);
                    assertDoesNotThrow(() -> fixture.launcher.validateInput(request(changed)));
                    ApiException denied = assertThrows(ApiException.class, () -> supervisor.submitQuery(prepared.owner(), request(changed), fixture.launcher, LanguageAnalysisSupervisor.Limits.defaults()));
                    assertEquals(403, denied.status());
                }
                assertEquals(0, starts.get()); assertTrue(fixture.store.list("processSession").isEmpty());
            }
        }
    }

    @Test
    void everyDurableProofChangeFencesTheOriginalOwner() throws Exception {
        try (var fixture = new Fixture(List.of("**"))) {
            fixture.file(fixture.source, "value.ts", "export const value = 1;");
            QuerySubject subject = fixture.project(); String query = id(); var condition = condition(subject, "value", 5);
            fixture.query(subject, query, condition, true);
            var prepared = fixture.registry().register(subject, query, condition, 1, fixture.capture(subject, query));
            for (Consumer<Map<String, Object>> change : List.<Consumer<Map<String, Object>>>of(
                    value -> value.put("proofDigest", "0".repeat(64)), value -> value.put("snapshotId", id()),
                    value -> value.put("analysisViewId", "sha256:" + "0".repeat(64)), value -> value.put("claimRevision", 2),
                    value -> map(value, "wireQuery").put("name", "other"), value -> map(value, "engine").put("version", "5.8.0"))) {
                var changed = prepared.record(); change.accept(changed); fixture.store.put("publicSymbolAnalysis", changed);
                assertThrows(ApiException.class, prepared.owner()::requireCurrentFacts);
                assertThrows(ApiException.class, () -> prepared.request(id(), id(), 1_000));
                fixture.store.put("publicSymbolAnalysis", prepared.record()); assertDoesNotThrow(prepared::requireCurrent);
            }
        }
    }

    @Test
    void cancellationAndRevisionChangeFenceRegistrationAndPreviouslyPreparedInput() throws Exception {
        try (var fixture = new Fixture(List.of("**"))) {
            fixture.file(fixture.source, "value.ts", "export const value = 1;");
            QuerySubject subject = fixture.project(); String query = id(); var condition = condition(subject, "value", 5);
            fixture.query(subject, query, condition, true); var captured = fixture.capture(subject, query); var registry = fixture.registry();
            var prepared = registry.register(subject, query, condition, 1, captured);
            assertTrue(fixture.store.requestRetrievalCancellation(query, 1, subject.authorityDigest()));
            assertEquals("CANCEL_REQUESTED", fixture.store.retrievalQuery(query).get("status"));
            assertThrows(ApiException.class, prepared.owner()::requireCurrentFacts);
            assertThrows(ApiException.class, prepared::requireCurrent);
            assertThrows(ApiException.class, () -> prepared.request(id(), id(), 1_000));
            assertThrows(ApiException.class, () -> registry.register(subject, query, condition, 2, captured));
            assertEquals(1, fixture.store.list("publicSymbolAnalysis").size()); assertTrue(fixture.store.list("processSession").isEmpty());
        }
    }

    @Test
    void currentAuthorityAndPhysicalRootAreIndependentFences() throws Exception {
        try (var fixture = new Fixture(List.of("**"))) {
            fixture.file(fixture.source, "value.ts", "export const value = 1;");
            QuerySubject subject = fixture.project(); String query = id(); var condition = condition(subject, "value", 5);
            fixture.query(subject, query, condition, true);
            var prepared = fixture.registry().register(subject, query, condition, 1, fixture.capture(subject, query));
            var node = fixture.store.get("executionNode", "node"); node.put("enabled", false); fixture.store.put("executionNode", node);
            assertThrows(ApiException.class, prepared.owner()::requireCurrentFacts); assertThrows(ApiException.class, prepared::requireCurrent);
            node.put("enabled", true); fixture.store.put("executionNode", node); assertDoesNotThrow(prepared::requireCurrent);
            Path moved = fixture.data.resolve("original-project").toAbsolutePath().normalize();
            assertTrue(fixture.source.startsWith(fixture.data)); assertTrue(moved.startsWith(fixture.data));
            Files.move(fixture.source, moved); Files.createDirectory(fixture.source);
            assertEquals(subject, fixture.project());
            synchronized (fixture.store) { assertDoesNotThrow(prepared.owner()::requireCurrentFacts); }
            assertThrows(ApiException.class, prepared::requireCurrent);
            assertThrows(ApiException.class, () -> prepared.request(id(), id(), 1_000));
        }
    }

    @Test
    void objectsMissingAtRegistrationCannotFallbackToTheLiveProject() throws Exception {
        try (var fixture = new Fixture(List.of("**"))) {
            fixture.file(fixture.source, "value.ts", "export const original = 1;");
            QuerySubject subject = fixture.project(); String query = id(); var condition = condition(subject, "value", 5);
            fixture.query(subject, query, condition, true); var captured = fixture.capture(subject, query);
            Map<String, Object> manifest = object(captured.manifestJson().getBytes(StandardCharsets.UTF_8));
            var file = objects(manifest.get("files")).stream().filter(row -> "PROJECT".equals(row.get("namespace"))).findFirst().orElseThrow();
            Path stored = fixture.data.resolve("source-snapshots").resolve(captured.snapshotId()).resolve("objects").resolve(str(file, "contentSha256"));
            assertTrue(stored.toAbsolutePath().normalize().startsWith(fixture.data)); Files.delete(stored);
            fixture.file(fixture.source, "value.ts", "export const liveReplacement = 2;");
            assertThrows(ApiException.class, () -> fixture.registry().register(subject, query, condition, 1, captured));
            assertNull(fixture.store.find("publicSymbolAnalysis", query)); assertTrue(fixture.store.healthy());
        }
    }

    @Test
    void publicMetadataRejectsChangedActorIdentityScopeViewAndUnknownFieldsEvenWithFreshDigest() throws Exception {
        try (var fixture = new Fixture(List.of("src/allowed.ts"))) {
            fixture.file(fixture.workspace, "src/allowed.ts", "export const allowed = 1;");
            QuerySubject subject = fixture.task(); String query = id(); var captured = fixture.capture(subject, query);
            assertDoesNotThrow(() -> SourceSnapshotMetadata.validatePublic(subject, query, captured));
            for (Consumer<Map<String, Object>> change : List.<Consumer<Map<String, Object>>>of(
                    value -> value.put("actorKind", "ROOT_STAGE"), value -> value.put("queryId", id()),
                    value -> value.put("taskId", "other-task"), value -> value.put("projectId", "other-project"),
                    value -> value.put("scopeDigest", "0".repeat(64)), value -> value.put("subjectAuthorityDigest", "0".repeat(64)),
                    value -> map(value, "workspace").put("taskId", "other-task"),
                    value -> map(value, "workspaceIdentity").put("nativeKey", "changed"),
                    value -> map(value, "view").put("optionsDigest", "0".repeat(64)),
                    value -> map(value, "view").put("libraryManifestDigest", "0".repeat(64)),
                    value -> value.put("operationId", "invented-root-operation"),
                    value -> objects(value.get("files")).stream().filter(row -> "PROJECT".equals(row.get("namespace"))).findFirst().orElseThrow().put("path", "private.ts"))) {
                var changed = changeManifest(captured, change);
                assertThrows(ApiException.class, () -> SourceSnapshotMetadata.validatePublic(subject, query, changed));
            }
            assertThrows(ApiException.class, () -> SourceSnapshotMetadata.validatePublic(QuerySubject.localOwner(), query, captured));
            assertThrows(ApiException.class, () -> SourceSnapshotMetadata.validate(captured.captureId(), captured.taskId(), captured.authorityDigest(), captured.snapshotId(), captured.manifestJson(), captured.coverageJson(), captured.manifestDigest()));
        }
    }

    @Test
    void restartRetainsProofButInterruptsOriginalClaimAndCannotReplayItsCapturedInput() throws Exception {
        try (var fixture = new Fixture(List.of("**"))) {
            fixture.file(fixture.source, "value.ts", "export const value = 1;");
            QuerySubject subject = fixture.project(); String query = id(); var condition = condition(subject, "value", 5);
            fixture.query(subject, query, condition, true); var captured = fixture.capture(subject, query);
            var prepared = fixture.registry().register(subject, query, condition, 1, captured); var proof = prepared.record();
            fixture.reopen(); assertEquals("INTERRUPTED", fixture.store.retrievalQuery(query).get("status"));
            assertEquals(proof, fixture.store.find("publicSymbolAnalysis", query));
            assertThrows(ApiException.class, () -> fixture.registry().register(fixture.project(), query, condition, 1, captured));
            assertFalse(fixture.store.claimRetrievalQuery(query, 0, subject.authorityDigest()));
            assertTrue(fixture.store.list("processSession").isEmpty()); assertTrue(fixture.store.list("agentRun").isEmpty());
            assertEquals("CORE_REOPENED_NO_REPLAY", fixture.store.retrievalQueryEvents(query).getLast().get("reason"));
        }
    }

    @Test
    void publicObjectReadsAndRequestCreationRefuseToRunUnderStoreMonitor() throws Exception {
        try (var fixture = new Fixture(List.of("**"))) {
            QuerySubject subject = fixture.project(); String query = id(); var condition = condition(subject, "value", 5);
            fixture.query(subject, query, condition, true); var captured = fixture.capture(subject, query); var registry = fixture.registry();
            synchronized (fixture.store) { assertThrows(ApiException.class, () -> registry.register(subject, query, condition, 1, captured)); }
            var prepared = registry.register(subject, query, condition, 1, captured);
            synchronized (fixture.store) {
                assertThrows(ApiException.class, prepared::requireCurrent);
                assertThrows(ApiException.class, () -> prepared.request(id(), id(), 1_000));
                assertDoesNotThrow(prepared.owner()::requireCurrentFacts);
            }
        }
    }

    private static QueryCondition condition(QuerySubject subject, String name, int limit) {
        return new QueryCondition(QueryCondition.TYPESCRIPT_SYMBOL_V1, name,
            Set.of(subject.taskId().isEmpty() ? QueryCondition.SourceKind.PROJECT_FILES : QueryCondition.SourceKind.TASK_WORKSPACE), limit);
    }

    private static Map<String, Object> object(byte[] encoded) throws IOException { return JSON.readValue(encoded, new TypeReference<>() { }); }

    private static LanguageAnalysisSupervisor.CapturedRequest request(Map<String, Object> wire) throws IOException {
        return new LanguageAnalysisSupervisor.CapturedRequest(str(wire, "requestId"), str(wire, "snapshotId"), str(wire, "generationId"), JSON.writeValueAsBytes(wire));
    }

    private static SourceSnapshotCapture.Captured changeManifest(SourceSnapshotCapture.Captured original, Consumer<Map<String, Object>> change) throws IOException {
        var manifest = object(original.manifestJson().getBytes(StandardCharsets.UTF_8)); change.accept(manifest);
        String canonical = SourceSnapshotMetadata.canonicalJson(JSON.writeValueAsString(manifest));
        String coverage = SourceSnapshotMetadata.canonicalJson(JSON.writeValueAsString(manifest.get("coverage")));
        return new SourceSnapshotCapture.Captured(original.captureId(), original.snapshotId(), original.taskId(), original.authorityDigest(), canonical, coverage,
            SourceSnapshotMetadata.digest(canonical), original.objects());
    }
}
