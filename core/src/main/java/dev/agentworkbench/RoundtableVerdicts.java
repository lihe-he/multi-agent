package dev.agentworkbench;

import dev.agentworkbench.runtime.CompletionFollowup;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.strings;

/**
 * 每项取舍对应一份提案下的一条末稿质疑。汇总者可分别采纳、驳回或保留待核实。
 */
final class RoundtableVerdicts {
    private final Map<String, Map<String, Object>> opinions = new LinkedHashMap<>();
    private final Map<String, String> evidenceIds;

    RoundtableVerdicts(Map<String, Object> comparison, Map<String, String> evidenceIds) {
        this.evidenceIds = evidenceIds;
        for (var entry : objects(comparison.get("entries"))) {
            if ("FINAL".equals(entry.get("state"))) opinions.put(label(entry), entry);
        }
    }

    static String label(Map<String, Object> item) {
        return str(item, "proposal") + str(item, "critique");
    }

    Set<String> labels() {
        return opinions.keySet();
    }

    static Map<String, Object> positions(Map<String, Object> fields) {
        return positions(objects(fields.get("verdicts")));
    }

    private static Map<String, Object> positions(List<Map<String, Object>> verdicts) {
        var result = obj();
        for (var item : verdicts) result.put(label(item), item.get("stance"));
        return result;
    }

    List<Map<String, Object>> read(Object value, List<String> gaps) {
        var submitted = map(value);
        if ((value != null && !(value instanceof Map<?, ?>)) || !opinions.keySet().containsAll(submitted.keySet())) {
            gaps.add("verdicts 只能包含本轮末稿质疑的编号");
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (var key : opinions.keySet()) {
            if (!(submitted.get(key) instanceof String stance) || !CompletionFollowup.VERDICTS.contains(stance)) {
                gaps.add(key + " 取舍请填 ACCEPT、REJECT 或 VERIFY");
                continue;
            }
            var opinion = opinions.get(key);
            String critique = str(opinion, "critique");
            result.add(obj("proposal", opinion.get("proposal"), "critique", critique, "stance", stance,
                "evidenceId", evidenceIds.get(critique), "opinionSha256", opinion.get("opinionSha256")));
        }
        return result;
    }

    /**
     * 实施时重建原始答复中的取舍。按字段补答只能替换本轮要求补交的编号。
     */
    boolean matches(Map<String, Object> summary) {
        var correction = map(summary, "correction");
        var initial = map(RoundtableAnswer.readObject(str(summary, "initialOutput")));
        var reply = summary.containsKey("finalOutput") ? map(RoundtableAnswer.readObject(str(summary, "finalOutput"))) : initial;
        List<Map<String, Object>> draft = "SYNTHESIS".equals(initial.get("roundtable"))
            ? read(initial.get("verdicts"), new ArrayList<>()) : List.of();
        Object submitted = null;
        if ("FIELDS".equals(correction.get("format"))) {
            if (!"SYNTHESIS".equals(initial.get("roundtable"))) return false;
            submitted = mergeCorrections(positions(draft), reply, correction);
            if (submitted == null) return false;
        } else if ("SYNTHESIS".equals(reply.get("roundtable")) && !"INVALID".equals(correction.get("format"))) {
            submitted = reply.get("verdicts");
        } else if ("COMPLETE".equals(summary.get("coverage"))) {
            return false;
        }
        List<String> gaps = new ArrayList<>();
        var expected = read(submitted, gaps);
        if (!expected.equals(summary.getOrDefault("verdicts", List.of()))
                || ("COMPLETE".equals(summary.get("coverage")) && !gaps.isEmpty())) return false;
        if (!omitted(draft, summary).equals(map(summary, "unresolvedDraft").getOrDefault("verdicts", List.of()))) return false;
        Set<String> required = new LinkedHashSet<>(RoundtableComparison.sourceChecks(map(summary, "comparison")));
        addPending(summary, required);
        return strings(summary.get("pending")).containsAll(required);
    }

    private Map<String, Object> mergeCorrections(Map<String, Object> draft, Map<String, Object> reply,
            Map<String, Object> correction) {
        var values = map(reply, "corrections");
        var requested = strings(correction.get("requested"));
        if (reply.size() != 1 || values.isEmpty() || values.size() != requested.size()
                || !values.keySet().equals(Set.copyOf(requested))) return null;
        for (String key : requested) {
            if (!key.startsWith("P")) continue;
            if (!opinions.containsKey(key) || draft.containsKey(key)) return null;
            draft.put(key, values.get(key));
        }
        return draft.keySet().equals(opinions.keySet()) ? draft : null;
    }

    static List<Map<String, Object>> omitted(List<Map<String, Object>> draft, Map<String, Object> record) {
        var finalPositions = positions(record);
        return draft.stream().filter(item -> !finalPositions.containsKey(label(item))).toList();
    }

    void addPending(Map<String, Object> record, Set<String> pending) {
        var positions = positions(record);
        for (var entry : opinions.entrySet()) {
            var opinion = entry.getValue();
            String name = opinion.get("critique") + " 对 " + opinion.get("proposal") + " 的质疑";
            Object stance = positions.get(entry.getKey());
            if (stance == null) pending.add(name + "缺少汇总取舍");
            else if ("VERIFY".equals(stance)) pending.add(name + "待核实");
        }
    }
}
