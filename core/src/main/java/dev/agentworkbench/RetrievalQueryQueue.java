package dev.agentworkbench;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import static dev.agentworkbench.Json.*;

/**
 * 单核心持久检索队列；领取授权和内容处理由宿主回调提供，不恢复或重放已领取查询。
 */
final class RetrievalQueryQueue implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(RetrievalQueryQueue.class.getName());
    private static final Set<String> ACTIVE = Set.of("CAPTURING", "RUNNING");

    /**
     * claim 在完成锁外物理核验后，须在宿主事实锁内复核授权并执行原查询 CAS。
     * execute 在锁外处理内容，发布仍须重验授权并服从持久取消状态。
     */
    enum ClaimResult { CLAIMED, LOST_RACE, AUTHORITY_REJECTED }

    interface Handler {
        ClaimResult claim(Map<String, Object> queued);
        void execute(Map<String, Object> claimed, BooleanSupplier cancellationRequested);
    }

    private final ExecutionStore store;
    private final Handler handler;
    private final Executor executor;
    private final ExecutorService ownedExecutor;
    private final ScheduledExecutorService poller;
    private final Semaphore capacity;
    private final Set<String> scheduled = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean polling = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile boolean closed;

    RetrievalQueryQueue(ExecutionStore store, Handler handler) {
        this(store, handler, Executors.newSingleThreadExecutor(runnable ->
            Thread.ofPlatform().daemon(true).name("workbench-query-worker").unstarted(runnable)), 1, true);
    }

    RetrievalQueryQueue(ExecutionStore store, Handler handler, Executor executor, int parallelism) {
        this(store, handler, executor, parallelism, false);
    }

    private RetrievalQueryQueue(ExecutionStore store, Handler handler, Executor executor, int parallelism, boolean owned) {
        if (parallelism < 1 || parallelism > 4) throw new IllegalArgumentException("query parallelism must be between 1 and 4");
        this.store = Objects.requireNonNull(store); this.handler = Objects.requireNonNull(handler);
        this.executor = Objects.requireNonNull(executor); this.ownedExecutor = owned ? (ExecutorService) executor : null;
        this.capacity = new Semaphore(parallelism);
        this.poller = Executors.newSingleThreadScheduledExecutor(runnable ->
            Thread.ofPlatform().daemon(true).name("workbench-query-dispatch").unstarted(runnable));
    }

    /**
     * 显式启动后台扫描；构造本身不读取、领取或执行任何查询。
     */
    void start() {
        if (closed) throw new ApiException(503, "检索队列已关闭");
        if (started.compareAndSet(false, true)) poller.scheduleWithFixedDelay(this::pollSafely, 0, 250, TimeUnit.MILLISECONDS);
    }

    void signal() {
        if (closed || !started.get()) return;
        try { poller.execute(this::pollSafely); }
        catch (RejectedExecutionException ignored) { }
    }

    void dispatchPending() {
        if (closed || !store.healthy() || !polling.compareAndSet(false, true)) return;
        try {
            for (Map<String, Object> queued : store.pendingRetrievalQueries(32)) {
                if (closed || !store.healthy() || !capacity.tryAcquire()) break;
                String queryId = str(queued, "id");
                if (!scheduled.add(queryId)) { capacity.release(); continue; }
                try { executor.execute(() -> dispatch(queued)); }
                catch (RuntimeException exception) {
                    scheduled.remove(queryId); capacity.release();
                    if (!(exception instanceof RejectedExecutionException)) throw exception;
                }
            }
        } finally { polling.set(false); }
    }

    int activeCount() { return scheduled.size(); }

    private void pollSafely() {
        try { dispatchPending(); }
        catch (RuntimeException exception) { LOGGER.log(Level.WARNING, "持久检索扫描失败；未领取查询不重建", exception); }
    }

    private void dispatch(Map<String, Object> queued) {
        String queryId = str(queued, "id");
        RuntimeException failure = null;
        boolean claimedByThisDispatch = false;
        try {
            if (closed || !store.healthy()) return;
            ClaimResult claimResult = Objects.requireNonNull(handler.claim(queued));
            if (claimResult == ClaimResult.AUTHORITY_REJECTED) {
                interruptRejectedQueuedClaim(queued);
                return;
            }
            if (claimResult != ClaimResult.CLAIMED) return;
            claimedByThisDispatch = true;
            Map<String, Object> claimed = store.retrievalQuery(queryId);
            if (claimed == null || !ACTIVE.contains(str(claimed, "status"))) return;
            if (closed) requestShutdownCancellation(claimed);
            if (!cancellationRequested(queryId)) handler.execute(claimed, () -> cancellationRequested(queryId));
        } catch (RuntimeException exception) {
            failure = exception;
        } finally {
            try {
                if (claimedByThisDispatch) settle(queryId, failure);
            }
            catch (RuntimeException exception) { LOGGER.log(Level.WARNING, "检索收尾未能持久保存；保留原状态供重开核对", exception); }
            if (!claimedByThisDispatch && failure != null) {
                LOGGER.log(Level.WARNING, "检索领取暂时失败；保留原状态供后续扫描重试", failure);
            }
            scheduled.remove(queryId); capacity.release();
        }
    }

    private void interruptRejectedQueuedClaim(Map<String, Object> queued) {
        if (!store.healthy()) return;
        String queryId = str(queued, "id");
        if (!"QUEUED".equals(str(queued, "status"))) return;
        String reason = "QUERY_CLAIM_REJECTED";
        store.finishRetrievalQuery(queryId, num(queued, "revision", -1), "QUEUED",
            str(queued, "authorityDigest"), "INTERRUPTED", reason,
            obj("scanComplete", false, "sourceSetComplete", false, "candidateCount", 0, "returnedCount", 0,
                "resultLimitTruncated", false, "reasonCounts", obj(reason, 1)), obj("completedAt", now()),
            obj("errorCode", reason));
    }

    private boolean cancellationRequested(String queryId) {
        if (closed) return true;
        Map<String, Object> current = store.retrievalQuery(queryId);
        return current == null || !ACTIVE.contains(str(current, "status"));
    }

    private void settle(String queryId, RuntimeException failure) {
        if (!store.healthy()) return;
        Map<String, Object> current = store.retrievalQuery(queryId);
        if (current == null) return;
        String state = str(current, "status");
        String finalStatus, reason;
        if ("CANCEL_REQUESTED".equals(state)) {
            finalStatus = "CANCELLED"; reason = "QUERY_WORKER_STOP_CONFIRMED";
        } else if (ACTIVE.contains(state)) {
            finalStatus = closed || failure instanceof ApiException api && api.status() == 409 ? "INTERRUPTED" : "FAILED";
            reason = closed ? "QUERY_QUEUE_CLOSED" : failure == null ? "QUERY_RETURNED_WITHOUT_RESULT" : "QUERY_HANDLER_FAILED";
        } else if ("QUEUED".equals(state) && failure != null) {
            finalStatus = "INTERRUPTED"; reason = "QUERY_CLAIM_REJECTED";
        } else return;
        long revision = ((Number) current.get("revision")).longValue();
        store.finishRetrievalQuery(queryId, revision, state, str(current, "authorityDigest"), finalStatus, reason,
            obj("scanComplete", false, "sourceSetComplete", false, "candidateCount", 0, "returnedCount", 0,
                "resultLimitTruncated", false, "reasonCounts", obj(reason, 1)), obj("completedAt", now()),
            obj("errorCode", reason));
    }

    private void requestShutdownCancellation(Map<String, Object> current) {
        if (!ACTIVE.contains(str(current, "status"))) return;
        store.requestRetrievalCancellation(str(current, "id"), ((Number) current.get("revision")).longValue(),
            str(current, "authorityDigest"), "QUERY_QUEUE_CLOSE_REQUESTED");
    }

    /**
     * 关闭不等于线程已停止；已领取查询先记录取消，只有原回调返回后才确认 CANCELLED。
     */
    @Override public void close() {
        closed = true; poller.shutdown();
        for (String queryId : scheduled) {
            if (!store.healthy()) break;
            try {
                Map<String, Object> current = store.retrievalQuery(queryId);
                if (current != null) requestShutdownCancellation(current);
            } catch (RuntimeException exception) { LOGGER.log(Level.WARNING, "检索关闭请求未能持久保存", exception); }
        }
        if (ownedExecutor != null) ownedExecutor.shutdown();
    }
}
