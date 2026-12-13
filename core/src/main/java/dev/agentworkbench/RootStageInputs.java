package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import static dev.agentworkbench.Json.*;

/**
 * 普通原生根阶段只读取原运行的固定提示和授权，消费时重新核对核心账本。
 */
final class RootStageInputs {
    private static final List<String> EXECUTION_SOURCE = List.of("taskExecutionId", "dispatchActionId", "workspaceWriteLeaseId");
    private static final List<String> RUN_SOURCE = List.of("id", "taskId", "rootTaskId", "projectId", "stage", "kind", "role", "readOnly",
        "workspace", "inputVersion", "routeId", "routeVersion", "engine", "model", "provider", "permissions", "profileVersions");
    private final ExecutionStore store;
    private final ObjectMapper mapper;
    private final String taskId;
    private final String runId;
    private final Map<String, Object> stage;
    private final Map<String, Object> taskAuthority;
    private final Map<String, Object> runAuthority;
    private final String originalPrompt;
    private final Callable<String> currentPrompt;
    private final Callable<String> safePrompt;
    private final SourceAnalysisService.Prepared source;

    RootStageInputs(ExecutionStore store, WorkbenchCatalog catalog, ObjectMapper mapper, String taskId, String runId,
                    Map<String, Object> stage, String originalPrompt, Callable<String> currentPrompt) {
        this(store, mapper, taskId, runId, stage, originalPrompt, currentPrompt, () -> catalog.redact(originalPrompt), null);
    }

    RootStageInputs(ExecutionStore store, ObjectMapper mapper, String taskId, String runId, Map<String, Object> stage,
                    String originalPrompt, Callable<String> currentPrompt, Callable<String> safePrompt, SourceAnalysisService.Prepared source) {
        this.store = store; this.mapper = mapper; this.taskId = taskId; this.runId = runId;
        this.stage = copy(stageIdentity(stage)); this.originalPrompt = originalPrompt; this.currentPrompt = currentPrompt;
        this.safePrompt = safePrompt;
        this.source = source;
        synchronized (store) {
            this.taskAuthority = copy(taskAuthority(store.get("task", taskId)));
            this.runAuthority = copy(runAuthority(store.get("agentRun", runId)));
        }
    }

    /**
     * 输入版本代表派发前事实，文件写入与预算、心跳更新不改变固定输入。
     */
    Map<String, Object> read(Map<String, Object> lease) {
        synchronized (store) {
            if (!store.healthy()) throw new ApiException(503, "持久存储不可用，停止读取阶段输入");
            if (lease == null || !"operation".equals(str(lease, "operationKind"))
                    || !Set.of("MODEL", "REVIEW").contains(str(lease, "operationType"))) throw invalid();
            Map<String, Object> liveLease = store.get("workerLease", text(lease, "id"));
            for (String field : List.of("id", "operationKind", "operationType", "operationId", "taskId", "projectId", "agentRunId",
                    "workerId", "epoch", "claimDigest", "workingDirectory")) {
                if (!Objects.equals(lease.get(field), liveLease.get(field))) throw invalid();
            }
            if (!"ACTIVE".equals(str(liveLease, "state"))) throw invalid();
            try {
                if (!Instant.now().isBefore(Instant.parse(text(liveLease, "expiresAt")))) throw invalid();
            } catch (DateTimeParseException exception) { throw invalid(); }

            Map<String, Object> task = store.get("task", taskId), run = store.get("agentRun", runId);
            Map<String, Object> operation = store.get("operation", text(lease, "operationId"));
            if (!"RUNNING".equals(str(task, "state")) || !bool(map(task, "contract"), "confirmed", false)
                    || bool(map(task, "collaboration"), "enabled", false) || !map(task, "workflow").isEmpty()
                    || !"RUNNING".equals(str(run, "state")) || !"DISPATCHED".equals(str(operation, "state"))
                    || !Set.of("CODEX", "CLAUDE").contains(str(run, "engine"))
                    || !taskId.equals(str(run, "taskId")) || !taskId.equals(str(run, "rootTaskId"))
                    || !runId.equals(str(lease, "agentRunId")) || !runId.equals(str(operation, "agentRunId"))
                    || !taskId.equals(str(lease, "taskId")) || !taskId.equals(str(operation, "taskId"))
                    || !text(task, "projectId").equals(text(run, "projectId")) || !text(task, "projectId").equals(text(lease, "projectId"))
                    || !text(operation, "id").equals(text(run, "operationId"))
                    || !text(stage, "id").equals(text(run, "stage")) || !text(stage, "id").equals(text(operation, "stage"))
                    || !text(stage, "kind").equals(text(run, "kind")) || !text(stage, "role").equals(text(run, "role"))
                    || !Objects.equals(stage.get("readOnly"), run.get("readOnly"))
                    || !str(lease, "operationType").equals(str(operation, "kind"))
                    || !("REVIEW".equals(str(stage, "kind")) ? "REVIEW" : "MODEL").equals(str(operation, "kind"))
                    || store.hasUnknownEffects(taskId)) throw invalid();
            for (String field : List.of("subtaskId", "parentRunId", "workflowRunId", "workflowNodeId", "workflowNodeAttemptId", "agentDefinitionTrialId")) {
                if (!str(run, field).isBlank() || !str(operation, field).isBlank() || !str(lease, field).isBlank()) throw invalid();
            }
            for (Map<String, Object> source : List.of(run, operation, lease, liveLease)) {
                for (String field : EXECUTION_SOURCE) if (!Objects.equals(task.get(field), source.get(field))) throw invalid();
                store.requireActiveTaskExecution(task, source);
            }
            if (!text(lease, "id").equals(text(operation, "workerLeaseId")) || !text(lease, "workerId").equals(text(operation, "workerId"))
                    || num(lease, "epoch", -1) != num(operation, "workerEpoch", -2)
                    || !text(lease, "id").equals(text(run, "workerLeaseId")) || !text(lease, "workerId").equals(text(run, "workerId"))
                    || num(lease, "epoch", -1) != num(run, "workerEpoch", -2)) throw invalid();
            if (!equalJson(taskAuthority, taskAuthority(task)) || !equalJson(runAuthority, runAuthority(run))) throw invalid();
            requireStage(task);
            requireRoute(task, run);
            if (!equalJson(CollaborationPolicy.rootPermissions(task, stage), map(run, "permissions"))) throw invalid();
            List<Map<String, Object>> profileVersions = profiles(task).stream().map(profile -> obj("id", profile.get("id"), "version", profile.get("version"))).toList();
            if (!equalJson(profileVersions, run.get("profileVersions"))) throw invalid();

            String workspace = text(run, "workspace");
            if (!ExecutionNodes.samePath(workspace, text(operation, "target"))
                    || !ExecutionNodes.samePath(workspace, text(operation, "workingDirectory"))
                    || !ExecutionNodes.samePath(workspace, text(lease, "workingDirectory"))
                    || !"REVIEW".equals(str(stage, "kind")) && !ExecutionNodes.samePath(workspace, text(task, "workspace"))) throw invalid();
            String renderedPrompt;
            try {
                if (!originalPrompt.equals(currentPrompt.call())) throw invalid();
                renderedPrompt = safePrompt.call();
            } catch (ApiException exception) { throw exception; }
            catch (Exception exception) { throw new ApiException(409, "阶段输入无法重新核对，停止读取"); }
            Map<String, Object> identity = obj("projectId", task.get("projectId"), "taskId", taskId, "agentRunId", runId,
                "taskExecutionId", run.get("taskExecutionId"), "dispatchActionId", run.get("dispatchActionId"),
                "stageId", stage.get("id"), "kind", stage.get("kind"), "role", stage.get("role"), "readOnly", stage.get("readOnly"),
                "inputVersion", text(run, "inputVersion"), "routeId", run.get("routeId"), "routeVersion", run.get("routeVersion"),
                "engine", run.get("engine"), "permissions", run.get("permissions"));
            Map<String, Object> input = obj("identity", identity, "prompt", renderedPrompt);
            if (source != null) input.put("source", source.nativeStageInputFacts(text(operation, "id")));
            return copy(input);
        }
    }

    /**
     * 修复阶段由本次修复轮次派生，审查与预留预算路径不依赖界面当前阶段。
     */
    private void requireStage(Map<String, Object> task) {
        if ("REPAIR".equals(str(stage, "kind"))) {
            Map<String, Object> repair = obj("id", "repair-" + num(task, "repairRounds", 0), "kind", "REPAIR", "role", "developer", "readOnly", false);
            if (num(task, "repairRounds", 0) < 1 || !equalJson(stage, stageIdentity(repair))) throw invalid();
            return;
        }
        List<Map<String, Object>> matches = objects(task.get("plan")).stream().filter(value -> str(stage, "id").equals(str(value, "id"))).toList();
        if (matches.size() != 1 || !equalJson(stage, stageIdentity(matches.getFirst()))) throw invalid();
    }

    private void requireRoute(Map<String, Object> task, Map<String, Object> run) {
        Map<String, Object> route = map(task, "routeSnapshot"), liveRoute = store.find("route", str(task, "routeId"));
        if (liveRoute == null || !bool(liveRoute, "enabled", false) || !BudgetPolicy.matchesLocks(route, map(task, "locks"))
                || !text(route, "id").equals(text(task, "routeId")) || !text(route, "id").equals(text(run, "routeId"))
                || num(route, "version", -1) != num(run, "routeVersion", -2)) throw invalid();
        for (String field : List.of("engine", "model", "provider")) if (!Objects.equals(route.get(field), run.get(field))) throw invalid();
    }

    private Map<String, Object> taskAuthority(Map<String, Object> task) {
        // 旧任务也必须与原根尝试和派发时冻结的策略一致。
        Map<String, Object> execution = store.get("taskExecution", text(task, "taskExecutionId"));
        Map<String, Object> action = store.get("dispatchAction", text(task, "dispatchActionId"));
        Object policyVersion = task.getOrDefault("policyVersion", "");
        if (!(policyVersion instanceof String) || !policyVersion.equals(execution.get("policyVersion"))
                || !policyVersion.equals(map(action, "authorization").getOrDefault("policyVersion", ""))) throw invalid();
        Map<String, Object> value = obj("projectId", task.get("projectId"), "workspace", task.get("workspace"), "mode", task.get("mode"),
            "routeId", task.get("routeId"), "routeSnapshot", task.get("routeSnapshot"), "locks", task.get("locks"),
            "contract", task.get("contract"), "profiles", profiles(task), "policyVersion", policyVersion);
        for (String field : EXECUTION_SOURCE) value.put(field, task.get(field));
        return value;
    }

    private Map<String, Object> runAuthority(Map<String, Object> run) {
        Map<String, Object> value = obj();
        for (String field : RUN_SOURCE) value.put(field, run.get(field));
        for (String field : EXECUTION_SOURCE) value.put(field, run.get(field));
        return value;
    }

    private List<Map<String, Object>> profiles(Map<String, Object> task) {
        return objects(task.get("profileSnapshot")).stream().filter(profile -> str(stage, "role").equals(str(profile, "role"))).toList();
    }

    private static Map<String, Object> stageIdentity(Map<String, Object> stage) {
        return obj("id", stage.get("id"), "kind", stage.get("kind"), "role", stage.get("role"),
            "readOnly", bool(stage, "readOnly", true), "permissions", strings(stage.get("permissions")));
    }

    private Map<String, Object> copy(Map<String, Object> value) { return mapper.convertValue(value, new TypeReference<Map<String, Object>>() { }); }
    private boolean equalJson(Object left, Object right) { return Objects.equals(mapper.valueToTree(left), mapper.valueToTree(right)); }

    private static String text(Map<String, Object> value, String field) {
        if (!(value.get(field) instanceof String text) || text.isBlank()) throw invalid();
        return text;
    }

    private static ApiException invalid() { return new ApiException(409, "阶段输入失去原根任务、阶段、路由或 Worker 操作来源"); }
}
