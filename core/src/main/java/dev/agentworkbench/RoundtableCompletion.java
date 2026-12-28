package dev.agentworkbench;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;

/**
 * 同一根运行最多发起一次只读补证。核验结构和引用身份，保留每次答复与尚待核实的问题。
 */
final class RoundtableCompletion {
    private static final Pattern PARAGRAPH_LIMIT = Pattern.compile(
        "(?:圆桌)?每段(?:正文|分析)?\\h*(?:限|最多|不超过)\\h*([1-9][0-9]{0,5})\\h*个?字符?");
    private static final Pattern QUOTED_TEXT = Pattern.compile("“[^”]*”|‘[^’]*’|「[^」]*」|『[^』]*』|\"[^\"]*\"|`[^`]*`");
    private final String phase;
    private final RoundtableHandoff handoff;
    private final int paragraphLimit;
    private final int correctionVersion;
    private final Set<String> pending;
    private Reply first;
    private Reply last;
    private RoundtableCorrection correction;
    private String feedback = "";

    private record Reply(String requestId, int calls, String raw, RoundtableAnswer parsed,
                         Integer longestParagraph, List<String> gaps) { }

    RoundtableCompletion(String phase, RoundtableHandoff handoff, int paragraphLimit) {
        this(phase, handoff, paragraphLimit, 0);
    }

    RoundtableCompletion(String phase, RoundtableHandoff handoff, int paragraphLimit, int correctionVersion) {
        this.phase = phase;
        this.handoff = handoff;
        this.paragraphLimit = paragraphLimit;
        this.correctionVersion = correctionVersion;
        this.pending = new LinkedHashSet<>(handoff.pending());
    }

    /**
     * 只识别根目标中的独立限字指令。跳过块引用、围栏代码和行内引文，有冲突时保留原要求供人核对。
     */
    static int paragraphLimit(String goal) {
        int limit = 0;
        String fence = "";
        for (String line : goal.lines().toList()) {
            String text = line.strip();
            if (!fence.isEmpty()) {
                if (text.startsWith(fence)) fence = "";
                continue;
            }
            if (text.startsWith("```") || text.startsWith("~~~")) {
                fence = text.substring(0, 3);
                continue;
            }
            if (text.startsWith(">")) continue;
            String instructions = QUOTED_TEXT.matcher(text).replaceAll("…");
            for (String sentence : instructions.split("[。；！？]")) {
                var match = PARAGRAPH_LIMIT.matcher(sentence.strip());
                if (!match.matches()) continue;
                int current = Integer.parseInt(match.group(1));
                if (limit != 0 && limit != current) return 0;
                limit = current;
            }
        }
        return limit;
    }

    String instructions() {
        if (handoff.compareByProposal()) return comparisonInstructions();
        String rules = switch (phase) {
            case "PROPOSAL" -> "先从原始资料选出预期不同的两项用例。涉及边界时，取边界本身及越界的第一项。"
                + "正文先写覆盖所有分支的完整修改表达式，再写两项输入、各自代入改法的结果和原始依据。"
                + "逐一核对，预测与任一预期不符时先修正方案。资料缺失时列为待验证项。\n";
            case "CRITIQUE", "SYNTHESIS" -> handoff.sharedSourceReminder() + envelopeInstructions();
            default -> "";
        };
        rules += "若目标指定 JSON 字段，先逐个填写原始事实和判断，严格遵循指定顺序和类型。原程序的实际值与是否通过只取修改前的结果。"
            + "最后在指定的文字字段内写建议与预测，保持原始字段不变。\n";
        if (paragraphLimit > 0) {
            rules += "正文每段最多 " + paragraphLimit + " 字，含空格和标点。JSON 中的文本值分别计长。"
                + "正文开头直接写本阶段结论。已有数值字段、逐项意见中的细节可以省略。\n";
        }
        return rules + "本轮只读。建议尚未运行，推演只写预期，声称已验证须有同版执行回执。\n";
    }

    private String proposalInstructions() {
        if (handoff.trackSourceReceipts()) {
            return "按目标指定的格式独立提案。说明用三句：第一句写修改后的完整表达式，含各分支条件和计算式。"
                + "第二句写来源及改前错误。第三句列两项预期不同的输入及其代入新表达式的预测。"
                + "涉及边界时取边界值和越界后的第一项，核对条件和计算起点。\n";
        }
        return "按目标指定的格式独立提交提案。若指定 JSON，整个回复只含用户要求的一个 JSON 对象。"
            + "在指定的分析字段内先写完整改法，包含所有分支，再引用原始依据。涉及边界时，取边界值和越界后的第一项，分支条件和计算起点都要核对。"
            + "对每项先从源码抄出原式，逐步代入，再按规则算预期，核对改法。只陈述有原始依据的结果。\n";
    }

    private String critiqueInstructions() {
        if (handoff.trackVerdicts()) {
            return """
                answer 按目标原字段填写，纯文本用字符串。说明先写“各提案共用哪些 S，同源只计一次”，再写主要分歧。
                分别检验 P1、P2、P3。quote 逐字复制该提案的改法。source 填覆盖本提案的直接依据 S 编号，BASELINE 仅代表改前命令，文件按 FILE 的 path 选择，缺证填 UNKNOWN。
                每项 test 采用“输入，规则预期，提案改后的完整步骤，预测结果，成立条件或反例”。挑能使候选改法得出不同结果的输入。涉及边界时逐项检查边界和越过边界后的第一项。
                只修改条件的提案仍沿用旧分支的计算式。已修改计算式的提案必须按新式推演。区分提案原话与自己补充的假设，推演不算执行结果。
                """;
        }
        if (handoff.trackSourceReceipts()) {
            return """
                answer 按用户指定字段填写，纯文本任务用字符串。说明写两句：哪些 P 共用哪些 S、同源只计一次；哪项改法有遗漏或矛盾。
                quote 逐字复制对应提案 output 中的改法。source 填直接依据的 S 编号，须列有该提案。BASELINE 只记录改前执行，文件按 FILE 的 path 选择。缺证填 UNKNOWN。
                三项 test 分别检验同一输入，优先取越过边界后的第一项。每项写清规则预期、提案原式代入过程、预测、是否相符。
                若提案只改条件，先代入源码中保留的计算式，再核对提案声称的数值。缺少分支时注明假设和遗漏。不要把自己的修正当成原提案。
                """;
        }
        return """
            answer 按用户指定字段填写，纯文本任务用字符串。共用来源及其对独立证据数量的影响须写在 answer 的分析字段内，再写主要分歧。
            每项 quote 从对应提案 output 逐字复制一小段建议，保留标点和空格。source 只填一个 S 编号，须列有该提案。缺证填 UNKNOWN。
            在 test 中针对这份提案改法举反例。先从原始资料独立计算预期，再将同一输入代入提案。若提案只改条件，须代入沿用原式的分支。写清哪个分支成立或仍有错，缺少改法时说明后果。核实原式时从源码代入，逐步复算各方给出的数值。
            """;
    }

    private String synthesisInstructions() {
        if (handoff.trackVerdicts()) {
            return """
                answer 按目标原字段填写，纯文本用字符串。说明给出完整方案和依据，点名主要分歧。
                逐条核对 crossChecks 中标有 label 的质疑。verdicts 的键逐字使用 label。每一项取舍回答“该质疑对这份提案的判断成立吗”。成立填 ACCEPT，判断错误填 REJECT，证据不足填 VERIFY。
                逐项复算提案改法。若质疑用改前结果指代改后的预测，应驳回该质疑；只改条件时仍须核对保留的原式。decisions 中每条 reason 按 C 编号点名对应的 P，写明复算依据和取舍，保留少数异议。
                recommendation 写明各分支和依据。counterexample 给出能推翻建议的具体输入和预期，unknowns 列待验证项及核对方法。
                """;
        }
        if (handoff.trackSourceReceipts()) {
            return """
                answer 按用户指定字段填写，纯文本任务用字符串。说明写两句：采用的完整改法和依据；仍有争议或遗漏的提案。
                逐项读 crossChecks。每条 reason 写明该 C 对哪个 P 的主张、复算及采纳或驳回原因。检查仅改条件时保留的原式，指出质疑者替提案补出的假设。保留少数异议。
                recommendation 给出所有分支和依据。counterexample 用“若输入…实际结果偏离…，则推翻…”给出判错条件。unknowns 列出尚未执行的检查和验证方法。原件已明确的事实无需再假设。
                """;
        }
        return """
            answer 严格按用户指定字段填写，纯文本任务用字符串。在说明中点名存在分歧、缺少具体改法或依据不足的提案。
            逐份查看 P1、P2、P3 的 output 及其 crossChecks。将同一输入的各方说法与原式、规则逐项对照。各 C 编号的 reason 写明针对哪个 P 编号、复算过程及采纳或驳回原因。保留少数异议和待核实意见。
            recommendation 写完整分支及依据。counterexample 直接检验你推荐的新方案，列出可能出错的输入、建议式代入过程、预期及可推翻建议的实际结果。涉及边界时须检验越界后的分支。unknowns 写待执行的验证或待确认的偏好。
            """;
    }

    private String comparisonInstructions() {
        String rules = switch (phase) {
            case "PROPOSAL" -> proposalInstructions();
            case "CRITIQUE" -> handoff.sharedSourceReminder() + """
                交回一个 JSON 对象，格式为 {"answer":{},"roundtable":"CRITIQUE","assessments":[{"proposal":"P1","quote":"短引","test":"检验","source":"UNKNOWN"},{"proposal":"P2","quote":"短引","test":"检验","source":"UNKNOWN"},{"proposal":"P3","quote":"短引","test":"检验","source":"UNKNOWN"}]}。
                """ + critiqueInstructions();
            case "SYNTHESIS" -> synthesisFormat() + synthesisInstructions();
            default -> "";
        };
        if (paragraphLimit > 0) {
            rules += "正文每段最多 " + paragraphLimit + " 字，含空格和标点。JSON 的文本值分别计长，逐项意见写入对应字段。\n";
            if (handoff.trackSourceReceipts() && paragraphLimit >= 30) {
                rules += "说明尽量在 " + (paragraphLimit * 2 / 3) + " 字内写完，省去已有数值字段和逐项意见的重复内容。\n";
            }
        }
        rules += "本轮只读，建议尚待执行。原程序的实际结果只取修改前的事实。若目标指定 JSON 字段，按要求的顺序和类型先写事实，再在指定文本字段内写结论。\n";
        if ("PROPOSAL".equals(phase)) {
            return rules + "若用户要求 JSON，从左花括号开始，右花括号结束，全部说明写入指定字段。\n";
        }
        return rules + "只返回一个 JSON 对象，以 {\"answer\": 开头，最后一个右花括号后立即结束。\n";
    }

    private String synthesisFormat() {
        var format = obj("answer", Map.of(), "roundtable", "SYNTHESIS");
        if (handoff.verdicts() != null) {
            var fields = obj();
            for (String key : handoff.verdicts().labels()) fields.put(key, "取舍");
            format.put("verdicts", fields);
        }
        format.put("decisions", List.of("C1", "C2", "C3").stream()
            .map(critique -> obj("critique", critique, "reason", "理由")).toList());
        format.put("recommendation", "建议");
        format.put("counterexample", "反证");
        format.put("unknowns", "未知");
        return "交回一个 JSON 对象，格式为 " + RetrievalLedger.json(format) + "。\n";
    }

    private String envelopeInstructions() {
        String format = switch (phase) {
            case "CRITIQUE" -> """
                顶层格式为 {"answer":{},"roundtable":"CRITIQUE","assessments":[{"proposal":"P1","quote":"短引","test":"检验","source":"UNKNOWN"},{"proposal":"P2","quote":"短引","test":"检验","source":"UNKNOWN"},{"proposal":"P3","quote":"短引","test":"检验","source":"UNKNOWN"}]}。
                answer 的说明写明共用来源如何影响独立依据数量，再写主要分歧。quote 摘对应提案 output 中描述改法的连续短句，保留标点和空格。
                source 选 proposals 包含该提案的 S 编号，缺证填 UNKNOWN。其他对照资料可写入 test。
                test 独立查原始规则或测试中预期不同的另一个样例，抄清输入和正确预期，再代入刚引用的改法。缺少原件时说明待核实条件。结果一致时写成立条件，不一致时指出有误的分支。
                对每份提案区分现状和改法。只写了现状的，指出还缺哪个分支以及缺失会影响的用例。给出改法的，用同一输入分别计算建议值和规则预期。
                """;
            case "SYNTHESIS" -> """
                顶层格式为 {"answer":{},"roundtable":"SYNTHESIS","decisions":[{"critique":"C1","reason":"理由"},{"critique":"C2","reason":"理由"},{"critique":"C3","reason":"理由"}],"recommendation":"改法","counterexample":"反证","unknowns":"未知"}。
                reason 按编号核对该质疑原文中的计算、条件和异议。用提案本身复算来说明采纳、驳回或待核实的依据。不能用多数意见抹去分歧。
                顶层再用三个字符串 recommendation、counterexample、unknowns 分别写明完整改法和依据、能推翻改法的输入及预期、未知及核验方法。保留少数异议，用户偏好列为待确认事项。
                recommendation 给出覆盖所有分支的表达式或步骤。有原始用例时选预期不同的两项输入，分别代入建议，不符合时纠正建议和 answer。
                纠正与原始规则矛盾的意见。unknowns 写明仍需实际执行的检查和预期结果，用户偏好交由用户确认。
                """;
            default -> "";
        };
        if (format.isEmpty()) return format;
        return "交回一个 JSON 对象。第一个字段 answer 就是交给用户的答复。若目标要求 JSON，先写 \"answer\":{...}，"
            + "与用户指定的字段名、类型和数量逐项对齐，在对象内给出简短判断。若要求纯文本，answer 填字符串。\n" + format
            + "将格式中的占位内容替换为实际判断。roundtable 是固定字符串。最后一个右花括号后立即结束。\n";
    }

    Map<String, Object> check(String output, String requestId, int calls, Map<String, Object> budget) {
        var parsed = correction == null ? handoff.parse(phase, output) : correction.resolve(output, handoff);
        var gaps = new ArrayList<>(parsed.gaps());
        Integer longest = null;
        if (paragraphLimit > 0 && parsed.hasBody()) {
            longest = parsed.longestParagraph();
            if (longest > paragraphLimit) {
                gaps.add("正文最长一段有 " + longest + " 字，超过 " + paragraphLimit + " 字上限。请精简文字，保留原字段、数据和关键依据。");
            }
        }
        last = new Reply(requestId, calls, output, parsed, longest, gaps);
        if (first != null) return Map.of();
        first = last;
        if (gaps.isEmpty()) return Map.of();
        if (BudgetPolicy.developmentAvailable(budget) == 0) {
            pending.add("开发额度已用尽，保留当前答复和缺项，待核实");
            return Map.of();
        }
        if (correctionVersion >= 1 && correctionVersion <= 4) {
            int shortenTo = longest != null && longest > paragraphLimit ? paragraphLimit : 0;
            correction = RoundtableCorrection.prepare(phase, output, parsed, shortenTo, correctionVersion, handoff.verdicts());
        }
        String problems = String.join("\n", gaps) + handoff.quoteReminder(gaps);
        feedback = correction == null || !correction.targeted()
            ? "本轮仅一次只读补证。保留已有效的意见，修正以下缺项后按原格式交回完整答复。\n" + problems + "\n" + instructions()
            : "本轮仅一次只读补证。只补以下缺项。\n" + problems + "\n" + correction.instructions(paragraphLimit);
        var decision = obj("followupPrompt", feedback);
        if (correctionVersion >= 3 && correction != null) correction.constrainFields(decision);
        return decision;
    }

    void attach(Map<String, Object> evidence, Map<String, Object> reads, int calls, RequestObservation observer) {
        var record = obj("schemaVersion", 1, "phase", phase, "independentSupportStatus", "UNVERIFIED",
            "targets", handoff.targets(), "sources", handoff.sources(), "sourceAccess", handoff.sourceAccess(),
            "fileReads", reads, "followupCalls", 0);
        if (!handoff.comparison().isEmpty()) record.put("comparison", handoff.comparison());
        List<String> gaps = new ArrayList<>();
        boolean passed = "PASSED".equals(evidence.get("status"));
        if (!passed) gaps.add("本阶段未取得成功回执");
        if (first == null) {
            gaps.add("缺少经核对的完整模型答复，请核对原始运行");
        } else {
            record.put("initialRequestId", first.requestId());
            record.put("initialOutput", observer.redactCompletion(first.raw()));
            record.put("initialGaps", first.gaps());
            if (paragraphLimit > 0) {
                var lengths = obj("limit", paragraphLimit);
                if (first.longestParagraph() != null) lengths.put("initialLongest", first.longestParagraph());
                if ((feedback.isEmpty() || first != last) && last.longestParagraph() != null) {
                    lengths.put("finalLongest", last.longestParagraph());
                }
                record.put("paragraphCheck", lengths);
            }
            record.put("followupCalls", Math.max(0, calls - first.calls()));
            if (!feedback.isEmpty()) record.put("feedback", observer.redactCompletion(feedback));
            if (correction != null && correction.targeted()) record.put("correction", correction.receipt());
            if (!feedback.isEmpty() && first == last) {
                gaps.add("补证尚未取得完整答复，保留首次意见");
            } else {
                record.put("finalRequestId", last.requestId());
                record.put("finalOutput", first == last ? record.get("initialOutput") : observer.redactCompletion(last.raw()));
            }
            RoundtableAnswer parsed = last.parsed();
            gaps.addAll(last.gaps());
            record.putAll(observer.redactDiscussion(parsed.fields()));
            if (passed && correction != null && correction.retainInitialAnswer()) {
                evidence.put("output", observer.redactCompletion(first.parsed().answer()));
                record.put("retainedInitialAnswer", true);
                gaps.add("补答未采用，正文沿用初稿，原缺项仍需核对");
            } else if (passed) {
                evidence.put("output", observer.redactCompletion(parsed.answer()));
            }
            if (first != last && !gaps.isEmpty() && !"PROPOSAL".equals(phase)) {
                retainUnresolved(record, observer.redactDiscussion(first.parsed().fields()));
            }
        }
        for (var entry : objects(record.get("assessments"))) {
            if ("UNKNOWN".equals(entry.get("source"))) pending.add(str(entry, "proposal") + " 的质疑缺少已核验来源");
        }
        if ("PROPOSAL".equals(phase) && reads.isEmpty()) pending.add("提案缺少同版文件完整读取回执");
        if (handoff.verdicts() != null) handoff.verdicts().addPending(record, pending);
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
        if (initial.containsKey("verdicts")) {
            var missing = RoundtableVerdicts.omitted(objects(initial.get("verdicts")), record);
            if (!missing.isEmpty()) unresolved.put("verdicts", missing);
        }
        for (String field : List.of("recommendation", "counterexample", "unknowns")) {
            if (initial.containsKey(field) && !record.containsKey(field)) unresolved.put(field, initial.get(field));
        }
        if (!unresolved.isEmpty()) record.put("unresolvedDraft", unresolved);
    }
}
