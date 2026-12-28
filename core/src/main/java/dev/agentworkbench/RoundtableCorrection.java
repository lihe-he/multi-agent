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
 * 原件、标签和阶段由当前运行固定，补答仅能填写平台列出的字段。
 */
final class RoundtableCorrection {
    private static final List<String> PROPOSALS = List.of("P1", "P2", "P3");
    private static final List<String> CRITIQUES = List.of("C1", "C2", "C3");
    private static final List<String> SYNTHESIS_FIELDS = List.of("recommendation", "counterexample", "unknowns");
    private final String phase;
    private final Object originalAnswer;
    private final Map<String, Object> originalFields;
    private final RoundtableTextRevision revision;
    private final Map<String, Object> requested = new LinkedHashMap<>();
    private Map<String, Integer> textLimits = Map.of();
    private String format = "";

    private RoundtableCorrection(String phase, Object originalAnswer, RoundtableAnswer draft, int limit, int version) {
        this.phase = phase;
        this.originalAnswer = originalAnswer;
        this.originalFields = draft.fields();
        this.revision = version >= 2 && version <= 4 ? RoundtableTextRevision.from(draft, originalAnswer, limit) : null;
    }

    static RoundtableCorrection prepare(String phase, String raw, RoundtableAnswer draft, int limit, int version,
            RoundtableVerdicts verdicts) {
        var envelope = RoundtableAnswer.readObject(raw);
        if ("PROPOSAL".equals(phase)) {
            var proposal = new RoundtableCorrection(phase, raw, draft, limit, version);
            if (proposal.revision == null) return null;
            // 提案正文可以使用任意键，顶层 corrections 与补答协议重名时仅允许整份重答。
            if (envelope == null || !envelope.containsKey("corrections")) proposal.requestText(version);
            return proposal;
        }
        if (draft.fields().isEmpty() || envelope == null) return null;
        var correction = new RoundtableCorrection(phase, envelope.get("answer"), draft, limit, version);
        boolean critique = "CRITIQUE".equals(phase);
        String collection = critique ? "assessments" : "decisions";
        String key = critique ? "proposal" : "critique";
        List<String> labels = critique ? PROPOSALS : CRITIQUES;
        // 标签重复或无法归属时需要整份重答，避免替模型取舍相互矛盾的意见。
        if (!(envelope.get(collection) instanceof List<?> entries)) return correction;
        var remaining = new ArrayList<>(labels);
        for (var item : entries) {
            if (!remaining.remove(map(item).get(key))) return correction;
        }
        if (verdicts != null && envelope.containsKey("verdicts")
                && (!(envelope.get("verdicts") instanceof Map<?, ?> submitted)
                    || !verdicts.labels().containsAll(submitted.keySet()))) return correction;
        if (limit > 0 && correction.revision != null) {
            if (!correction.requestText(version)) return correction;
        } else if (!draft.hasBody() || limit > 0) {
            correction.requested.put("answer", "按根目标填写正文或 JSON 对象");
        }
        var accepted = objects(draft.fields().get(collection));
        for (String label : labels) {
            if (accepted.stream().anyMatch(entry -> label.equals(entry.get(key)))) continue;
            correction.requested.put(label, critique ? obj("quote", "短引", "test", "检验", "source", "UNKNOWN") : "处理理由");
        }
        if (!critique) {
            if (verdicts != null) {
                var positions = RoundtableVerdicts.positions(draft.fields());
                for (String label : verdicts.labels()) {
                    if (!positions.containsKey(label)) correction.requested.put(label, "ACCEPT、REJECT 或 VERIFY");
                }
            }
            for (String field : SYNTHESIS_FIELDS) {
                if (!draft.fields().containsKey(field)) correction.requested.put(field, "填写依据和判断");
            }
        }
        return correction;
    }

    private boolean requestText(int version) {
        if (!revision.request(requested)) return false;
        if (version == 4) textLimits = revision.singleParagraphLimits();
        return true;
    }

    boolean targeted() {
        return !requested.isEmpty();
    }

    /**
     * 缺失的完整正文可以是文本或任意对象，保留原始作答方式。
     */
    void constrainFields(Map<String, Object> decision) {
        if (!targeted() || requested.containsKey("answer")) return;
        decision.put("correctionFields", List.copyOf(requested.keySet()));
        if (!textLimits.isEmpty()) decision.put("correctionTextLimits", textLimits);
    }

    boolean retainInitialAnswer() {
        return revision != null && "INVALID".equals(format);
    }

    private boolean requestsText() {
        return revision != null && requested.keySet().stream().anyMatch(key -> key.startsWith("T"));
    }

    String instructions(int limit) {
        String prompt = "仅返回以下 JSON，按给出的键填写 corrections，平台保留其余原文。用实际答复替换占位说明。\n"
            + RetrievalLedger.json(obj("corrections", requested));
        if (requestsText()) {
            String scope = "PROPOSAL".equals(phase) ? "提案正文" : "answer 内";
            prompt += "\n按初稿" + scope + "的文本值出现顺序从 T1 编号，包含短文本，跳过键名、数字、布尔值和 null。"
                + "直接写精简后的结论，保留原条件、完整表达式和关键依据。不要描述精简过程。只返回示例中的键。";
            prompt += switch (phase) {
                case "PROPOSAL" -> "先写完整改法，再用两项预期不同的输入复算。保留越过边界的分支及原始依据。";
                case "CRITIQUE" -> "先点名提案编号、冲突的用例和预期。共用资料用来源编号概括，说明同源只计一次。";
                case "SYNTHESIS" -> "先写最终建议和仍有争议的条件。各方理由和反证已在独立字段，正文省去重复细节。";
                default -> "";
            };
            if (limit >= 30) {
                prompt += "每个待精简的文本尽量在 " + (limit * 2 / 3) + " 字内用两句写完，最多 " + limit
                    + " 字。删去原程序的重复描述，保留完整语句。";
            }
            if (!textLimits.isEmpty()) {
                prompt += "\n" + String.join("、", textLimits.keySet()) + " 各写一段，先写结论，句子须完整。避免照抄整段代码和已有的数值字段。";
            }
        }
        if (requested.containsKey("answer") && limit > 0) prompt += "\n正文每段最多 " + limit + " 字，保留事实、字段及类型。";
        if (requested.keySet().stream().anyMatch(PROPOSALS::contains)) {
            prompt += "\nquote 直接复制提案中一小段原文，保留符号和空格。test 对照原始规则复算该建议，source 填该提案的单个来源编号或 UNKNOWN。";
        }
        if (requested.keySet().stream().anyMatch(key -> key.startsWith("P") && key.length() == 4)) {
            prompt += "\n按提案和质疑的组合编号核对原文。采纳质疑填 ACCEPT，驳回填 REJECT，待核实填 VERIFY。";
        }
        return prompt;
    }

    RoundtableAnswer resolve(String raw, RoundtableHandoff handoff) {
        var response = RoundtableAnswer.readObject(raw);
        format = "INVALID";
        if (!targeted() || response == null || !response.containsKey("corrections")) {
            var full = handoff.parse(phase, raw);
            boolean proposal = "PROPOSAL".equals(phase);
            Object submitted = proposal ? raw : map(response).get("answer");
            if (revision != null && !revision.permits(full, submitted)) {
                return RoundtableAnswer.malformed(raw, "补答须保留初稿正文的结构、类型和所有无需精简的值");
            }
            if (proposal || !full.fields().isEmpty()) format = "FULL";
            return full;
        }
        var values = map(response, "corrections");
        if (response.size() != 1 || !values.keySet().equals(requested.keySet())) {
            return RoundtableAnswer.malformed(raw, "补答字段和本轮缺项不一致，请核对两次答复");
        }
        Object answer = originalAnswer;
        if (requestsText()) {
            answer = revision.apply(values);
            if (answer == null) return RoundtableAnswer.malformed(raw, "精简后的正文各项须为非空文本");
        }
        if ("PROPOSAL".equals(phase)) {
            String body = (String) answer;
            if (body.length() > RoundtableAnswer.MAX_OUTPUT) return RoundtableAnswer.malformed(raw, "合并后的提案超出可核对范围");
            format = "FIELDS";
            return handoff.parse(phase, body);
        }
        return mergeOpinions(raw, handoff, values, answer);
    }

    private RoundtableAnswer mergeOpinions(String raw, RoundtableHandoff handoff, Map<String, Object> values, Object answer) {
        boolean critique = "CRITIQUE".equals(phase);
        String collection = critique ? "assessments" : "decisions";
        var items = new ArrayList<>(objects(originalFields.get(collection)));
        var combined = obj("roundtable", phase, "answer", answer, collection, items);
        var positions = RoundtableVerdicts.positions(originalFields);
        if (handoff.verdicts() != null) combined.put("verdicts", positions);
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
            } else if (handoff.verdicts() != null && handoff.verdicts().labels().contains(key)) {
                positions.put(key, value);
            } else if (!key.startsWith("T")) {
                combined.put(key, value);
            }
        }
        // 使用普通完整答复的校验入口重新绑定全部证据，模型提供的内容不能改变来源或证据编号。
        var parsed = handoff.parse(phase, RoundtableAnswer.body(combined));
        if (parsed.fields().isEmpty()) return RoundtableAnswer.malformed(raw, "合并后的补答超出可核对范围，请核对原件");
        // 逐项取舍可以独立成立，正文缺项时也需保留按字段合并的依据。
        if (parsed.hasBody() || handoff.verdicts() != null) format = "FIELDS";
        if (!parsed.hasBody()) {
            // 缺少正文时展示模型实际提交的补答，内部重组的对象包含平台绑定的证据编号。
            return new RoundtableAnswer(raw, parsed.fields(), parsed.gaps(), false);
        }
        return parsed;
    }

    Map<String, Object> receipt() {
        var result = obj("requested", List.copyOf(requested.keySet()));
        if (!textLimits.isEmpty()) result.put("textLimits", textLimits);
        if (!format.isEmpty()) result.put("format", format);
        return result;
    }
}
