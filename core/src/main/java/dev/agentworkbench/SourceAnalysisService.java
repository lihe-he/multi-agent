package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.AgentToolSession;
import dev.agentworkbench.runtime.SourceObjectStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;
import static dev.agentworkbench.Json.*;

/**
 * 连接原宿主授权、登记捕获与真实模型工具调用；不从实时项目补读分析输入。
 */
final class SourceAnalysisService {
    private static final String ALIAS = "source_symbols";
    private final ExecutionStore store;
    private final SourceAuthorityResolver resolver;
    private final SourceSnapshotRegistry registry;
    private final Supplier<SourceSnapshotCapture> captureFactory;
    private volatile SourceSnapshotCapture capture;
    private final LanguageAnalysisSupervisor supervisor;
    private final TypeScriptAnalysisLauncher launcher;
    private final ObjectMapper mapper;
    private final Map<String, Object> options;
    private final LanguageAnalysisSupervisor.Limits limits;
    private volatile SourceRetrievalDiagnostics diagnostics;

    /**
     * 只注入原宿主的脱敏与持久诊断边界，不提供新的 SOURCE actor 或模型额度。
     */
    void configureDiagnostics(WorkbenchCatalog catalog) { diagnostics = new SourceRetrievalDiagnostics(store, Objects.requireNonNull(catalog)); }

    SourceAnalysisService(ExecutionStore store, SourceAuthorityResolver resolver, SourceObjectStore objects, SourceSnapshotCapture capture,
                          LanguageAnalysisSupervisor supervisor, TypeScriptAnalysisLauncher launcher, ObjectMapper mapper) {
        this(store, resolver, objects, capture, supervisor, launcher, mapper, defaultOptions(), LanguageAnalysisSupervisor.Limits.defaults());
    }

    SourceAnalysisService(ExecutionStore store, SourceAuthorityResolver resolver, SourceObjectStore objects, SourceSnapshotCapture capture,
                          LanguageAnalysisSupervisor supervisor, TypeScriptAnalysisLauncher launcher, ObjectMapper mapper,
                          Map<String, Object> options, LanguageAnalysisSupervisor.Limits limits) {
        this.store = Objects.requireNonNull(store); this.resolver = Objects.requireNonNull(resolver);
        this.registry = new SourceSnapshotRegistry(store, resolver, Objects.requireNonNull(objects));
        this.capture = capture; this.captureFactory = capture == null ? null : () -> capture; this.supervisor = supervisor; this.launcher = launcher;
        this.mapper = Objects.requireNonNull(mapper).copy(); this.options = freezeMap(options); this.limits = Objects.requireNonNull(limits);
    }

    private SourceAnalysisService(ExecutionStore store, SourceAuthorityResolver resolver, SourceObjectStore objects,
                                  Supplier<SourceSnapshotCapture> captureFactory, LanguageAnalysisSupervisor supervisor,
                                  TypeScriptAnalysisLauncher launcher, ObjectMapper mapper) {
        this.store = Objects.requireNonNull(store); this.resolver = Objects.requireNonNull(resolver);
        this.registry = new SourceSnapshotRegistry(store, resolver, Objects.requireNonNull(objects));
        this.captureFactory = captureFactory; this.supervisor = supervisor; this.launcher = launcher;
        this.mapper = Objects.requireNonNull(mapper).copy(); this.options = freezeMap(defaultOptions()); this.limits = LanguageAnalysisSupervisor.Limits.defaults();
    }

    /**
     * 初始化仅保存显式配置；可信库的固定字节在首次已授权 prepare 时才加载。
     */
    static SourceAnalysisService fromConfiguration(ExecutionStore store, SourceAuthorityResolver resolver, SourceObjectStore objects,
                                                   LanguageAnalysisSupervisor supervisor, ObjectMapper mapper,
                                                   TypeScriptAnalysisLauncher.Configuration configuration) {
        TypeScriptAnalysisLauncher launcher = new TypeScriptAnalysisLauncher(mapper, configuration);
        boolean present = configuration != null && configuration.node() != null && configuration.worker() != null && configuration.compiler() != null && configuration.libraryDirectory() != null
            && nonblank(configuration.nodeSha256()) && nonblank(configuration.workerSha256()) && nonblank(configuration.compilerSha256()) && nonblank(configuration.libraryManifestSha256());
        Supplier<SourceSnapshotCapture> factory = present ? () -> {
            requireExplicitConfiguration(configuration);
            return new SourceSnapshotCapture(store, objects, SourceSnapshotCapture.TrustedLibraries.load(configuration.libraryDirectory()));
        } : null;
        return new SourceAnalysisService(store, resolver, objects, factory, supervisor, launcher, mapper);
    }

    private static void requireExplicitConfiguration(TypeScriptAnalysisLauncher.Configuration configuration) {
        if (!configuration.node().isAbsolute() || !configuration.worker().isAbsolute() || !configuration.compiler().isAbsolute() || !configuration.libraryDirectory().isAbsolute()
                || !configuration.nodeSha256().matches("[0-9a-f]{64}") || !TypeScriptAnalysisLauncher.WORKER_SHA256.equals(configuration.workerSha256())
                || !TypeScriptAnalysisLauncher.COMPILER_SHA256.equals(configuration.compilerSha256()) || !TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256.equals(configuration.libraryManifestSha256())) throw new ApiException(503, "LANGUAGE_ANALYSIS_UNAVAILABLE: UNTRUSTED_CONFIGURATION");
    }

    static Map<String, Object> defaultOptions() {
        return Map.of("target", "ES2022", "module", "CommonJS", "moduleResolution", "Node10", "jsx", "Preserve", "strict", true);
    }

    static String optionsDigest(ObjectMapper mapper) {
        try { return SourceSnapshotMetadata.digest(SourceSnapshotMetadata.canonicalJson(mapper.writeValueAsString(defaultOptions()))); }
        catch (Exception exception) { throw new IllegalStateException("固定 SOURCE 选项无法编码", exception); }
    }

    /**
     * 仅明确的缺配置异常可降级，存储或授权返回的其他 503 仍须原样上抛。
     */
    static boolean isAvailabilityFailure(Throwable failure) { return failure instanceof AvailabilityFailure; }

    Prepared prepare(String operationId) {
        outsideStore();
        if (captureFactory == null || supervisor == null || launcher == null) {
            resolver.resolve(operationId);
            throw new AvailabilityFailure();
        }
        SourceSnapshotRegistry.Reservation reservation = registry.reserve(operationId);
        try {
            SourceSnapshotCapture.Captured captured = capture().capture(reservation.authority(), reservation.captureId(), reservation.snapshotId());
            if (!reservation.captureId().equals(captured.captureId()) || !reservation.snapshotId().equals(captured.snapshotId())
                    || !reservation.authority().taskId().equals(captured.taskId()) || !reservation.authority().digest().equals(captured.authorityDigest())) throw new ApiException(403, "SOURCE 捕获不是原预留身份");
            SourceSnapshotRegistry.Snapshot snapshot = registry.publish(reservation, captured.manifestJson(), captured.coverageJson(), captured.manifestDigest());
            SourceSnapshotRegistry.AnalysisView view = registry.registerAnalysisView(snapshot, options);
            return new Prepared(snapshot.authority(), snapshot, view, "");
        } catch (RuntimeException failure) {
            try { registry.abandon(reservation, "REJECTED"); }
            catch (RuntimeException abandonment) { failure.addSuppressed(abandonment); }
            throw failure;
        }
    }

    Prepared unavailable(String operationId, String reason) {
        outsideStore();
        if (reason == null || !reason.matches("[A-Z][A-Z0-9_]{0,127}")) throw new IllegalArgumentException("SOURCE 不可用原因必须为固定代码");
        return new Prepared(resolver.resolve(operationId), null, null, reason);
    }

    private static final class AvailabilityFailure extends ApiException {
        private AvailabilityFailure() { super(503, "SOURCE_RUNTIME_NOT_CONFIGURED"); }
    }

    private synchronized SourceSnapshotCapture capture() {
        if (capture == null) capture = Objects.requireNonNull(captureFactory.get());
        return capture;
    }

    private static boolean nonblank(String value) { return value != null && !value.isBlank(); }

    private record Invocation(String requestId, String queryJson, CompletableFuture<Map<String, Object>> result) { }

    final class Prepared {
        private final SourceAuthorityResolver.Envelope authority;
        private final SourceSnapshotRegistry.Snapshot snapshot;
        private final SourceSnapshotRegistry.AnalysisView view;
        private final Map<String, Object> permissions;
        private final boolean nativeRoot;
        private final Map<String, Object> nativeSummary;
        private final String unavailableReason;
        private final Map<String, Invocation> invocations = new LinkedHashMap<>();
        private final Map<String, Invocation> recordedInvocations = new LinkedHashMap<>();

        private Prepared(SourceAuthorityResolver.Envelope authority, SourceSnapshotRegistry.Snapshot snapshot, SourceSnapshotRegistry.AnalysisView view, String unavailableReason) {
            this.authority = authority; this.snapshot = snapshot; this.view = view; this.unavailableReason = unavailableReason;
            synchronized (store) {
                resolver.requireCurrentFacts(authority);
                Map<String, Object> run = store.get("agentRun", str(map(authority.fields(), "references"), "agentRunId"));
                permissions = freezeMap(map(run, "permissions"));
                nativeRoot = !"API".equals(run.get("engine"));
            }
            nativeSummary = nativeRoot && snapshot != null ? freezeMap(registry.nativeSourceSummary(snapshot)) : Map.of();
        }

        /**
         * stageInput 锁内只重验登记事实，返回不含源码及物理路径的引用。
         */
        Map<String, Object> stageInputFacts() {
            synchronized (store) {
                resolver.requireCurrentFacts(authority);
                if (snapshot == null) return obj("schemaVersion", 2, "state", "UNAVAILABLE", "reason", unavailableReason, "authorityDigest", authority.digest());
                Map<String, Object> facts = new LinkedHashMap<>(registry.requireRegisteredFacts(snapshot));
                registry.requireAnalysisViewFacts(snapshot, view.id());
                facts.put("state", "PREPARED"); facts.put("analysisViewId", view.id());
                return facts;
            }
        }

        /**
         * 原生阶段仅能读取原操作已登记的固定输入，写入后的工作区由后续阶段重新捕获。
         */
        Map<String, Object> nativeStageInputFacts(String operationId) {
            if (!nativeRoot || !authority.operationId().equals(operationId)) {
                throw new ApiException(403, "SOURCE 输入不属于本次原生根操作");
            }
            if (snapshot == null && !"SOURCE_RUNTIME_NOT_CONFIGURED".equals(unavailableReason)) {
                throw new ApiException(403, "原生 SOURCE 输入缺少有效的运行时状态");
            }
            Map<String, Object> facts = stageInputFacts();
            facts.putAll(nativeSummary);
            return facts;
        }

        AgentToolSession wrap(AgentToolSession delegate, Supplier<String> currentModelRequestId, Runnable beforeSourceAnalysis) {
            if (nativeRoot) throw new ApiException(403, "SOURCE 查询工具仅支持 API 根阶段");
            Objects.requireNonNull(currentModelRequestId); Objects.requireNonNull(beforeSourceAnalysis);
            return new AgentToolSession() {
                @Override public List<Map<String, Object>> definitions() {
                    List<Map<String, Object>> definitions = new ArrayList<>(delegate == null ? List.of() : delegate.definitions());
                    if (definitions.stream().anyMatch(tool -> ALIAS.equals(str(map(tool, "function"), "name")))) throw new ApiException(409, "SOURCE 工具别名已被占用");
                    definitions.add(definition()); return List.copyOf(definitions);
                }
                @Override public AutoCloseable acquireModel() {
                    boolean recorded;
                    synchronized (recordedInvocations) { recorded = !recordedInvocations.isEmpty(); }
                    if (diagnostics != null && recorded) resolver.requireCurrent(authority);
                    return delegate == null ? () -> { } : delegate.acquireModel();
                }
                @Override public AutoCloseable acquireTool() { return delegate == null ? () -> { } : delegate.acquireTool(); }
                @Override public Map<String, Object> permissions() { return delegate == null ? permissions : delegate.permissions(); }
                @Override public boolean usesRootBuiltinTools() { return delegate == null || delegate.usesRootBuiltinTools(); }
                @Override public List<Map<String, Object>> inbox() { return delegate == null ? List.of() : delegate.inbox(); }
                @Override public void checkCurrent() {
                    if (delegate != null) delegate.checkCurrent();
                    resolver.requireCurrentFacts(authority);
                }
                @Override public Map<String, Object> invoke(String alias, Map<String, Object> arguments) {
                    if (!ALIAS.equals(alias) && delegate != null) return delegate.invoke(alias, arguments);
                    return obj("state", "REJECTED", "error", "SOURCE 工具需要原成功模型请求及工具调用身份");
                }
                @Override public Map<String, Object> invoke(String alias, Map<String, Object> arguments, String requestId, String toolCallId) {
                    if (!ALIAS.equals(alias)) return delegate == null ? obj("state", "REJECTED", "error", "未授权工具") : delegate.invoke(alias, arguments, requestId, toolCallId);
                    try {
                        outsideStore(); checkCurrent();
                        return diagnostics == null ? source(arguments, requestId, toolCallId, currentModelRequestId, beforeSourceAnalysis)
                            : recordedSource(arguments, requestId, toolCallId, currentModelRequestId, beforeSourceAnalysis);
                    } catch (ApiException failure) { return obj("state", !store.healthy() ? "UNKNOWN" : isAvailabilityFailure(failure) ? "UNAVAILABLE" : failure.status() >= 500 ? "UNKNOWN" : "REJECTED", "error", "SOURCE_REQUEST_REJECTED"); }
                    catch (CancellationException failure) { return obj("state", "CANCELLED", "error", "SOURCE_CANCELLED"); }
                    catch (InterruptedException failure) { Thread.currentThread().interrupt(); return obj("state", "CANCELLED", "error", "SOURCE_INTERRUPTED"); }
                    catch (Exception failure) { return obj("state", "UNKNOWN", "error", "SOURCE_ANALYSIS_OUTCOME_UNKNOWN"); }
                }
            };
        }

        private Map<String, Object> recordedSource(Map<String, Object> arguments, String requestId, String toolCallId, Supplier<String> currentRequest, Runnable beforeAnalysis) throws Exception {
            SourceRetrievalDiagnostics recorder = diagnostics;
            synchronized (store) { requireRequest(requestId, toolCallId, currentRequest); }
            Map<String, Object> query;
            try { query = new SourceAnalysisRequestBuilder(mapper, launcher).query(arguments); }
            catch (ApiException invalidQuery) { query = Map.of(); }
            String key = requestId + "\n" + toolCallId, encoded = SourceSnapshotMetadata.canonicalJson(mapper.writeValueAsString(arguments));
            Invocation invocation; boolean created = false;
            synchronized (recordedInvocations) {
                invocation = recordedInvocations.get(key);
                if (invocation != null) requireSameInvocation(invocation, requestId, encoded);
                else {
                    if (recordedInvocations.size() >= 1000) throw new ApiException(429, "SOURCE 本阶段诊断达到上限");
                    invocation = new Invocation(requestId, encoded, new CompletableFuture<>()); recordedInvocations.put(key, invocation); created = true;
                }
            }
            if (created) {
                try {
                    Map<String, Object> record = recorder.begin(authority, snapshot, view, query, arguments, requestId, toolCallId,
                        () -> requireRequest(requestId, toolCallId, currentRequest));
                    Map<String, Object> result;
                    try { result = source(arguments, requestId, toolCallId, currentRequest, beforeAnalysis); }
                    catch (ApiException failure) { result = obj("state", !store.healthy() ? "UNKNOWN" : isAvailabilityFailure(failure) ? "UNAVAILABLE" : failure.status() >= 500 ? "UNKNOWN" : "REJECTED", "error", "SOURCE_REQUEST_REJECTED"); }
                    catch (CancellationException failure) { result = obj("state", "CANCELLED", "error", "SOURCE_CANCELLED"); }
                    catch (InterruptedException failure) { Thread.currentThread().interrupt(); result = obj("state", "CANCELLED", "error", "SOURCE_INTERRUPTED"); }
                    catch (Exception failure) { result = obj("state", "UNKNOWN", "error", "SOURCE_ANALYSIS_OUTCOME_UNKNOWN"); }
                    invocation.result().complete(freezeMap(recorder.finish(record, result, authority)));
                } catch (Throwable failure) { invocation.result().completeExceptionally(failure); }
            }
            try { return invocation.result().get(); }
            catch (ExecutionException failure) {
                if (failure.getCause() instanceof Exception cause) throw cause;
                throw new IllegalStateException("SOURCE 诊断未取得完整回执", failure.getCause());
            }
        }

        private Map<String, Object> source(Map<String, Object> arguments, String requestId, String toolCallId, Supplier<String> currentRequest, Runnable beforeAnalysis) throws Exception {
            SourceAnalysisRequestBuilder builder = new SourceAnalysisRequestBuilder(mapper, launcher);
            Map<String, Object> query = builder.query(arguments);
            synchronized (store) { requireRequest(requestId, toolCallId, currentRequest); }
            if (snapshot == null) return obj("state", "UNAVAILABLE", "reason", unavailableReason);
            String queryJson = SourceSnapshotMetadata.canonicalJson(mapper.writeValueAsString(query));
            synchronized (store) {
                requireRequest(requestId, toolCallId, currentRequest);
                Invocation previous = invocations.get(toolCallId);
                if (previous != null) requireSameInvocation(previous, requestId, queryJson);
                else requireNoRecordedInvocation(toolCallId);
            }
            SourceSnapshotRegistry.Snapshot current = registry.read(snapshot.id());
            registry.requireAnalysisViewFacts(current, view.id());
            Invocation invocation;
            boolean created = false;
            synchronized (store) {
                requireRequest(requestId, toolCallId, currentRequest);
                invocation = invocations.get(toolCallId);
                if (invocation != null) {
                    requireSameInvocation(invocation, requestId, queryJson);
                } else {
                    requireNoRecordedInvocation(toolCallId);
                    if (invocations.size() >= 1000) throw new ApiException(429, "SOURCE 本阶段工具调用记录达到上限");
                    invocation = new Invocation(requestId, queryJson, new CompletableFuture<>()); invocations.put(toolCallId, invocation); created = true;
                }
            }
            if (created) {
                try {
                    String analysisRequestId = UUID.randomUUID().toString(), generationId = UUID.randomUUID().toString();
                    var captured = builder.build(current, view, analysisRequestId, generationId, query, Math.toIntExact(limits.timeoutMillis()));
                    beforeAnalysis.run();
                    synchronized (store) { requireRequest(requestId, toolCallId, currentRequest); registry.requireAnalysisViewFacts(current, view.id()); }
                    LanguageAnalysisSupervisor.Result result = supervisor.submitSource(registry, current, captured, requestId, toolCallId, launcher, limits).result().get();
                    synchronized (store) { requireRequest(requestId, toolCallId, currentRequest); registry.requireAnalysisViewFacts(current, view.id()); }
                    invocation.result().complete(freezeMap(obj("state", resultState(result), "analysis", result.response(), "supervisor", obj("outcome", result.outcome(), "cleanup", result.cleanup(), "receipt", result.receipt()))));
                } catch (Throwable failure) { invocation.result().completeExceptionally(failure); }
            }
            try {
                Map<String, Object> result = invocation.result().get();
                synchronized (store) { requireRequest(requestId, toolCallId, currentRequest); registry.requireAnalysisViewFacts(current, view.id()); }
                return result;
            } catch (ExecutionException failure) {
                Throwable cause = failure.getCause();
                if (cause instanceof Exception exception) throw exception;
                throw new IllegalStateException("SOURCE 分析失败", cause);
            }
        }

        private void requireSameInvocation(Invocation invocation, String requestId, String queryJson) {
            if (!requestId.equals(invocation.requestId()) || !queryJson.equals(invocation.queryJson())) throw new ApiException(409, "SOURCE 工具身份不能跨请求复用或更改参数");
        }

        private void requireRequest(String requestId, String toolCallId, Supplier<String> currentRequest) {
            resolver.requireCurrentFacts(authority);
            if (requestId == null || requestId.isBlank() || !requestId.equals(currentRequest.get()) || toolCallId == null || !toolCallId.matches("[A-Za-z0-9._:-]{1,200}")) throw new ApiException(403, "SOURCE 缺少原运行当前模型工具身份");
            Map<String, Object> request = store.get("modelRequest", requestId), references = map(authority.fields(), "references");
            if (!authority.taskId().equals(request.get("taskId")) || !references.get("agentRunId").equals(request.get("agentRunId"))
                    || !references.get("workerLeaseId").equals(request.get("workerLeaseId")) || !"MODEL_RESPONSE".equals(request.get("requestKind")) || !"SUCCEEDED".equals(request.get("state"))) throw new ApiException(403, "SOURCE 不是原 Worker 成功普通模型回执");
        }

        private void requireNoRecordedInvocation(String toolCallId) {
            for (Map<String, Object> session : store.list("processSession")) {
                Map<String, Object> source = map(map(session, "analysisIdentity"), "hostSource");
                if (authority.operationId().equals(source.get("operationId")) && toolCallId.equals(source.get("toolCallId"))) throw new ApiException(409, "SOURCE 原工具已有持久分析记录，禁止重新执行");
            }
        }
    }

    private static String resultState(LanguageAnalysisSupervisor.Result result) {
        if ("STOP_UNKNOWN".equals(result.cleanup()) || Boolean.TRUE.equals(result.receipt().get("persistenceFailed"))) return "UNKNOWN";
        return switch (result.outcome()) {
            case "RESPONSE_RECEIVED" -> "ACKNOWLEDGED";
            case "UNAVAILABLE" -> "UNAVAILABLE";
            case "CANCELLED" -> "CANCELLED";
            default -> "REJECTED";
        };
    }

    private static Map<String, Object> definition() {
        Map<String, Object> query = obj("type", "object", "properties", obj("operation", obj("type", "string", "enum", List.of("symbols", "definition", "references")),
            "name", obj("type", "string", "maxLength", 256), "path", obj("type", "string", "maxLength", 1024), "position", obj("type", "object", "properties", obj("line", obj("type", "integer", "minimum", 0), "character", obj("type", "integer", "minimum", 0)), "required", List.of("line", "character"), "additionalProperties", false),
            "limit", obj("type", "integer", "minimum", 1, "maximum", 500), "includeDeclaration", obj("type", "boolean")), "additionalProperties", false);
        return obj("type", "function", "function", obj("name", ALIAS, "description", "在本阶段首次模型请求前登记的固定 snapshot 中查找 TypeScript 符号、定义或引用，位置从零开始。不是实时项目视图；保留 captureCoverage、analyzerCoverage、合并 coverage 及 PARTIAL，不能据此声称完整依赖闭包或完整无匹配。", "parameters", obj("type", "object", "properties", obj("query", query), "required", List.of("query"), "additionalProperties", false)));
    }

    private void outsideStore() { if (Thread.holdsLock(store)) throw new ApiException(409, "SOURCE 捕获和分析等待必须在 store 锁外"); }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> freezeMap(Map<String, Object> value) { return (Map<String, Object>) freeze(Objects.requireNonNull(value)); }

    private static Object freeze(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, child) -> { if (!(key instanceof String text)) throw new IllegalArgumentException("SOURCE 映射键必须为文本"); result.put(text, freeze(child)); });
            return Collections.unmodifiableMap(result);
        }
        if (value instanceof List<?> list) return Collections.unmodifiableList(list.stream().map(SourceAnalysisService::freeze).toList());
        if (value == null || value instanceof String || value instanceof Number || value instanceof Boolean) return value;
        throw new IllegalArgumentException("SOURCE 事实必须为 JSON 值");
    }
}
