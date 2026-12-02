package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class RetrievalQueryQueueTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private ExecutionStore store;
    private QuerySubject subject;

    @BeforeEach
    void open() throws Exception {
        Path source = Files.createDirectories(directory.resolve("project")).toRealPath();
        Path data = Files.createDirectories(directory.resolve("data")).toRealPath();
        store = new ExecutionStore(mapper, data.toString());
        WorkspaceRuntime runtime = new WorkspaceRuntime(mapper, data.toString());
        store.put("executionNode", obj("id", "node-a", "version", 1, "enabled", true));
        store.put("repositoryBinding", obj("id", "binding-a", "version", 1, "enabled", true,
            "projectId", "project-a", "executionNodeId", "node-a", "path", source.toString()));
        store.put("project", obj("id", "project-a", "path", source.toString(), "repositoryBindingId", "binding-a", "enabled", true));
        subject = QueryAuthorities.host(store, runtime).resolveProjectUser("project-a");
    }

    @AfterEach
    void close() throws Exception { if (store != null) store.close(); }

    @Test
    void pendingClaimIsSingleWinnerAndHandlerRunsOnce() throws Exception {
        String queryId = create("queue-claim-01", subject.captureScope().digest());
        ExecutorService workers = Executors.newFixedThreadPool(4);
        AtomicInteger claims = new AtomicInteger(), executions = new AtomicInteger();
        RetrievalQueryQueue queue = new RetrievalQueryQueue(store, new RetrievalQueryQueue.Handler() {
            @Override public RetrievalQueryQueue.ClaimResult claim(Map<String, Object> queued) {
                claims.incrementAndGet();
                return store.claimRetrievalQuery(str(queued, "id"), num(queued, "revision", -1), str(queued, "authorityDigest"))
                    ? RetrievalQueryQueue.ClaimResult.CLAIMED : RetrievalQueryQueue.ClaimResult.LOST_RACE;
            }

            @Override public void execute(Map<String, Object> claimed, java.util.function.BooleanSupplier cancellationRequested) {
                executions.incrementAndGet();
                Map<String, Object> current = store.retrievalQuery(str(claimed, "id"));
                assertTrue(store.finishRetrievalQuery(str(claimed, "id"), num(current, "revision", -1), "CAPTURING",
                    str(current, "authorityDigest"), "FAILED", "QUEUE_TEST_FAILED", failureCoverage(), obj("completedAt", now()), obj("errorCode", "QUEUE_TEST_FAILED")));
            }
        }, workers, 4);
        try {
            queue.dispatchPending(); queue.dispatchPending();
            workers.shutdown(); assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals(1, claims.get()); assertEquals(1, executions.get());
            assertEquals("FAILED", str(store.retrievalQuery(queryId), "status"));
        } finally { queue.close(); workers.shutdownNow(); }
    }

    @Test
    void cancelBeforeClaimFinishesWithoutExecuting() throws Exception {
        String queryId = create("queue-cancel-01", subject.captureScope().digest());
        Map<String, Object> queued = store.retrievalQuery(queryId);
        assertTrue(store.requestRetrievalCancellation(queryId, num(queued, "revision", -1), str(queued, "authorityDigest")));
        assertEquals("CANCELLED", str(store.retrievalQuery(queryId), "status"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM retrieval_snapshots WHERE query_id='" + queryId + "'"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM retrieval_candidates WHERE query_id='" + queryId + "'"));
        AtomicInteger executions = new AtomicInteger();
        RetrievalQueryQueue queue = new RetrievalQueryQueue(store, new RetrievalQueryQueue.Handler() {
            @Override public RetrievalQueryQueue.ClaimResult claim(Map<String, Object> ignored) { return fail("cancelled query was claimed"); }
            @Override public void execute(Map<String, Object> ignored, java.util.function.BooleanSupplier cancellationRequested) { executions.incrementAndGet(); }
        }, Runnable::run, 1);
        try { queue.dispatchPending(); assertEquals(0, executions.get()); }
        finally { queue.close(); }
    }

    @Test
    void cancellationDuringCaptureWinsPublicationRace() throws Exception {
        String queryId = create("queue-cancel-race-01", subject.captureScope().digest());
        CountDownLatch claimed = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService workers = Executors.newSingleThreadExecutor();
        RetrievalQueryQueue queue = new RetrievalQueryQueue(store, new RetrievalQueryQueue.Handler() {
            @Override public RetrievalQueryQueue.ClaimResult claim(Map<String, Object> queued) {
                boolean result = store.claimRetrievalQuery(str(queued, "id"), num(queued, "revision", -1), str(queued, "authorityDigest"));
                if (result) claimed.countDown();
                return result ? RetrievalQueryQueue.ClaimResult.CLAIMED : RetrievalQueryQueue.ClaimResult.LOST_RACE;
            }

            @Override public void execute(Map<String, Object> current, java.util.function.BooleanSupplier cancellationRequested) {
                try {
                    while (!cancellationRequested.getAsBoolean()) release.await(10, TimeUnit.MILLISECONDS);
                } catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
            }
        }, workers, 1);
        try {
            queue.dispatchPending(); assertTrue(claimed.await(5, TimeUnit.SECONDS));
            Map<String, Object> running = store.retrievalQuery(queryId);
            assertTrue(store.requestRetrievalCancellation(queryId, num(running, "revision", -1), str(running, "authorityDigest")));
            release.countDown(); workers.shutdown(); assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
            assertEquals("CANCELLED", str(store.retrievalQuery(queryId), "status"));
            assertEquals(0, scalar("SELECT COUNT(*) FROM retrieval_snapshots WHERE query_id='" + queryId + "'"));
        } finally { release.countDown(); queue.close(); workers.shutdownNow(); }
    }

    @Test
    void rejectedOldestClaimIsInterruptedAndDoesNotStarveFollowingQuery() {
        String first = create("queue-rejected-01", subject.captureScope().digest());
        String second = create("queue-after-rejected-01", subject.captureScope().digest());
        String rejectedId = str(store.pendingRetrievalQueries(32).get(0), "id");
        AtomicInteger executions = new AtomicInteger();
        RetrievalQueryQueue queue = new RetrievalQueryQueue(store, new RetrievalQueryQueue.Handler() {
            @Override public RetrievalQueryQueue.ClaimResult claim(Map<String, Object> queued) {
                String queryId = str(queued, "id");
                if (queryId.equals(rejectedId)) return RetrievalQueryQueue.ClaimResult.AUTHORITY_REJECTED;
                return store.claimRetrievalQuery(queryId, num(queued, "revision", -1), str(queued, "authorityDigest"))
                    ? RetrievalQueryQueue.ClaimResult.CLAIMED : RetrievalQueryQueue.ClaimResult.LOST_RACE;
            }

            @Override public void execute(Map<String, Object> claimed, java.util.function.BooleanSupplier cancellationRequested) {
                executions.incrementAndGet();
                String queryId = str(claimed, "id");
                Map<String, Object> current = store.retrievalQuery(queryId);
                assertTrue(store.finishRetrievalQuery(queryId, num(current, "revision", -1), "CAPTURING",
                    str(current, "authorityDigest"), "FAILED", "QUEUE_TEST_FAILED", failureCoverage(),
                    obj("completedAt", now()), obj("errorCode", "QUEUE_TEST_FAILED")));
            }
        }, Runnable::run, 1);
        try {
            queue.dispatchPending();
            assertEquals("INTERRUPTED", str(store.retrievalQuery(rejectedId), "status"));
            String followingId = rejectedId.equals(first) ? second : first;
            assertEquals("FAILED", str(store.retrievalQuery(followingId), "status"));
            assertEquals(1, executions.get());
        } finally { queue.close(); }
    }

    @Test
    void transientClaimFailureKeepsQueuedQueryForRetry() {
        String queryId = create("queue-claim-retry-01", subject.captureScope().digest());
        AtomicInteger attempts = new AtomicInteger(), executions = new AtomicInteger();
        RetrievalQueryQueue queue = new RetrievalQueryQueue(store, new RetrievalQueryQueue.Handler() {
            @Override public RetrievalQueryQueue.ClaimResult claim(Map<String, Object> queued) {
                if (attempts.incrementAndGet() == 1) throw new IllegalStateException("temporary authority store failure");
                return store.claimRetrievalQuery(str(queued, "id"), num(queued, "revision", -1), str(queued, "authorityDigest"))
                    ? RetrievalQueryQueue.ClaimResult.CLAIMED : RetrievalQueryQueue.ClaimResult.LOST_RACE;
            }

            @Override public void execute(Map<String, Object> claimed, java.util.function.BooleanSupplier cancellationRequested) {
                executions.incrementAndGet();
                Map<String, Object> current = store.retrievalQuery(str(claimed, "id"));
                assertTrue(store.finishRetrievalQuery(str(claimed, "id"), num(current, "revision", -1), "CAPTURING",
                    str(current, "authorityDigest"), "FAILED", "QUEUE_TEST_FAILED", failureCoverage(), obj("completedAt", now()), obj("errorCode", "QUEUE_TEST_FAILED")));
            }
        }, Runnable::run, 1);
        try {
            queue.dispatchPending();
            assertEquals("QUEUED", str(store.retrievalQuery(queryId), "status"));
            assertEquals(0, terminalEventCount(queryId));
            queue.dispatchPending();
            assertEquals("FAILED", str(store.retrievalQuery(queryId), "status"));
            assertEquals(2, attempts.get());
            assertEquals(1, executions.get());
        } finally { queue.close(); }
    }

    @Test
    void lostClaimRaceDoesNotFinishAnotherWorkersActiveQuery() {
        String queryId = create("queue-lost-race-01", subject.captureScope().digest());
        RetrievalQueryQueue queue = new RetrievalQueryQueue(store, new RetrievalQueryQueue.Handler() {
            @Override public RetrievalQueryQueue.ClaimResult claim(Map<String, Object> queued) {
                assertTrue(store.claimRetrievalQuery(str(queued, "id"), num(queued, "revision", -1), str(queued, "authorityDigest")));
                return RetrievalQueryQueue.ClaimResult.LOST_RACE;
            }

            @Override public void execute(Map<String, Object> claimed, java.util.function.BooleanSupplier cancellationRequested) {
                fail("a lost claim race must not execute");
            }
        }, Runnable::run, 1);
        try {
            queue.dispatchPending();
            Map<String, Object> current = store.retrievalQuery(queryId);
            assertEquals("CAPTURING", str(current, "status"));
            assertEquals(1, num(current, "revision", -1));
            assertEquals(0, terminalEventCount(queryId));
        } finally { queue.close(); }
    }

    @Test
    void authorityRejectionRaceDoesNotFinishAnotherWorkersActiveQuery() {
        String queryId = create("queue-rejected-race-01", subject.captureScope().digest());
        RetrievalQueryQueue queue = new RetrievalQueryQueue(store, new RetrievalQueryQueue.Handler() {
            @Override public RetrievalQueryQueue.ClaimResult claim(Map<String, Object> queued) {
                assertTrue(store.claimRetrievalQuery(str(queued, "id"), num(queued, "revision", -1), str(queued, "authorityDigest")));
                return RetrievalQueryQueue.ClaimResult.AUTHORITY_REJECTED;
            }

            @Override public void execute(Map<String, Object> claimed, java.util.function.BooleanSupplier cancellationRequested) {
                fail("a rejected claim must not execute");
            }
        }, Runnable::run, 1);
        try {
            queue.dispatchPending();
            Map<String, Object> current = store.retrievalQuery(queryId);
            assertEquals("CAPTURING", str(current, "status"));
            assertEquals(1, num(current, "revision", -1));
            assertEquals(0, terminalEventCount(queryId));
        } finally { queue.close(); }
    }

    @Test
    void idempotencyRejectsCaptureScopeDigestChange() {
        String queryId = create("queue-scope-01", subject.captureScope().digest());
        assertNotNull(queryId);
        QueryCondition condition = QueryCondition.keyword("needle", List.of(QueryCondition.SourceKind.PROJECT_FILES), 3);
        assertThrows(ApiException.class, () -> store.beginRetrievalQuery("another-query", "queue-scope-01", subject, condition,
            obj("items", List.of()), "f".repeat(64)));
    }

    private String create(String requestId, String scopeDigest) {
        QueryCondition condition = QueryCondition.keyword("needle", List.of(QueryCondition.SourceKind.PROJECT_FILES), 3);
        ExecutionStore.RetrievalStart start = store.beginRetrievalQuery(java.util.UUID.randomUUID().toString(), requestId, subject,
            condition, obj("items", List.of()), RetrievalLedger.digest(subject.sourcePath() + "\n" + scopeDigest), "ASYNC_QUERY_ENQUEUED");
        assertTrue(start.created()); return str(start.query(), "id");
    }

    private static Map<String, Object> failureCoverage() {
        return obj("scanComplete", false, "sourceSetComplete", false, "candidateCount", 0, "returnedCount", 0,
            "resultLimitTruncated", false, "reasonCounts", obj("QUEUE_TEST_FAILED", 1));
    }

    private int scalar(String sql) {
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("data/workbench.sqlite"));
             var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            return rows.next() ? rows.getInt(1) : -1;
        } catch (Exception exception) { throw new AssertionError(exception); }
    }

    private int terminalEventCount(String queryId) {
        return scalar("SELECT COUNT(*) FROM retrieval_query_events WHERE query_id='" + queryId
            + "' AND to_status IN ('FAILED','INTERRUPTED','CANCELLED')");
    }
}
