package dev.agentworkbench;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;

/**
 * 质疑和汇总按缺项补答。原件、标签和阶段由当前运行固定，补答仅能填写平台列出的字段。
 */
final class RoundtableCorrection {
    private static final List<String> PROPOSALS = List.of("P1", "P2", "P3");
    private static final List<String> CRITIQUES = List.of("C1", "C2", "C3");
    private static final List<String> SYNTHESIS_FIELDS = List.of("recommendation", "counterexample", "unknowns");
    private final String phase;
    private final Object originalAnswer;
    private final Map<String, Object> originalFields;
    private final Map<String, Object> requested = new LinkedHashMap<>();
    private String format = "";

    private RoundtableCorrection(String phase, Object originalAnswer, Map<String, Object> originalFields) {
        this.phase = phase;
        this.originalAnswer = originalAnswer;
        this.originalFields = originalFields;
    }

    static RoundtableCorrection prepare(String phase, String raw, RoundtableAnswer draft, boolean shorten) {
        if (draft.fields().isEmpty()) return null;
        boolean critique = "CRITIQUE".equals(phase);
        String collection = critique ? "assessments" : "decisions";
        String key = critique ? "proposal" : "critique";
        List<String> labels = critique ? PROPOSALS : CRITIQUES;
        // 标签重复或无法归属时需要整份重答，避免替模型取舍相互矛盾的意见。
        var envelope = RoundtableAnswer.readObject(raw);
        if (envelope == null || !(envelope.get(collection) instanceof List<?> entries)) return null;
        var remaining = new ArrayList<>(labels);
        for (var item : entries) {
            if (!remaining.remove(map(item).get(key))) return null;
        }
        var correction = new RoundtableCorrection(phase, envelope.get("answer"), draft.fields());
        if (!draft.hasBody() || shorten) correction.requested.put("answer", "按根目标填写正文或 JSON 对象");
        var accepted = objects(draft.fields().get(collection));
        for (String label : labels) {
            if (accepted.stream().anyMatch(entry -> label.equals(entry.get(key)))) continue;
            correction.requested.put(label, critique ? obj("quote", "短引", "test", "检验", "source", "UNKNOWN") : "处理理由");
        }
        if (!critique) {
            for (String field : SYNTHESIS_FIELDS) {
                if (!draft.fields().containsKey(field)) correction.requested.put(field, "填写依据和判断");
            }
        }
        return correction.requested.isEmpty() ? null : correction;
    }

    String instructions(int limit) {
        String prompt = "仅返回以下 JSON，按给出的键填写 corrections，平台保留其余原文。用实际答复替换占位说明。\n"
            + RetrievalLedger.json(obj("corrections", requested));
        if (requested.containsKey("answer") && limit > 0) prompt += "\n正文每段最多 " + limit + " 字，保留事实、字段及类型。";
        if (requested.keySet().stream().anyMatch(PROPOSALS::contains)) {
            prompt += "\nquote 直接复制提案中一小段原文，保留符号和空格。test 对照原始规则复算该建议，source 填该提案的单个来源编号或 UNKNOWN。";
        }
        return prompt;
    }

    RoundtableAnswer resolve(String raw, RoundtableHandoff handoff) {
        var response = RoundtableAnswer.readObject(raw);
        if (response == null || !response.containsKey("corrections")) {
            var full = handoff.parse(phase, raw);
            format = full.fields().isEmpty() ? "INVALID" : "FULL";
            return full;
        }
        var values = map(response, "corrections");
        format = "INVALID";
        if (response.size() != 1 || !values.keySet().equals(requested.keySet())) {
            return RoundtableAnswer.malformed(raw, "补答字段和本轮缺项不一致，请核对两次答复");
        }
        boolean critique = "CRITIQUE".equals(phase);
        String collection = critique ? "assessments" : "decisions";
        var items = new ArrayList<>(objects(originalFields.get(collection)));
        var combined = obj("roundtable", phase, "answer", originalAnswer, collection, items);
        for (String field : SYNTHESIS_FIELDS) {
            if (originalFields.containsKey(field)) combined.put(field, originalFields.get(field));
        }
        for (var entry : values.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (PROPOSALS.contains(key)) {
                var fields = map(value);
                if (!fields.keySet().equals(Set.of("quote", "test", "source"))) {
                    return RoundtableAnswer.malformed(raw, key + " 补答须且仅须包含 quote、test 和 source");
                }
                var assessment = obj("proposal", key);
                assessment.putAll(fields);
                items.add(assessment);
            } else if (CRITIQUES.contains(key)) {
                items.add(obj("critique", key, "reason", value));
            } else {
                combined.put(key, value);
            }
        }
        // 使用普通完整答复的校验入口重新绑定全部证据，模型提供的内容不能改变来源或证据编号。
        var parsed = handoff.parse(phase, RoundtableAnswer.body(combined));
        if (parsed.fields().isEmpty()) return RoundtableAnswer.malformed(raw, "合并后的补答超出可核对范围，请核对原件");
        if (!parsed.hasBody()) {
            // 缺少正文时展示模型实际提交的补答，内部重组的对象包含平台绑定的证据编号。
            return new RoundtableAnswer(raw, parsed.fields(), parsed.gaps(), false);
        }
        format = "FIELDS";
        return parsed;
    }

    Map<String, Object> receipt() {
        var result = obj("requested", List.copyOf(requested.keySet()));
        if (!format.isEmpty()) result.put("format", format);
        return result;
    }
}
