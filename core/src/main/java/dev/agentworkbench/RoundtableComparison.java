package dev.agentworkbench;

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

/**
 * 将同一提案收到的三份质疑并排交接。来源只按末稿中的明确引用归并，原件数量不表示独立支持度。
 */
final class RoundtableComparison {
    private static final List<String> PROPOSALS = List.of("P1", "P2", "P3");
    private static final List<String> CRITIQUES = List.of("C1", "C2", "C3");
    private final Map<String, Map<String, Review>> byProposal = new LinkedHashMap<>();

    private record Review(String state, String quote, String test, String source) { }

    /**
     * 只接收已绑定本轮目标和来源的记录。补答遗漏的初稿与末稿不能占用同一个位置。
     */
    boolean bind(List<Map<String, Object>> inputs) {
        for (String proposal : PROPOSALS) byProposal.put(proposal, new LinkedHashMap<>());
        for (int i = 0; i < CRITIQUES.size(); i++) {
            String critique = CRITIQUES.get(i);
            var record = map(inputs.get(PROPOSALS.size() + i), "roundtable");
            var sources = objects(record.get("sources"));
            if (!collect(critique, "FINAL", record, inputs, sources)) return false;
            if (record.containsKey("unresolvedDraft") && !(record.get("unresolvedDraft") instanceof Map<?, ?>)) return false;
            if (!collect(critique, "DRAFT", map(record, "unresolvedDraft"), inputs, sources)) return false;
        }
        return true;
    }

    private boolean collect(String critique, String state, Map<String, Object> opinions,
            List<Map<String, Object>> inputs, List<Map<String, Object>> sources) {
        if (!opinions.containsKey("assessments")) return true;
        if (!(opinions.get("assessments") instanceof List<?> entries) || entries.size() > PROPOSALS.size()) return false;
        for (Object value : entries) {
            var entry = map(value);
            if (!(entry.get("proposal") instanceof String proposal)) return false;
            int index = PROPOSALS.indexOf(proposal);
            if (index < 0) return false;
            var original = inputs.get(index);
            if (!original.get("id").equals(entry.get("evidenceId"))
                    || !(entry.get("quote") instanceof String quote) || !RoundtableAnswer.validQuote(str(original, "output"), quote)
                    || !(entry.get("test") instanceof String test) || !RoundtableAnswer.validDetail(test)
                    || !(entry.get("source") instanceof String source) || !RoundtableAnswer.validSource(sources, proposal, source)) return false;
            if (byProposal.get(proposal).putIfAbsent(critique, new Review(state, quote, test, source)) != null) return false;
        }
        return true;
    }

    /**
     * 原文留在各质疑回执，汇总只存位置、状态及原文摘要。实施前按汇总者当时的读取权限复算。
     */
    Map<String, Object> index(boolean sourceAccess) {
        List<Map<String, Object>> entries = new ArrayList<>();
        Set<String> cited = new LinkedHashSet<>();
        int references = 0;
        for (String proposal : PROPOSALS) {
            for (String critique : CRITIQUES) {
                Review review = byProposal.get(proposal).get(critique);
                var entry = obj("proposal", proposal, "critique", critique, "state", review == null ? "MISSING" : review.state());
                entries.add(entry);
                if (review == null) continue;
                // 前缀为短引的 UTF-16 长度，跨端复核无需依赖 JSON 转义规则。
                entry.put("opinionSha256", RetrievalLedger.digest(review.quote().length() + ":" + review.quote() + review.test()));
                if (!sourceAccess) continue;
                entry.put("source", review.source());
                if ("FINAL".equals(review.state()) && !"UNKNOWN".equals(review.source())) {
                    references++;
                    cited.add(review.source());
                }
            }
        }
        var result = obj("entries", entries);
        if (sourceAccess) {
            result.put("references", references);
            result.put("citedSources", List.copyOf(cited));
        }
        return result;
    }

    /**
     * 将质疑移到对应提案下方，保留质疑正文。实施阶段已有提案原文，省略重复短引。
     */
    void arrange(List<Map<String, Object>> materials, boolean sourceAccess, boolean implementing) {
        for (int i = 0; i < PROPOSALS.size(); i++) {
            var reviews = byProposal.get(PROPOSALS.get(i));
            List<Map<String, Object>> checks = new ArrayList<>();
            for (String critique : CRITIQUES) {
                Review review = reviews.get(critique);
                var check = obj("critique", critique, "state", review == null ? "MISSING" : review.state());
                checks.add(check);
                if (review == null) continue;
                if (!implementing) check.put("quote", review.quote());
                check.put("test", review.test());
                if (sourceAccess) check.put("source", review.source());
            }
            materials.get(i).put("crossChecks", checks);
        }
        for (int i = PROPOSALS.size(); i < PROPOSALS.size() + CRITIQUES.size(); i++) {
            var critique = materials.get(i);
            critique.remove("assessments");
            critique.remove("unresolvedDraft");
        }
    }
}
