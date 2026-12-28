package dev.agentworkbench;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.strings;

/**
 * 固定圆桌的标签只在当前任务、输入版本和本组有效原件内有意义。
 */
final class RoundtableHandoff {
    static final int CURRENT_VERSION = 6;
    private static final List<String> DISCUSSION_FIELDS = List.of("coverage", "assessments", "decisions",
        "recommendation", "counterexample", "unknowns", "gaps", "pending", "unresolvedDraft");
    private final List<Map<String, Object>> targets = new ArrayList<>();
    private final List<Map<String, Object>> sources = new ArrayList<>();
    private final List<Map<String, Object>> materials = new ArrayList<>();
    private final Map<String, String> visible = new LinkedHashMap<>();
    private final Map<String, String> evidenceIds = new LinkedHashMap<>();
    private final Set<String> pending = new LinkedHashSet<>();
    private final boolean sourceAccess;
    private final int version;
    private Map<String, Object> comparison = Map.of();
    private RoundtableVerdicts verdicts;

    RoundtableHandoff(Map<String, Object> permissions) {
        this(permissions, 3);
    }

    RoundtableHandoff(Map<String, Object> permissions, int version) {
        sourceAccess = permitsSources(permissions);
        this.version = version;
    }

    static boolean permitsSources(Map<String, Object> permissions) {
        return AgentPermissions.has(permissions, "read") && permissions.get("readScopeLayers") instanceof List<?> layers
            && !layers.isEmpty() && layers.stream().allMatch(layer -> layer instanceof List<?> patterns
            && (patterns.contains("**") || patterns.contains(".")));
    }

    /**
     * 上游已按计划顺序核对运行、租约及证据原件。恢复后须逐份重建并核对当时实际收到的输入。
     */
    boolean bind(String phase, List<Map<String, Object>> inputs, List<Map<String, Object>> baseline) {
        int expected = switch (phase) {
            case "PROPOSAL" -> 0;
            case "CRITIQUE" -> 3;
            case "SYNTHESIS" -> 6;
            case "IMPLEMENT" -> 7;
            default -> -1;
        };
        if (inputs.size() != expected) return false;
        List<Map<String, Object>> checks = new ArrayList<>();
        Set<String> identities = new HashSet<>();
        for (var check : baseline) {
            if (compareByProposal() && (str(check, "id").isBlank() || !identities.add(str(check, "id")))) return false;
            var entry = obj("label", nextSource(), "kind", "BASELINE", "evidenceId", check.get("id"), "proposals", List.of());
            sources.add(entry);
            checks.add(new LinkedHashMap<>(entry));
        }
        for (int index = 0; index < inputs.size(); index++) {
            var item = inputs.get(index);
            var record = map(item, "roundtable");
            if (str(item, "id").isBlank() || !identities.add(str(item, "id"))) return false;
            String label = label(index);
            String kind = switch (index) {
                case 0, 1, 2 -> "PROPOSAL";
                case 3, 4, 5 -> "CRITIQUE";
                default -> "SYNTHESIS";
            };
            int targetCount = switch (kind) {
                case "PROPOSAL" -> 0;
                case "CRITIQUE" -> 3;
                default -> 6;
            };
            if (!Integer.valueOf(1).equals(record.get("schemaVersion")) || !kind.equals(record.get("phase"))
                    || !targets.subList(0, targetCount).equals(record.get("targets"))
                    || !(record.get("sourceAccess") instanceof Boolean readable)) return false;
            List<Map<String, Object>> expectedSources = index < 3 ? checks : sources;
            if (!(readable ? expectedSources : List.of()).equals(record.get("sources"))) return false;
            if (index < 3 && readable) addProposalSources(record, label);
            addMaterial(item, record, label, !compareByProposal() && "IMPLEMENT".equals(phase));
        }
        if (compareByProposal() && ("SYNTHESIS".equals(phase) || "IMPLEMENT".equals(phase))) {
            var reviews = new RoundtableComparison(trackSourceReceipts());
            if (!reviews.bind(inputs)) return false;
            boolean implementing = "IMPLEMENT".equals(phase);
            comparison = reviews.index(sourceAccess);
            if (version >= 6) verdicts = new RoundtableVerdicts(comparison, evidenceIds);
            Map<String, Object> positions = Map.of();
            if (implementing) {
                var synthesis = map(inputs.getLast(), "roundtable");
                boolean readable = Boolean.TRUE.equals(synthesis.get("sourceAccess"));
                var original = readable == sourceAccess ? comparison : reviews.index(readable);
                if (!original.equals(synthesis.get("comparison"))) return false;
                if (verdicts != null) {
                    if (!verdicts.matches(synthesis)) return false;
                    positions = RoundtableVerdicts.positions(synthesis);
                }
                if (trackSourceReceipts() && readable != sourceAccess) {
                    var material = materials.getLast();
                    var issues = new LinkedHashSet<>(strings(material.get("pending")));
                    issues.removeAll(RoundtableComparison.sourceChecks(original));
                    issues.addAll(RoundtableComparison.sourceChecks(comparison));
                    material.put("pending", List.copyOf(issues));
                }
            } else {
                pending.addAll(RoundtableComparison.sourceChecks(comparison));
            }
            reviews.arrange(materials, sourceAccess, implementing, verdicts != null, positions);
        }
        if (!sourceAccess) sources.clear();
        return true;
    }

    private static String label(int index) {
        return switch (index) {
            case 0, 1, 2 -> "P" + (index + 1);
            case 3, 4, 5 -> "C" + (index - 2);
            default -> "SYNTHESIS";
        };
    }

    private void addMaterial(Map<String, Object> item, Map<String, Object> record, String label, boolean implementing) {
        String output = str(item, "output");
        int end = Math.min(output.length(), RoundtableAnswer.VISIBLE_LIMIT);
        if (end > 0 && Character.isHighSurrogate(output.charAt(end - 1))) end--;
        String excerpt = output.substring(0, end);
        boolean truncated = end < output.length();
        var material = obj("label", label, "stage", item.get("stage"), "role", item.get("role"), "output", excerpt,
            "version", item.get("version"), "truncated", truncated);
        for (String field : DISCUSSION_FIELDS) {
            if (record.containsKey(field)) material.put(field, record.get(field));
        }
        // 实施者已收到全部提案原文，逐项传递质疑和来源即可，避免同一段引文重复出现。
        if (implementing && record.containsKey("assessments")) {
            material.put("assessments", objects(record.get("assessments")).stream()
                .map(itemAssessment -> obj("proposal", itemAssessment.get("proposal"), "test", itemAssessment.get("test"),
                    "source", itemAssessment.get("source"))).toList());
        }
        materials.add(material);
        if ("SYNTHESIS".equals(label)) return;
        targets.add(obj("label", label, "role", item.get("role"), "evidenceId", item.get("id"),
            "agentRunId", item.get("agentRunId"), "inputVersion", item.get("inputVersion"),
            "outputSha256", RetrievalLedger.digest(output), "truncated", truncated));
        visible.put(label, excerpt);
        evidenceIds.put(label, str(item, "id"));
        if (truncated) pending.add(label + " 正文已截断，引用范围限于交接片段");
        if ("INCOMPLETE".equals(record.get("coverage"))) pending.add(label + " 的回应仍有缺项，请核对原文");
        for (String issue : strings(record.get("pending"))) {
            if (!pending.contains(issue)) pending.add(label + " · " + issue);
        }
    }

    /**
     * 基线按检查原件归并，文件按提案顺序和路径分配标签。同版同路径的相同内容只登记一次。
     */
    private void addProposalSources(Map<String, Object> record, String proposal) {
        for (var source : sources) {
            if ("BASELINE".equals(source.get("kind"))) addReader(source, proposal);
        }
        for (var file : new TreeMap<>(map(record, "fileReads")).entrySet()) {
            String path = file.getKey(), sha = str(map(file.getValue()), "sha256");
            if (!sha.matches("[0-9a-f]{64}")) continue;
            var source = sources.stream().filter(value -> path.equals(value.get("path")) && sha.equals(value.get("sha256")))
                .findFirst().orElse(null);
            if (source == null) {
                source = obj("label", nextSource(), "kind", "FILE", "path", path, "sha256", sha, "proposals", new ArrayList<String>());
                sources.add(source);
            }
            addReader(source, proposal);
        }
    }

    private static void addReader(Map<String, Object> source, String proposal) {
        List<String> readers = new ArrayList<>(strings(source.get("proposals")));
        if (!readers.contains(proposal)) readers.add(proposal);
        source.put("proposals", readers);
    }

    private String nextSource() { return "S" + (sources.size() + 1); }

    List<Map<String, Object>> materials() { return materials; }
    boolean sourceAccess() { return sourceAccess; }
    List<Map<String, Object>> sources() { return sources; }
    List<Map<String, Object>> targets() { return targets; }
    Set<String> pending() { return pending; }
    boolean compareByProposal() { return version >= 4; }
    boolean trackSourceReceipts() { return version >= 5; }
    boolean trackVerdicts() { return version >= 6; }
    RoundtableVerdicts verdicts() { return verdicts; }
    Map<String, Object> comparison() { return comparison; }

    String comparisonReminder() {
        if (comparison.isEmpty()) return "";
        String states = "每份提案下的 crossChecks 对应三位质疑者。FINAL 为末稿，DRAFT 为补答遗漏的初稿，MISSING 为缺项。初稿及缺项仍需核实。\n";
        if (verdicts != null) {
            states += "逐项取舍针对质疑本身。ACCEPT 为采纳该质疑，REJECT 为驳回该质疑，VERIFY 为待核实。保留不同意见，汇总者的判断仍需验证。\n";
        }
        if (!sourceAccess) return states;
        var cited = strings(comparison.get("citedSources"));
        String labels = cited.isEmpty() ? "" : "（" + String.join("、", cited) + "）";
        String totals = states + "末稿中有来源编号的 " + comparison.get("references") + " 条引用指向 " + cited.size()
            + " 份原件" + labels + "。重复引用不增加独立依据，引用内容需回查原件。\n";
        if (!trackSourceReceipts()) return totals;
        var summary = map(comparison, "sourceSummary");
        String checks = String.join("。", RoundtableComparison.sourceChecks(comparison));
        return totals + "其中 " + summary.get("baselineReferences") + " 条引用修改前的命令结果。"
            + summary.get("fileReferences") + " 条文件引用中，" + summary.get("confirmedFileReferences") + " 条有质疑者本轮的完整读取回执。"
            + "引用的文件共 " + summary.get("distinctFileContents") + " 种内容。\n"
            + "basis 中 BASELINE 表示改前命令结果，FILE_READ 表示质疑者完整读取同版文件，FILE_UNCONFIRMED 表示缺少对应读取回执。"
            + "请按原文复算，仍缺依据的意见列入待核实项。\n"
            + (checks.isEmpty() ? "" : checks + "。\n");
    }

    /**
     * 按实际读者归并同版原件。仅使用当前角色可见的标签，不把共同读取解释成独立支持。
     */
    String sharedSourceReminder() {
        Map<List<String>, List<String>> groups = new LinkedHashMap<>();
        for (var source : sources) {
            List<String> readers = strings(source.get("proposals"));
            if (readers.size() > 1) {
                groups.computeIfAbsent(readers, ignored -> new ArrayList<>()).add(str(source, "label"));
            }
        }
        if (groups.isEmpty()) return "";
        StringBuilder text = new StringBuilder("本轮实际共用的原件：\n");
        groups.forEach((readers, labels) -> text.append(String.join("、", readers)).append(" 同源于 ")
            .append(String.join("、", labels)).append("。\n"));
        return text.append("同一原件的重复读取只计一次。请在正文说明哪些提案共用哪些来源，独立证据数量不会因转述增加。\n").toString();
    }

    String quoteReminder(List<String> gaps) {
        Map<String, String> excerpts = new LinkedHashMap<>();
        for (var entry : visible.entrySet()) {
            if (gaps.stream().noneMatch(gap -> gap.startsWith(entry.getKey() + " 的 quote"))) continue;
            String output = entry.getValue();
            int length = Math.min(1200, output.length());
            if (length > 0 && Character.isHighSurrogate(output.charAt(length - 1))) length--;
            excerpts.put(entry.getKey(), output.substring(0, length));
        }
        if (excerpts.isEmpty()) return "";
        return "\n以下为对应原件的可见片段。请从中复制短语，保留空格和标点。\n" + RetrievalLedger.json(excerpts);
    }

    RoundtableAnswer parse(String phase, String output) {
        return RoundtableAnswer.parse(phase, output, visible, evidenceIds, sources, verdicts);
    }
}
