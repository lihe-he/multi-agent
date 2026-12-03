package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.runtime.SourceObjectStore;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实公共捕获和登记上的诊断可见性；发布及模型消费记录是明确隔离夹具，不声称实际引擎或模型执行。
 */
class PublicSymbolDiagnosticsVisibilityTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PAYLOAD = "ISOLATED_SYMBOL_DIAGNOSTIC_PAYLOAD";
    @TempDir static Path libraryDirectory;
    @TempDir Path directory;
    private static SourceSnapshotCapture.TrustedLibraries libraries;

    @BeforeAll
    static void pinnedLibraries() throws Exception {
        libraryDirectory = libraryDirectory.toRealPath();
        try (var input = PublicSymbolDiagnosticsVisibilityTest.class.getResourceAsStream("/symbols/launcher-v2/symbols.input.json")) {
            assertNotNull(input);
            Map<String, Object> fixture = JSON.readValue(input, new TypeReference<>() { });
            for (var file : objects(fixture.get("files"))) if ("LIB".equals(file.get("namespace"))) Files.writeString(libraryDirectory.resolve(str(file, "path")), str(file, "content"), StandardCharsets.UTF_8);
        }
        libraries = SourceSnapshotCapture.TrustedLibraries.load(libraryDirectory); assertEquals(95, libraries.size());
    }

    private final class Fixture implements AutoCloseable {
        final Path data = Files.createDirectories(directory.resolve("data")).toRealPath();
        final Path source = Files.createDirectories(directory.resolve("project")).toRealPath();
        final ExecutionStore store = new ExecutionStore(JSON, data.toString());
        final WorkspaceRuntime runtime = new WorkspaceRuntime(JSON, data.toString());
        final WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        final RetrievalDiagnosticsService diagnostics = new RetrievalDiagnosticsService(store, catalog, runtime);
        final QuerySubject subject;
        final String queryId = id(), candidateId = "b".repeat(64);
        final QueryCondition condition = new QueryCondition(QueryCondition.TYPESCRIPT_SYMBOL_V1, "value", Set.of(QueryCondition.SourceKind.PROJECT_FILES), 10);

        Fixture() throws Exception {
            Files.writeString(source.resolve("value.ts"), "export const value = 1;\n", StandardCharsets.UTF_8);
            store.put("executionNode", obj("id", "node", "version", 1, "enabled", true));
            store.put("repositoryBinding", obj("id", "binding", "version", 1, "enabled", true, "projectId", "project", "executionNodeId", "node", "path", source.toString()));
            store.put("project", obj("id", "project", "path", source.toString(), "repositoryBindingId", "binding", "enabled", true));
            subject = QueryAuthorities.host(store, runtime).resolveProjectUser("project");
            assertTrue(store.beginRetrievalQuery(queryId, "diagnostic-visibility-" + queryId, subject, condition, Map.of(),
                RetrievalLedger.digest(subject.sourcePath() + "\n" + subject.captureScope().digest()), "ASYNC_QUERY_ENQUEUED").created());
            assertTrue(store.claimRetrievalQuery(queryId, 0, subject.authorityDigest()));
            var objects = new SourceObjectStore(data); var launcher = new TypeScriptAnalysisLauncher(JSON, null);
            var captured = new SourceSnapshotCapture(store, objects, libraries).capturePublic(subject, queryId, id(), id());
            var prepared = new PublicSymbolRegistry(store, QueryAuthorities.host(store, runtime), objects, launcher).register(subject, queryId, condition, 1, captured);
            assertDoesNotThrow(() -> launcher.validateInput(prepared.request(id(), id(), 1_000)));
            var coverage = JSON.readValue(captured.coverageJson(), new TypeReference<Map<String, Object>>() { });
            var file = prepared.files().stream().filter(value -> "PROJECT".equals(value.namespace())).findFirst().orElseThrow();
            var snapshot = obj("state", "PARTIAL", "sourceKind", "PROJECT_FILES", "manifestDigest", captured.manifestDigest(), "manifestJson", captured.manifestJson(), "coverage", coverage, "consistency", "OBSERVED_STABLE_CAPTURE");
            var candidate = obj("ordinal", 1, "id", candidateId, "contentDigest", file.sha256(), "excerpt", PAYLOAD,
                "location", obj("relativePath", file.path(), "line", 1), "attribution", obj("projectId", "project", "sourceKind", "PROJECT_FILES", "fixture", true));
            assertTrue(store.publishRetrievalQuery(queryId, 1, subject.authorityDigest(), captured.snapshotId(), snapshot, List.of(candidate), List.of(),
                obj("candidateCount", 1, "query", PAYLOAD, "paths", List.of(file.path())), Map.of(), obj("kind", "SYMBOL", "fixturePayload", PAYLOAD), "PARTIAL"));
            var selection = obj("queryId", queryId, "candidateId", candidateId, "sourceKind", "PROJECT_FILES", "queryKind", QueryCondition.TYPESCRIPT_SYMBOL_V1,
                "analysisViewId", prepared.record().get("analysisViewId"), "location", obj("relativePath", file.path(), "symbolName", PAYLOAD));
            store.put("task", obj("id", "task", "projectId", "project", "retrievalSelection", List.of(selection)));
            store.put("modelRequest", obj("id", "isolated-consumer", "taskId", "task", "state", "SUCCEEDED", "requestKind", "MODEL_RESPONSE",
                "retrievalContext", obj("items", List.of(selection), "messageDigest", "a".repeat(64))));
        }

        Map<String, Object> opinion(String request, boolean candidate) {
            return obj("requestId", request, "kind", candidate ? "IRRELEVANT" : "MISSING_REFERENCE", "comment", "isolated human opinion",
                "target", candidate ? obj("queryId", queryId, "candidateId", candidateId) : obj("queryId", queryId));
        }

        void replaceDirectory() throws Exception {
            Path target = source.getParent().resolve("original-project").toAbsolutePath().normalize();
            assertTrue(source.startsWith(directory.toRealPath())); assertTrue(target.startsWith(directory.toRealPath()));
            Files.move(source, target); Files.createDirectory(source); Files.copy(target.resolve("value.ts"), source.resolve("value.ts"));
            assertEquals(subject, QueryAuthorities.host(store, runtime).resolveProjectUser("project"));
        }

        void assertHidden(Map<String, Object> page) {
            Map<String, Object> selection = objects(page.get("selections")).getFirst();
            assertEquals("SOURCE_UNAVAILABLE", selection.get("status")); assertFalse(selection.containsKey("query"));
            Map<String, Object> item = objects(selection.get("selections")).getFirst();
            assertEquals(Set.of("queryId", "candidateId", "selectionOrdinal"), item.keySet());
            Map<String, Object> consumption = objects(selection.get("consumptions")).getFirst();
            assertEquals("isolated-consumer", consumption.get("modelRequestId")); assertEquals("SUCCEEDED", consumption.get("state"));
            assertFalse(consumption.containsKey("retrievalContext"));
            assertFalse(RetrievalLedger.json(page).contains(PAYLOAD)); assertFalse(RetrievalLedger.json(page).contains("value.ts"));
        }

        @Override public void close() throws Exception { store.close(); }
    }

    @Test
    void replacedPhysicalRootHidesDiagnosticsFeedbackReplayAndCorrectionsWithoutChangingOriginalOpinion() throws Exception {
        try (var fixture = new Fixture()) {
            var visible = fixture.diagnostics.diagnostics(QuerySubject.localOwner(), "task", 0, 10);
            assertTrue(RetrievalLedger.json(visible).contains(PAYLOAD));
            assertTrue(objects(objects(visible.get("selections")).getFirst().get("consumptions")).getFirst().containsKey("retrievalContext"));
            var projectInput = fixture.opinion("original-project-opinion", false); var taskInput = fixture.opinion("original-task-opinion", true);
            var first = fixture.diagnostics.annotate(QuerySubject.localOwner(), "project", "", projectInput);
            var taskFirst = fixture.diagnostics.annotate(QuerySubject.localOwner(), "project", "task", taskInput);
            String originalVersion = RetrievalLedger.json(first.get("targetVersion"));
            assertTrue(originalVersion.contains(PAYLOAD)); assertTrue(RetrievalLedger.json(taskFirst.get("targetVersion")).contains("value.ts"));
            fixture.replaceDirectory(); fixture.assertHidden(fixture.diagnostics.diagnostics(QuerySubject.localOwner(), "task", 0, 10));
            fixture.assertHidden(obj("selections", List.of(fixture.diagnostics.diagnostic(QuerySubject.localOwner(), "task", "query:" + fixture.queryId))));
            fixture.assertHidden(fixture.diagnostics.export(QuerySubject.localOwner(), "task"));
            for (String task : List.of("", "task")) {
                var rows = objects(fixture.diagnostics.feedback(QuerySubject.localOwner(), "project", task, 0, 100).get("feedback"));
                assertEquals(1, rows.size()); assertEquals(obj("visibility", "SOURCE_UNAVAILABLE"), rows.getFirst().get("targetVersion"));
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.diagnostics.annotate(QuerySubject.localOwner(), "project", task,
                    fixture.opinion("new-opinion-" + (task.isBlank() ? "project" : task), false))).status());
            }
            var replay = fixture.diagnostics.annotate(QuerySubject.localOwner(), "project", "", projectInput);
            assertEquals(first.get("id"), replay.get("id")); assertEquals(obj("visibility", "SOURCE_UNAVAILABLE"), replay.get("targetVersion"));
            var correctionInput = fixture.opinion("corrected-project-opinion", false); correctionInput.put("supersedesId", first.get("id"));
            var correction = fixture.diagnostics.annotate(QuerySubject.localOwner(), "project", "", correctionInput);
            assertEquals(obj("visibility", "SOURCE_UNAVAILABLE"), correction.get("targetVersion"));
            var withdrawal = fixture.diagnostics.annotate(QuerySubject.localOwner(), "project", "", obj("requestId", "withdrawn-project-opinion", "kind", "WITHDRAWAL", "supersedesId", correction.get("id")));
            assertEquals("WITHDRAWN", withdrawal.get("historyState")); assertEquals(obj("visibility", "SOURCE_UNAVAILABLE"), withdrawal.get("targetVersion"));
            assertEquals(originalVersion, RetrievalLedger.json(fixture.store.get("retrievalFeedback", str(correction, "id")).get("targetVersion")));
            assertEquals(originalVersion, RetrievalLedger.json(fixture.store.get("retrievalFeedback", str(withdrawal, "id")).get("targetVersion")));
            assertFalse(RetrievalLedger.json(fixture.diagnostics.feedback(QuerySubject.localOwner(), "project", "", 0, 100)).contains(PAYLOAD));
        }
    }

    @Test
    void changedProofAfterPhysicalPreflightCannotReachTheCatalogAndStoreProjection() throws Exception {
        try (var fixture = new Fixture()) {
            AtomicReference<Thread> reader = new AtomicReference<>(); var executor = Executors.newSingleThreadExecutor();
            java.util.concurrent.Future<Map<String, Object>> pending;
            try {
                synchronized (fixture.catalog) {
                    pending = executor.submit(() -> { reader.set(Thread.currentThread()); return fixture.diagnostics.diagnostics(QuerySubject.localOwner(), "task", 0, 10); });
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while ((reader.get() == null || reader.get().getState() != Thread.State.BLOCKED) && System.nanoTime() < deadline) Thread.sleep(10);
                    assertNotNull(reader.get()); assertEquals(Thread.State.BLOCKED, reader.get().getState());
                    assertTrue(List.of(reader.get().getStackTrace()).stream().anyMatch(frame -> frame.getClassName().equals(RetrievalDiagnosticsService.class.getName()) && frame.getMethodName().equals("current")));
                    var proof = fixture.store.get("publicSymbolAnalysis", fixture.queryId); proof.put("proofDigest", "0".repeat(64)); fixture.store.put("publicSymbolAnalysis", proof);
                }
                fixture.assertHidden(pending.get(5, TimeUnit.SECONDS));
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.diagnostics.annotate(QuerySubject.localOwner(), "project", "", fixture.opinion("after-proof-change", false))).status());
            } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)); }
        }
    }

    @Test
    void symbolProofMustBindTheOriginalQueryOwnerConditionAndPhysicalNativeKey() throws Exception {
        try (var fixture = new Fixture()) {
            var authorities = QueryAuthorities.host(fixture.store, fixture.runtime); var query = fixture.store.retrievalQuery(fixture.queryId);
            var checked = PublicSymbolVisibility.inspect(fixture.store, authorities, fixture.subject, query);
            assertThrows(ApiException.class, () -> checked.requireCurrentFacts(fixture.store, fixture.subject));
            synchronized (fixture.store) { assertDoesNotThrow(() -> checked.requireCurrentFacts(fixture.store, fixture.subject)); }
            var original = fixture.store.get("publicSymbolAnalysis", fixture.queryId);
            for (java.util.function.Consumer<Map<String, Object>> change : List.<java.util.function.Consumer<Map<String, Object>>>of(
                    proof -> proof.put("id", id()), proof -> proof.put("conditionDigest", "a".repeat(64)),
                    proof -> map(proof, "subject").put("projectId", "other-project"))) {
                var forged = JSON.readValue(RetrievalLedger.json(original), new TypeReference<Map<String, Object>>() { });
                change.accept(forged); forged.remove("proofDigest"); forged.put("proofDigest", RetrievalLedger.digest(RetrievalLedger.json(forged)));
                try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite"));
                     var update = connection.prepareStatement("UPDATE entities SET body=? WHERE kind='publicSymbolAnalysis' AND id=?")) {
                    update.setString(1, RetrievalLedger.json(forged)); update.setString(2, fixture.queryId); assertEquals(1, update.executeUpdate());
                }
                assertThrows(ApiException.class, () -> PublicSymbolVisibility.inspect(fixture.store, authorities, fixture.subject, query));
                fixture.store.put("publicSymbolAnalysis", original);
            }
            fixture.store.put("publicSymbolAnalysis", original); fixture.replaceDirectory();
            assertThrows(ApiException.class, () -> PublicSymbolVisibility.inspect(fixture.store, authorities, fixture.subject, query));
        }
    }
}
