package dev.agentworkbench;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;

/**
 * 外部等待诊断只复制已知身份和分段观察，不带入工具参数或凭据。
 */
public final class ExternalWaitDiagnostics {
    private static final List<String> SOURCE_STRINGS = List.of("rootTaskId", "taskExecutionId", "dispatchActionId", "workspaceWriteLeaseId",
        "agentRunId", "modelRequestId", "toolCallId", "actorKind", "teamId", "subtaskId", "parentRunId", "definitionId",
        "workflowRunId", "workflowNodeId", "workflowNodeAttemptId", "sessionId", "workerLeaseId", "workerId", "executionNodeId",
        "repositoryBindingId", "deployment", "processStartedAt", "operationId", "serverId", "serverIdentity",
        "agentDefinitionTrialId", "candidateId", "candidateDigest");
    private static final List<String> SOURCE_NUMBERS = List.of("definitionVersion", "bindingVersion", "depth", "workerEpoch", "executorPid", "corePid");

    private ExternalWaitDiagnostics() { }

    public static Map<String, Object> source(Map<String, Object> original) {
        Map<String, Object> source = obj("taskId", str(original, "taskId"), "projectId", str(original, "projectId"));
        for (String field : SOURCE_STRINGS) if (original.get(field) != null) source.put(field, str(original, field));
        for (String field : SOURCE_NUMBERS) {
            if (original.get(field) instanceof Number value && value.doubleValue() == value.longValue()) source.put(field, value.longValue());
        }
        return Collections.unmodifiableMap(source);
    }

    public static Map<String, Object> segment(String scope, String capturedAt, String coverage, List<Map<String, Object>> items, int limit) {
        List<Map<String, Object>> returned = items.stream().limit(limit).toList();
        return obj("scope", scope, "capturedAt", capturedAt, "coverage", coverage, "total", items.size(),
            "returned", returned.size(), "hasMore", items.size() > returned.size(), "items", returned);
    }

    static Map<String, Object> recordedProcess(Map<String, Object> original) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String field : List.of("id", "sessionId", "processStartedAt", "origin", "role", "observedFromStartedAt", "recordedAt")) result.put(field, str(original, field));
        for (String field : List.of("pid", "observedFromPid")) result.put(field, number(original, field));
        return result;
    }

    static long number(Map<String, Object> original, String field) {
        return original.get(field) instanceof Number value ? value.longValue() : 0;
    }
}
