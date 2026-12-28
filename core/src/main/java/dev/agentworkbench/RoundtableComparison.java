package dev.agentworkbench;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.strings;

/**
 * 将同一提案收到的三份质疑并排交接。来源只按末稿中的明确引用归并，原件数量不表示独立支持度。
 */
final class RoundtableComparison {
    private static final List<String> PROPOSALS = List.of("P1", "P2", "P3");
    private static final List<String> CRITIQUES = List.of("C1", "C2", "C3");
    private final Map<String, Map<String, Review>> byProposal = new LinkedHashMap<>();
    private final boolean trackSourceReceipts;

    RoundtableComparison(boolean trackSourceReceipts) {
        this.trackSourceReceipts = trackSourceReceipts;
    }

    private record Review(String state, String quote, String test, String source, Citation citation) { }

    /**
     * 文件回执仅能证明质疑者本轮读到了该原件。不同路径指向同样内容时，仍按各自路径查回执。
     */
    private record Citation(String basis, String fileHash, String readReceiptDigest) {
        static Citation resolve(Map<String, Object> original, Map<String, Object> reads) {
            if ("BASELINE".equals(original.get("kind"))) return new Citation("BASELINE", "", "");
            String hash = str(original, "sha256");
            var receipt = map(reads, str(original, "path"));
            String digest = str(receipt, "receiptDigest");
            if (hash.equals(receipt.get("sha256")) && digest.matches("[0-9a-f]{64}")) {
                return new Citation("FILE_READ", hash, digest);
            }
            return new Citation("FILE_UNCONFIRMED", hash, "");
        }
    }

    /**
     * 只接收已绑定本轮目标和来源的记录。补答遗漏的初稿与末稿不能占用同一个位置。
     */
    boolean bind(List<Map<String, Object>> inputs) {
        for (String proposal : PROPOSALS) byProposal.put(proposal, new LinkedHashMap<>());
        for (int i = 0; i < CRITIQUES.size(); i++) {
            String critique = CRITIQUES.get(i);
            var record = map(inputs.get(PROPOSALS.size() + i), "roundtable");
            var sources = objects(record.get("sources"));
            var reads = map(record, "fileReads");
            if (!collect(critique, "FINAL", record, inputs, sources, reads)) return false;
            if (record.containsKey("unresolvedDraft") && !(record.get("unresolvedDraft") instanceof Map<?, ?>)) return false;
            if (!collect(critique, "DRAFT", map(record, "unresolvedDraft"), inputs, sources, reads)) return false;
        }
        return true;
    }

    private boolean collect(String critique, String state, Map<String, Object> opinions,
            List<Map<String, Object>> inputs, List<Map<String, Object>> sources, Map<String, Object> reads) {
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
                    || !(entry.get("source") instanceof String source)) return false;
            Citation citation = null;
            if (!"UNKNOWN".equals(source)) {
                var cited = RoundtableAnswer.sourceFor(sources, proposal, source);
                if (cited.isEmpty()) return false;
                if (trackSourceReceipts) citation = Citation.resolve(cited, reads);
            }
            if (byProposal.get(proposal).putIfAbsent(critique, new Review(state, quote, test, source, citation)) != null) return false;
        }
        return true;
    }

    /**
     * 原文留在各质疑回执，汇总只存位置、状态及原文摘要。实施前按汇总者当时的读取权限复算。
     */
    Map<String, Object> index(boolean sourceAccess) {
        List<Map<String, Object>> entries = new ArrayList<>();
        Set<String> cited = new LinkedHashSet<>();
        Set<String> fileHashes = new LinkedHashSet<>();
        int references = 0;
        int files = 0;
        int confirmed = 0;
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
                Citation citation = review.citation();
                if (citation != null) {
                    entry.put("basis", citation.basis());
                    if (!citation.readReceiptDigest().isEmpty()) entry.put("readReceiptDigest", citation.readReceiptDigest());
                }
                if (!"FINAL".equals(review.state()) || "UNKNOWN".equals(review.source())) continue;
                references++;
                cited.add(review.source());
                if (citation == null || citation.fileHash().isEmpty()) continue;
                files++;
                fileHashes.add(citation.fileHash());
                if (!citation.readReceiptDigest().isEmpty()) confirmed++;
            }
        }
        var result = obj("entries", entries);
        if (sourceAccess) {
            result.put("references", references);
            result.put("citedSources", List.copyOf(cited));
            if (trackSourceReceipts) {
                result.put("sourceSummary", obj("baselineReferences", references - files, "fileReferences", files,
                    "confirmedFileReferences", confirmed, "distinctFileContents", fileHashes.size()));
            }
        }
        return result;
    }

    /**
     * 同一份命令结果或同一内容被多次引用，仍需独立验证。初稿不计入末稿的来源统计。
     */
    static List<String> sourceChecks(Map<String, Object> index) {
        var summary = map(index, "sourceSummary");
        if (summary.isEmpty()) return List.of();
        List<String> checks = new ArrayList<>();
        for (var entry : objects(index.get("entries"))) {
            if ("FINAL".equals(entry.get("state")) && "FILE_UNCONFIRMED".equals(entry.get("basis"))) {
                checks.add(entry.get("critique") + " 对 " + entry.get("proposal") + " 的引用需回查原件");
            }
        }
        boolean sameFileContent = num(summary, "baselineReferences", 0) == 0 && num(summary, "distinctFileContents", 0) == 1;
        if (num(index, "references", 0) > 1 && (sameFileContent || strings(index.get("citedSources")).size() == 1)) {
            checks.add("请用独立验证核对同源质疑的结论");
        }
        return checks;
    }

    /**
     * 将质疑移到对应提案下方，保留质疑正文。实施阶段已有提案原文，省略重复短引。
     */
    void arrange(List<Map<String, Object>> materials, boolean sourceAccess, boolean implementing,
            boolean trackVerdicts, Map<String, Object> positions) {
        for (int i = 0; i < PROPOSALS.size(); i++) {
            var reviews = byProposal.get(PROPOSALS.get(i));
            List<Map<String, Object>> checks = new ArrayList<>();
            for (String critique : CRITIQUES) {
                Review review = reviews.get(critique);
                var check = obj("critique", critique, "state", review == null ? "MISSING" : review.state());
                checks.add(check);
                if (review == null) continue;
                if (trackVerdicts && "FINAL".equals(review.state())) {
                    String key = PROPOSALS.get(i) + critique;
                    check.put("label", key);
                    if (positions.containsKey(key)) check.put("stance", positions.get(key));
                }
                if (!implementing) check.put("quote", review.quote());
                check.put("test", review.test());
                if (sourceAccess) {
                    check.put("source", review.source());
                    if (review.citation() != null) check.put("basis", review.citation().basis());
                }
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
