package dev.agentworkbench;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import static dev.agentworkbench.Json.*;

/**
 * 核心持有的单请求分析进程；分析回执与原进程停止事实分别保存。
 */
final class LanguageAnalysisSupervisor implements AutoCloseable {
    interface Launcher {
        LaunchSpec prepare(Path directory) throws Exception;
        Map<String, Object> validate(byte[] stdout, int exitCode, CapturedRequest request) throws Exception;
    }

    interface ProcessStarter { Process start(ProcessBuilder builder) throws Exception; }

    /**
     * 仅宿主登记器创建公共查询授权；当前快照及 view 的归属由回调重验，摘要本身不授予权限。
     */
    interface QueryAuthorization {
        String queryId();
        String projectId();
        String taskId();
        String authorityDigest();
        Map<String, Object> identity();
        void requireCurrent();
        void requireCurrentFacts();
    }

    record LaunchSpec(List<String> command, Map<String, String> environment, Map<String, Object> identity) {
        LaunchSpec {
            command = List.copyOf(command); environment = Map.copyOf(environment); identity = Map.copyOf(identity);
            if (command.isEmpty() || !Path.of(command.getFirst()).isAbsolute()) throw new IllegalArgumentException("分析运行时必须使用明确的绝对路径");
        }
    }

    record CapturedRequest(String requestId, String snapshotId, String generationId, byte[] input) {
        CapturedRequest {
            for (String value : List.of(requestId, snapshotId, generationId)) if (value.isBlank() || value.length() > 128) throw new IllegalArgumentException("缺少分析请求身份");
            input = input.clone();
        }
        @Override public byte[] input() { return input.clone(); }
    }

    record Limits(long timeoutMillis, long queueTimeoutMillis, long stopGraceMillis, int inputBytes, int outputBytes, int stderrBytes) {
        Limits {
            if (timeoutMillis < 1 || timeoutMillis > 30_000 || queueTimeoutMillis < 1 || queueTimeoutMillis > 60_000
                    || stopGraceMillis < 1 || stopGraceMillis > 10_000 || inputBytes < 1 || inputBytes > 32 * 1024 * 1024
                    || outputBytes < 1 || outputBytes > 1024 * 1024 || stderrBytes < 0 || stderrBytes > 64 * 1024) throw new IllegalArgumentException("分析进程额度无效");
        }
        static Limits defaults() { return new Limits(30_000, 30_000, 2_000, 32 * 1024 * 1024, 1024 * 1024, 64 * 1024); }
    }

    record Result(String outcome, String cleanup, Map<String, Object> response, Map<String, Object> receipt) {
        Result { response = Map.copyOf(response); receipt = Map.copyOf(receipt); }
    }

    private record SourceOwner(SourceSnapshotRegistry registry, SourceSnapshotRegistry.Snapshot snapshot, String modelRequestId, String toolCallId, String analysisViewId) {
        Map<String, Object> fields() {
            Map<String, Object> references = map(snapshot.authority().fields(), "references");
            return obj("snapshotId", snapshot.id(), "authorityDigest", snapshot.authority().digest(), "operationId", snapshot.authority().operationId(),
                "agentRunId", references.get("agentRunId"), "workerLeaseId", references.get("workerLeaseId"), "modelRequestId", modelRequestId,
                "toolCallId", toolCallId, "analysisViewId", analysisViewId);
        }
    }

    private record QueryOwner(QueryAuthorization authorization, String queryId, String projectId, String taskId,
                              String authorityDigest, String snapshotId, String analysisViewId, String identityJson) { }
    private record Owner(String taskId, Map<String, Object> source, Map<String, Object> execution, SourceOwner sourceOwner, QueryOwner queryOwner) { }
    private record Observed(long pid, String birth) { }
    private final ExecutionStore store;
    private final ExecutionNodes nodes;
    private final ManagedProcessLedger ledger;
    private final ResourceManager resources;
    private final ObjectMapper mapper;
    private final ProcessStarter starter;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private final ExecutorService controllers = Executors.newFixedThreadPool(4, Thread.ofPlatform().daemon(true).name("analysis-control-", 0).factory());
    private final ExecutorService io = Executors.newFixedThreadPool(24, Thread.ofPlatform().daemon(true).name("analysis-pipe-", 0).factory());
    private final ExecutorService cleaners = Executors.newFixedThreadPool(4, Thread.ofPlatform().daemon(true).name("analysis-cleanup-", 0).factory());
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).name("analysis-deadline").factory());
    private final AtomicBoolean closed = new AtomicBoolean();

    LanguageAnalysisSupervisor(ExecutionStore store, ExecutionNodes nodes, ManagedProcessLedger ledger, ResourceManager resources, ObjectMapper mapper) {
        this(store, nodes, ledger, resources, mapper, ProcessBuilder::start);
    }

    LanguageAnalysisSupervisor(ExecutionStore store, ExecutionNodes nodes, ManagedProcessLedger ledger, ResourceManager resources, ObjectMapper mapper, ProcessStarter starter) {
        this.store = store; this.nodes = nodes; this.ledger = ledger; this.resources = resources; this.starter = starter;
        this.mapper = mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        watchdog.scheduleAtFixedRate(this::deadlines, 10, 20, TimeUnit.MILLISECONDS);
    }

    /**
     * 入口仅接核心已捕获文本，不把调用者自报的文件摘要当作权限授权。
     */
    Run submit(String taskId, CapturedRequest request, Launcher launcher, Limits limits) {
        try {
            if (num(json(request.input), "schemaVersion", 0) != 1) throw new ApiException(400, "SOURCE v2 只能通过原登记快照入口派发");
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw new ApiException(400, "分析输入不是有效 JSON"); }
        return submitBound(taskId, request, launcher, limits, null);
    }

    /**
     * SOURCE v2 绑定已登记快照和原成功普通模型回执，不能走自报文本的旧入口。
     */
    Run submitSource(SourceSnapshotRegistry registry, SourceSnapshotRegistry.Snapshot snapshot, CapturedRequest request,
                     String modelRequestId, String toolCallId, Launcher launcher, Limits limits) {
        if (Thread.holdsLock(store)) throw new ApiException(409, "SOURCE 输入复验必须在 store 锁外");
        try {
            Map<String, Object> input = json(request.input);
            String viewId = str(input, "analysisViewId");
            if (num(input, "schemaVersion", 0) != 2 || !snapshot.id().equals(request.snapshotId()) || !viewId.matches("sha256:[0-9a-f]{64}")
                    || modelRequestId == null || modelRequestId.isBlank() || toolCallId == null || !toolCallId.matches("[A-Za-z0-9._:-]{1,200}")) throw new ApiException(400, "SOURCE 分析缺少原快照、view 或模型工具身份");
            new TypeScriptAnalysisProtocolV2(mapper).validateInput(request);
            SourceOwner sourceOwner = new SourceOwner(registry, snapshot, modelRequestId, toolCallId, viewId);
            return submitBound(snapshot.authority().taskId(), request, launcher, limits, sourceOwner);
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw new ApiException(400, "SOURCE v2 输入无效"); }
    }

    /**
     * 公共 v2 分析只接受已登记查询的独立授权，不借用 ROOT claim、模型回执或空任务身份。
     */
    Run submitQuery(QueryAuthorization authorization, CapturedRequest request, Launcher launcher, Limits limits) {
        if (Thread.holdsLock(store)) throw new ApiException(409, "公共分析物理复验必须在 store 锁外");
        if (authorization == null) throw new ApiException(403, "公共分析缺少宿主查询授权");
        if (request.input.length > limits.inputBytes()) throw new ApiException(400, "分析请求超过输入额度");
        QueryOwner query;
        try {
            Map<String, Object> input = json(request.input);
            if (num(input, "schemaVersion", 0) != 2) throw new ApiException(400, "公共查询分析仅支持已登记 v2 输入");
            new TypeScriptAnalysisProtocolV2(mapper).validateInput(request);
            String identity = queryIdentity(authorization);
            Map<String, Object> fields = mapper.readValue(identity, new TypeReference<>() { });
            String queryId = authorization.queryId(), projectId = authorization.projectId(), taskId = optionalTask(authorization.taskId());
            String authorityDigest = authorization.authorityDigest(), viewId = str(input, "analysisViewId");
            if (!queryId(queryId) || !queryId(projectId) || !taskId.isEmpty() && !queryId(taskId)
                    || authorityDigest == null || !authorityDigest.matches("[0-9a-f]{64}")
                    || !"PUBLIC_SYMBOL_QUERY".equals(fields.get("ownerKind")) || !queryId.equals(fields.get("queryId"))
                    || !projectId.equals(fields.get("projectId")) || !taskId.equals(str(fields, "taskId"))
                    || !authorityDigest.equals(fields.get("authorityDigest")) || !request.snapshotId().equals(fields.get("snapshotId"))
                    || !viewId.equals(fields.get("analysisViewId"))
                    || !RetrievalLedger.digest(RetrievalLedger.json(input.get("query"))).equals(fields.get("queryDigest"))) {
                throw new ApiException(403, "公共分析输入不属于原查询登记快照");
            }
            query = new QueryOwner(authorization, queryId, projectId, taskId, authorityDigest, request.snapshotId(), viewId, identity);
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw new ApiException(400, "公共查询 v2 输入或登记身份无效"); }
        Map<String, Object> source = obj("projectId", query.projectId());
        if (!query.taskId().isEmpty()) source.put("taskId", query.taskId());
        Owner owner = new Owner(query.taskId(), Map.copyOf(source), Map.of(), null, query);
        synchronized (store) {
            requireQueryQueueAvailable(owner);
            requireOwner(owner, false);
        }
        requireOwner(owner, true);
        Run run;
        synchronized (store) {
            requireQueryQueueAvailable(owner);
            requireOwner(owner, false);
            run = new Run(owner, request, launcher, limits);
            runs.put(run.id, run);
        }
        try { controllers.submit(() -> control(run)); }
        catch (RuntimeException exception) { runs.remove(run.id); run.fence("UNAVAILABLE"); run.finishResult("NOT_STARTED", Map.of()); }
        return run;
    }

    private void requireQueryQueueAvailable(Owner owner) {
        if (closed.get()) throw new ApiException(503, "分析 supervisor 已关闭");
        if (runs.size() >= 32) throw new ApiException(429, "分析等待队列已满");
        requireQueryStopped(owner.queryOwner.queryId());
        if (!owner.taskId().isEmpty()) requireTaskStopped(owner.taskId());
    }

    private Run submitBound(String taskId, CapturedRequest request, Launcher launcher, Limits limits, SourceOwner sourceOwner) {
        if (request.input.length > limits.inputBytes()) throw new ApiException(400, "分析请求超过输入额度");
        try { requireIdentity(json(request.input), request); }
        catch (Exception exception) { throw new ApiException(400, "分析输入不是同一请求的有效 UTF-8 JSON 对象"); }
        Owner owner;
        synchronized (store) {
            if (closed.get()) throw new ApiException(503, "分析 supervisor 已关闭");
            if (runs.size() >= 32) throw new ApiException(429, "分析等待队列已满");
            requireTaskStopped(taskId);
            owner = capture(taskId, sourceOwner);
        }
        requireOwner(owner, true);
        Run run;
        synchronized (store) {
            if (closed.get()) throw new ApiException(503, "分析 supervisor 已关闭");
            if (runs.size() >= 32) throw new ApiException(429, "分析等待队列已满");
            requireTaskStopped(taskId);
            requireOwner(owner, false);
            run = new Run(owner, request, launcher, limits);
            runs.put(run.id, run);
        }
        try { controllers.submit(() -> control(run)); }
        catch (RuntimeException exception) { runs.remove(run.id); run.fence("UNAVAILABLE"); run.finishResult("NOT_STARTED", Map.of()); }
        return run;
    }

    void requestTaskStop(String taskId) {
        if (taskId == null || taskId.isBlank()) return;
        for (Run run : runs.values()) if (run.owner.taskId.equals(taskId)) run.fence("CANCELLED");
    }

    void requestQueryStop(String queryId) {
        if (queryId == null || queryId.isBlank()) return;
        for (Run run : runs.values()) if (run.owner.queryOwner != null && queryId.equals(run.owner.queryOwner.queryId())) run.fence("CANCELLED");
    }

    /**
     * 状态门禁不枚举操作系统进程，未知持久会话不会因移除内存句柄而消失。
     */
    boolean hasUnsettledTask(String taskId) {
        if (taskId == null || taskId.isBlank()) return false;
        if (runs.values().stream().anyMatch(run -> run.owner.taskId.equals(taskId))) return true;
        return store.list("processSession").stream().anyMatch(session -> taskId.equals(str(session, "taskId"))
            && "LANGUAGE_ANALYSIS".equals(str(session, "type")) && !Set.of("CLOSED", "RECONCILED").contains(str(session, "state")));
    }

    void requireTaskStopped(String taskId) {
        if (hasUnsettledTask(taskId)) throw new ApiException(409, "原分析进程仍在启动、运行或停止未知，请先核对");
    }

    boolean hasUnsettledQuery(String queryId) {
        if (queryId == null || queryId.isBlank()) return false;
        if (runs.values().stream().anyMatch(run -> run.owner.queryOwner != null && queryId.equals(run.owner.queryOwner.queryId()))) return true;
        return store.list("processSession").stream().anyMatch(session -> {
            Map<String, Object> identity = map(session, "analysisIdentity");
            return "LANGUAGE_ANALYSIS".equals(str(session, "type")) && "PUBLIC_SYMBOL_QUERY".equals(identity.get("ownerKind"))
                && queryId.equals(identity.get("queryId")) && !Set.of("CLOSED", "RECONCILED").contains(str(session, "state"));
        });
    }

    void requireQueryStopped(String queryId) {
        if (hasUnsettledQuery(queryId)) throw new ApiException(409, "原查询分析仍在启动、运行或停止未知，请先核对");
    }

    @Override public void close() {
        closed.set(true);
        for (Run run : runs.values()) run.fence("CANCELLED");
        controllers.shutdown();
        retireExecutors();
    }

    final class Run {
        private final String id = Json.id();
        private final Owner owner;
        private final CapturedRequest request;
        private final Launcher launcher;
        private final Limits limits;
        private final long queuedAt = System.nanoTime();
        private final CompletableFuture<Result> result = new CompletableFuture<>();
        private final AtomicReference<String> decision = new AtomicReference<>();
        private final Map<Long, Observed> descendants = new ConcurrentHashMap<>();
        private final AtomicBoolean killQueued = new AtomicBoolean();
        private final AtomicBoolean released = new AtomicBoolean();
        private final String inputSha256;
        private volatile long startedAt;
        private volatile long fencedAt;
        private volatile boolean startRequested;
        private volatile Process process;
        private volatile String birth = "";
        private volatile ManagedProcessLedger.Tracking tracking;
        private volatile ResourceManager.Lease lease;
        private volatile boolean observationFailed;
        private volatile boolean persistenceFailed;
        private volatile boolean controlFinished;
        private volatile boolean launchSettled = true;
        private volatile long nextCleanupAt;
        private volatile String cleanup = "NOT_STARTED";
        private volatile long stdoutBytes;
        private volatile long stderrBytes;
        private volatile long inputBytes;

        private Run(Owner owner, CapturedRequest request, Launcher launcher, Limits limits) {
            this.owner = owner; this.request = request; this.launcher = launcher; this.limits = limits;
            inputSha256 = digest(request.input);
        }
        CompletableFuture<Result> result() { return result.copy(); }
        String sessionId() { return tracking == null ? "" : tracking.id(); }

        private void fence(String reason) {
            if (decision.compareAndSet(null, reason)) fencedAt = System.nanoTime();
            if (!"RESPONSE_RECEIVED".equals(decision.get()) && process != null && killQueued.compareAndSet(false, true)) {
                try { cleaners.execute(() -> { try { stopKnown(this); } finally { killQueued.set(false); } }); }
                catch (RuntimeException ignored) { observationFailed = true; }
            }
        }

        private void finishResult(String stop, Map<String, Object> response) {
            if (result.isDone()) return;
            Map<String, Object> receipt = obj("analysisRequestId", request.requestId(), "supervisorRunId", id, "processSessionId", sessionId(),
                "snapshotId", request.snapshotId(), "generationId", request.generationId(), "inputSha256", inputSha256,
                "inputBytesWritten", inputBytes, "stdoutBytes", stdoutBytes, "stderrBytes", stderrBytes,
                "coverage", "OBSERVED_ONLY", "observationFailed", observationFailed, "persistenceFailed", persistenceFailed,
                "launchPending", !launchSettled, "pid", process == null ? 0 : process.pid(), "processStartedAt", birth,
                "observedDescendants", descendants.size(), "recordedAt", now());
            if (owner.queryOwner != null) receipt.putAll(obj("ownerKind", "PUBLIC_SYMBOL_QUERY", "queryId", owner.queryOwner.queryId(),
                "authorityDigest", owner.queryOwner.authorityDigest(), "analysisViewId", owner.queryOwner.analysisViewId()));
            result.complete(new Result(decision.get() == null ? "FAILED" : decision.get(), stop, response, receipt));
        }
    }

    private void deadlines() {
        long now = System.nanoTime();
        for (Run run : runs.values()) {
            if (!run.result.isDone()) {
                long base = run.startedAt == 0 ? run.queuedAt : run.startedAt;
                long limit = run.startedAt == 0 ? run.limits.queueTimeoutMillis() : run.limits.timeoutMillis();
                if (now - base >= TimeUnit.MILLISECONDS.toNanos(limit)) run.fence("TIMED_OUT");
                if (run.fencedAt > 0 && now - run.fencedAt >= TimeUnit.MILLISECONDS.toNanos(run.limits.stopGraceMillis())) {
                    run.finishResult("STOP_CONFIRMED_OBSERVED".equals(run.cleanup) ? run.cleanup : run.startRequested ? "STOP_UNKNOWN" : "NOT_STARTED", Map.of());
                }
            }
            if (run.controlFinished && !run.released.get() && now >= run.nextCleanupAt && run.killQueued.compareAndSet(false, true)) {
                run.nextCleanupAt = now + TimeUnit.MILLISECONDS.toNanos(250);
                try { cleaners.execute(() -> { try { reap(run); } finally { run.killQueued.set(false); } }); }
                catch (RuntimeException failure) { run.killQueued.set(false); }
            }
        }
        retireExecutors();
    }

    private void control(Run run) {
        boolean normal = false;
        Map<String, Object> candidate = Map.of();
        try {
            run.lease = resources.acquire(Map.of("process", 1), () -> run.decision.get() != null || closed.get());
            if (run.decision.get() != null) return;
            run.startedAt = System.nanoTime();
            requireOwner(run.owner, true);
            Path directory = store.directory().resolve("analysis").resolve(run.id);
            Files.createDirectories(directory);
            LaunchSpec spec = run.launcher.prepare(directory);
            if (run.decision.get() != null) return;
            requireOwner(run.owner, true);
            Map<String, Object> source = new LinkedHashMap<>(run.owner.source);
            source.put("analysisRequestId", run.request.requestId());
            source.put("analysisIdentity", obj("requestId", run.request.requestId(), "snapshotId", run.request.snapshotId(),
                "generationId", run.request.generationId(), "inputSha256", run.inputSha256, "owner", run.owner.source, "launcher", spec.identity()));
            if (run.owner.sourceOwner != null) map(source, "analysisIdentity").put("hostSource", run.owner.sourceOwner.fields());
            if (run.owner.queryOwner != null) {
                QueryOwner owner = run.owner.queryOwner;
                map(source, "analysisIdentity").putAll(obj("ownerKind", "PUBLIC_SYMBOL_QUERY", "queryId", owner.queryId(),
                    "authorityDigest", owner.authorityDigest(), "analysisViewId", owner.analysisViewId(),
                    "hostQuery", json(owner.identityJson().getBytes(StandardCharsets.UTF_8))));
            }
            run.tracking = ledger.begin("LANGUAGE_ANALYSIS", source);
            if (run.decision.get() != null) return;
            run.tracking.starting();
            ProcessBuilder builder = new ProcessBuilder(spec.command()).directory(directory.toFile());
            builder.environment().clear(); builder.environment().putAll(spec.environment());
            run.startRequested = true; run.launchSettled = false;
            CompletableFuture<Process> launch = new CompletableFuture<>();
            io.execute(() -> {
                try { launch.complete(starter.start(builder)); }
                catch (Throwable failure) { launch.completeExceptionally(failure); }
            });
            while (!launch.isDone()) { if (closed.get()) run.fence("CANCELLED"); TimeUnit.MILLISECONDS.sleep(20); }
            try { run.process = launch.join(); }
            finally { run.launchSettled = true; }
            run.birth = run.process.info().startInstant().map(Object::toString).orElse("");
            run.cleanup = "STOPPING";
            run.tracking.launched(run.process.toHandle());
            if (run.birth.isBlank()) throw new IllegalStateException("分析进程出生身份不可核验");
            if (run.decision.get() != null) return;
            requireOwner(run.owner, true);
            Sink stdout = new Sink(run.limits.outputBytes(), true), stderr = new Sink(run.limits.stderrBytes(), false);
            Future<?> output = io.submit(() -> read(run, run.process.getInputStream(), stdout));
            Future<?> error = io.submit(() -> read(run, run.process.getErrorStream(), stderr));
            Future<?> input = io.submit(() -> {
                try {
                    requireOwner(run.owner, false);
                    if (run.decision.get() != null) return;
                    try (var stream = run.process.getOutputStream()) { stream.write(run.request.input); stream.flush(); run.inputBytes = run.request.input.length; }
                } catch (Exception failure) { run.fence("FAILED"); }
            });
            long observedAt = 0;
            while (true) {
                if (run.decision.get() != null) break;
                requireOwner(run.owner, false);
                if (System.nanoTime() - observedAt >= TimeUnit.MILLISECONDS.toNanos(100)) { observe(run); persistObservations(run); observedAt = System.nanoTime(); }
                if (!run.process.isAlive() && input.isDone() && output.isDone() && error.isDone() && stopped(run)) {
                    input.get(); output.get(); error.get();
                    byte[] bytes = stdout.bytes();
                    Map<String, Object> response = line(bytes);
                    requireIdentity(response, run.request);
                    Map<String, Object> verified = run.launcher.validate(bytes, run.process.exitValue(), run.request);
                    if (!response.equals(verified)) throw new IllegalStateException("分析适配器不能改写原响应");
                    if (run.owner.queryOwner != null) requireOwner(run.owner, true);
                    synchronized (store) {
                        requireOwner(run.owner, false);
                        if (run.observationFailed) throw new IllegalStateException("分析进程观察失败，不能接受响应");
                        if (run.decision.compareAndSet(null, "RESPONSE_RECEIVED")) normal = true;
                    }
                    if (normal) candidate = response;
                    break;
                }
                TimeUnit.MILLISECONDS.sleep(20);
            }
        } catch (Throwable failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            run.fence(failure instanceof ApiException api && api.status() == 503 ? "UNAVAILABLE" : "FAILED");
        } finally {
            if (!normal && run.decision.get() == null) run.fence("CANCELLED");
            try {
                if (run.process != null) {
                    stopKnown(run);
                    long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(run.limits.stopGraceMillis());
                    while (!stopped(run) && System.nanoTime() < end) {
                        stopKnown(run);
                        try { TimeUnit.MILLISECONDS.sleep(25); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
                    }
                    run.cleanup = stopped(run) ? "STOP_CONFIRMED_OBSERVED" : "STOP_UNKNOWN";
                    closePipes(run);
                }
                if (!run.launchSettled || run.startRequested && run.process == null) run.cleanup = "STOP_UNKNOWN";
                if (run.tracking != null) {
                    persistObservations(run);
                    if (!run.startRequested) run.tracking.failed(); else run.tracking.finished(normal);
                }
                saveOutcome(run);
            } catch (Throwable failure) {
                run.persistenceFailed = true;
                if (normal) run.decision.set("FAILED"); else run.fence("FAILED");
                try { if (run.tracking != null) run.tracking.finished(false); saveOutcome(run); }
                catch (Throwable ignored) { }
            } finally {
                if (run.launchSettled && (!run.startRequested || run.process != null && "STOP_CONFIRMED_OBSERVED".equals(run.cleanup))) release(run);
                run.controlFinished = true;
                run.finishResult(run.cleanup, normal && !run.persistenceFailed ? candidate : Map.of());
                retireExecutors();
            }
        }
    }

    private Owner capture(String taskId, SourceOwner sourceOwner) {
        Map<String, Object> task = store.get("task", taskId), execution = new LinkedHashMap<>(map(task, "execution"));
        Map<String, Object> source = obj("taskId", taskId, "projectId", str(task, "projectId"), "taskExecutionId", str(task, "taskExecutionId"),
            "dispatchActionId", str(task, "dispatchActionId"), "workspaceWriteLeaseId", str(task, "workspaceWriteLeaseId"),
            "executionNodeId", str(execution, "executionNodeId"), "repositoryBindingId", str(execution, "repositoryBindingId"),
            "bindingVersion", num(execution, "bindingVersion", 0), "nodeVersion", num(execution, "nodeVersion", 0), "authorizationVersion", num(execution, "version", 0));
        for (String key : List.of("projectId", "taskExecutionId", "dispatchActionId", "executionNodeId", "repositoryBindingId")) if (str(source, key).isBlank()) throw new ApiException(409, "分析请求缺少完整当前根归属");
        if (num(execution, "version", 0) < 1 || num(execution, "nodeVersion", 0) < 1 || num(execution, "bindingVersion", 0) < 1) throw new ApiException(409, "分析请求缺少授权版本");
        Owner owner = new Owner(taskId, Map.copyOf(source), Map.copyOf(execution), sourceOwner, null);
        requireOwner(owner, false); return owner;
    }

    /**
     * 最终归属复查与接受 CAS 共用 store 锁；锁内不等待管道或系统进程。
     */
    private void requireOwner(Owner owner, boolean filesystem) {
        if (filesystem && Thread.holdsLock(store)) throw new IllegalStateException("分析物理归属检查不能持有 store 锁");
        if (owner.queryOwner != null) {
            synchronized (store) { requireQueryOwnerFacts(owner.queryOwner); }
            if (filesystem) {
                owner.queryOwner.authorization().requireCurrent();
                synchronized (store) { requireQueryOwnerFacts(owner.queryOwner); }
            }
            return;
        }
        Map<String, Object> task;
        synchronized (store) { task = requireOwnerFacts(owner); }
        if (filesystem) {
            nodes.requireCurrent(task);
            synchronized (store) { requireOwnerFacts(owner); }
        }
    }

    private void requireQueryOwnerFacts(QueryOwner owner) {
        if (!Thread.holdsLock(store)) throw new IllegalStateException("公共分析事实复查需要 store 锁");
        if (!store.healthy()) throw new ApiException(503, "公共分析存储已封闭");
        QueryAuthorization authorization = owner.authorization();
        authorization.requireCurrentFacts();
        if (!owner.queryId().equals(authorization.queryId()) || !owner.projectId().equals(authorization.projectId())
                || !owner.taskId().equals(optionalTask(authorization.taskId())) || !owner.authorityDigest().equals(authorization.authorityDigest())
                || !owner.identityJson().equals(queryIdentity(authorization))) throw new ApiException(409, "公共分析的登记身份已变化");
    }

    private static String optionalTask(String taskId) { return taskId == null ? "" : taskId; }

    private static boolean queryId(String value) {
        return value != null && !value.isBlank() && value.length() <= 160 && value.chars().noneMatch(Character::isISOControl);
    }

    private String queryIdentity(QueryAuthorization authorization) {
        try { return SourceSnapshotMetadata.canonicalJson(mapper.writeValueAsString(authorization.identity())); }
        catch (Exception exception) { throw new ApiException(403, "公共分析登记身份无法核对"); }
    }

    private Map<String, Object> requireOwnerFacts(Owner owner) {
        synchronized (store) {
            Map<String, Object> task = store.get("task", owner.taskId);
            if (!"RUNNING".equals(str(task, "state")) || !str(owner.source, "projectId").equals(str(task, "projectId"))
                    || !owner.execution.equals(map(task, "execution"))) throw new ApiException(409, "分析请求原授权或执行状态已变化");
            for (String key : List.of("taskExecutionId", "dispatchActionId", "workspaceWriteLeaseId"))
                if (!str(owner.source, key).equals(str(task, key))) throw new ApiException(409, "分析请求原根来源已撤回或更换");
            store.requireActiveTaskExecution(task, owner.source);
            Map<String, Object> node = store.get("executionNode", str(owner.source, "executionNodeId"));
            Map<String, Object> binding = store.get("repositoryBinding", str(owner.source, "repositoryBindingId"));
            if (!bool(node, "enabled", false) || !bool(binding, "enabled", false)
                    || num(node, "version", 0) != num(owner.source, "nodeVersion", -1)
                    || num(binding, "version", 0) != num(owner.source, "bindingVersion", -1)
                    || !str(node, "id").equals(str(binding, "executionNodeId"))
                    || !str(owner.source, "projectId").equals(str(binding, "projectId"))
                    || !str(owner.execution, "sourcePath").equals(str(binding, "path"))) throw new ApiException(409, "分析请求节点或仓库绑定已失效");
            if (owner.sourceOwner != null) requireSourceOwner(owner.sourceOwner);
            return task;
        }
    }

    private void requireSourceOwner(SourceOwner owner) {
        owner.registry.requireAnalysisViewFacts(owner.snapshot, owner.analysisViewId);
        Map<String, Object> references = map(owner.snapshot.authority().fields(), "references");
        Map<String, Object> request = store.get("modelRequest", owner.modelRequestId);
        if (!owner.snapshot.authority().taskId().equals(request.get("taskId")) || !references.get("agentRunId").equals(request.get("agentRunId"))
                || !references.get("workerLeaseId").equals(request.get("workerLeaseId")) || !"MODEL_RESPONSE".equals(request.get("requestKind"))
                || !"SUCCEEDED".equals(request.get("state"))) throw new ApiException(403, "SOURCE 分析不属于原成功 Worker 模型回执");
    }

    private void observe(Run run) {
        if (run.process == null || !run.process.isAlive() || run.birth.isBlank()) return;
        try {
            for (ProcessHandle child : ManagedProcessLedger.originalDescendants(run.process.toHandle(), run.birth)) {
                String birth = child.info().startInstant().map(Object::toString).orElse("");
                Observed original = new Observed(child.pid(), birth);
                Observed previous = run.descendants.putIfAbsent(child.pid(), original);
                if (birth.isBlank() || previous != null && !previous.equals(original)) { run.observationFailed = true; run.fence("FAILED"); }
            }
        } catch (Throwable failure) { run.observationFailed = true; run.fence("FAILED"); }
    }

    private void stopKnown(Run run) {
        observe(run);
        for (Observed child : new ArrayList<>(run.descendants.values())) ManagedProcessLedger.stopObservedProcess(child.pid, child.birth);
        if (run.process != null && run.process.pid() != ProcessHandle.current().pid() && !run.birth.isBlank()) ManagedProcessLedger.stopObservedProcess(run.process.pid(), run.birth);
    }

    private boolean stopped(Run run) {
        if (run.process == null || run.process.isAlive()) return false;
        return ManagedProcessLedger.inspectProcesses(() -> ManagedProcessLedger.observedProcessStopped(run.process.pid(), run.birth)
            && run.descendants.values().stream().allMatch(child -> ManagedProcessLedger.observedProcessStopped(child.pid, child.birth)));
    }

    private void persistObservations(Run run) {
        if (run.tracking == null || run.process == null) return;
        for (Observed child : run.descendants.values()) run.tracking.observed(obj("pid", child.pid, "processStartedAt", child.birth,
            "observedFromPid", run.process.pid(), "observedFromStartedAt", run.birth), "CORE_SNAPSHOT");
    }

    /**
     * 已返回的未知清理仍保留原句柄；释放容量不替代清单覆盖的人工核对。
     */
    private void reap(Run run) {
        try {
            if (!run.controlFinished || !run.launchSettled || run.released.get()) return;
            if (run.process != null) {
                stopKnown(run);
                if (!stopped(run)) return;
                run.cleanup = "STOP_CONFIRMED_OBSERVED";
                try { persistObservations(run); run.tracking.finished(false); saveOutcome(run); }
                catch (Throwable failure) { run.persistenceFailed = true; }
                closePipes(run);
                release(run);
            } else if (run.tracking != null) {
                Map<String, Object> session = store.get("processSession", run.tracking.id());
                if ("RECONCILED".equals(str(session, "state")) && bool(map(session, "lastReconciliation"), "observedProcessesStopped", false)
                        && bool(map(session, "lastReconciliation"), "unrecordedProcessesChecked", false)) release(run);
            }
        } catch (Throwable failure) { run.observationFailed = true; }
        finally { retireExecutors(); }
    }

    private void release(Run run) {
        if (run.released.compareAndSet(false, true)) {
            if (run.lease != null) run.lease.close();
            runs.remove(run.id, run);
        }
    }

    private void closePipes(Run run) {
        try { io.execute(() -> { try { run.process.getOutputStream().close(); } catch (Exception ignored) { } }); } catch (RuntimeException ignored) { }
        try { io.execute(() -> { try { run.process.getInputStream().close(); } catch (Exception ignored) { } }); } catch (RuntimeException ignored) { }
        try { io.execute(() -> { try { run.process.getErrorStream().close(); } catch (Exception ignored) { } }); } catch (RuntimeException ignored) { }
    }

    private void read(Run run, InputStream stream, Sink sink) {
        try {
            byte[] buffer = new byte[8192]; int count;
            while ((count = stream.read(buffer)) != -1) {
                sink.add(buffer, count);
                if (sink.output) run.stdoutBytes = sink.count; else run.stderrBytes = sink.count;
                if (sink.output && sink.count > sink.limit) run.fence("LIMIT_REACHED");
            }
        } catch (Exception failure) { run.fence("FAILED"); }
    }

    private static final class Sink {
        final int limit; final boolean output; long count;
        final ByteArrayOutputStream kept = new ByteArrayOutputStream();
        Sink(int limit, boolean output) { this.limit = limit; this.output = output; }
        synchronized void add(byte[] bytes, int size) { count += size; kept.write(bytes, 0, Math.min(size, Math.max(0, limit - kept.size()))); }
        synchronized byte[] bytes() { return kept.toByteArray(); }
    }

    private Map<String, Object> json(byte[] bytes) throws Exception {
        String decoded = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        return mapper.readValue(decoded, new TypeReference<LinkedHashMap<String, Object>>() { });
    }

    private Map<String, Object> line(byte[] bytes) throws Exception {
        if (bytes.length == 0 || bytes[bytes.length - 1] != '\n') throw new IllegalArgumentException("分析回执缺少完整单行边界");
        for (int index = 0; index < bytes.length - 1; index++) if (bytes[index] == '\n' || bytes[index] == '\r' && index != bytes.length - 2) throw new IllegalArgumentException("分析回执不能包含多个响应行");
        return json(bytes);
    }

    private void requireIdentity(Map<String, Object> response, CapturedRequest request) throws Exception {
        Map<String, Object> input = json(request.input);
        Object version = response.get("schemaVersion"), expected = input.get("schemaVersion");
        if (!(expected instanceof Integer || expected instanceof Long) || !Set.of(1L, 2L).contains(((Number) expected).longValue())
                || !(version instanceof Integer || version instanceof Long) || ((Number) version).longValue() != ((Number) expected).longValue()
                || !request.requestId.equals(response.get("requestId")) || !request.snapshotId.equals(response.get("snapshotId"))
                || !request.generationId.equals(response.get("generationId"))) throw new IllegalArgumentException("分析响应不属于原捕获请求");
        if (((Number) expected).longValue() == 2 && (!(input.get("analysisViewId") instanceof String view) || !view.matches("sha256:[0-9a-f]{64}")
                || !view.equals(response.get("analysisViewId")))) throw new IllegalArgumentException("分析响应不属于原登记 view");
    }

    private void saveOutcome(Run run) {
        if (run.tracking == null) return;
        synchronized (store) {
            Map<String, Object> session = store.get("processSession", run.tracking.id());
            session.put("analysisOutcome", obj("outcome", run.decision.get(), "cleanup", run.cleanup, "inputBytesWritten", run.inputBytes,
                "stdoutBytes", run.stdoutBytes, "stderrBytes", run.stderrBytes, "observationFailed", run.observationFailed, "recordedAt", now()));
            store.put("processSession", session);
        }
    }

    private void retireExecutors() {
        if (closed.get() && runs.isEmpty()) { watchdog.shutdown(); io.shutdown(); cleaners.shutdown(); }
    }

    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }
}
