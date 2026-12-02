package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class PublicQueryServiceTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private Path source;
    private ExecutionStore store;
    private WorkspaceRuntime runtime;
    private PublicQueryService service;

    @BeforeEach
    void open() throws Exception {
        source = Files.createDirectories(directory.resolve("project")).toRealPath();
        Files.writeString(source.resolve("main.ts"), "needle one\nNEEDLE two\nneedle three\n");
        Path data = Files.createDirectories(directory.resolve("data")).toRealPath();
        store = new ExecutionStore(mapper, data.toString());
        runtime = new WorkspaceRuntime(mapper, data.toString());
        store.put("executionNode", obj("id", "node-a", "version", 1, "enabled", true));
        store.put("repositoryBinding", obj("id", "binding-a", "version", 1, "enabled", true, "projectId", "project-a", "executionNodeId", "node-a", "path", source.toString()));
        store.put("project", obj("id", "project-a", "path", source.toString(), "repositoryBindingId", "binding-a", "enabled", true));
        service = new PublicQueryService(store, runtime);
    }

    @AfterEach
    void close() throws Exception {
        if (service != null) service.close();
        if (store != null) store.close();
    }

    @Test
    void asynchronousQueryIsPersistedClaimedPublishedAndIdempotentlyReplayed() throws Exception {
        Map<String, Object> request = request("request-async-01", "needle", 3);
        Map<String, Object> accepted = service.enqueue(QuerySubject.localOwner(), "project-a", request);
        String queryId = str(map(accepted, "query"), "id");
        assertEquals("QUEUED", str(map(accepted, "query"), "status"));
        Map<String, Object> replay = service.enqueue(QuerySubject.localOwner(), "project-a", request);
        assertEquals(queryId, str(map(replay, "query"), "id"));
        assertEquals("ASYNC_QUERY_ENQUEUED", str(store.retrievalQueryEvents(queryId).getFirst(), "reason"));
        Map<String, Object> completed = awaitQuery(queryId, Set.of("COMPLETED", "PARTIAL", "FAILED", "INTERRUPTED", "CANCELLED"));
        assertEquals("COMPLETED", str(completed, "status"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM retrieval_queries WHERE client_request_id='request-async-01'"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM retrieval_snapshots WHERE query_id='" + queryId + "'"));
    }

    @Test
    void asynchronousCancellationWinningDuringCapturePreventsPublication() throws Exception {
        CountDownLatch reading = new CountDownLatch(1), releaseRead = new CountDownLatch(1);
        service.close();
        service = new PublicQueryService(store, QueryAuthorities.host(store, runtime),
            new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
                @Override public void beforeRead(String relativePath) throws IOException {
                    reading.countDown();
                    try {
                        if (!releaseRead.await(5, TimeUnit.SECONDS)) throw new IOException("capture test release timed out");
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IOException("capture test interrupted", exception);
                    }
                }
            }));
        try {
            Map<String, Object> accepted = service.enqueue(QuerySubject.localOwner(), "project-a", request("request-async-cancel-01", "needle", 3));
            String queryId = str(map(accepted, "query"), "id");
            assertTrue(reading.await(5, TimeUnit.SECONDS));
            Map<String, Object> capturing = store.retrievalQuery(queryId);
            assertEquals("CAPTURING", str(capturing, "status"));
            Map<String, Object> cancellation = service.cancel(QuerySubject.localOwner(), "project-a", queryId,
                num(capturing, "revision", -1));
            assertTrue(bool(cancellation, "cancellationRequested", false));
            assertEquals("CANCEL_REQUESTED", str(map(cancellation, "query"), "status"));
            releaseRead.countDown();
            Map<String, Object> cancelled = awaitQuery(queryId, Set.of("CANCELLED", "FAILED", "INTERRUPTED", "COMPLETED", "PARTIAL"));
            assertEquals("CANCELLED", str(cancelled, "status"));
            assertEquals(0, scalar("SELECT COUNT(*) FROM retrieval_snapshots WHERE query_id='" + queryId + "'"));
            assertEquals(0, scalar("SELECT COUNT(*) FROM retrieval_candidates WHERE query_id='" + queryId + "'"));
            assertEquals(4, store.retrievalQueryEvents(queryId).size());
        } finally {
            releaseRead.countDown();
        }
    }

    @Test
    void asynchronousCancellationCannotCancelSynchronousCapture() throws Exception {
        CountDownLatch reading = new CountDownLatch(1), releaseRead = new CountDownLatch(1);
        service.close();
        service = new PublicQueryService(store, QueryAuthorities.host(store, runtime),
            new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
                @Override public void beforeRead(String relativePath) throws IOException {
                    reading.countDown();
                    try {
                        if (!releaseRead.await(5, TimeUnit.SECONDS)) throw new IOException("synchronous capture test release timed out");
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IOException("synchronous capture test interrupted", exception);
                    }
                }
            }));
        var executor = Executors.newSingleThreadExecutor();
        try {
            var running = executor.submit(() -> service.create(QuerySubject.localOwner(), "project-a",
                request("request-sync-cancel-01", "needle", 3)));
            assertTrue(reading.await(5, TimeUnit.SECONDS));
            Map<String, Object> capturing = store.retrievalQueryForRequest("project-a", "request-sync-cancel-01");
            String queryId = str(capturing, "id");
            assertEquals("CAPTURING", str(capturing, "status"));
            assertEquals(1, num(capturing, "revision", -1));
            assertEquals("SYNCHRONOUS_QUERY_CREATED", str(store.retrievalQueryEvents(queryId).getFirst(), "reason"));
            int eventCount = store.retrievalQueryEvents(queryId).size();

            ApiException rejected = assertThrows(ApiException.class,
                () -> service.cancel(QuerySubject.localOwner(), "project-a", queryId, num(capturing, "revision", -1)));
            assertEquals(409, rejected.status());
            Map<String, Object> unchanged = store.retrievalQuery(queryId);
            assertEquals("CAPTURING", str(unchanged, "status"));
            assertEquals(1, num(unchanged, "revision", -1));
            assertEquals(eventCount, store.retrievalQueryEvents(queryId).size());

            releaseRead.countDown();
            Map<String, Object> completed = running.get(8, TimeUnit.SECONDS);
            assertEquals("COMPLETED", str(map(completed, "query"), "status"));
            assertEquals(1, scalar("SELECT COUNT(*) FROM retrieval_snapshots WHERE query_id='" + queryId + "'"));
            assertEquals(3, scalar("SELECT COUNT(*) FROM retrieval_candidates WHERE query_id='" + queryId + "'"));
        } finally {
            releaseRead.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private Map<String, Object> awaitQuery(String queryId, Set<String> terminalStates) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        Map<String, Object> current;
        do {
            current = store.retrievalQuery(queryId);
            if (terminalStates.contains(str(current, "status"))) return current;
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        fail("asynchronous query did not reach a terminal state: " + str(current, "status"));
        return current;
    }

    @Test
    void createsImmutableLedgerAndServesStableKeysetPages() {
        Map<String, Object> response = service.create(QuerySubject.localOwner(), "project-a", request("request-page-01", "needle", 3));
        Map<String, Object> query = map(response, "query");
        assertEquals("COMPLETED", str(query, "status"));
        assertEquals(3, objects(map(response, "page").get("candidates")).size());
        assertEquals(4, store.retrievalQueryEvents(str(query, "id")).size());

        Map<String, Object> first = service.candidates(QuerySubject.localOwner(), "project-a", str(query, "id"), 0, 2);
        Map<String, Object> firstPage = map(first, "page");
        assertEquals(List.of(1, 2), objects(firstPage.get("candidates")).stream().map(candidate -> num(candidate, "ordinal", -1)).toList());
        assertTrue(bool(firstPage, "hasMore", false));
        Map<String, Object> secondPage = map(service.candidates(QuerySubject.localOwner(), "project-a", str(query, "id"), 2, 2), "page");
        assertEquals(List.of(3), objects(secondPage.get("candidates")).stream().map(candidate -> num(candidate, "ordinal", -1)).toList());
        assertFalse(bool(secondPage, "hasMore", true));
    }

    @Test
    void concurrentRetriesWithSameIdempotencyKeyCreateOnlyOneQuery() throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        try {
            var one = executor.submit(() -> service.create(QuerySubject.localOwner(), "project-a", request("request-race-01", "needle", 3)));
            var two = executor.submit(() -> service.create(QuerySubject.localOwner(), "project-a", request("request-race-01", "needle", 3)));
            String firstId = str(map(one.get(10, TimeUnit.SECONDS), "query"), "id");
            String secondId = str(map(two.get(10, TimeUnit.SECONDS), "query"), "id");
            assertEquals(firstId, secondId);
            assertNotNull(store.retrievalQueryForRequest("project-a", "request-race-01"));
            assertEquals(1, scalar("SELECT COUNT(*) FROM retrieval_queries WHERE client_request_id='request-race-01'"));
            assertEquals(1, scalar("SELECT COUNT(*) FROM retrieval_snapshots WHERE query_id='" + firstId + "'"));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void alpha45ProjectQueryPolicyRemainsReadableAndIdempotentWhenDirectoryIsUnchanged() throws Exception {
        QuerySubject subject = QueryAuthorities.host(store, runtime).resolveProjectUser("project-a");
        Map<String, Object> created = service.create(QuerySubject.localOwner(), "project-a", request("request-legacy-policy-01", "needle", 3));
        String queryId = str(map(created, "query"), "id");
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("data/workbench.sqlite"));
             var statement = connection.prepareStatement("UPDATE retrieval_queries SET policy_digest=? WHERE query_id=?")) {
            statement.setString(1, subject.captureScope().digest()); statement.setString(2, queryId);
            assertEquals(1, statement.executeUpdate());
        }

        assertEquals("COMPLETED", str(map(service.get(QuerySubject.localOwner(), "project-a", queryId), "query"), "status"));
        Map<String, Object> replay = service.create(QuerySubject.localOwner(), "project-a", request("request-legacy-policy-01", "needle", 3));
        assertEquals(queryId, str(map(replay, "query"), "id"));
    }

    @Test
    void reusedRequestIdWithDifferentConditionIsConflict() {
        service.create(QuerySubject.localOwner(), "project-a", request("request-reuse-01", "needle", 3));
        ApiException exception = assertThrows(ApiException.class,
            () -> service.create(QuerySubject.localOwner(), "project-a", request("request-reuse-01", "other", 3)));
        assertEquals(409, exception.status());
        assertEquals(1, scalar("SELECT COUNT(*) FROM retrieval_queries WHERE client_request_id='request-reuse-01'"));
    }

    @Test
    void authorityDriftDuringCapturePreventsPublicationAndLaterReads() {
        var authorities = QueryAuthorities.host(store, runtime);
        var observation = new TextSnapshotCapture.Observation() {
            private boolean changed;
            @Override public void afterRead(String relativePath) {
                if (changed) return;
                changed = true;
                store.put("repositoryBinding", obj("id", "binding-a", "version", 2, "enabled", true,
                    "projectId", "project-a", "executionNodeId", "node-a", "path", source.toString()));
            }
        };
        var racingService = new PublicQueryService(store, authorities,
            new TextSnapshotCapture(new TextSnapshotCapture.Limits(4096, 8192, 100, 100, 8, Duration.ofSeconds(2)), observation));

        ApiException exception = assertThrows(ApiException.class,
            () -> racingService.create(QuerySubject.localOwner(), "project-a", request("request-drift-01", "needle", 3)));
        assertEquals(409, exception.status());
        Map<String, Object> persisted = store.retrievalQueryForRequest("project-a", "request-drift-01");
        assertEquals("INTERRUPTED", str(persisted, "status"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM retrieval_snapshots WHERE query_id='" + str(persisted, "id") + "'"));
        assertEquals(0, store.retrievalCandidatePage(str(persisted, "id"), 0, 10).get("candidates") instanceof List<?> values ? values.size() : -1);
        assertEquals("AUTHORITY_CHANGED_BEFORE_PUBLICATION", str(store.retrievalQueryEvents(str(persisted, "id")).getLast(), "reason"));
    }

    @Test
    void captureFailureAfterAuthorityDriftIsInterruptedInsteadOfFailed() {
        DriftingFacts facts = new DriftingFacts();
        TextSnapshotCapture failingCapture = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void afterRead(String relativePath) {
                bindingVersion(2);
                throw new IllegalStateException("capture fixture failure");
            }
        });
        PublicQueryService racingService = new PublicQueryService(store,
            new QueryAuthorityResolver(facts, PublicQueryServiceTest::realDirectory), failingCapture);

        assertConflict(() -> racingService.create(QuerySubject.localOwner(), "project-a", request("request-fail-drift-01", "needle", 3)));
        Map<String, Object> persisted = store.retrievalQueryForRequest("project-a", "request-fail-drift-01");
        assertEquals("INTERRUPTED", str(persisted, "status"));
        assertEquals("AUTHORITY_CHANGED_BEFORE_PUBLICATION", str(store.retrievalQueryEvents(str(persisted, "id")).getLast(), "reason"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM retrieval_snapshots WHERE query_id='" + str(persisted, "id") + "'"));
        assertTrue(store.healthy());
    }

    @Test
    void completedQueryCannotBeReadAfterProjectAuthorityChanges() {
        Map<String, Object> created = service.create(QuerySubject.localOwner(), "project-a", request("request-read-drift", "needle", 3));
        String queryId = str(map(created, "query"), "id");
        store.put("repositoryBinding", obj("id", "binding-a", "version", 2, "enabled", true,
            "projectId", "project-a", "executionNodeId", "node-a", "path", source.toString()));
        assertEquals(409, assertThrows(ApiException.class, () -> service.get(QuerySubject.localOwner(), "project-a", queryId)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> service.candidates(QuerySubject.localOwner(), "project-a", queryId, 0, 10)).status());
    }

    @Test
    void authorityChangeAfterResolutionCannotReplayOrReadStoredResults() {
        String queryId = str(map(service.create(QuerySubject.localOwner(), "project-a", request("request-window-01", "needle", 3)), "query"), "id");
        DriftingFacts facts = new DriftingFacts();
        PublicQueryService racing = new PublicQueryService(store, new QueryAuthorityResolver(facts, PublicQueryServiceTest::realDirectory), new TextSnapshotCapture());

        facts.driftOnNodeRead(2);
        assertConflict(() -> racing.create(QuerySubject.localOwner(), "project-a", request("request-window-01", "needle", 3)));
        bindingVersion(1);
        facts.driftOnNodeRead(2);
        assertConflict(() -> racing.get(QuerySubject.localOwner(), "project-a", queryId));
        bindingVersion(1);
        facts.driftOnNodeRead(2);
        assertConflict(() -> racing.candidates(QuerySubject.localOwner(), "project-a", queryId, 0, 10));

        bindingVersion(1);
        assertEquals(3, objects(map(racing.candidates(QuerySubject.localOwner(), "project-a", queryId, 0, 10), "page").get("candidates")).size());
        assertEquals(1, scalar("SELECT COUNT(*) FROM retrieval_queries WHERE client_request_id='request-window-01'"));
    }

    @Test
    void authorityChangeAfterPostCaptureCheckInterruptsInsteadOfPublishing() {
        DriftingFacts facts = new DriftingFacts();
        PublicQueryService racing = new PublicQueryService(store, new QueryAuthorityResolver(facts, PublicQueryServiceTest::realDirectory), new TextSnapshotCapture());
        facts.driftOnNodeRead(5);
        assertConflict(() -> racing.create(QuerySubject.localOwner(), "project-a", request("request-publish-01", "needle", 3)));

        Map<String, Object> persisted = store.retrievalQueryForRequest("project-a", "request-publish-01");
        assertEquals("INTERRUPTED", str(persisted, "status"));
        assertEquals("AUTHORITY_CHANGED_BEFORE_PUBLICATION", str(store.retrievalQueryEvents(str(persisted, "id")).getLast(), "reason"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM retrieval_snapshots WHERE query_id='" + str(persisted, "id") + "'"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM retrieval_candidates WHERE query_id='" + str(persisted, "id") + "'"));
    }

    @Test
    void rejectsUnresolvedGrantsAndTaskSourcesOnProjectRoutes() {
        assertEquals(403, assertThrows(ApiException.class,
            () -> service.create(QuerySubject.projectGrant("project-a", "grant-a"), "project-a", request("request-mcp-01", "needle", 3))).status());
        Map<String, Object> body = obj("requestId", "request-project-task", "condition",
            QueryCondition.keyword("needle", Set.of(QueryCondition.SourceKind.TASK_WORKSPACE), 3).toMap());
        assertEquals(400, assertThrows(ApiException.class, () -> service.create(QuerySubject.localOwner(), "project-a", body)).status());
    }

    @Test
    void projectQueryInterleavesSourcesWithOneLimitAndStablePageOrder() throws Exception {
        store.put("memory", memory("memory-a", "ACTIVE", 1, "needle memory\nneedle another memory line"));
        var session = store.createSession("project-a", "Saved decisions");
        store.appendSessionNote("project-a", str(session, "id"), "note-a", "needle in the session");
        var request = obj("requestId", "project-mixed-page", "condition", QueryCondition.keyword("needle", 4).toMap());
        var subject = QuerySubject.localOwner();
        var response = service.create(subject, "project-a", request);
        var query = map(response, "query");
        String queryId = str(query, "id");
        var coverage = map(query, "coverage");
        assertEquals("COMPLETED", query.get("status"));
        assertEquals(6, num(map(coverage, "query"), "candidateCount", -1));
        assertEquals(4, num(map(coverage, "query"), "returnedCount", -1));
        assertEquals(true, map(coverage, "query").get("resultLimitTruncated"));
        assertEquals(3, map(coverage, "sources").size());
        assertEquals(1, num(map(map(map(coverage, "sources"), "PROJECT_MEMORY"), "query"), "returnedCount", -1));
        assertEquals(2, scalar("SELECT COUNT(*) FROM retrieval_snapshots WHERE query_id='" + queryId + "' AND consistency='TRANSACTIONAL_DB_CAPTURE'"));
        var initial = objects(map(response, "page").get("candidates"));
        assertEquals(List.of("PROJECT_FILES", "PROJECT_MEMORY", "SESSION_MESSAGES", "PROJECT_FILES"),
            initial.stream().map(row -> str(map(row, "attribution"), "sourceKind")).toList());
        var page = map(service.candidates(subject, "project-a", queryId, 1, 2), "page");
        assertEquals(initial.subList(1, 3), objects(page.get("candidates")));
        assertEquals(3, num(page, "cursor", -1));
        assertEquals(true, page.get("hasMore"));
        assertEquals(initial.subList(3, 4), objects(map(service.candidates(subject, "project-a", queryId, 3, 2), "page").get("candidates")));
    }

    @Test
    void changingFileLeavesOnlyDatabaseCandidatesAndIdentifiesFailedCapture() throws Exception {
        store.put("memory", memory("stable-memory", "ACTIVE", 1, "needle from database"));
        service.close();
        var changingFiles = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void afterRead(String relativePath) throws IOException {
                Files.writeString(source.resolve(relativePath), "a different file length");
            }
        });
        service = new PublicQueryService(store, QueryAuthorities.host(store, runtime), changingFiles);
        var request = obj("requestId", "project-changing-file", "condition", QueryCondition.keyword("needle", 3).toMap());
        var response = service.create(QuerySubject.localOwner(), "project-a", request);
        var query = map(response, "query");
        assertEquals("PARTIAL", query.get("status"));
        var sources = map(map(query, "coverage"), "sources");
        assertEquals("CAPTURE_NOT_ESTABLISHED", map(sources, "PROJECT_FILES").get("consistency"));
        assertEquals("FAILED", map(map(sources, "PROJECT_FILES"), "capture").get("status"));
        assertEquals("TRANSACTIONAL_DB_CAPTURE", map(sources, "PROJECT_MEMORY").get("consistency"));
        var candidates = objects(map(response, "page").get("candidates"));
        assertEquals(1, candidates.size());
        assertEquals("needle from database", candidates.getFirst().get("excerpt"));
    }

    @Test
    void disabledMemoryIsRedactedOnEveryPublicReadIncludingBothReplaysAndAfterReopen() throws Exception {
        var memory = memory("memory-withdrawn", "ACTIVE", 1, "needle withheld-text");
        store.put("memory", memory);
        var request = obj("requestId", "project-memory-replay", "condition",
            QueryCondition.keyword("needle", Set.of(QueryCondition.SourceKind.PROJECT_MEMORY), 2).toMap());
        var subject = QuerySubject.localOwner();
        var response = service.create(subject, "project-a", request);
        String queryId = str(map(response, "query"), "id");
        var original = objects(map(response, "page").get("candidates")).getFirst();
        assertEquals("CURRENT", original.get("freshness"));
        assertEquals("needle withheld-text", original.get("excerpt"));
        memory.put("status", "DISABLED");
        memory.put("version", 2);
        store.put("memory", memory);
        service.close();
        store.close();
        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        service = new PublicQueryService(store, runtime);
        for (var read : List.of(service.get(subject, "project-a", queryId), service.candidates(subject, "project-a", queryId, 0, 1),
                service.create(subject, "project-a", request), service.enqueue(subject, "project-a", request))) {
            var candidate = objects(map(read, "page").get("candidates")).getFirst();
            assertEquals(original.get("id"), candidate.get("id"));
            assertEquals("STALE", candidate.get("freshness"));
            assertEquals("", candidate.get("excerpt"));
            assertFalse(map(candidate, "location").containsKey("matchedText"));
            assertFalse(read.toString().contains("withheld-"));
        }
        var fresh = service.create(subject, "project-a", obj("requestId", "project-memory-new", "condition", request.get("condition")));
        assertTrue(objects(map(fresh, "page").get("candidates")).isEmpty());
    }

    @Test
    void onlyDesktopProjectUserCanEnqueueDatabaseSources() throws Exception {
        var grant = QuerySubject.projectGrant("project-a", "grant-a");
        var request = obj("requestId", "restricted-db-request", "condition",
            QueryCondition.keyword("needle", Set.of(QueryCondition.SourceKind.PROJECT_MEMORY, QueryCondition.SourceKind.SESSION_MESSAGES), 3).toMap());
        try (var withGrants = new PublicQueryService(store, runtime, id -> "grant-a".equals(id) ? "project-a" : "")) {
            assertEquals(400, assertThrows(ApiException.class, () -> withGrants.create(grant, "project-a", request)).status());
            assertEquals(400, assertThrows(ApiException.class, () -> withGrants.enqueue(grant, "project-a", request)).status());
            assertEquals(0, scalar("SELECT COUNT(*) FROM retrieval_queries WHERE client_request_id='restricted-db-request'"));
            var owner = QuerySubject.localOwner();
            store.put("memory", memory("async-mem", "ACTIVE", 2, "needle from async"));
            var accepted = withGrants.enqueue(owner, "project-a", request);
            String queryId = str(map(accepted, "query"), "id");
            assertEquals("COMPLETED", str(awaitQuery(queryId, Set.of("COMPLETED", "FAILED", "INTERRUPTED")), "status"));
            var page = map(withGrants.get(owner, "project-a", queryId), "page");
            assertEquals("needle from async", objects(page.get("candidates")).getFirst().get("excerpt"));
            assertThrows(ApiException.class, () -> withGrants.candidates(grant, "project-a", queryId, 0, 10));
        }
    }

    private Map<String, Object> memory(String id, String status, int version, String content) {
        return obj("id", id, "projectId", "project-a", "kind", "RULE", "content", content, "source", "withheld-source",
            "version", version, "status", status, "createdAt", now());
    }

    @Test
    void rejectsEmptyManifestAsBadRequest() {
        ApiException exception = assertThrows(ApiException.class, () -> RetrievalLedger.validatePublication(
            obj("coverage", obj(), "manifestJson", "", "manifestDigest", "0".repeat(64)),
            List.of(), List.of(), obj(), obj(), obj()));
        assertEquals(400, exception.status());
    }

    @Test
    void reopeningStoreMarksUnfinishedQueriesInterruptedWithoutReplay() throws Exception {
        var authority = QueryAuthorities.host(store, runtime).resolveProjectUser("project-a");
        store.beginRetrievalQuery("11111111-1111-4111-8111-111111111111", "request-restart-01", authority,
            QueryCondition.keyword("needle", java.util.Set.of(QueryCondition.SourceKind.PROJECT_FILES), 3), obj("items", List.of()));
        String queryId = str(store.retrievalQueryForRequest("project-a", "request-restart-01"), "id");
        store.close(); store = null;
        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        assertEquals("INTERRUPTED", str(store.retrievalQuery(queryId), "status"));
        assertEquals("CORE_REOPENED_NO_REPLAY", str(store.retrievalQueryEvents(queryId).getLast(), "reason"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM retrieval_snapshots WHERE query_id='" + queryId + "'"));
    }

    private Map<String, Object> request(String requestId, String query, int limit) {
        return obj("requestId", requestId, "condition", QueryCondition.keyword(query,
            java.util.Set.of(QueryCondition.SourceKind.PROJECT_FILES), limit).toMap());
    }

    private void bindingVersion(int version) {
        store.put("repositoryBinding", obj("id", "binding-a", "version", version, "enabled", true,
            "projectId", "project-a", "executionNodeId", "node-a", "path", source.toString()));
    }

    private static void assertConflict(Executable action) {
        assertEquals(409, assertThrows(ApiException.class, action).status());
    }

    private static String realDirectory(String path) {
        try { return Path.of(path).toRealPath().toString(); }
        catch (IOException exception) { throw new UncheckedIOException(exception); }
    }

    /**
     * 在指定次数的节点读取后改写绑定版本，模拟授权在解析返回与账本操作之间变化。
     * 每次解析在目录核验前后各读一次节点，锁内复核再读一次；创建流程第 5 次读取是捕获后复核的最后一次读取。
     */
    private final class DriftingFacts implements QueryAuthorityResolver.Facts {
        private int nodeReads;
        private int driftAt;

        void driftOnNodeRead(int read) { nodeReads = 0; driftAt = read; }

        @Override public Map<String, Object> project(String id) { return store.find("project", id); }
        @Override public Map<String, Object> task(String id) { return store.find("task", id); }
        @Override public Map<String, Object> binding(String id) { return store.find("repositoryBinding", id); }
        @Override public Map<String, Object> node(String id) {
            Map<String, Object> value = store.find("executionNode", id);
            if (++nodeReads == driftAt) { driftAt = 0; bindingVersion(2); }
            return value;
        }
        @Override public Object monitor() { return store; }
    }

    private int scalar(String sql) {
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("data/workbench.sqlite"));
             var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            return rows.next() ? rows.getInt(1) : -1;
        } catch (Exception exception) { throw new AssertionError(exception); }
    }
}
