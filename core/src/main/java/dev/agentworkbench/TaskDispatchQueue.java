package dev.agentworkbench;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import static dev.agentworkbench.Json.*;

/**
 * 根任务持久队列。只领取未开始的原动作，已领取的未知结果永不自动重放。
 */
final class TaskDispatchQueue {
    static final String WORKFLOW_GENERATION = "USER_WORKFLOW_GENERATION";
    static final String AGENT_DEFINITION_TRIAL = "USER_AGENT_DEFINITION_TRIAL";
    private static final String INTEGRATION_VALIDATION = "USER_INTEGRATION_VALIDATION";
    static final Set<String> EXECUTION_STATES = Set.of("QUEUED", "RUNNING", "SUCCEEDED", "FAILED", "UNKNOWN", "PAUSED", "CANCELLED", "WAITING_INPUT");
    static final Set<String> ACTION_STATES = Set.of("PENDING", "CLAIMED", "SETTLED", "WITHDRAWN", "UNKNOWN");
    private static final List<String> ROOT_AUTHORIZATION_FIELDS = List.of("contract", "execution", "workspaceSelection", "routeId",
        "routeSnapshot", "locks", "mcpAuthorization", "collaboration", "policyVersion", "retrievalSelection",
        "stagePromptVersion", "roundtableHandoffVersion", "roundtableParagraphLimit", "roundtableCorrectionVersion", "integrationValidation");
    static final int MAX_ACTIVE_TERMINALS = 4;
    private final ExecutionStore store;
    private final WorkspaceWriteLedger workspaceWrites;
    private final Supplier<Map<String, Object>> writerIdentity;

    TaskDispatchQueue(ExecutionStore store) { this(store, null, Map::of); }

    TaskDispatchQueue(ExecutionStore store, WorkspaceWriteLedger workspaceWrites, Supplier<Map<String, Object>> writerIdentity) {
        this.store = store; this.workspaceWrites = workspaceWrites; this.writerIdentity = writerIdentity;
    }

    Map<String, Object> enqueue(String taskId, String trigger, Consumer<Map<String, Object>> edit) {
        return enqueue(taskId, trigger, edit, Map.of());
    }

    /**
     * 用户确认的撤销预览与新根动作同事务排队，避免只消费预览而没有执行编号。
     */
    Map<String, Object> enqueue(String taskId, String trigger, Consumer<Map<String, Object>> edit, Map<String, List<Map<String, Object>>> related) {
        return enqueue(taskId, trigger, edit, related, null);
    }

    /**
     * 验证任务、候选反链与首次派发同事务落库，不留下可单独批准或重放的草稿。
     */
    void enqueueIntegrationValidation(Map<String, Object> task, Map<String, Object> candidate) {
        enqueue(str(task, "id"), INTEGRATION_VALIDATION, ignored -> {},
            Map.of("repositoryIntegrationCandidate", List.of(candidate)), task);
    }

    private Map<String, Object> enqueue(String taskId, String trigger, Consumer<Map<String, Object>> edit,
            Map<String, List<Map<String, Object>>> related, Map<String, Object> validationTask) {
        synchronized (store) {
            Map<String, Object> task = validationTask == null ? store.get("task", taskId) : validationTask;
            boolean validating = validationTask != null;
            if (validating != task.containsKey("integrationValidation") || validating != INTEGRATION_VALIDATION.equals(trigger)
                    || validating && store.find("task", taskId) != null) {
                throw new ApiException(409, "组合验证只能由原整合候选发起一次独立派发");
            }
            boolean terminalStart = "USER_TERMINAL".equals(trigger);
            boolean generationStart = WORKFLOW_GENERATION.equals(trigger);
            boolean trialStart = AGENT_DEFINITION_TRIAL.equals(trigger);
            if (!Set.of("DRAFT", "PAUSED", "WAITING_INPUT", "FAILED").contains(str(task, "state"))
                    && !(("USER_CHECKPOINT_RESTORE".equals(trigger) || terminalStart || generationStart || trialStart) && "AWAITING_ACCEPTANCE".equals(str(task, "state")))
                    && !((generationStart || trialStart) && "COMPLETED".equals(str(task, "state")))) throw new ApiException(409, "当前任务不能建立新的执行尝试");
            if (store.hasUnknownTaskExecution(taskId) || store.hasUnknownEffects(taskId)) throw new ApiException(409, "根执行或外部效果尚未核对，不能建立新尝试");
            String previousState = str(task, "state"), time = now(), executionId = id(), actionId = id();
            edit.accept(task);
            if (!generationStart && !bool(map(task, "contract"), "confirmed", false)) throw new ApiException(409, "完成约定尚未确认");
            int attempt = store.nextTaskExecutionAttempt(taskId);
            Map<String, Object> execution = obj("id", executionId, "schemaVersion", 1, "taskId", taskId, "rootTaskId", taskId,
                "projectId", task.get("projectId"), "sessionId", task.getOrDefault("sessionId", ""), "attempt", attempt, "trigger", trigger,
                "state", "QUEUED", "createdAt", time, "dispatchActionId", actionId, "sourceTaskState", previousState,
                "policyVersion", task.getOrDefault("policyVersion", ""), "budgetAtEnqueue", new LinkedHashMap<>(map(task, "budget")),
                "contractVersion", num(map(task, "contract"), "version", 1), "authorizationVersion", num(map(task, "execution"), "version", 0));
            if (task.containsKey("workspaceSelection")) execution.put("workspaceSelection", task.get("workspaceSelection"));
            if (task.containsKey("pendingRepair")) execution.put("pendingRepair", task.get("pendingRepair"));
            Map<String, Object> action = obj("id", actionId, "schemaVersion", 1, "kind", "ROOT_TASK", "taskId", taskId,
                "projectId", task.get("projectId"), "sessionId", task.getOrDefault("sessionId", ""), "taskExecutionId", executionId,
                "attempt", attempt, "state", "PENDING", "version", 1, "dispatchCount", 0, "createdAt", time,
                "enqueuedCoreSessionId", store.coreSessionId(), "authorization", authorization(task));
            Map<String, Object> terminal = terminalStart ? terminalStart(task, related, executionId, actionId) : obj();
            if (!terminal.isEmpty()) { execution.put("terminalId", terminal.get("id")); action.put("terminalId", terminal.get("id")); }
            Map<String, Object> generation = generationStart ? generationIntent(task, related, executionId, actionId) : obj();
            if (!generation.isEmpty()) {
                execution.put("workflowGenerationId", generation.get("id")); action.put("workflowGenerationId", generation.get("id"));
                Map<String, Object> original = obj();
                for (String key : List.of("state", "outcome", "error", "stoppedAt")) if (task.containsKey(key)) original.put(key, task.get(key));
                execution.put("beforeWorkflowGeneration", original);
            }
            Map<String, Object> trial = trialStart ? trialIntent(task, related, executionId, actionId) : obj();
            if (!trial.isEmpty()) {
                execution.put("agentDefinitionTrialId", trial.get("id")); action.put("agentDefinitionTrialId", trial.get("id"));
                Map<String, Object> original = obj();
                for (String key : List.of("state", "outcome", "error", "stoppedAt")) if (task.containsKey(key)) original.put(key, task.get(key));
                execution.put("beforeAgentDefinitionTrial", original);
            }
            task.putAll(obj("state", "QUEUED", "taskExecutionId", executionId, "dispatchActionId", actionId, "updatedAt", time));
            task.remove("workspaceWriteLeaseId");
            task.remove("error"); summarize(task, execution, action);
            List<Map<String, Object>> events = new ArrayList<>();
            if (validating) events.add(obj("type", "INTEGRATION_VALIDATION_QUEUED", "message", "在独立副本验证所选组合，沿用原完成约定和剩余预算"));
            if ("USER_APPROVAL".equals(trigger)) events.add(obj("type", "PLAN_APPROVED", "message", "用户确认了完成约定、范围、路由与预算"));
            if ("USER_RESUME".equals(trigger)) events.add(obj("type", "CONTEXT_REFRESHED", "message", "按当前有效记忆重新组装上下文，旧证据保留"));
            events.add(obj("type", "QUEUED", "message", "任务与第 " + attempt + " 次执行已同事务进入持久队列，动作 " + actionId + " 尚未领取"));
            Map<String, List<Map<String, Object>>> records = records(task, execution, action);
            if (!validating && !terminalStart && !generationStart && !trialStart && !Set.of("checkpointRestorePreview").containsAll(related.keySet())) throw new ApiException(400, "根队列包含无效关联记录。");
            if (terminalStart) records.put("terminalSession", List.of(terminal));
            else if (generationStart) records.put("workflowGeneration", List.of(generation));
            else if (trialStart) records.put("agentDefinitionTrial", List.of(trial));
            else records.putAll(related);
            store.commitRecords(records, taskId, events);
            return action;
        }
    }

    /**
     * 原状态、版本、任务指针及冻结授权在同一 owner 锁内复查；竞争失败不产生执行。
     */
    Map<String, Object> claim(String actionId, int expectedVersion, Consumer<Map<String, Object>> preflight) {
        synchronized (store) {
            Map<String, Object> action = store.find("dispatchAction", actionId);
            if (action == null || !"PENDING".equals(str(action, "state")) || num(action, "version", 0) != expectedVersion || num(action, "dispatchCount", -1) != 0) return Map.of();
            Map<String, Object> task = store.get("task", str(action, "taskId")), execution = store.get("taskExecution", str(action, "taskExecutionId"));
            if (!unclaimed(task, execution, action) || !map(action, "authorization").equals(authorization(task))
                    || !Objects.equals(execution.get("pendingRepair"), task.get("pendingRepair"))) {
                waiting(actionId, "原任务状态或冻结授权已变化，请暂停队列并重新确认"); return Map.of();
            }
            if (!str(action, "terminalId").isBlank() && !queuedTerminal(task, execution, action)) {
                waiting(actionId, "原终端启动意图或根归属已变化，当前动作不会领取"); return Map.of();
            }
            if (WORKFLOW_GENERATION.equals(str(execution, "trigger")) && !queuedGeneration(task, execution, action)) {
                waiting(actionId, "原生成意图或根归属已变化，当前动作不会领取"); return Map.of();
            }
            if (AGENT_DEFINITION_TRIAL.equals(str(execution, "trigger")) && !queuedTrial(task, execution, action)) {
                waiting(actionId, "原职责试运行意图或根归属已变化，当前动作不会领取"); return Map.of();
            }
            if (store.hasUnknownEffects(str(task, "id")) || store.hasUnknownTaskExecution(str(task, "id"))) {
                waiting(actionId, "存在尚未核对的根执行或外部效果，当前动作不会领取"); return Map.of();
            }
            preflight.accept(task);
            Map<String, Object> writeLease = workspaceWrites == null ? obj() : workspaceWrites.intent(task, execution, action, writerIdentity.get());
            String time = now();
            Map<String, Object> owner = obj("ownerCoreSessionId", store.coreSessionId(), "ownerCorePid", ProcessHandle.current().pid(),
                "ownerCoreStartedAt", ProcessHandle.current().info().startInstant().map(Object::toString).orElse(""));
            action.putAll(owner); action.putAll(obj("state", "CLAIMED", "version", expectedVersion + 1, "dispatchCount", 1, "claimedAt", time)); action.remove("waitReason");
            execution.putAll(owner); execution.putAll(obj("state", "RUNNING", "startedAt", time, "budgetAtStart", new LinkedHashMap<>(map(task, "budget"))));
            if (!writeLease.isEmpty()) {
                task.put("workspaceWriteLeaseId", writeLease.get("id")); execution.put("workspaceWriteLeaseId", writeLease.get("id")); action.put("workspaceWriteLeaseId", writeLease.get("id"));
            }
            task.put("updatedAt", time); task.remove("error"); summarize(task, execution, action);
            return store.claimDispatch(task, execution, action, expectedVersion, writeLease) ? execution : Map.of();
        }
    }

    void waiting(String actionId, String reason) {
        synchronized (store) {
            Map<String, Object> action = store.find("dispatchAction", actionId);
            if (action == null || !"PENDING".equals(str(action, "state")) || reason.equals(str(action, "waitReason"))) return;
            Map<String, Object> task = store.get("task", str(action, "taskId")), execution = store.get("taskExecution", str(action, "taskExecutionId"));
            action.put("waitReason", reason); action.put("observedAt", now());
            if (actionId.equals(str(task, "dispatchActionId"))) { task.put("updatedAt", now()); summarize(task, execution, action); }
            store.commitRecords(records(task, execution, action), str(task, "id"), "DISPATCH_WAITING", "未领取动作等待条件：" + reason);
        }
    }

    /**
     * 未领取的暂停与取消撤回原动作，不生成 Control，也不发送进程停止信号。
     */
    boolean withdraw(String taskId, String state, String reason) {
        synchronized (store) {
            if (!Set.of("PAUSED", "CANCELLED").contains(state)) throw new IllegalArgumentException("Invalid withdrawal state");
            Map<String, Object> task = store.get("task", taskId), action = store.find("dispatchAction", str(task, "dispatchActionId"));
            if (action == null || !"PENDING".equals(str(action, "state")) || num(action, "dispatchCount", -1) != 0) return false;
            Map<String, Object> execution = store.get("taskExecution", str(action, "taskExecutionId"));
            if (!unclaimed(task, execution, action)) throw new ApiException(409, "原任务不再是未领取意图");
            boolean generation = WORKFLOW_GENERATION.equals(str(execution, "trigger"));
            boolean trial = AGENT_DEFINITION_TRIAL.equals(str(execution, "trigger"));
            if (generation && !queuedGeneration(task, execution, action)) throw new ApiException(409, "原流程生成不再是未领取意图");
            if (trial && !queuedTrial(task, execution, action)) throw new ApiException(409, "原试运行不再是未领取意图");
            Map<String, List<Map<String, Object>>> records = records(task, execution, action);
            task.putAll(obj("state", state, "updatedAt", now(), "stoppedAt", now(), "userStopRequestId", id()));
            if ("CANCELLED".equals(state)) {
                task.put("outcome", "CANCELLED");
                if (!generation && !trial) task.remove("pendingRepair");
            }
            if (generation) closeGeneration(records, task, execution, state, reason);
            if (trial) closeTrial(records, task, execution, state, reason);
            end(execution, task, state, reason); action.putAll(obj("state", "WITHDRAWN", "version", num(action, "version", 1) + 1, "endedAt", now(), "reason", reason));
            summarize(task, execution, action);
            if (!str(action, "terminalId").isBlank()) {
                Map<String, Object> terminal = store.get("terminalSession", str(action, "terminalId"));
                if (!"QUEUED".equals(str(terminal, "state")) || bool(terminal, "nativeLaunchAttempted", true)
                        || !str(execution, "id").equals(str(terminal, "taskExecutionId"))) throw new ApiException(409, "终端启动边界不再是未领取意图，不能按零执行撤回");
                terminal.putAll(obj("state", "CANCELLED", "inputFenced", true, "endedAt", now(), "reason", reason, "withdrawnBeforeLaunch", true));
                task.remove("pendingTerminalId"); records.put("terminalSession", List.of(terminal));
            }
            store.commitRecords(records, taskId, "CONTROL", reason + "；原动作未领取，未开始任何执行");
            return true;
        }
    }

    void finish(String executionId) {
        synchronized (store) {
            Map<String, Object> execution = store.get("taskExecution", executionId);
            if (!"RUNNING".equals(str(execution, "state"))) return;
            Map<String, Object> task = store.get("task", str(execution, "taskId")), action = store.get("dispatchAction", str(execution, "dispatchActionId"));
            if (!store.coreSessionId().equals(str(action, "ownerCoreSessionId")) || !"CLAIMED".equals(str(action, "state"))) throw new ApiException(409, "根执行终态缺少本次核心原领取");
            Map<String, Object> terminal = str(action, "terminalId").isBlank() ? obj() : store.get("terminalSession", str(action, "terminalId"));
            if (!terminal.isEmpty() && !Set.of("EXITED", "CANCELLED", "FAILED", "UNKNOWN").contains(str(terminal, "state"))) {
                terminal.putAll(obj("state", "UNKNOWN", "inputFenced", true, "outputIntegrity", "UNCONFIRMED", "lostAt", now(), "reason", "原根结束缺少终端完整收尾回执，不重建 shell"));
                unresolved(task, "原终端尚未取得完整收尾回执");
            }
            if (!terminal.isEmpty() && "UNKNOWN".equals(str(terminal, "state"))) unresolved(task, "原终端进程、输入或输出尚待核对");
            Map<String, Object> writeLease = store.find("workspaceWriteLease", str(execution, "workspaceWriteLeaseId"));
            if (writeLease != null) {
                if (!bool(writeLease, "protectionReleased", false)) {
                    writeLease.put("state", "UNKNOWN"); writeLease.putIfAbsent("lostAt", now()); writeLease.putIfAbsent("reason", "根结束缺少原现场写入保护的完整释放回执");
                    unresolved(task, "原现场写入保护尚未完成收尾，保留原根归属供核对");
                }
                execution.putAll(obj("workspaceWriteStateAtEnd", writeLease.get("state"), "workspaceWriteProtectionReleased", writeLease.get("protectionReleased")));
            }
            if (store.hasUnknownEffects(str(task, "id")) && executionId.equals(str(task, "taskExecutionId"))) unresolved(task, "根执行收尾仍有未确认效果，保留原动作供核对");
            String state = switch (str(task, "state")) {
                case "AWAITING_ACCEPTANCE", "COMPLETED" -> "SUCCEEDED";
                case "FAILED", "PAUSED", "CANCELLED", "WAITING_INPUT" -> str(task, "state");
                default -> "UNKNOWN";
            };
            boolean generation = WORKFLOW_GENERATION.equals(str(execution, "trigger"));
            boolean trial = AGENT_DEFINITION_TRIAL.equals(str(execution, "trigger"));
            if (generation && !"UNKNOWN".equals(str(task, "state"))) {
                Map<String, Object> original = store.get("workflowGeneration", str(execution, "workflowGenerationId"));
                if (Set.of("COMPLETED", "INVALID").contains(str(original, "state"))) state = "SUCCEEDED";
                else if ("SUCCEEDED".equals(state)) state = "UNKNOWN";
            }
            Map<String, List<Map<String, Object>>> records = records(task, execution, action);
            if (generation && "UNKNOWN".equals(state) && !"UNKNOWN".equals(str(task, "state"))) unresolved(task, "流程生成缺少原结束回执，保留原编号供核对");
            if (trial && !Set.of("UNKNOWN", "CANCELLED", "PAUSED").contains(str(task, "state"))) {
                Map<String, Object> originalTrial = store.get("agentDefinitionTrial", str(execution, "agentDefinitionTrialId"));
                if ("SUCCEEDED".equals(str(originalTrial, "state"))) state = "SUCCEEDED";
                else if ("SUCCEEDED".equals(state)) state = "UNKNOWN";
            }
            if (executionId.equals(str(task, "taskExecutionId")) && !generation && !trial) {
                if ("CANCELLED".equals(state)) task.remove("pendingRepair");
                if ("UNKNOWN".equals(state)) task.remove("outcome", "CANCELLED");
            }
            String reason = str(task, "error");
            if (generation) closeGeneration(records, task, execution, state, reason);
            if (trial) closeTrial(records, task, execution, state, reason);
            end(execution, task, state, reason);
            action.putAll(obj("state", "UNKNOWN".equals(state) ? "UNKNOWN" : "SETTLED", "version", num(action, "version", 1) + 1, "endedAt", now(), "executionState", state));
            if (executionId.equals(str(task, "taskExecutionId"))) { task.put("updatedAt", now()); summarize(task, execution, action); }
            if (!terminal.isEmpty()) records.put("terminalSession", List.of(terminal));
            if (writeLease != null && !bool(writeLease, "protectionReleased", false)) records.put("workspaceWriteLease", List.of(writeLease));
            store.commitRecords(records, str(task, "id"), "TASK_EXECUTION_FINISHED", "根执行 " + executionId + "：" + state + "；任务状态与人工验收另行保存");
        }
    }

    /**
     * 重开只封闭已领取动作；PENDING 的原编号和从未执行事实保持不变。
     */
    void recover() {
        for (Map<String, Object> original : store.list("dispatchAction")) {
            if (!"CLAIMED".equals(str(original, "state"))) continue;
            synchronized (store) {
                Map<String, Object> action = store.get("dispatchAction", str(original, "id")), execution = store.get("taskExecution", str(action, "taskExecutionId")), task = store.get("task", str(action, "taskId"));
                if (!"CLAIMED".equals(str(action, "state"))) continue;
                String reason = "核心重启，原动作已领取但根结束回执缺失；保留原身份和预算，不自动重放";
                boolean generation = WORKFLOW_GENERATION.equals(str(execution, "trigger"));
                boolean trial = AGENT_DEFINITION_TRIAL.equals(str(execution, "trigger"));
                // 已领取的根在最终收尾前可能仅记录了停止回执，取消和计费都需按原根核对。
                if (str(execution, "id").equals(str(task, "taskExecutionId"))
                        && (generation || trial || INTEGRATION_VALIDATION.equals(execution.get("trigger")) || !"COMPLETED".equals(str(task, "state")))) {
                    task.putAll(obj("state", "UNKNOWN", "error", reason, "updatedAt", now()));
                    task.remove("outcome", "CANCELLED");
                    if (INTEGRATION_VALIDATION.equals(execution.get("trigger"))) task.put("outcome", "UNDETERMINED");
                }
                if ("RUNNING".equals(str(execution, "state"))) end(execution, task, "UNKNOWN", reason);
                action.putAll(obj("state", "UNKNOWN", "version", num(action, "version", 1) + 1, "endedAt", now(), "reason", reason, "executionState", "UNKNOWN"));
                if (str(execution, "id").equals(str(task, "taskExecutionId"))) summarize(task, execution, action);
                Map<String, List<Map<String, Object>>> records = records(task, execution, action);
                if (!str(action, "terminalId").isBlank()) {
                    Map<String, Object> terminal = store.get("terminalSession", str(action, "terminalId"));
                    if (Set.of("QUEUED", "STARTING", "RUNNING", "STOPPING").contains(str(terminal, "state"))) {
                        terminal.putAll(obj("state", "UNKNOWN", "inputFenced", true, "outputIntegrity", "UNCONFIRMED", "lostAt", now(), "reason", reason));
                        records.put("terminalSession", List.of(terminal));
                    }
                }
                if (generation) closeGeneration(records, task, execution, "UNKNOWN", reason);
                if (trial) closeTrial(records, task, execution, "UNKNOWN", reason);
                store.commitRecords(records, str(task, "id"), "RECOVERY_REQUIRED", reason);
            }
        }
    }

    boolean unclaimed(Map<String, Object> task) {
        synchronized (store) {
            Map<String, Object> action = store.find("dispatchAction", str(task, "dispatchActionId")), execution = store.find("taskExecution", str(task, "taskExecutionId"));
            return action != null && execution != null && unclaimed(task, execution, action);
        }
    }

    void reconcile(String taskId, Map<String, Object> body, Consumer<Map<String, Object>> edit) {
        synchronized (store) {
            Map<String, Object> task = store.get("task", taskId);
            List<Map<String, Object>> executions = new ArrayList<>(), actions = new ArrayList<>();
            Map<String, Object> confirmation = obj("actor", "USER", "note", str(body, "note"), "processesStopped", true, "sideEffectsChecked", true, "createdAt", now());
            for (Map<String, Object> execution : store.taskDispatchRecords("taskExecution", taskId)) if ("UNKNOWN".equals(str(execution, "state")) && !execution.containsKey("reconciliation")) { execution.put("reconciliation", confirmation); executions.add(execution); }
            for (Map<String, Object> action : store.taskDispatchRecords("dispatchAction", taskId)) if ("UNKNOWN".equals(str(action, "state")) && !action.containsKey("reconciliation")) { action.put("reconciliation", confirmation); actions.add(action); }
            List<Map<String, Object>> terminals = store.unreconciledTerminalRecords("terminalSession", taskId), terminalActions = store.unreconciledTerminalRecords("terminalAction", taskId);
            for (Map<String, Object> terminal : terminals) { terminal.put("reconciliation", confirmation); terminal.put("inputFenced", true); }
            for (Map<String, Object> action : terminalActions) action.put("reconciliation", confirmation);
            if (!str(task, "pendingTerminalId").isBlank()) {
                Map<String, Object> terminal = store.get("terminalSession", str(task, "pendingTerminalId"));
                if (!taskId.equals(str(terminal, "taskId")) || !"UNKNOWN".equals(str(terminal, "state"))) throw new ApiException(409, "原终端仍未完成未知结果核对边界");
                task.remove("pendingTerminalId");
            }
            edit.accept(task); task.put("updatedAt", now());
            if (!str(task, "taskExecutionId").isBlank()) {
                Map<String, Object> execution = executions.stream().filter(item -> str(item, "id").equals(str(task, "taskExecutionId"))).findFirst().orElseGet(() -> store.get("taskExecution", str(task, "taskExecutionId")));
                Map<String, Object> action = actions.stream().filter(item -> str(item, "id").equals(str(task, "dispatchActionId"))).findFirst().orElseGet(() -> store.get("dispatchAction", str(task, "dispatchActionId")));
                summarize(task, execution, action);
            }
            store.commitRecords(Map.of("task", List.of(task), "taskExecution", executions, "dispatchAction", actions, "terminalSession", terminals, "terminalAction", terminalActions), taskId, "RECONCILED", "人工核对后保持暂停；原 UNKNOWN 和预算保留，下一次恢复建立新尝试");
        }
    }

    private static boolean unclaimed(Map<String, Object> task, Map<String, Object> execution, Map<String, Object> action) {
        return "QUEUED".equals(str(task, "state")) && "QUEUED".equals(str(execution, "state")) && "PENDING".equals(str(action, "state")) && num(action, "dispatchCount", -1) == 0
            && str(task, "id").equals(str(execution, "taskId")) && str(task, "id").equals(str(action, "taskId"))
            && str(task, "taskExecutionId").equals(str(execution, "id")) && str(task, "dispatchActionId").equals(str(action, "id"))
            && str(execution, "dispatchActionId").equals(str(action, "id")) && str(action, "taskExecutionId").equals(str(execution, "id")) && !action.containsKey("claimedAt");
    }

    static Map<String, Object> rootAuthorization(Map<String, Object> task) {
        Map<String, Object> authorization = new LinkedHashMap<>();
        for (String field : ROOT_AUTHORIZATION_FIELDS) {
            if (task.containsKey(field)) authorization.put(field, task.get(field));
        }
        return authorization;
    }

    static Map<String, Object> authorization(Map<String, Object> task) {
        Map<String, Object> authorization = rootAuthorization(task);
        if (task.containsKey("workflow")) authorization.put("workflowSnapshotDigest", map(task, "workflow").get("snapshotDigest"));
        if (task.containsKey("pendingWorkflowGenerationId")) authorization.put("pendingWorkflowGenerationId", task.get("pendingWorkflowGenerationId"));
        if (task.containsKey("pendingAgentDefinitionTrialId")) authorization.put("pendingAgentDefinitionTrialId", task.get("pendingAgentDefinitionTrialId"));
        if (!str(task, "pendingTerminalId").isBlank()) for (String field : List.of("pendingTerminalId", "workspace", "workspaceOwnership")) authorization.put(field, task.get(field));
        return authorization;
    }

    private Map<String, Object> trialIntent(Map<String, Object> task, Map<String, List<Map<String, Object>>> related, String executionId, String actionId) {
        if (!related.keySet().equals(Set.of("agentDefinitionTrial")) || related.get("agentDefinitionTrial").size() != 1) throw new ApiException(400, "试运行需要唯一原意图");
        Map<String, Object> trial = new LinkedHashMap<>(related.get("agentDefinitionTrial").getFirst());
        if (!"QUEUED".equals(str(trial, "state")) || !str(task, "id").equals(str(trial, "taskId"))
                || !str(trial, "id").equals(str(task, "pendingAgentDefinitionTrialId")) || store.find("agentDefinitionTrial", str(trial, "id")) != null
                || str(task, "workspace").isBlank()) throw new ApiException(409, "试运行意图不属于已准备的样例根任务");
        trial.putAll(obj("taskExecutionId", executionId, "dispatchActionId", actionId));
        return trial;
    }

    private boolean queuedTrial(Map<String, Object> task, Map<String, Object> execution, Map<String, Object> action) {
        Map<String, Object> trial = store.find("agentDefinitionTrial", str(action, "agentDefinitionTrialId"));
        return trial != null && "QUEUED".equals(str(trial, "state")) && str(task, "id").equals(str(trial, "taskId"))
            && str(trial, "id").equals(str(task, "pendingAgentDefinitionTrialId")) && str(trial, "id").equals(str(execution, "agentDefinitionTrialId"))
            && str(execution, "id").equals(str(trial, "taskExecutionId")) && str(action, "id").equals(str(trial, "dispatchActionId"));
    }

    /**
     * 独立试运行不替换样例验收；取消与未知保留本次状态，不能恢复成旧成功。
     */
    private void closeTrial(Map<String, List<Map<String, Object>>> records, Map<String, Object> task, Map<String, Object> execution, String state, String reason) {
        Map<String, Object> trial = store.get("agentDefinitionTrial", str(execution, "agentDefinitionTrialId"));
        if (!str(task, "id").equals(str(trial, "taskId")) || !str(execution, "id").equals(str(trial, "taskExecutionId"))
                || !str(execution, "dispatchActionId").equals(str(trial, "dispatchActionId"))) throw new ApiException(409, "原试运行根执行来源不完整");
        if (Set.of("QUEUED", "RUNNING").contains(str(trial, "state")) || "UNKNOWN".equals(state) || Set.of("CANCELLED", "PAUSED").contains(str(task, "state"))) {
            trial.putAll(obj("state", state, "reason", reason, "endedAt", now(), "budgetAfter", task.get("budget")));
            if (num(trial, "protocolVersion", 1) >= 3) {
                trial.put("collaborationSpawnedAfter", num(map(task, "collaboration"), "spawned", 0));
            }
            if (num(trial, "protocolVersion", 1) == 4) {
                Map<String, Object> mcpBudget = map(task, "mcpBudget");
                trial.put("mcpBudgetAfter", obj("usedCalls", num(mcpBudget, "usedCalls", 0),
                    "committedDurationMs", num(mcpBudget, "committedDurationMs", 0)));
            }
        }
        records.put("agentDefinitionTrial", List.of(trial));
        if (!str(trial, "id").equals(str(task, "pendingAgentDefinitionTrialId"))) return;
        task.remove("pendingAgentDefinitionTrialId"); task.put("lastAgentDefinitionTrialId", trial.get("id"));
        if (Set.of("UNKNOWN", "CANCELLED", "PAUSED").contains(state) || Set.of("UNKNOWN", "CANCELLED", "PAUSED").contains(str(task, "state"))) return;
        Map<String, Object> original = map(execution, "beforeAgentDefinitionTrial");
        for (String key : List.of("state", "outcome", "error", "stoppedAt")) {
            if (original.containsKey(key)) task.put(key, original.get(key)); else task.remove(key);
        }
    }

    /**
     * 只读生成拥有独立原编号；排队不改变实现计划的确认状态。
     */
    private Map<String, Object> generationIntent(Map<String, Object> task, Map<String, List<Map<String, Object>>> related, String executionId, String actionId) {
        if (!related.keySet().equals(Set.of("workflowGeneration")) || related.get("workflowGeneration").size() != 1) throw new ApiException(400, "生成需要唯一原意图");
        Map<String, Object> generation = new LinkedHashMap<>(related.get("workflowGeneration").getFirst());
        if (!"QUEUED".equals(str(generation, "state")) || !str(generation, "taskId").equals(str(task, "id"))
                || !str(generation, "projectId").equals(str(task, "projectId")) || !str(generation, "id").equals(str(task, "pendingWorkflowGenerationId"))
                || store.find("workflowGeneration", str(generation, "id")) != null) throw new ApiException(409, "生成意图与任务不一致");
        generation.putAll(obj("taskExecutionId", executionId, "dispatchActionId", actionId)); return generation;
    }

    private boolean queuedGeneration(Map<String, Object> task, Map<String, Object> execution, Map<String, Object> action) {
        Map<String, Object> generation = store.find("workflowGeneration", str(action, "workflowGenerationId"));
        return generation != null && "QUEUED".equals(str(generation, "state")) && str(generation, "id").equals(str(task, "pendingWorkflowGenerationId"))
            && str(generation, "id").equals(str(execution, "workflowGenerationId")) && str(task, "id").equals(str(generation, "taskId"))
            && str(execution, "id").equals(str(generation, "taskExecutionId")) && str(action, "id").equals(str(generation, "dispatchActionId"));
    }

    /**
     * 根结束和原生成的状态一同保存；核心重启只保留真正未领取的原生成。
     */
    private void closeGeneration(Map<String, List<Map<String, Object>>> records, Map<String, Object> task, Map<String, Object> execution, String state, String reason) {
        Map<String, Object> generation = store.get("workflowGeneration", str(execution, "workflowGenerationId"));
        if (!str(execution, "id").equals(str(generation, "taskExecutionId")) || !str(execution, "dispatchActionId").equals(str(generation, "dispatchActionId"))
                || !str(task, "id").equals(str(generation, "taskId"))) throw new ApiException(409, "原生成根执行归属不完整");
        if (Set.of("QUEUED", "RUNNING").contains(str(generation, "state"))) {
            generation.putAll(obj("state", state, "reason", reason, "endedAt", now()));
            records.put("workflowGeneration", List.of(generation));
        }
        if (str(generation, "id").equals(str(task, "pendingWorkflowGenerationId"))) {
            task.remove("pendingWorkflowGenerationId"); task.put("lastWorkflowGenerationId", generation.get("id"));
            Map<String, Object> original = map(execution, "beforeWorkflowGeneration");
            if (original.containsKey("outcome")) task.put("outcome", original.get("outcome")); else task.remove("outcome");
            if (!"UNKNOWN".equals(state)) {
                for (String key : List.of("state", "error", "stoppedAt")) {
                    if (original.containsKey(key)) task.put(key, original.get(key)); else task.remove(key);
                }
                if (!str(generation, "proposalId").isBlank()) task.put("latestWorkflowProposalId", generation.get("proposalId"));
            }
        }
    }

    /**
     * 原终端、任务指针和新根编号同事务保存，启动数量独立于模型容量。
     */
    private Map<String, Object> terminalStart(Map<String, Object> task, Map<String, List<Map<String, Object>>> related, String executionId, String actionId) {
        if (!related.keySet().equals(Set.of("terminalSession")) || related.get("terminalSession").size() != 1) throw new ApiException(400, "终端启动必须携带唯一原意图");
        Map<String, Object> terminal = new LinkedHashMap<>(related.get("terminalSession").getFirst());
        if (!str(terminal, "id").matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                || !str(terminal, "id").equals(str(task, "pendingTerminalId")) || store.find("terminalSession", str(terminal, "id")) != null
                || !"QUEUED".equals(str(terminal, "state")) || bool(terminal, "nativeLaunchAttempted", true)
                || str(task, "workspace").isBlank() || map(task, "workspaceOwnership").isEmpty()
                || !str(task, "id").equals(str(terminal, "taskId")) || !str(task, "projectId").equals(str(terminal, "projectId"))
                || !str(task, "workspace").equals(str(terminal, "workspace")) || !map(task, "workspaceOwnership").equals(map(terminal, "workspaceOwnership"))
                || !map(task, "execution").equals(map(terminal, "execution"))) throw new ApiException(409, "终端意图不属于原任务已拥有现场");
        if (store.activeTerminalCount() >= MAX_ACTIVE_TERMINALS) throw new ApiException(409, "本机终端数量已达到上限，原启动尚未排队");
        if (store.taskHasActiveTerminal(str(task, "id"))) throw new ApiException(409, "任务已持有原终端，不能建立第二个 shell");
        terminal.putAll(obj("taskExecutionId", executionId, "dispatchActionId", actionId, "rootTaskId", task.get("id"), "queuedCoreSessionId", store.coreSessionId()));
        return terminal;
    }

    private boolean queuedTerminal(Map<String, Object> task, Map<String, Object> execution, Map<String, Object> action) {
        Map<String, Object> terminal = store.find("terminalSession", str(action, "terminalId"));
        return terminal != null && "QUEUED".equals(str(terminal, "state")) && !bool(terminal, "nativeLaunchAttempted", true)
            && str(action, "terminalId").equals(str(task, "pendingTerminalId")) && str(task, "id").equals(str(terminal, "taskId"))
            && str(execution, "id").equals(str(terminal, "taskExecutionId")) && str(action, "id").equals(str(terminal, "dispatchActionId"))
            && str(task, "workspace").equals(str(terminal, "workspace")) && map(task, "workspaceOwnership").equals(map(terminal, "workspaceOwnership"))
            && map(task, "execution").equals(map(terminal, "execution"));
    }

    private static Map<String, List<Map<String, Object>>> records(Map<String, Object> task, Map<String, Object> execution, Map<String, Object> action) {
        Map<String, List<Map<String, Object>>> records = new LinkedHashMap<>();
        records.put("task", List.of(task)); records.put("taskExecution", List.of(execution)); records.put("dispatchAction", List.of(action)); return records;
    }

    private static void end(Map<String, Object> execution, Map<String, Object> task, String state, String reason) {
        execution.putAll(obj("state", state, "endedAt", now(), "reason", reason, "taskStateAtEnd", task.get("state"), "taskOutcomeAtEnd", task.getOrDefault("outcome", "UNDETERMINED"),
            "budgetAtEnd", new LinkedHashMap<>(map(task, "budget")), "workspace", task.getOrDefault("workspace", ""), "resultVersion", task.getOrDefault("version", "")));
        execution.put("elapsedMs", Math.max(0, Duration.between(Instant.parse(str(execution, "createdAt")), Instant.parse(str(execution, "endedAt"))).toMillis()));
        if (task.containsKey("workspaceOwnership")) execution.put("workspaceOwnership", task.get("workspaceOwnership"));
    }

    private static void unresolved(Map<String, Object> task, String reason) {
        String previous = str(task, "error");
        task.putAll(obj("state", "UNKNOWN", "error", previous.isBlank() ? reason : previous.contains(reason) ? previous : previous + "\n" + reason));
    }

    private static void summarize(Map<String, Object> task, Map<String, Object> execution, Map<String, Object> action) {
        task.put("taskExecution", obj("id", execution.get("id"), "attempt", execution.get("attempt"), "state", execution.get("state"), "createdAt", execution.get("createdAt"),
            "endedAt", execution.getOrDefault("endedAt", ""), "reconciled", execution.containsKey("reconciliation")));
        task.put("dispatch", obj("id", action.get("id"), "state", action.get("state"), "dispatchCount", action.get("dispatchCount"), "createdAt", action.get("createdAt"),
            "claimedAt", action.getOrDefault("claimedAt", ""), "waitReason", action.getOrDefault("waitReason", "")));
    }
}
