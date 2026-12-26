package dev.agentworkbench;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import dev.agentworkbench.runtime.AgentToolSession;
import dev.agentworkbench.runtime.ModelCallObserver;
import dev.agentworkbench.runtime.NativeCliReceipt;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import static dev.agentworkbench.Json.*;

/**
 * 核心边界先脱敏再截断；工具仅取得该运行实际成功回执的本地身份。
 */
final class RequestObservation implements ModelCallObserver {
    private static final ObjectMapper CONTEXT_JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final ExecutionStore store;
    private final WorkbenchCatalog catalog;
    private final String taskId;
    private final String runId;
    private final boolean reserved;
    private final BooleanSupplier cancelled;
    private final AtomicBoolean denied;
    private final Runnable before;
    private final AgentToolSession tools;
    private final int maxCalls;
    private final CheckpointLedger checkpoints;
    private final Function<Map<String, Object>, Map<String, Object>> stageInput;
    private final Function<String, Map<String, Object>> completionChecker;
    @FunctionalInterface
    interface SelectionSource {
        Map<String, Object> withCurrent(Function<List<Map<String, Object>>, Map<String, Object>> consume);
    }

    private final SelectionSource selectedItems;
    private String requestId = "";
    private String receiptId = "";
    private ModelRequestLeases.GrantScope apiGrant;
    private boolean implicitApiScope;
    private BooleanSupplier firstRequestInputCurrent;
    private boolean stageInputRejected;
    private List<Map<String, Object>> editSteps = List.of();
    private String completionOutputDigest = "";
    /**
     * 核心规范摘要只随原成功压缩回执暂存，不进入实体账本。
     */
    private PreparedSummary preparedSummary;

    private record PreparedSummary(String requestId, String summary, long credentialSetGeneration) { }

    RequestObservation(ExecutionStore store, WorkbenchCatalog catalog, String taskId, String runId, boolean reserved, BooleanSupplier cancelled, AtomicBoolean denied, Runnable before, AgentToolSession tools, int maxCalls) {
        this(store, catalog, taskId, runId, reserved, cancelled, denied, before, tools, maxCalls, null);
    }

    RequestObservation(ExecutionStore store, WorkbenchCatalog catalog, String taskId, String runId, boolean reserved, BooleanSupplier cancelled, AtomicBoolean denied, Runnable before, AgentToolSession tools, int maxCalls, CheckpointLedger checkpoints) {
        this(store, catalog, taskId, runId, reserved, cancelled, denied, before, tools, maxCalls, checkpoints, null);
    }

    RequestObservation(ExecutionStore store, WorkbenchCatalog catalog, String taskId, String runId, boolean reserved, BooleanSupplier cancelled, AtomicBoolean denied, Runnable before, AgentToolSession tools, int maxCalls, CheckpointLedger checkpoints,
                       Function<Map<String, Object>, Map<String, Object>> stageInput) {
        this(store, catalog, taskId, runId, reserved, cancelled, denied, before, tools, maxCalls, checkpoints, stageInput, null);
    }

    RequestObservation(ExecutionStore store, WorkbenchCatalog catalog, String taskId, String runId, boolean reserved, BooleanSupplier cancelled, AtomicBoolean denied, Runnable before, AgentToolSession tools, int maxCalls, CheckpointLedger checkpoints,
                       Function<Map<String, Object>, Map<String, Object>> stageInput, SelectionSource selectedItems) {
        this(store, catalog, taskId, runId, reserved, cancelled, denied, before, tools, maxCalls, checkpoints, stageInput, selectedItems, null);
    }

    RequestObservation(ExecutionStore store, WorkbenchCatalog catalog, String taskId, String runId, boolean reserved, BooleanSupplier cancelled, AtomicBoolean denied, Runnable before, AgentToolSession tools, int maxCalls, CheckpointLedger checkpoints,
                       Function<Map<String, Object>, Map<String, Object>> stageInput, SelectionSource selectedItems,
                       Function<String, Map<String, Object>> completionChecker) {
        this.store = store; this.catalog = catalog; this.taskId = taskId; this.runId = runId; this.reserved = reserved;
        this.cancelled = cancelled; this.denied = denied; this.before = before; this.tools = tools; this.maxCalls = maxCalls;
        this.checkpoints = checkpoints;
        this.stageInput = stageInput;
        this.selectedItems = selectedItems;
        this.completionChecker = completionChecker;
    }

    @Override
    public synchronized AutoCloseable acquireApiRequest() {
        if (!"API".equals(str(store.get("agentRun", runId), "engine"))) throw new ApiException(409, "CLI 会话不使用 API 请求授予");
        if (!requestId.isBlank()) {
            end(obj("state", "UNKNOWN", "remoteOutcome", "UNKNOWN", "errorType", "MISSING_OBSERVATION", "reason", "前次请求缺少观测回执"));
            throw new ApiException(409, "前次请求结果未知，不能继续派发");
        }
        if (apiGrant != null) throw new ApiException(409, "原 API 容量作用域尚未关闭");
        before.run();
        // Worker 按取消回执收尾，容量或授权冲突才进入等待处理。
        if (cancelled.getAsBoolean()) throw new CancellationException("原 API 执行已停止");
        ModelRequestLeases.GrantScope acquired = store.modelRequestLeases().acquire(taskId, runId, cancelled);
        apiGrant = acquired;
        return () -> {
            synchronized (RequestObservation.this) {
                try {
                    if (!requestId.isBlank()) end(obj("state", "UNKNOWN", "remoteOutcome", "UNKNOWN", "errorType", "MISSING_OBSERVATION", "reason", "API 作用域结束但缺少原回执"));
                } finally {
                    acquired.close();
                    if (apiGrant == acquired) apiGrant = null;
                }
            }
        };
    }

    @Override public synchronized String activeModelRequestId() { return requestId; }
    @Override public synchronized String activeModelRequestLeaseId() {
        return requestId.isBlank() ? "" : str(store.get("modelRequest", requestId), "modelRequestLeaseId");
    }

    private boolean prepareDispatch() {
        preparedSummary = null;
        completionOutputDigest = "";
        if (!requestId.isBlank()) {
            end(obj("state", "UNKNOWN", "remoteOutcome", "UNKNOWN", "errorType", "MISSING_OBSERVATION", "reason", "前次请求缺少观测回执"));
            throw new ApiException(409, "前次请求结果未知，不能继续派发");
        }
        if (cancelled.getAsBoolean()) return false;
        before.run();
        if (cancelled.getAsBoolean()) return false;
        if (maxCalls > 0 && num(store.get("agentRun", runId), "calls", 0) >= maxCalls) { denied.set(true); return false; }
        if ("API".equals(str(store.get("agentRun", runId), "engine")) && apiGrant == null) {
            acquireApiRequest(); implicitApiScope = true;
        }
        return true;
    }

    /**
     * 同一轮仅在首个计费请求前复核原现场，后续调用可读取本轮工具写入。
     */
    void verifyFirstRequestInput(BooleanSupplier current) {
        firstRequestInputCurrent = current;
    }

    synchronized boolean stageInputRejected() {
        return stageInputRejected;
    }

    @Override
    public synchronized boolean begin(Map<String, Object> metadata) {
        if (hasRetrievalSelection() || metadata.containsKey("retrievalContext") || metadata.containsKey("toolRetrievalContext")) throw new ApiException(403, "检索资料只能由原选择派发");
        if (!prepareDispatch()) return false;
        try {
            // 容量等待结束后再读取工作区文件，避免在配置和账本锁内执行 Git 或磁盘读取。
            if (firstRequestInputCurrent != null) {
                if (stageInputRejected || !firstRequestInputCurrent.getAsBoolean()) {
                    stageInputRejected = true;
                    return false;
                }
                if (cancelled.getAsBoolean()) return false;
            }
            synchronized (catalog) {
                synchronized (store) {
                    Map<String, Object> safeInput = new LinkedHashMap<>(metadata);
                    addSourceBindings(safeInput, str(metadata, "inputPreview"), metadata.get("sourceToolBindings"), 0);
                    if (safeInput.containsKey("inputPreview")) {
                        String redacted = redactPreview(str(safeInput, "inputPreview"));
                        safeInput.put("inputPreview", redacted.substring(0, Math.min(6000, redacted.length())));
                        safeInput.put("inputTruncated", redacted.length() > 6000);
                    }
                    receiptId = "";
                    requestId = store.beginModelRequest(taskId, runId, reserved, safeInput, apiGrant);
                    if (requestId.isBlank()) denied.set(true);
                    else firstRequestInputCurrent = null;
                    return !requestId.isBlank();
                }
            }
        } finally { closeUnboundImplicitScope(); }
    }

    private void closeUnboundImplicitScope() {
        if (implicitApiScope && requestId.isBlank() && apiGrant != null) {
            apiGrant.close(); apiGrant = null; implicitApiScope = false;
        }
    }

    @Override public boolean hasRetrievalSelection() { return selectedItems != null; }
    @Override public boolean hasCompletionCheck() { return completionChecker != null; }

    @Override
    public synchronized Map<String, Object> beginSelectedApiRequest(Map<String, Object> metadata) {
        if (!hasRetrievalSelection() || metadata.containsKey("retrievalContext") || metadata.containsKey("toolRetrievalContext")) throw new ApiException(403, "该模型阶段没有检索资料授权");
        if (!prepareDispatch()) return obj("state", "DENIED");
        try {
            return selectedItems.withCurrent(items -> {
                var selected = SelectedRequestInput.prepare(metadata, items, catalog::redact);
                addSourceBindings(selected.metadata(), selected.wireInput(), metadata.get("sourceToolBindings"), 1);
                if (cancelled.getAsBoolean()) return obj("state", "DENIED");
                receiptId = "";
                requestId = store.beginSelectedModelRequest(taskId, runId, reserved, selected, apiGrant);
                if (requestId.isBlank()) { denied.set(true); return obj("state", "DENIED"); }
                return obj("state", "READY", "input", selected.wireInput(), "addedMessageBytes", selected.addedMessageBytes());
            });
        } catch (ApiException exception) {
            if (exception.status() < 500) return obj("state", "REJECTED", "reason", exception.status() == 413 ? "CONTEXT_LIMIT" : "SOURCE_UNAVAILABLE");
            throw exception;
        } finally { closeUnboundImplicitScope(); }
    }

    private void addSourceBindings(Map<String, Object> metadata, String wireInput, Object bindings, int shift) {
        metadata.remove("sourceToolBindings");
        if (bindings == null) return;
        if (!(bindings instanceof List<?>)) throw new ApiException(409, "SOURCE 消费引用格式无效");
        if (!objects(bindings).isEmpty()) {
            if (stageInput == null) throw new ApiException(403, "SOURCE 消费缺少原阶段授权");
            var currentSource = map(stageInput.apply(Map.of()), "source");
            var facts = SourceRetrievalDiagnostics.bind(store, catalog, taskId, runId, wireInput, bindings, shift, currentSource);
            if (!facts.isEmpty()) metadata.put("toolRetrievalContext", facts);
        }
    }

    @Override
    public synchronized void end(Map<String, Object> observation) {
        preparedSummary = null;
        completionOutputDigest = "";
        if (requestId.isBlank()) return;
        Map<String, Object> safe = new LinkedHashMap<>(observation);
        boolean compaction = "CONTEXT_COMPACTION".equals(str(store.get("modelRequest", requestId), "requestKind"));
        safe.remove("assistantMessageDigest"); safe.remove("toolCallSources");
        if (!compaction && "SUCCEEDED".equals(str(observation, "state")) && "API".equals(str(store.get("agentRun", runId), "engine"))) {
            try { safe.putAll(SourceRetrievalDiagnostics.producerFacts(str(observation, "outputPreview"), !editSteps.isEmpty())); }
            catch (ApiException unavailableSource) { /* 缺少完整响应的历史或测试回执不补造工具来源。 */ }
        }
        for (String field : List.of("providerRequestId", "responseId", "responseModel", "finishReason", "outputPreview", "reason", "errorType", "errorChain")) if (safe.containsKey(field)) {
            String redacted = field.equals("outputPreview") ? (compaction ? "" : redactPreview(str(safe, field))) : catalog.redact(str(safe, field));
            safe.put(field, redacted.substring(0, Math.min(6000, redacted.length())));
            if (field.equals("outputPreview")) safe.put("outputTruncated", !compaction && (Boolean.TRUE.equals(safe.get("outputTruncated")) || redacted.length() > 6000));
        }
        if (java.util.Set.of("CODEX", "CLAUDE").contains(str(store.get("agentRun", runId), "engine")) || safe.containsKey("nativeReceipt")) {
            Map<String, Object> terminal = new LinkedHashMap<>(NativeCliReceipt.metadata(safe.get("nativeReceipt")));
            terminal.replaceAll((field, value) -> value instanceof String text ? catalog.redact(text) : value);
            terminal = NativeCliReceipt.metadata(terminal);
            safe.put("nativeReceipt", terminal);
            if (java.util.Set.of("SUCCEEDED", "FAILED").contains(str(safe, "state")) && !str(safe, "state").equals(str(terminal, "executionState"))) {
                safe.put("state", "UNKNOWN"); safe.put("remoteOutcome", "UNKNOWN"); safe.put("outputPreview", "");
                safe.put("errorType", "CLI_RECEIPT_INVALID");
            }
        }
        store.finishModelRequest(requestId, safe);
        receiptId = "SUCCEEDED".equals(str(store.get("modelRequest", requestId), "state")) ? requestId : "";
        requestId = "";
        if (implicitApiScope && apiGrant != null) {
            apiGrant.close(); apiGrant = null; implicitApiScope = false;
        }
        if (completionChecker != null && !receiptId.isBlank() && !compaction
                && "API".equals(str(store.get("agentRun", runId), "engine"))) {
            try {
                JsonNode message = CONTEXT_JSON.readTree(str(observation, "outputPreview"));
                if (message != null && message.isObject() && "assistant".equals(message.path("role").asText())
                        && message.path("content").isTextual()
                        && (!message.has("tool_calls") || message.get("tool_calls").isArray() && message.get("tool_calls").isEmpty())) {
                    completionOutputDigest = completionDigest(message.get("content").textValue());
                }
            } catch (JsonProcessingException exception) { /* 未取得完整普通输出时不授权追加核查。 */ }
        }
    }

    /**
     * 核查只消费原成功普通响应的完整输出，既有调用与预算门禁继续约束后续请求。
     */
    @Override
    public synchronized Map<String, Object> completionCheck(String output) {
        if (completionChecker == null) return Map.of();
        if (cancelled.getAsBoolean()) throw new ApiException(409, "原模型执行已停止，不能追加输出核查");
        before.run();
        if (cancelled.getAsBoolean() || !requestId.isBlank() || receiptId.isBlank() || completionOutputDigest.isBlank()
                || output == null || !completionOutputDigest.equals(completionDigest(output))) {
            throw new ApiException(409, "输出核查缺少原成功模型响应或完整内容");
        }
        Map<String, Object> receipt = store.get("modelRequest", receiptId);
        if (!taskId.equals(str(receipt, "taskId")) || !runId.equals(str(receipt, "agentRunId"))
                || !"SUCCEEDED".equals(str(receipt, "state")) || !"MODEL_RESPONSE".equals(str(receipt, "requestKind"))) {
            throw new ApiException(409, "输出核查不属于原运行的成功普通模型响应");
        }
        completionOutputDigest = "";
        return completionChecker.apply(output);
    }

    /**
     * 摘要绑定原正文的 UTF-8 字节，不受检索元数据对象的类型与大小限制影响。
     */
    private static String completionDigest(String output) {
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(output)) {
            throw new ApiException(409, "输出核查正文包含非法 Unicode 字符");
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(output.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("无法计算输出核查正文摘要", exception);
        }
    }

    /**
     * API 预览在截断前逐层解码 JSON；无法安全解析的结构化片段不保存原文。
     */
    private String redactPreview(String preview) {
        if (java.util.Set.of("CODEX", "CLAUDE").contains(str(store.get("agentRun", runId), "engine"))) return catalog.redact(preview);
        try { return redactPreviewValue(TextNode.valueOf(preview), 0).textValue(); }
        catch (JsonProcessingException exception) { return "[REDACTED_PREVIEW]"; }
    }

    /**
     * 普通正文保留原有排版。结构化字段中的转义文本在解码后再核对脱敏值。
     */
    String redactCompletion(String output) {
        return redactCompletion(output, 0);
    }

    /**
     * 逐个处理带转义的字符串，保留重复键、数值与空白。仅嵌套编码的文本需要再次解码。
     */
    private String redactCompletion(String output, int depth) {
        if (output == null || !output.contains("\\") || !output.contains("\"")) return catalog.redact(output);
        if (depth >= 16) return "[REDACTED_PREVIEW]";
        StringBuilder result = new StringBuilder();
        int copiedUntil = 0;
        for (int start = output.indexOf('"'); start >= 0; ) {
            int end = start + 1;
            boolean hasEscapes = false;
            while (end < output.length() && output.charAt(end) != '"') {
                if (output.charAt(end) == '\\') {
                    hasEscapes = true;
                    end++;
                }
                end++;
            }
            if (end >= output.length()) break;
            if (hasEscapes) {
                String encoded = output.substring(start, end + 1);
                try {
                    String decoded = CONTEXT_JSON.readValue(encoded, String.class);
                    String safe = redactCompletion(decoded, depth + 1);
                    if (!safe.equals(decoded)) {
                        result.append(output, copiedUntil, start).append(CONTEXT_JSON.writeValueAsString(safe));
                        copiedUntil = end + 1;
                    }
                } catch (JsonProcessingException malformedString) {
                    // 普通正文也可能含有引号和反斜线，非 JSON 片段仅按原文脱敏。
                }
            }
            start = output.indexOf('"', end + 1);
        }
        if (copiedUntil > 0) output = result.append(output, copiedUntil, output.length()).toString();
        return catalog.redact(output);
    }

    Map<String, Object> redactDiscussion(Map<String, Object> fields) {
        var safe = new LinkedHashMap<String, Object>();
        fields.forEach((key, value) -> {
            if (value instanceof String text) {
                safe.put(key, redactCompletion(text));
                return;
            }
            // 标签和证据编号由引擎绑定，仅对模型返回的正文脱敏。
            safe.put(key, objects(value).stream().map(entry -> {
                var item = new LinkedHashMap<>(entry);
                for (String name : List.of("quote", "test", "reason")) {
                    if (item.get(name) instanceof String text) item.put(name, redactCompletion(text));
                }
                return item;
            }).toList());
        });
        return safe;
    }

    private JsonNode redactPreviewValue(JsonNode value, int depth) throws JsonProcessingException {
        if (depth >= 16) return TextNode.valueOf("[REDACTED_PREVIEW]");
        if (value.isTextual()) {
            String text = value.textValue();
            String stripped = text.stripLeading();
            if (stripped.startsWith("{") || stripped.startsWith("[") || stripped.startsWith("\"")) {
                JsonNode decoded = CONTEXT_JSON.readTree(text);
                if (decoded == null) return TextNode.valueOf("[REDACTED_PREVIEW]");
                return TextNode.valueOf(CONTEXT_JSON.writeValueAsString(redactPreviewValue(decoded, depth + 1)));
            }
            return TextNode.valueOf(catalog.redact(text));
        }
        if (value instanceof ObjectNode object) {
            ObjectNode result = CONTEXT_JSON.createObjectNode();
            var fields = object.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                String name = catalog.redact(field.getKey());
                if (result.has(name)) return TextNode.valueOf("[REDACTED_PREVIEW]");
                result.set(name, redactPreviewValue(field.getValue(), depth + 1));
            }
            return result;
        }
        if (value instanceof ArrayNode array) {
            ArrayNode result = CONTEXT_JSON.createArrayNode();
            for (JsonNode entry : array) result.add(redactPreviewValue(entry, depth + 1));
            return result;
        }
        return value;
    }

    @Override public AgentToolSession tools() { return tools; }

    void requireEditSteps(List<Map<String, Object>> steps) { editSteps = List.copyOf(steps); }
    @Override public List<Map<String, Object>> editSteps() { return editSteps; }
    @Override public String lastRequestId() { return receiptId; }
    @Override public synchronized String redactContextSummary(String summary) {
        PreparedSummary previous = preparedSummary;
        preparedSummary = null;
        synchronized (catalog) {
            if (previous != null) {
                if (!requestId.isBlank() || !previous.requestId().equals(receiptId)
                        || previous.credentialSetGeneration() != catalog.credentialSetGeneration()
                        || !previous.summary().equals(summary)) throw new ApiException(409, "原上下文摘要已经准备，不能替换核心规范内容");
                preparedSummary = previous;
                return previous.summary();
            }
            return prepareContextSummary(summary);
        }
    }
    private String prepareContextSummary(String summary) {
        if (summary == null || summary.length() > dev.agentworkbench.runtime.ContextCompaction.MAX_SUMMARY_CHARS) throw new ApiException(400, "上下文摘要超过持久化上限");
        requirePairedSurrogates(summary);
        try {
            JsonNode root = CONTEXT_JSON.readTree(summary);
            if (!(root instanceof ObjectNode)) throw new ApiException(400, "上下文摘要必须为 JSON 对象");
            // 先解码各字符串再脱敏，凭据中的引号、反斜线和 Unicode 转义不能绕过匹配。
            var pending = new ArrayDeque<JsonNode>(); pending.add(root);
            while (!pending.isEmpty()) {
                JsonNode node = pending.removeFirst();
                if (node instanceof ObjectNode object) {
                    var fields = object.fields();
                    while (fields.hasNext()) {
                        var field = fields.next();
                        requirePairedSurrogates(field.getKey());
                        if (field.getValue().isTextual()) {
                            requirePairedSurrogates(field.getValue().textValue());
                            String redacted = catalog.redact(field.getValue().textValue());
                            requirePairedSurrogates(redacted);
                            field.setValue(TextNode.valueOf(redacted));
                        }
                        else if (field.getValue().isContainerNode()) pending.add(field.getValue());
                    }
                } else if (node instanceof ArrayNode array) {
                    for (int index = 0; index < array.size(); index++) {
                        JsonNode value = array.get(index);
                        if (value.isTextual()) {
                            requirePairedSurrogates(value.textValue());
                            String redacted = catalog.redact(value.textValue());
                            requirePairedSurrogates(redacted);
                            array.set(index, TextNode.valueOf(redacted));
                        }
                        else if (value.isContainerNode()) pending.add(value);
                    }
                }
            }
            String redacted = CONTEXT_JSON.writeValueAsString(root);
            if (redacted.length() > dev.agentworkbench.runtime.ContextCompaction.MAX_SUMMARY_CHARS) throw new ApiException(400, "脱敏后的上下文摘要超过持久化上限");
            if (requestId.isBlank() && !receiptId.isBlank()) {
                Map<String, Object> receipt = store.get("modelRequest", receiptId);
                if ("CONTEXT_COMPACTION".equals(str(receipt, "requestKind")) && "SUCCEEDED".equals(str(receipt, "state"))
                        && "PREPARED".equals(str(map(receipt, "contextCompaction"), "status"))) {
                    preparedSummary = new PreparedSummary(receiptId, redacted, catalog.credentialSetGeneration());
                }
            }
            return redacted;
        } catch (JsonProcessingException exception) { throw new ApiException(400, "上下文摘要不是有效 JSON"); }
    }
    /**
     * 不猜测替换无法经 RPC 和 SQLite 精确保真的孤立 UTF-16 代理项。
     */
    private static void requirePairedSurrogates(String text) {
        for (int index = 0; index < text.length(); index++) {
            char value = text.charAt(index);
            if (Character.isHighSurrogate(value)) {
                if (index + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(index + 1))) throw new ApiException(400, "上下文摘要包含未配对 Unicode 代理项");
                index++;
            } else if (Character.isLowSurrogate(value)) throw new ApiException(400, "上下文摘要包含未配对 Unicode 代理项");
        }
    }
    @Override public synchronized void contextCompactionFinished(String completedRequestId, String state, Map<String, Object> details) {
        try {
            synchronized (catalog) {
                Map<String, Object> safe = new LinkedHashMap<>(details);
                if ("APPLIED".equals(state)) {
                    if (cancelled.getAsBoolean()) throw new ApiException(409, "原调用已停止，保留原上下文");
                    PreparedSummary prepared = preparedSummary;
                    if (prepared == null || !requestId.isBlank() || !prepared.requestId().equals(completedRequestId)
                            || !prepared.requestId().equals(receiptId)) throw new ApiException(409, "上下文摘要缺少原核心准备回执");
                    if (prepared.credentialSetGeneration() != catalog.credentialSetGeneration()) throw new ApiException(409, "摘要准备后脱敏凭据已变化，保留原上下文");
                    if (!prepared.summary().equals(safe.get("summary"))) throw new ApiException(400, "上下文摘要与核心准备内容不一致");
                    Map<String, Object> receipt = store.get("modelRequest", completedRequestId);
                    if (!taskId.equals(str(receipt, "taskId")) || !runId.equals(str(receipt, "agentRunId"))
                            || !"CONTEXT_COMPACTION".equals(str(receipt, "requestKind")) || !"SUCCEEDED".equals(str(receipt, "state"))
                            || !"PREPARED".equals(str(map(receipt, "contextCompaction"), "status"))) throw new ApiException(409, "上下文摘要不属于原待应用任务运行");
                    try {
                        dev.agentworkbench.runtime.ContextCompaction.verifyPreparedSummary(CONTEXT_JSON, prepared.summary(),
                            java.util.Set.copyOf(strings(map(receipt, "contextCompaction").get("sourceRequestIds"))), str(safe, "summaryDigest"));
                    } catch (Exception exception) { throw new ApiException(400, "上下文摘要结构、来源或摘要校验失败"); }
                    safe.put("summary", prepared.summary());
                } else {
                    safe.remove("summary"); safe.remove("summaryDigest"); safe.remove("retainedTurns");
                }
                if (safe.get("reason") instanceof String reason) safe.put("reason", catalog.redact(reason));
                store.finishContextCompaction(completedRequestId, state, safe);
            }
        } finally { preparedSummary = null; }
    }
    @Override public Map<String, Object> stageInput(Map<String, Object> lease) {
        if (stageInput == null) return obj();
        if (!taskId.equals(str(lease, "taskId")) || !runId.equals(str(lease, "agentRunId"))) throw new ApiException(403, "阶段输入缺少原任务与运行来源");
        return stageInput.apply(lease);
    }
    @Override public Map<String, Object> checkpointContext() { return checkpoints == null ? obj() : checkpoints.context(taskId, runId); }
    @Override public void checkpoint(Map<String, Object> descriptor) {
        if (checkpoints == null || receiptId.isBlank()) throw new ApiException(403, "文件检查点缺少原成功请求来源。");
        checkpoints.observe(taskId, runId, receiptId, descriptor);
    }
}
