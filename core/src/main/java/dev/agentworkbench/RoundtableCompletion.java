package dev.agentworkbench;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;

/**
 * 同一根运行最多发起一次只读补证。核验结构和引用身份，保留每次答复与尚待核实的问题。
 */
final class RoundtableCompletion {
    private final String phase;
    private final RoundtableHandoff handoff;
    private final Set<String> pending;
    private Reply first;
    private Reply last;
    private String feedback = "";

    private record Reply(String requestId, int calls, String raw, RoundtableAnswer parsed) { }

    RoundtableCompletion(String phase, RoundtableHandoff handoff) {
        this.phase = phase;
        this.handoff = handoff;
        this.pending = new LinkedHashSet<>(handoff.pending());
    }

    static String instructions(String phase) {
        String format = switch (phase) {
            case "CRITIQUE" -> """
                在 answer 之后填写 "roundtable":"CRITIQUE" 和 assessments 数组。按 P1、P2、P3 各写一项：
                {"proposal":"P编号","quote":"逐字摘录该提案 output 中的一个短语","test":"新输入、原规则预期、该提案预测及差异","source":"S编号或UNKNOWN"}。
                test 针对建议本身，选一个能区分不同修法的新例，避开基线已暴露的失败输入。建议不完整时，指出在哪个分支无法预测。
                在 answer 中指出哪些提案共用同一原件、重复引用能否增加独立依据。
                """;
            case "SYNTHESIS" -> """
                在 answer 之后填写 "roundtable":"SYNTHESIS" 和 decisions 数组，按 C1、C2、C3 各写一项：
                {"critique":"C编号","reason":"一句话说明采纳、保留异议或待核实的理由"}。
                顶层再用三个字符串 recommendation、counterexample、unknowns 分别写明完整改法和依据、能推翻改法的输入及预期、未知及核验方法。保留少数异议，用户偏好列为待确认事项。
                recommendation 给出覆盖所有分支的表达式或步骤。选一个基线以外的新例，按原始规则算出预期，代入建议交叉核对，并与 answer 对齐。
                纠正与原始规则矛盾的意见。原件已说明的条件直接采用。没有未决问题时，unknowns 写明依据。
                """;
            default -> "";
        };
        if (format.isEmpty()) return format;
        return "交回一个 JSON 对象。第一个字段 answer 就是交给用户的答复。若目标要求 JSON，先写 \"answer\":{...}，"
            + "与用户指定的字段名、类型和数量逐项对齐，在对象内给出简短判断。若要求纯文本，answer 填字符串。\n" + format;
    }

    Map<String, Object> check(String output, String requestId, int calls, Map<String, Object> budget) {
        last = new Reply(requestId, calls, output, handoff.parse(phase, output));
        if (first != null) return Map.of();
        first = last;
        List<String> gaps = first.parsed().gaps();
        if (gaps.isEmpty()) return Map.of();
        if (BudgetPolicy.developmentAvailable(budget) == 0) {
            pending.add("开发额度已用尽，保留当前答复和缺项，待核实");
            return Map.of();
        }
        feedback = "本轮仅一次只读补证。保留已有效的意见，修正以下缺项后交回完整对象。\n"
            + String.join("\n", gaps) + handoff.quoteReminder(gaps) + "\n" + instructions(phase);
        return obj("followupPrompt", feedback);
    }

    void attach(Map<String, Object> evidence, Map<String, Object> reads, int calls, RequestObservation observer) {
        var record = obj("schemaVersion", 1, "phase", phase, "independentSupportStatus", "UNVERIFIED",
            "targets", handoff.targets(), "sources", handoff.sources(), "sourceAccess", handoff.sourceAccess(),
            "fileReads", reads, "followupCalls", 0);
        List<String> gaps = new ArrayList<>();
        boolean passed = "PASSED".equals(evidence.get("status"));
        if (!passed) gaps.add("本阶段未取得成功回执");
        if (first == null) {
            gaps.add("缺少经核对的完整模型答复，请核对原始运行");
        } else {
            record.put("initialRequestId", first.requestId());
            record.put("initialOutput", observer.redactCompletion(first.raw()));
            record.put("initialGaps", first.parsed().gaps());
            record.put("followupCalls", Math.max(0, calls - first.calls()));
            if (!feedback.isEmpty()) record.put("feedback", observer.redactCompletion(feedback));
            if (!feedback.isEmpty() && first == last) {
                gaps.add("补证尚未取得完整答复，保留首次意见");
            } else {
                record.put("finalRequestId", last.requestId());
                record.put("finalOutput", first == last ? record.get("initialOutput") : observer.redactCompletion(last.raw()));
            }
            RoundtableAnswer parsed = last.parsed();
            gaps.addAll(parsed.gaps());
            record.putAll(observer.redactDiscussion(parsed.fields()));
            if (passed) evidence.put("output", observer.redactCompletion(parsed.answer()));
            if (first != last && !gaps.isEmpty()) {
                retainUnresolved(record, observer.redactDiscussion(first.parsed().fields()));
            }
        }
        for (var entry : objects(record.get("assessments"))) {
            if ("UNKNOWN".equals(entry.get("source"))) pending.add(str(entry, "proposal") + " 的质疑缺少已核验来源");
        }
        if ("PROPOSAL".equals(phase) && reads.isEmpty()) pending.add("提案缺少同版文件完整读取回执");
        if ("SYNTHESIS".equals(phase) && record.containsKey("unknowns")) pending.add(str(record, "unknowns"));
        if (!gaps.isEmpty()) pending.add("请核对缺项及相关原件");
        record.put("gaps", gaps);
        record.put("pending", List.copyOf(pending));
        String coverage = "PROPOSAL".equals(phase) ? "RECORDED" : "COMPLETE";
        record.put("coverage", gaps.isEmpty() ? coverage : "INCOMPLETE");
        evidence.put("roundtable", record);
    }

    /**
     * 补答缺少的原意见仍交给下游核对，不能用初稿填充最终覆盖率。
     */
    private void retainUnresolved(Map<String, Object> record, Map<String, Object> initial) {
        record.put("initialFields", initial);
        var unresolved = obj();
        String collection = "CRITIQUE".equals(phase) ? "assessments" : "decisions";
        String label = "CRITIQUE".equals(phase) ? "proposal" : "critique";
        List<Map<String, Object>> retained = new ArrayList<>();
        for (var item : objects(initial.get(collection))) {
            String reference = str(item, label);
            if (objects(record.get(collection)).stream().anyMatch(entry -> reference.equals(entry.get(label)))) continue;
            retained.add(item);
            pending.add(reference + " 的初稿意见在补答中缺失，待核对原文及来源");
        }
        if (!retained.isEmpty()) unresolved.put(collection, retained);
        for (String field : List.of("recommendation", "counterexample", "unknowns")) {
            if (initial.containsKey(field) && !record.containsKey(field)) unresolved.put(field, initial.get(field));
        }
        if (!unresolved.isEmpty()) record.put("unresolvedDraft", unresolved);
    }
}
