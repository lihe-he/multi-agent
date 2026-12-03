package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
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

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 真实捕获、登记与查询账本验证取消投影；发布候选为显式隔离夹具，没有执行或声称真实引擎结果。
 */
class PublicSymbolCancellationProjectionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FIXTURE_PAYLOAD = "ISOLATED_PUBLICATION_FIXTURE_PAYLOAD";
    @TempDir static Path libraryDirectory;
    @TempDir Path directory;
    private static SourceSnapshotCapture.TrustedLibraries libraries;

    @BeforeAll
    static void pinnedLibraries() throws Exception {
        libraryDirectory = libraryDirectory.toRealPath();
        try (var input = PublicSymbolCancellationProjectionTest.class.getResourceAsStream("/symbols/launcher-v2/symbols.input.json")) {
            assertNotNull(input);
            Map<String, Object> fixture = JSON.readValue(input, new TypeReference<>() { });
            for (var file : objects(fixture.get("files"))) if ("LIB".equals(file.get("namespace"))) {
                Files.writeString(libraryDirectory.resolve(str(file, "path")), str(file, "content"), StandardCharsets.UTF_8);
            }
        }
        libraries = SourceSnapshotCapture.TrustedLibraries.load(libraryDirectory); assertEquals(95, libraries.size());
    }

    private final class Fixture implements AutoCloseable {
        final Path data = Files.createDirectories(directory.resolve("data")).toRealPath();
        final Path source = Files.createDirectories(directory.resolve("project")).toRealPath();
        final ExecutionStore store = new ExecutionStore(JSON, data.toString());
        final WorkspaceRuntime runtime = new WorkspaceRuntime(JSON, data.toString());
        final QueryAuthorityResolver authorities = QueryAuthorities.host(store, runtime);
        final LanguageAnalysisSupervisor supervisor = mock(LanguageAnalysisSupervisor.class);
        final PublicQueryService queries = new PublicQueryService(store, authorities, new TextSnapshotCapture(), null, supervisor, null);
        final QuerySubject subject;
        final String queryId = id();
        final QueryCondition condition = new QueryCondition(QueryCondition.TYPESCRIPT_SYMBOL_V1, "value", Set.of(QueryCondition.SourceKind.PROJECT_FILES), 10);
        final SourceSnapshotCapture.Captured captured;
        final PublicSymbolRegistry.Prepared prepared;

        Fixture() throws Exception {
            Files.writeString(source.resolve("value.ts"), "export const value = 1;\n", StandardCharsets.UTF_8);
            store.put("executionNode", obj("id", "node", "version", 1, "enabled", true));
            store.put("repositoryBinding", obj("id", "binding", "version", 1, "enabled", true, "projectId", "project", "executionNodeId", "node", "path", source.toString()));
            store.put("project", obj("id", "project", "path", source.toString(), "repositoryBindingId", "binding", "enabled", true));
            subject = authorities.resolveProjectUser("project");
            assertTrue(store.beginRetrievalQuery(queryId, "cancel-projection-" + queryId, subject, condition, Map.of(),
                RetrievalLedger.digest(subject.sourcePath() + "\n" + subject.captureScope().digest()), "ASYNC_QUERY_ENQUEUED").created());
            assertTrue(store.claimRetrievalQuery(queryId, 0, subject.authorityDigest()));
            var objects = new SourceObjectStore(data); var launcher = new TypeScriptAnalysisLauncher(JSON, null);
            captured = new SourceSnapshotCapture(store, objects, libraries).capturePublic(subject, queryId, id(), id());
            prepared = new PublicSymbolRegistry(store, authorities, objects, launcher).register(subject, queryId, condition, 1, captured);
            assertDoesNotThrow(() -> launcher.validateInput(prepared.request(id(), id(), 1_000)));
        }

        void publishIsolatedFixture() throws Exception {
            var record = prepared.record();
            var coverage = JSON.readValue(captured.coverageJson(), new TypeReference<Map<String, Object>>() { });
            var snapshot = obj("state", "PARTIAL", "sourceKind", "PROJECT_FILES", "manifestDigest", captured.manifestDigest(), "manifestJson", captured.manifestJson(),
                "coverage", coverage, "consistency", "OBSERVED_STABLE_CAPTURE");
            var file = prepared.files().stream().filter(value -> "PROJECT".equals(value.namespace())).findFirst().orElseThrow();
            var candidate = obj("ordinal", 1, "id", "b".repeat(64), "contentDigest", file.sha256(), "excerpt", FIXTURE_PAYLOAD,
                "location", obj("relativePath", file.path(), "line", 1), "attribution", obj("projectId", "project", "sourceKind", "PROJECT_FILES",
                    "queryKind", QueryCondition.TYPESCRIPT_SYMBOL_V1, "analysisViewId", record.get("analysisViewId"), "queryDigest", record.get("queryDigest"), "fixture", true));
            var result = obj("kind", "SYMBOL", "fixture", FIXTURE_PAYLOAD, "analysisViewId", record.get("analysisViewId"), "captureCoverage", coverage,
                "semanticLevel", "ISOLATED_NONENGINE_PUBLICATION", "emptyMeaning", "ISOLATED_NONENGINE_PUBLICATION");
            assertTrue(store.publishRetrievalQuery(queryId, 1, subject.authorityDigest(), captured.snapshotId(), snapshot, List.of(candidate), List.of(),
                obj("candidateCount", 1, "scanComplete", false), Map.of(), result, "PARTIAL"));
            assertEquals("PARTIAL", store.retrievalQuery(queryId).get("status"));
        }

        void replacePhysicalDirectory() throws Exception {
            Path target = source.getParent().resolve("original-project").toAbsolutePath().normalize();
            assertTrue(source.toAbsolutePath().normalize().startsWith(directory.toRealPath())); assertTrue(target.startsWith(directory.toRealPath()));
            Files.move(source, target); Files.createDirectory(source);
            Files.copy(target.resolve("value.ts"), source.resolve("value.ts"));
            assertEquals(subject, authorities.resolveProjectUser("project"));
            assertDoesNotThrow(() -> authorities.withCurrentFacts(subject, () -> null));
        }

        @Override public void close() throws Exception { queries.close(); store.close(); }
    }

    @Test
    void normalTerminalCancellationPreservesResultButReplacedDirectoryRejectsEveryProjection() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.publishIsolatedFixture();
            var query = fixture.store.retrievalQuery(fixture.queryId); long revision = ((Number) query.get("revision")).longValue();
            var header = fixture.queries.get(QuerySubject.localOwner(), "project", fixture.queryId);
            var page = fixture.queries.candidates(QuerySubject.localOwner(), "project", fixture.queryId, 0, 10);
            assertEquals(FIXTURE_PAYLOAD, map(map(header, "query"), "result").get("fixture"));
            assertEquals(FIXTURE_PAYLOAD, objects(map(page, "page").get("candidates")).getFirst().get("excerpt"));
            var request = obj("requestId", "cancel-projection-" + fixture.queryId, "condition", fixture.condition.toMap());
            assertEquals(fixture.queryId, map(fixture.queries.create(QuerySubject.localOwner(), "project", request), "query").get("id"));
            assertEquals(fixture.queryId, map(fixture.queries.enqueue(QuerySubject.localOwner(), "project", request), "query").get("id"));
            var cancellation = fixture.queries.cancel(QuerySubject.localOwner(), "project", fixture.queryId, revision);
            assertEquals(false, cancellation.get("cancellationRequested")); assertEquals(map(header, "query"), cancellation.get("query"));
            assertEquals(query, fixture.store.retrievalQuery(fixture.queryId)); verifyNoInteractions(fixture.supervisor);
            fixture.replacePhysicalDirectory();
            List<org.junit.jupiter.api.function.Executable> reads = List.of(
                () -> fixture.queries.get(QuerySubject.localOwner(), "project", fixture.queryId),
                () -> fixture.queries.candidates(QuerySubject.localOwner(), "project", fixture.queryId, 0, 10),
                () -> fixture.queries.cancel(QuerySubject.localOwner(), "project", fixture.queryId, revision));
            for (var read : reads) {
                ApiException rejected = assertThrows(ApiException.class, read); assertEquals(409, rejected.status());
                assertFalse(rejected.getMessage().contains(FIXTURE_PAYLOAD)); assertFalse(rejected.getMessage().contains(fixture.source.toString()));
            }
            assertEquals(query, fixture.store.retrievalQuery(fixture.queryId));
            assertEquals(1, objects(fixture.store.retrievalCandidatePage(fixture.queryId, 0, 10).get("candidates")).size());
            verifyNoInteractions(fixture.supervisor); assertTrue(fixture.store.list("processSession").isEmpty());
        }
    }

    @Test
    void cancellationStillPersistsAndStopsOriginalRunBeforeItsStaleProjectionIsRejected() throws Exception {
        try (var fixture = new Fixture()) {
            assertEquals("CAPTURING", fixture.store.retrievalQuery(fixture.queryId).get("status")); fixture.replacePhysicalDirectory();
            ApiException rejected = assertThrows(ApiException.class, () -> fixture.queries.cancel(QuerySubject.localOwner(), "project", fixture.queryId, 1));
            assertEquals(409, rejected.status()); assertFalse(rejected.getMessage().contains(FIXTURE_PAYLOAD));
            var current = fixture.store.retrievalQuery(fixture.queryId); assertEquals("CANCEL_REQUESTED", current.get("status"));
            assertEquals(2, num(current, "revision", -1));
            verify(fixture.supervisor, times(1)).requestQueryStop(fixture.queryId); verifyNoMoreInteractions(fixture.supervisor);
            assertEquals("USER_QUERY_CANCEL_REQUESTED", fixture.store.retrievalQueryEvents(fixture.queryId).getLast().get("reason"));
            assertTrue(objects(fixture.store.retrievalCandidatePage(fixture.queryId, 0, 10).get("candidates")).isEmpty());
            assertTrue(fixture.store.list("modelRequest").isEmpty()); assertTrue(fixture.store.list("agentRun").isEmpty());
        }
    }
}
