package dev.agentworkbench;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.strings;

/**
 * 圆桌正文与逐项回应分开交接。标签和短引只绑定本轮可见原件，观点的可信度仍需独立核验。
 */
record RoundtableAnswer(String answer, Map<String, Object> fields, List<String> gaps, boolean hasBody) {
    static final int VISIBLE_LIMIT = 12_000;
    static final int MAX_OUTPUT = 512_000;
    private static final int MAX_QUOTE = 300;
    private static final int MAX_DETAIL = 4_000;
    private static final Pattern LINE_BREAK = Pattern.compile("\\R");
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(64).build())
        .build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    static RoundtableAnswer parse(String phase, String raw, Map<String, String> visibleOutputs,
            Map<String, String> evidenceIds, List<Map<String, Object>> sources) {
        return parse(phase, raw, visibleOutputs, evidenceIds, sources, null);
    }

    static RoundtableAnswer parse(String phase, String raw, Map<String, String> visibleOutputs,
            Map<String, String> evidenceIds, List<Map<String, Object>> sources, RoundtableVerdicts verdicts) {
        String output = raw == null ? "" : raw;
        boolean critique = "CRITIQUE".equals(phase);
        if (!critique && !"SYNTHESIS".equals(phase)) return new RoundtableAnswer(output, Map.of(), List.of(), true);
        if (output.length() > MAX_OUTPUT) {
            return malformed(output, "圆桌答复请控制在 " + MAX_OUTPUT + " 字符以内");
        }
        Map<String, Object> envelope = readObject(output);
        if (envelope == null) {
            return malformed(output, "请仅返回一个合法的 JSON 对象，键名不得重复，结尾请勿附加说明");
        }
        if (!phase.equals(envelope.get("roundtable"))) {
            return malformed(output, "请将顶层 roundtable 设为 " + phase + "，原答复放入 answer");
        }

        List<String> gaps = new ArrayList<>();
        String answer = body(envelope.get("answer"));
        if (answer == null) gaps.add("answer 请填写用户所需的非空正文或 JSON 对象");
        Map<String, Object> fields = new LinkedHashMap<>();
        String collection = critique ? "assessments" : "decisions";
        String key = critique ? "proposal" : "critique";
        List<String> labels = critique ? List.of("P1", "P2", "P3") : List.of("C1", "C2", "C3");
        Map<String, Map<String, Object>> indexed = index(envelope, collection, key, labels, gaps);
        List<Map<String, Object>> accepted = new ArrayList<>();
        for (String label : labels) {
            Map<String, Object> entry = indexed.get(label);
            if (entry == null) continue;
            String visible = visibleOutputs.get(label);
            String id = evidenceIds.get(label);
            if (visible == null || !valid(visible) || id == null || id.isBlank()) {
                gaps.add(label + " 缺少本轮可核验的原件");
                continue;
            }
            if (critique) {
                assessment(entry, label, visible, sources, id, accepted, gaps);
            } else {
                String reason = detail(entry.get("reason"), label + " 的 reason", gaps);
                if (reason != null) accepted.add(obj("critique", label, "reason", reason, "evidenceId", id));
            }
        }
        fields.put(collection, accepted);
        if (!critique) {
            if (verdicts != null) fields.put("verdicts", verdicts.read(envelope.get("verdicts"), gaps));
            for (String field : List.of("recommendation", "counterexample", "unknowns")) {
                String value = detail(envelope.get(field), field, gaps);
                if (value != null) fields.put(field, value);
            }
        }
        return new RoundtableAnswer(answer == null ? output : answer, fields, gaps, answer != null);
    }

    static Map<String, Object> readObject(String output) {
        if (output == null || output.length() > MAX_OUTPUT) return null;
        try {
            return JSON.readValue(output, new TypeReference<Map<String, Object>>() { });
        } catch (JsonProcessingException exception) {
            return null;
        }
    }

    static RoundtableAnswer malformed(String raw, String problem) {
        return new RoundtableAnswer(raw, Map.of(), List.of(problem), false);
    }

    /**
     * 正文按 Unicode 码点计长。结构化答复只计各文本值，短引、协议字段和 JSON 标点不占正文额度。
     */
    int longestParagraph() {
        return longestText(structuredBody());
    }

    Object structuredBody() {
        String start = answer.stripLeading();
        if (answer.length() <= MAX_OUTPUT && (start.startsWith("{") || start.startsWith("["))) {
            try {
                return JSON.readValue(answer, Object.class);
            } catch (JsonProcessingException ignored) {
                // 提案可以是以括号开头的普通文本。
            }
        }
        return answer;
    }

    static int longestText(Object value) {
        if (value instanceof String text) {
            return LINE_BREAK.splitAsStream(text).mapToInt(line -> line.codePointCount(0, line.length())).max().orElse(0);
        }
        if (value instanceof Map<?, ?> fields) value = fields.values();
        int longest = 0;
        if (value instanceof Iterable<?> values) {
            for (Object item : values) longest = Math.max(longest, longestText(item));
        }
        return longest;
    }

    static String body(Object value) {
        if (value instanceof String text && valid(text)) return text;
        return value instanceof Map<?, ?> ? encode(value) : null;
    }

    static String encode(Object value) {
        try {
            String encoded = JSON.writeValueAsString(value);
            if (valid(encoded)) return encoded;
        } catch (JsonProcessingException exception) {
            // 无法还原对象时保留原答复。
        }
        return null;
    }

    /**
     * 同一标签出现多次时无法唯一归属，保留其余可归属的意见。
     */
    private static Map<String, Map<String, Object>> index(Map<String, Object> envelope, String collection,
            String key, List<String> labels, List<String> gaps) {
        if (!(envelope.get(collection) instanceof List<?> entries)) {
            gaps.add(collection + " 须为数组，按 " + key + " 各回应一次 " + String.join("、", labels));
            return Map.of();
        }
        Map<String, Map<String, Object>> indexed = new HashMap<>();
        Set<String> duplicates = new HashSet<>();
        boolean invalid = false;
        for (Object value : entries) {
            Map<String, Object> entry = map(value);
            if (!(entry.get(key) instanceof String label) || !labels.contains(label)) {
                invalid = true;
            } else if (indexed.putIfAbsent(label, entry) != null) {
                duplicates.add(label);
            }
        }
        if (invalid) gaps.add("每项应是 JSON 对象，" + key + " 仅可填写 " + String.join("、", labels));
        for (String label : labels) {
            if (duplicates.contains(label)) {
                gaps.add(label + " 重复，请合并为一项");
                indexed.remove(label);
            } else if (!indexed.containsKey(label)) {
                gaps.add("请补充 " + label + " 的回应");
            }
        }
        return indexed;
    }

    private static void assessment(Map<String, Object> entry, String label, String visible, List<Map<String, Object>> sources,
            String id, List<Map<String, Object>> accepted, List<String> gaps) {
        String test = detail(entry.get("test"), label + " 的 test", gaps);
        String quote = entry.get("quote") instanceof String text ? text : "";
        String source = entry.get("source") instanceof String text ? text : "";
        boolean quoted = validQuote(visible, quote);
        boolean known = "UNKNOWN".equals(source) || !sourceFor(sources, label, source).isEmpty();
        if (!quoted) {
            gaps.add(label + " 的 quote 请逐字摘录该提案可见原文中的连续片段，限 " + MAX_QUOTE + " 字符");
        }
        if (!known) {
            gaps.add(label + " 的 source 须对应该提案收到的基线或完整读过的文件，缺证请填 UNKNOWN");
        }
        if (test != null && quoted && known) {
            accepted.add(obj("proposal", label, "quote", quote, "test", test, "source", source, "evidenceId", id));
        }
    }

    static boolean validQuote(String visible, String quote) {
        return quote.length() <= MAX_QUOTE && valid(quote)
            && visible.indexOf(quote, 0, Math.min(visible.length(), VISIBLE_LIMIT)) >= 0;
    }

    static Map<String, Object> sourceFor(List<Map<String, Object>> sources, String proposal, String label) {
        for (var source : sources) {
            if (label.equals(source.get("label")) && strings(source.get("proposals")).contains(proposal)) return source;
        }
        return Map.of();
    }

    static boolean validDetail(String text) {
        return text.length() <= MAX_DETAIL && valid(text);
    }

    private static String detail(Object value, String field, List<String> gaps) {
        if (value instanceof String text && validDetail(text)) return text;
        gaps.add(field + " 请填写非空文本，限 " + MAX_DETAIL + " 字符");
        return null;
    }

    private static boolean valid(String text) {
        return text.codePoints().anyMatch(code -> !Character.isSpaceChar(code) && !Character.isISOControl(code)
            && Character.getType(code) != Character.FORMAT) && StandardCharsets.UTF_8.newEncoder().canEncode(text);
    }
}
