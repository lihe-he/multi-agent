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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 真实捕获和账本上的最终读取边界；候选发布为隔离夹具，不代表真实引擎执行。
 */
class PublicQuerySymbolReadBoundaryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PAYLOAD = "ISOLATED_PUBLIC_SYMBOL_READ_BOUNDARY_PAYLOAD";
    @TempDir static Path libraryDirectory;
    @TempDir Path directory;
    private static SourceSnapshotCapture.TrustedLibraries libraries;

    @BeforeAll
    static void pinnedLibraries() throws Exception {
        libraryDirectory = libraryDirectory.toRealPath();
        try (var input = PublicQuerySymbolReadBoundaryTest.class.getResourceAsStream("/symbols/launcher-v2/symbols.input.json")) {
            assertNotNull(input);
            Map<String, Object> fixture = JSON.readValue(input, new TypeReference<>() { });
            for (var file : objects(fixture.get("files"))) if ("LIB".equals(file.get("namespace"))) {
                Files.writeString(libraryDirectory.resolve(str(file, "path")), str(file, "content"), StandardCharsets.UTF_8);
            }
        }
        libraries = SourceSnapshotCapture.TrustedLibraries.load(libraryDirectory);
        assertEquals(95, libraries.size());
    }

    enum ReadAction { GET, CANDIDATES, CREATE_REPLAY, ENQUEUE_REPLAY, CANCEL_COMPLETED }

    private final class Fixture implements AutoCloseable {
        final Path data = Files.createDirectories(directory.resolve("data")).toRealPath();
        final Path source = Files.createDirectories(directory.resolve("project")).toRealPath();
        final ExecutionStore store = new ExecutionStore(JSON, data.toString());
        final WorkspaceRuntime runtime = new WorkspaceRuntime(JSON, data.toString());
        final QueryAuthorityResolver authorities = spy(QueryAuthorities.host(store, runtime));
        final LanguageAnalysisSupervisor supervisor = mock(LanguageAnalysisSupervisor.class);
        final PublicQueryService queries = new PublicQueryService(store, authorities, new TextSnapshotCapture(), null, supervisor, null);
        final String queryId = id(), requestId = "read-boundary-" + queryId;
        final QuerySubject subject;
        final QueryCondition condition = new QueryCondition(QueryCondition.TYPESCRIPT_SYMBOL_V1, "value", Set.of(QueryCondition.SourceKind.PROJECT_FILES), 10);
        final SourceSnapshotCapture.Captured captured;
        final PublicSymbolRegistry.Prepared prepared;
        final AtomicBoolean preflightSeen = new AtomicBoolean(), mutationApplied = new AtomicBoolean();

        Fixture() throws Exception {
            Files.writeString(source.resolve("value.ts"), "export const value = 1;\n", StandardCharsets.UTF_8);
            store.put("executionNode", obj("id", "node", "version", 1, "enabled", true));
            store.put("repositoryBinding", obj("id", "binding", "version", 1, "enabled", true, "projectId", "project", "executionNodeId", "node", "path", source.toString()));
            store.put("project", obj("id", "project", "path", source.toString(), "repositoryBindingId", "binding", "enabled", true));
            subject = authorities.resolveProjectUser("project");
            assertTrue(store.beginRetrievalQuery(queryId, requestId, subject, condition, Map.of(),
                RetrievalLedger.digest(subject.sourcePath() + "\n" + subject.captureScope().digest()), "ASYNC_QUERY_ENQUEUED").created());
            assertTrue(store.claimRetrievalQuery(queryId, 0, subject.authorityDigest()));
            var objects = new SourceObjectStore(data);
            captured = new SourceSnapshotCapture(store, objects, libraries).capturePublic(subject, queryId, id(), id());
            prepared = new PublicSymbolRegistry(store, authorities, objects, new TypeScriptAnalysisLauncher(JSON, null))
                .register(subject, queryId, condition, 1, captured);
        }

        void publishIsolatedFixture() throws Exception {
            var record = prepared.record();
            Map<String, Object> coverage = JSON.readValue(captured.coverageJson(), new TypeReference<>() { });
            var file = prepared.files().stream().filter(value -> "PROJECT".equals(value.namespace())).findFirst().orElseThrow();
            var snapshot = obj("state", "PARTIAL", "sourceKind", "PROJECT_FILES", "manifestDigest", captured.manifestDigest(),
                "manifestJson", captured.manifestJson(), "coverage", coverage, "consistency", "OBSERVED_STABLE_CAPTURE");
            var candidate = obj("ordinal", 1, "id", "b".repeat(64), "contentDigest", file.sha256(), "excerpt", PAYLOAD,
                "location", obj("relativePath", file.path(), "line", 1), "attribution", obj("projectId", "project", "sourceKind", "PROJECT_FILES", "fixture", true));
            assertTrue(store.publishRetrievalQuery(queryId, 1, subject.authorityDigest(), captured.snapshotId(), snapshot, List.of(candidate), List.of(),
                obj("candidateCount", 1), Map.of(), obj("kind", "SYMBOL", "fixturePayload", PAYLOAD, "analysisViewId", record.get("analysisViewId")), "PARTIAL"));
        }

        void mutateBeforeFinalFacts(CheckedMutation mutation) {
            doAnswer(invocation -> {
                Object current = invocation.callRealMethod();
                if (hasFrame(PublicSymbolVisibility.class, "inspect")) preflightSeen.set(true);
                return current;
            }).when(authorities).requireCurrent(any(QuerySubject.class));
            doAnswer(invocation -> {
                if (preflightSeen.get() && !hasFrame(PublicSymbolQueries.class, "requireReadable") && mutationApplied.compareAndSet(false, true)) {
                    assertFalse(Thread.holdsLock(store), "The controlled publication race must run after physical preflight and before the final facts lock");
                    mutation.run();
                }
                return invocation.callRealMethod();
            }).when(authorities).withCurrentFacts(any(QuerySubject.class), any());
        }

        Map<String, Object> read(ReadAction action) {
            return switch (action) {
                case GET -> queries.get(QuerySubject.localOwner(), "project", queryId);
                case CANDIDATES -> queries.candidates(QuerySubject.localOwner(), "project", queryId, 0, 10);
                case CREATE_REPLAY -> queries.create(QuerySubject.localOwner(), "project", obj("requestId", requestId, "condition", condition.toMap()));
                case ENQUEUE_REPLAY -> queries.enqueue(QuerySubject.localOwner(), "project", obj("requestId", requestId, "condition", condition.toMap()));
                case CANCEL_COMPLETED -> queries.cancel(QuerySubject.localOwner(), "project", queryId, 3);
            };
        }

        void replacePhysicalDirectory() throws Exception {
            Path original = source.getParent().resolve("original-project").toAbsolutePath().normalize();
            assertTrue(source.startsWith(directory.toRealPath()));
            assertTrue(original.startsWith(directory.toRealPath()));
            Files.move(source, original);
            Files.createDirectory(source);
            Files.copy(original.resolve("value.ts"), source.resolve("value.ts"));
        }

        void assertRejected(ReadAction action) {
            ApiException rejected = assertThrows(ApiException.class, () -> read(action));
            assertEquals(409, rejected.status());
            assertFalse(rejected.getMessage().contains(PAYLOAD));
            assertTrue(preflightSeen.get());
            assertTrue(mutationApplied.get(), "The mutation must occur after preflight, before the response projection");
            verifyNoInteractions(supervisor);
            assertTrue(store.list("processSession").isEmpty());
            assertTrue(store.list("modelRequest").isEmpty());
        }

        @Override public void close() throws Exception { queries.close(); store.close(); }
    }

    @FunctionalInterface
    private interface CheckedMutation { void run() throws Exception; }

    private static boolean hasFrame(Class<?> type, String method) {
        return StackWalker.getInstance().walk(frames -> frames.anyMatch(frame -> frame.getClassName().equals(type.getName()) && frame.getMethodName().equals(method)));
    }

    @ParameterizedTest
    @EnumSource(ReadAction.class)
    void proofChangedAfterPhysicalPreflightCannotReachTheFinalPublicProjection(ReadAction action) throws Exception {
        try (var fixture = new Fixture()) {
            fixture.publishIsolatedFixture();
            assertTrue(RetrievalLedger.json(fixture.read(action)).contains(PAYLOAD));
            fixture.mutateBeforeFinalFacts(() -> {
                var proof = fixture.store.get("publicSymbolAnalysis", fixture.queryId);
                proof.put("proofDigest", "0".repeat(64));
                fixture.store.put("publicSymbolAnalysis", proof);
            });
            fixture.assertRejected(action);
        }
    }

    @Test
    void pendingQueryCannotReturnANewPublicationWithAnUninspectedProofAndReplacedPhysicalRoot() throws Exception {
        try (var fixture = new Fixture()) {
            var originalProof = fixture.prepared.record();
            fixture.store.delete("publicSymbolAnalysis", fixture.queryId);
            assertEquals("CAPTURING", fixture.store.retrievalQuery(fixture.queryId).get("status"));
            assertTrue(objects(map(fixture.read(ReadAction.GET), "page").get("candidates")).isEmpty());
            fixture.mutateBeforeFinalFacts(() -> {
                fixture.store.put("publicSymbolAnalysis", originalProof);
                fixture.publishIsolatedFixture();
                fixture.replacePhysicalDirectory();
            });
            fixture.assertRejected(ReadAction.GET);
            assertEquals("PARTIAL", fixture.store.retrievalQuery(fixture.queryId).get("status"));
            assertEquals(1, objects(fixture.store.retrievalCandidatePage(fixture.queryId, 0, 10).get("candidates")).size());
        }
    }

    @ParameterizedTest
    @EnumSource(value = ReadAction.class, names = {"GET", "CANDIDATES", "CREATE_REPLAY", "ENQUEUE_REPLAY"})
    void concurrentPublicationIsReinspectedBeforeReturningTheCurrentPage(ReadAction action) throws Exception {
        try (var fixture = new Fixture()) {
            var originalProof = fixture.prepared.record();
            fixture.store.delete("publicSymbolAnalysis", fixture.queryId);
            fixture.mutateBeforeFinalFacts(() -> {
                fixture.store.put("publicSymbolAnalysis", originalProof);
                fixture.publishIsolatedFixture();
            });
            var response = fixture.read(action);
            assertEquals("PARTIAL", map(response, "query").get("status"));
            assertEquals(PAYLOAD, objects(map(response, "page").get("candidates")).getFirst().get("excerpt"));
            assertTrue(fixture.mutationApplied.get());
            verifyNoInteractions(fixture.supervisor);
        }
    }

    @Test
    void concurrentRegistrationIsReinspectedWithoutChangingThePendingQuery() throws Exception {
        try (var fixture = new Fixture()) {
            var originalProof = fixture.prepared.record();
            fixture.store.delete("publicSymbolAnalysis", fixture.queryId);
            fixture.mutateBeforeFinalFacts(() -> fixture.store.put("publicSymbolAnalysis", originalProof));
            var response = fixture.read(ReadAction.GET);
            assertEquals("CAPTURING", map(response, "query").get("status"));
            assertTrue(objects(map(response, "page").get("candidates")).isEmpty());
            assertTrue(fixture.mutationApplied.get());
            verifyNoInteractions(fixture.supervisor);
        }
    }

    @Test
    void continuouslyChangingFactsStopWithAnExplicitBusyResponse() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.publishIsolatedFixture();
            AtomicInteger mutations = new AtomicInteger();
            doAnswer(invocation -> {
                if (hasFrame(PublicQueryService.class, "withReadableCurrent")) {
                    assertFalse(Thread.holdsLock(fixture.store));
                    var proof = fixture.store.get("publicSymbolAnalysis", fixture.queryId);
                    proof.remove("proofDigest");
                    proof.put("createdAt", "controlled-change-" + mutations.incrementAndGet());
                    proof.put("proofDigest", RetrievalLedger.digest(RetrievalLedger.json(proof)));
                    fixture.store.put("publicSymbolAnalysis", proof);
                }
                return invocation.callRealMethod();
            }).when(fixture.authorities).withCurrentFacts(any(QuerySubject.class), any());
            ApiException rejected = assertThrows(ApiException.class, () -> fixture.read(ReadAction.GET));
            assertEquals(409, rejected.status());
            assertEquals("PUBLIC_SYMBOL_READ_BUSY", rejected.getMessage());
            assertEquals(8, mutations.get());
            verifyNoInteractions(fixture.supervisor);
        }
    }
}
