package dev.agentworkbench;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.SourceToolMessage;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.agentworkbench.Json.*;

/**
 * SOURCE 查询只保存来源、定位与摘要；核心消息只在原调用内存中交付一次。
 */
final class SourceRetrievalDiagnostics {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private final ExecutionStore store;
    private final WorkbenchCatalog catalog;

    SourceRetrievalDiagnostics(ExecutionStore store, WorkbenchCatalog catalog) { this.store = store; this.catalog = catalog; }

    Map<String, Object> begin(SourceAuthorityResolver.Envelope authority, SourceSnapshotRegistry.Snapshot snapshot,
                               SourceSnapshotRegistry.AnalysisView view, Map<String, Object> query, Map<String, Object> arguments, String producerId, String toolCallId, Runnable authorize) {
        synchronized (catalog) { synchronized (store) {
            authorize.run();
            Map<String, Object> producer = store.get("modelRequest", producerId), references = map(authority.fields(), "references");
            if (!authority.taskId().equals(producer.get("taskId")) || !references.get("agentRunId").equals(producer.get("agentRunId"))
                    || !"SUCCEEDED".equals(producer.get("state")) || !"MODEL_RESPONSE".equals(producer.get("requestKind"))
                    || !str(producer, "assistantMessageDigest").matches("[0-9a-f]{64}")) throw denied();
            String queryDigest = canonicalDigest(arguments);
            boolean verifiedCall = bindings(producer.get("toolCallSources")).stream().anyMatch(call -> toolCallId.equals(call.get("toolCallId"))
                && "source_symbols".equals(call.get("toolName")) && queryDigest.equals(call.get("argumentsDigest")));
            if (!verifiedCall) throw denied();
            Map<String, Object> record = obj("id", id(), "schemaVersion", 1, "kind", "SOURCE_QUERY", "projectId", producer.get("projectId"),
                "taskId", producer.get("taskId"), "agentRunId", producer.get("agentRunId"), "modelRequestId", producerId, "toolCallId", toolCallId,
                "operationId", authority.operationId(), "workerLeaseId", references.get("workerLeaseId"), "authorityDigest", authority.digest(),
                "query", redact(query), "queryDigest", canonicalDigest(query), "queryRedacted", !query.equals(redact(query)),
                "producerMessageDigest", producer.get("assistantMessageDigest"), "status", "PREPARED", "queryStatus", "NOT_EVALUATED", "toolState", "PENDING",
                "createdAt", now(), "presentation", "NO_MESSAGE", "candidates", List.of());
            Map<String, Object> readAuthorization = new LinkedHashMap<>();
            for (String field : List.of("repositoryBindingId", "bindingVersion", "executionNodeId", "nodeVersion")) readAuthorization.put(field, references.get(field));
            readAuthorization.put("scope", redact(map(authority.fields(), "scope")));
            readAuthorization.put("scopeDigest", authority.scopeDigest());
            record.put("readAuthorization", readAuthorization);
            record.put("capabilities", obj("items", List.of("SYMBOL", "DEFINITION", "REFERENCE", "SEMANTIC").stream().map(name -> {
                boolean available = snapshot != null && !"SEMANTIC".equals(name);
                return obj("name", name, "state", available ? "AVAILABLE" : "UNAVAILABLE", "reason", available ? "CONFIGURED" : "NOT_CONFIGURED");
            }).toList()));
            if (snapshot != null) { record.put("snapshotId", snapshot.id()); record.put("manifestDigest", snapshot.digest()); }
            if (view != null) record.put("analysisViewId", view.id());
            if (store.retrievalDiagnosticCalls(str(producer, "agentRunId")).size() >= 1000) throw new ApiException(429, "SOURCE 诊断数量达到运行上限");
            store.beginSourceRetrievalDiagnostic(record);
            return record;
        } }
    }

    Map<String, Object> finish(Map<String, Object> initial, Map<String, Object> observation, SourceAuthorityResolver.Envelope authority) {
        synchronized (catalog) { synchronized (store) {
            try {
                Map<String, Object> record = new LinkedHashMap<>(initial), analysis = map(observation, "analysis"), supervisor = map(observation, "supervisor");
                String state = str(observation, "state");
                record.putAll(obj("status", Set.of("UNKNOWN", "CANCELLED").contains(state) ? "UNKNOWN" : "REJECTED".equals(state) ? "FAILED" : "COMPLETED", "toolState", state,
                    "queryStatus", str(analysis, "status").isBlank() ? "NOT_EVALUATED" : analysis.get("status"), "endedAt", now(),
                    "elapsedMs", Math.max(0, Duration.between(Instant.parse(str(record, "createdAt")), Instant.now()).toMillis())));
                for (String field : List.of("requestId", "generationId")) if (analysis.get(field) instanceof String value) record.put(field.equals("requestId") ? "analysisRequestId" : field, value);
                boolean[] redacted = {false};
                for (String field : List.of("captureCoverage", "analyzerCoverage", "coverage")) if (analysis.containsKey(field)) {
                    Object original = analysis.get(field), safe = redact(original); record.put(field, safe); redacted[0] |= !original.equals(safe);
                }
                if (!supervisor.isEmpty()) record.put("supervisor", redact(supervisor));
                if (!analysis.isEmpty()) {
                    record.put("semanticLevel", analysis.getOrDefault("semanticLevel", "NONE")); record.put("emptyMeaning", analysis.getOrDefault("emptyMeaning", "NOT_EVALUATED"));
                    record.put("reasons", redact(analysis.getOrDefault("reasons", List.of()))); record.put("resultCount", analysis.getOrDefault("resultCount", 0));
                    record.put("candidates", candidates(str(record, "id"), analysis, authority, redacted));
                    if (analysis.containsKey("engine")) record.put("engine", redact(analysis.get("engine")));
                } else {
                    record.putAll(obj("semanticLevel", "NONE", "emptyMeaning", "NOT_EVALUATED", "resultCount", 0));
                    String reason = str(observation, observation.containsKey("reason") ? "reason" : "error");
                    if (reason.matches("[A-Z][A-Z0-9_]{0,127}")) record.put("reasons", List.of(reason));
                }
                record.put("metadataRedacted", redacted[0]);
                record.put("resultDigest", canonicalDigest(observation));
                if (Set.of("UNKNOWN", "CANCELLED", "WAITING_INPUT").contains(state)) {
                    store.finishSourceRetrievalDiagnostic(record);
                    return obj("state", state, "error", "SOURCE_ANALYSIS_NOT_DELIVERED");
                }
                String content = SourceToolMessage.content(JSON, observation);
                Map<String, Object> parsed = JSON.readValue(content, new com.fasterxml.jackson.core.type.TypeReference<>() { });
                String presentation = Boolean.TRUE.equals(parsed.get("analysisOmitted")) ? "RESULT_OMITTED" : analysis.isEmpty() ? "STATUS_ONLY" : "FULL_RESULT";
                if (!observation.equals(redact(observation)) || !content.equals(catalog.redact(content))) {
                    content = JSON.writeValueAsString(obj("state", "REJECTED", "error", "SOURCE_RESULT_CONTAINS_REGISTERED_CREDENTIAL", "analysisOmitted", true));
                    presentation = "RESULT_OMITTED";
                }
                record.putAll(obj("presentation", presentation, "messageDigest", digest(content), "messageBytes", content.getBytes(StandardCharsets.UTF_8).length,
                    "messageChars", content.length()));
                store.finishSourceRetrievalDiagnostic(record);
                return obj("state", state, SourceToolMessage.DELIVERY, obj("schemaVersion", 1, "diagnosticId", record.get("id"), "producerModelRequestId", record.get("modelRequestId"),
                    "toolCallId", record.get("toolCallId"), "presentation", presentation, "content", content, "messageDigest", record.get("messageDigest")));
            } catch (JsonProcessingException failure) { throw new ApiException(503, "SOURCE 工具消息无法完整编码"); }
            catch (ApiException failure) { throw failure; }
            catch (Exception failure) { throw new ApiException(503, "SOURCE 诊断保存失败"); }
        } }
    }

    private List<Map<String, Object>> candidates(String diagnosticId, Map<String, Object> analysis, SourceAuthorityResolver.Envelope authority, boolean[] redacted) {
        List<Map<String, Object>> results = new ArrayList<>();
        for (Map<String, Object> group : objects(analysis.get("groups"))) {
            Map<String, Object> definition = map(group, "definition");
            addCandidate(results, diagnosticId, group, map(definition, "location"), "DEFINITION", authority, redacted);
            for (Map<String, Object> reference : objects(group.get("references"))) addCandidate(results, diagnosticId, group, map(reference, "location"), str(reference, "role"), authority, redacted);
        }
        return List.copyOf(results);
    }

    private void addCandidate(List<Map<String, Object>> results, String diagnosticId, Map<String, Object> group, Map<String, Object> location,
                              String role, SourceAuthorityResolver.Envelope authority, boolean[] redacted) {
        if (location.isEmpty()) return;
        if (results.size() >= 1000) throw new ApiException(409, "SOURCE 诊断候选数量超限");
        if ("PROJECT".equals(str(location, "namespace")) && !authority.permitsRead(str(location, "path"))) throw denied();
        Map<String, Object> candidate = new LinkedHashMap<>();
        for (String field : List.of("sourceId", "namespace", "path", "version", "sha256", "range", "start", "length", "kind")) if (location.containsKey(field)) {
            Object original = location.get(field), safe = redact(original); redacted[0] |= !original.equals(safe);
            if ("path".equals(field) && !original.equals(safe)) continue;
            candidate.put(field, safe);
        }
        candidate.putAll(obj("ordinal", results.size() + 1, "groupId", redact(group.get("groupId")), "symbolId", redact(group.get("symbolId")), "role", redact(role)));
        candidate.put("candidateId", canonicalDigest(obj("diagnosticId", diagnosticId, "location", location, "ordinal", results.size() + 1)));
        results.add(candidate);
    }

    private Object redact(Object value) { return redact(catalog, value); }

    private static Object redact(WorkbenchCatalog catalog, Object value) {
        if (value instanceof String text) return catalog.redact(text);
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (var field : map.entrySet()) {
                String key = catalog.redact(String.valueOf(field.getKey()));
                if (result.containsKey(key)) return "[REDACTED_METADATA]";
                result.put(key, redact(catalog, field.getValue()));
            }
            return result;
        }
        if (value instanceof List<?> list) return list.stream().map(entry -> redact(catalog, entry)).toList();
        return value;
    }

    /**
     * 核心从完整成功响应派生来源摘要；预览截断与脱敏不参与调用组身份。
     */
    static Map<String, Object> producerFacts(String raw) {
        return producerFacts(raw, false);
    }

    static Map<String, Object> producerFacts(String raw, boolean orderedEdit) {
        try {
            if (raw.isBlank() || raw.length() > 4_000_000) throw denied();
            JsonNode message = JSON.readTree(raw);
            if (message == null || !message.isObject() || !"assistant".equals(message.path("role").asText())) throw denied();
            List<Map<String, Object>> calls = new ArrayList<>();
            if (message.has("tool_calls")) {
                if (!message.get("tool_calls").isArray() || message.get("tool_calls").size() > 16) throw denied();
                for (JsonNode call : message.get("tool_calls")) {
                    String arguments = call.path("function").path("arguments").asText();
                    String argumentDigest;
                    JsonNode input = null;
                    try {
                        input = JSON.readTree(arguments);
                        argumentDigest = canonicalDigest(input);
                    }
                    catch (Exception invalidArguments) { argumentDigest = digest(arguments); }
                    var source = obj("toolCallId", call.path("id").asText(), "toolName", call.path("function").path("name").asText(), "argumentsDigest", argumentDigest);
                    if (orderedEdit) {
                        source.put("rawArgumentsSha256", digest(arguments));
                        if ("write_file".equals(source.get("toolName")) && input != null && input.path("content").isTextual()) {
                            source.put("contentSha256", digest(input.get("content").textValue()));
                        }
                    }
                    calls.add(source);
                }
            }
            return obj("assistantMessageDigest", canonicalDigest(message), "toolCallSources", calls);
        } catch (JsonProcessingException failure) { throw denied(); }
    }

    /**
     * sidecar 只定位原消息对象；消费记录以最终正文、原成功响应和核心消息摘要共同核验。
     */
    static List<Map<String, Object>> bind(ExecutionStore store, WorkbenchCatalog catalog, String taskId, String runId,
                                        String input, Object rawBindings, int messageShift, Map<String, Object> currentSource) {
        List<Map<String, Object>> bindings = bindings(rawBindings);
        if (bindings.isEmpty()) return List.of();
        if (bindings.size() > 1000 || messageShift < 0 || messageShift > 1 || !str(currentSource, "authorityDigest").matches("[0-9a-f]{64}")) throw denied();
        try {
            JsonNode body = JSON.readTree(input), messages = body.path("messages");
            if (!messages.isArray()) throw denied();
            Map<String, Map<String, Object>> records = new HashMap<>();
            for (Map<String, Object> row : store.retrievalDiagnosticCalls(runId)) records.put(str(row, "id"), row);
            List<Map<String, Object>> result = new ArrayList<>(); Set<Integer> seen = new HashSet<>();
            for (Map<String, Object> binding : bindings) {
                if (!binding.keySet().equals(Set.of("diagnosticId", "producerModelRequestId", "toolCallId", "messageIndex"))
                        || !(binding.get("messageIndex") instanceof Number position) || !Double.isFinite(position.doubleValue())
                        || position.doubleValue() < 0 || position.doubleValue() > Integer.MAX_VALUE - messageShift || position.doubleValue() != position.intValue()) throw denied();
                int index = position.intValue() + messageShift;
                if (index < 1 || index >= messages.size() || !seen.add(index)) throw denied();
                Map<String, Object> row = records.get(str(binding, "diagnosticId"));
                if (row == null || !Set.of("COMPLETED", "FAILED").contains(str(row, "status")) || !taskId.equals(row.get("taskId")) || !runId.equals(row.get("agentRunId"))
                        || !currentSource.get("authorityDigest").equals(row.get("authorityDigest"))
                        || "NO_MESSAGE".equals(row.get("presentation")) || !str(row, "producerMessageDigest").matches("[0-9a-f]{64}")
                        || !str(row, "modelRequestId").equals(str(binding, "producerModelRequestId")) || !str(row, "toolCallId").equals(str(binding, "toolCallId"))) throw denied();
                JsonNode tool = messages.get(index); String content = tool.path("content").asText();
                if (!tool.path("content").isTextual() || !"tool".equals(tool.path("role").asText()) || !str(row, "toolCallId").equals(tool.path("tool_call_id").asText())
                        || !digest(content).equals(row.get("messageDigest")) || !content.equals(catalog.redact(content))) throw denied();
                Object parsedContent = JSON.readValue(content, Object.class);
                if (parsedContent == null || !parsedContent.equals(redact(catalog, parsedContent))) throw denied();
                int assistantIndex = index - 1;
                while (assistantIndex > 0 && "tool".equals(messages.get(assistantIndex).path("role").asText())) assistantIndex--;
                JsonNode assistant = messages.get(assistantIndex);
                if (!"assistant".equals(assistant.path("role").asText()) || !canonicalDigest(assistant).equals(row.get("producerMessageDigest"))) throw denied();
                long calls = 0;
                for (JsonNode call : assistant.path("tool_calls")) if (str(row, "toolCallId").equals(call.path("id").asText())
                        && "source_symbols".equals(call.path("function").path("name").asText())) calls++;
                if (calls != 1) throw denied();
                Map<String, Object> producer = store.get("modelRequest", str(row, "modelRequestId"));
                if (!taskId.equals(producer.get("taskId")) || !runId.equals(producer.get("agentRunId")) || !"SUCCEEDED".equals(producer.get("state"))
                        || !"MODEL_RESPONSE".equals(producer.get("requestKind")) || !row.get("producerMessageDigest").equals(producer.get("assistantMessageDigest"))) throw denied();
                result.add(obj("diagnosticId", row.get("id"), "producerModelRequestId", row.get("modelRequestId"), "toolCallId", row.get("toolCallId"),
                    "messageIndex", index, "messageDigest", row.get("messageDigest"), "omitted", "RESULT_OMITTED".equals(row.get("presentation"))));
            }
            return List.copyOf(result);
        } catch (JsonProcessingException failure) { throw denied(); }
    }

    static String canonicalDigest(Object value) {
        try { return digest(SourceSnapshotMetadata.canonicalJson(JSON.writeValueAsString(value))); }
        catch (JsonProcessingException failure) { throw denied(); }
    }

    private static List<Map<String, Object>> bindings(Object raw) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) throw denied();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object entry : list) {
            if (!(entry instanceof Map<?, ?> source)) throw denied();
            Map<String, Object> item = new LinkedHashMap<>();
            for (var field : source.entrySet()) {
                if (!(field.getKey() instanceof String key)) throw denied();
                item.put(key, field.getValue());
            }
            result.add(item);
        }
        return result;
    }

    private static String digest(String text) {
        try { StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text)); }
        catch (CharacterCodingException malformed) { throw denied(); }
        return RetrievalLedger.digest(text);
    }
    private static ApiException denied() { return new ApiException(409, "SOURCE 工具消息缺少同运行的原始消费来源"); }
}
