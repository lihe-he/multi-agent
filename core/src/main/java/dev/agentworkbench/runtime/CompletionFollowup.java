package dev.agentworkbench.runtime;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import static dev.agentworkbench.Json.obj;

/**
 * 核心和 Worker 核对同一份只读补答决定。响应结构只取平台指定的字段，不接受模型提供的 Schema。
 */
public record CompletionFollowup(String prompt, Map<String, Object> responseFormat) {
    // 本机解码器会展开字符串重复规则，限制整次补答的展开量。
    public static final int MAX_TEXT_REPETITIONS = 2000;
    public static final List<String> VERDICTS = List.of("ACCEPT", "REJECT", "VERIFY");
    private static final Pattern VERDICT_LABEL = Pattern.compile("P[1-3]C[1-3]");
    private static final Pattern TEXT = Pattern.compile("T[1-9][0-9]{0,5}");
    private static final Set<String> OPINIONS = Set.of("P1", "P2", "P3");
    private static final Set<String> SYNTHESIS = Set.of("C1", "C2", "C3", "recommendation", "counterexample", "unknowns");
    private static final Map<String, Object> STRING = Map.of("type", "string", "minLength", 1);

    public static CompletionFollowup parse(Map<String, Object> decision) {
        if (!(decision.get("followupPrompt") instanceof String prompt) || prompt.isBlank()) return null;
        if (decision.size() == 1) return new CompletionFollowup(prompt, Map.of());
        // 最多 128 个超长文本和汇总的 6 个字段。
        // 逐项取舍再允许每份提案对应三位质疑者各一项。
        if (!(decision.get("correctionFields") instanceof List<?> fields)
                || fields.isEmpty() || fields.size() > 143) return null;
        Map<?, ?> limits = Map.of();
        if (decision.size() != 2) {
            if (decision.size() != 3 || !(decision.get("correctionTextLimits") instanceof Map<?, ?> requested)
                    || requested.isEmpty() || requested.size() > fields.size()) return null;
            limits = requested;
        }
        Map<String, Object> properties = new LinkedHashMap<>();
        boolean critique = false;
        boolean synthesis = false;
        int texts = 0;
        int bounded = 0;
        int remaining = MAX_TEXT_REPETITIONS;
        for (Object field : fields) {
            if (!(field instanceof String name) || properties.containsKey(name)) return null;
            if (OPINIONS.contains(name)) {
                critique = true;
                properties.put(name, schema(obj("quote", STRING, "test", STRING, "source", STRING)));
            } else if (SYNTHESIS.contains(name)) {
                synthesis = true;
                properties.put(name, STRING);
            } else if (VERDICT_LABEL.matcher(name).matches()) {
                synthesis = true;
                properties.put(name, obj("type", "string", "enum", VERDICTS));
            } else if (TEXT.matcher(name).matches()) {
                texts++;
                if (limits.containsKey(name)) {
                    if (!(limits.get(name) instanceof Integer maximum) || maximum < 1 || maximum > remaining) return null;
                    properties.put(name, obj("type", "string", "minLength", 1, "maxLength", maximum));
                    remaining -= maximum;
                    bounded++;
                } else {
                    properties.put(name, STRING);
                }
            } else {
                return null;
            }
        }
        if (texts > 128 || bounded != limits.size() || (critique && synthesis)) return null;
        var definition = schema(obj("corrections", schema(properties)));
        return new CompletionFollowup(prompt, obj("type", "json_schema", "json_schema",
            obj("name", "roundtable_corrections", "strict", true, "schema", definition)));
    }

    private static Map<String, Object> schema(Map<String, Object> fields) {
        return obj("type", "object", "properties", fields, "required", List.copyOf(fields.keySet()), "additionalProperties", false);
    }
}
