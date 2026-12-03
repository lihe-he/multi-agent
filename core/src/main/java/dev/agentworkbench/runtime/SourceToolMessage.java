package dev.agentworkbench.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SOURCE 工具的完整消息由核心一次构造；私有封套不会成为模型可见的工具正文。
 */
public final class SourceToolMessage {
    public static final String DELIVERY = "_workbenchSourceDelivery";
    public static final int MAX_CHARS = 512_000;

    private SourceToolMessage() { }

    public static String content(ObjectMapper json, Map<String, Object> observation) throws Exception {
        String serialized = json.writeValueAsString(observation);
        if (serialized.length() <= MAX_CHARS) return serialized;
        Map<String, Object> reference = new LinkedHashMap<>();
        Object supervisor = observation.get("supervisor");
        if (supervisor instanceof Map<?, ?> details && details.get("receipt") instanceof Map<?, ?> receipt) {
            for (String field : List.of("analysisRequestId", "supervisorRunId", "processSessionId", "snapshotId", "generationId", "inputSha256")) {
                if (receipt.get(field) instanceof String value && !value.isBlank() && value.length() <= 128) reference.put(field, value);
            }
        }
        Map<String, Object> omitted = new LinkedHashMap<>();
        omitted.put("state", "REJECTED"); omitted.put("error", "SOURCE_RESULT_LIMIT_REACHED"); omitted.put("analysisOmitted", true); omitted.put("supervisorReference", reference);
        return json.writeValueAsString(omitted);
    }
}
