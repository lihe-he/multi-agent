package dev.agentworkbench;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;

/**
 * 审计协作阶段的原始提案回执与相同输出，并在证据缺口可补齐时触发单次受控反思核查。
 */
final class WorkflowReflectionGate {
    /**
     * 显式声明存在未证实证据、需要补充核查的标记。
     */
    static final String UNVERIFIED_MARKER = "[NEEDS_EVIDENCE]";

    private WorkflowReflectionGate() { }

    /**
     * 只统计原始回执与不同输出；不同文字不证明事实来源独立。
     */
    static Map<String, Object> auditAncestors(ExecutionStore store, List<Map<String, Object>> ancestorAttempts) {
        Map<String, String> evidenceByAttempt = new LinkedHashMap<>();
        Set<String> proposalEvidenceIds = new LinkedHashSet<>();
        Set<String> proposalOutputDigests = new LinkedHashSet<>();
        for (Map<String, Object> source : ancestorAttempts) {
            String attemptId = str(source, "id");
            String evidenceId = str(source, "evidenceId");
            Map<String, Object> evidence = store.find("evidence", evidenceId);
            if (attemptId.isBlank() || evidenceId.isBlank() || evidence == null || !"PASSED".equals(str(evidence, "status"))
                    || str(evidence, "output").isBlank() || !attemptId.equals(str(evidence, "workflowNodeAttemptId"))
                    || str(source, "workflowRunId").isBlank() || !str(source, "workflowRunId").equals(str(evidence, "workflowRunId"))
                    || str(source, "agentRunId").isBlank() || !str(source, "agentRunId").equals(str(evidence, "agentRunId"))) {
                throw new ApiException(409, "前置节点缺少已验证的原始证据：" + str(source, "nodeId"));
            }
            String previous = evidenceByAttempt.putIfAbsent(attemptId, evidenceId);
            if (previous != null) {
                if (!previous.equals(evidenceId)) {
                    throw new ApiException(409, "同一前置尝试引用了不同证据：" + str(source, "nodeId"));
                }
                continue;
            }
            Map<String, Object> node = map(source, "node");
            if ("PROPOSAL".equals(str(node, "kind"))) {
                proposalEvidenceIds.add(evidenceId);
                proposalOutputDigests.add(normalizedOutputDigest(str(evidence, "output")));
            }
        }
        return obj(
            "validatedAncestorCount", evidenceByAttempt.size(),
            "validatedAttemptIds", new ArrayList<>(evidenceByAttempt.keySet()),
            "proposalNodeCount", proposalEvidenceIds.size(),
            "proposalEvidenceIds", new ArrayList<>(proposalEvidenceIds),
            "distinctProposalOutputCount", proposalOutputDigests.size(),
            "independentSupportStatus", "UNVERIFIED",
            "duplicateProposalEchoDetected", proposalEvidenceIds.size() > proposalOutputDigests.size()
        );
    }

    /**
     * 判断首次节点输出是否需要且允许在同一现场执行单次补充反思核查。
     */
    static Decision evaluate(Map<String, Object> node, String output, int usedCalls, int maxCalls,
            Map<String, Object> taskBudget, Map<String, Object> ancestorAudit) {
        String trimmed = output == null ? "" : output.trim();
        String kind = str(node, "kind");
        boolean explicitGap = unresolved(trimmed);
        boolean duplicateEcho = Set.of("CRITIQUE", "SYNTHESIS", "REFLECT").contains(kind)
            && bool(ancestorAudit, "duplicateProposalEchoDetected", false);
        if (!explicitGap && !duplicateEcho) {
            return new Decision(false, "", "");
        }
        if (usedCalls >= maxCalls) {
            return new Decision(false, "NODE_CALL_LIMIT_REACHED", "");
        }
        if (!BudgetPolicy.acquire(new LinkedHashMap<>(taskBudget), false)) {
            return new Decision(false, "ROOT_DEVELOPMENT_BUDGET_EXHAUSTED", "");
        }
        String reason = explicitGap ? "UNVERIFIED_EVIDENCE_MARKER" : "DUPLICATE_PROPOSAL_ECHO_UNADDRESSED";
        String followupPrompt = buildFollowupPrompt(node, trimmed, reason, ancestorAudit);
        return new Decision(true, reason, followupPrompt);
    }

    static boolean unresolved(String output) {
        return output != null && output.contains(UNVERIFIED_MARKER);
    }

    /**
     * 模型只接收审计统计，原文和回执编号由节点声明的直接输入提供。
     */
    static Map<String, Object> promptAudit(Map<String, Object> audit) {
        Map<String, Object> summary = new LinkedHashMap<>(audit);
        summary.remove("validatedAttemptIds");
        summary.remove("proposalEvidenceIds");
        return summary;
    }

    private static String buildFollowupPrompt(Map<String, Object> node, String firstOutput, String reason,
            Map<String, Object> ancestorAudit) {
        String clipped = firstOutput.substring(0, Math.min(4000, firstOutput.length()));
        return "\n\n【反思核查轮次】上一轮输出触发证据完整性自检（原因：" + reason + "）。"
            + "\n前置原始提案回执审计（不证明事实来源独立）：" + promptAudit(ancestorAudit)
            + "\n上一轮草稿摘要：\n" + clipped
            + "\n请在不超出当前权限的前提下读取或检索真实项目文件核实未决假设："
            + "\n1. 若找到原始代码或文档依据，给出明确路径与结论，并移除 " + UNVERIFIED_MARKER + " 标记；"
            + "\n2. 若前置提案存在重复转述同一猜测，明确指出重复来源，不得将转述计为独立证据；"
            + "\n3. 若现场确实缺少依据，请保留 " + UNVERIFIED_MARKER + " 标记，明确列出未证实项与阻塞条件，严禁编造证据。阶段节点：" + str(node, "id");
    }

    private static String normalizedOutputDigest(String text) {
        String normalized = text == null ? "" : text.trim().replaceAll("\\s+", " ");
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception exception) {
            throw new IllegalStateException("无法计算证据内容摘要", exception);
        }
    }

    /**
     * 节点证据自检结果。
     */
    record Decision(boolean shouldReflect, String reason, String followupPrompt) { }
}
