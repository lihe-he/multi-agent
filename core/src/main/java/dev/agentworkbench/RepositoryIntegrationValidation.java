package dev.agentworkbench;

import dev.agentworkbench.RepositoryIntegrationBlocks.Projection;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.id;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.now;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.strings;

/**
 * 每次组合验证有独立的派发、工作目录、审查会话和证据。原任务只承担实际复审调用的预算。
 */
final class RepositoryIntegrationValidation {
    private static final Set<String> ACTIVE = Set.of("QUEUED", "RUNNING", "WAITING_RESOURCE", "PAUSING", "CANCELLING");
    private static final List<String> FROZEN_FIELDS = List.of("projectId", "goal", "contract", "execution", "routeId",
        "routeSnapshot", "locks", "profileSnapshot", "context", "policyVersion");
    private final ExecutionStore store;
    private final WorkspaceRuntime runtime;
    private final WorkbenchCatalog catalog;
    private final TaskDispatchQueue dispatch;
    private final Consumer<Map<String, Object>> enforceGates;

    RepositoryIntegrationValidation(ExecutionStore store, WorkspaceRuntime runtime, WorkbenchCatalog catalog,
            TaskDispatchQueue dispatch, Consumer<Map<String, Object>> enforceGates) {
        this.store = store;
        this.runtime = runtime;
        this.catalog = catalog;
        this.dispatch = dispatch;
        this.enforceGates = enforceGates;
    }

    boolean hasContract(Map<String, Object> candidate) {
        Map<String, Object> parent = store.get("task", str(candidate, "taskId"));
        Map<String, Object> contract = map(parent, "contract"), acceptance = map(candidate, "acceptanceRecord");
        return bool(contract, "confirmed", false) && !str(contract, "id").isBlank()
            && str(contract, "id").equals(acceptance.get("contractId")) && num(contract, "version", 0) > 0
            && Objects.equals(contract.get("version"), acceptance.get("contractVersion"))
            && contract.get("commands") instanceof List<?> commands && !commands.isEmpty() && commands.size() <= 12
            && commands.stream().allMatch(item -> item instanceof String command && !command.isBlank());
    }

    Map<String, Object> start(Map<String, Object> candidate, Map<String, Object> preview, Projection projection) {
        if (!hasContract(candidate)) throw new ApiException(409, "原验收记录与必要验证命令或完成约定不一致");
        String selectionDigest = str(preview, "selectionDigest");
        Map<String, Object> previous = current(candidate);
        if (!previous.isEmpty()) {
            boolean same = selectionDigest.equals(map(previous, "integrationValidation").get("selectionDigest"));
            if (same && (active(previous) || "APPROVED".equals(map(preview, "validation").get("status"))))
                return map(preview, "validation");
            requireSettled(previous);
        }
        Map<String, Object> parent = store.get("task", str(candidate, "taskId"));
        int remaining = remainingCalls(parent);
        if (remaining < 1) throw new ApiException(409, "原任务的剩余预算不足以执行独立复审");
        Map<String, Object> target = map(candidate, "targetSnapshot"), source = map(target, "source");
        Map<String, Object> selection = runtime.selectWorkspace(str(candidate, "sourcePath"), obj("strategy", "CLONE", "ref", "HEAD",
            "expectedHead", source.get("head"), "sourceVersion", source.get("version"), "sourceIndex", source.get("index")), true, 1);
        Map<String, Object> identity = new LinkedHashMap<>(target);
        identity.remove("source");
        if (!identity.equals(selection.get("sourceIdentity")) || !source.equals(selection.get("source")))
            throw new ApiException(409, "验证前目标仓库已变化，请重新预览");
        List<String> paths = strings(preview.get("selectedPaths")).stream().sorted().toList();
        projection.archive(runtime);
        selection.put("integrationChanges", projection.changes());
        Map<String, Object> link = obj("candidateId", candidate.get("id"), "parentTaskId", parent.get("id"),
            "acceptedVersion", candidate.get("acceptedVersion"), "targetVersion", source.get("version"),
            "selectionDigest", selectionDigest, "paths", paths, "predecessorAttemptIds", strings(candidate.get("predecessorAttemptIds")),
            "semanticWarnings", preview.get("semanticWarnings"), "semanticCoverage", preview.get("semanticCoverage"));
        if (!projection.blocks().isEmpty()) {
            link.put("blocks", projection.blocks());
            link.put("partialFiles", projection.partialFiles());
        }
        String validationId = id();
        Map<String, Object> budget = obj("maxCalls", remaining, "reserveCalls", remaining, "usedCalls", 0,
            "usedReservedCalls", 0, "usedDevelopmentCalls", 0, "type", map(parent, "budget").get("type"));
        BudgetPolicy.refreshBalances(budget);
        Map<String, Object> task = obj("id", validationId, "schemaVersion", 1, "title", "组合验证 · " + str(parent, "title"),
            "mode", "PIPELINE", "modeReason", "按原完成约定验证所选文件并独立复审", "state", "DRAFT", "outcome", "UNDETERMINED",
            "createdAt", now(), "updatedAt", now(), "budget", budget, "includeChanges", true, "workspaceSelection", selection,
            "integrationValidation", link, "plan", catalog.integrationValidationPlan(), "evidence", List.of(), "issues", List.of(),
            "verification", obj("status", "NOT_RUN"), "review", obj("status", "NOT_RUN"), "workspace", "", "version", "", "repairRounds", 0);
        for (String field : FROZEN_FIELDS) task.put(field, parent.get(field));
        List<String> history = new ArrayList<>(strings(candidate.get("validationTaskIds")));
        history.add(validationId);
        candidate.putAll(obj("validationTaskId", validationId, "validationTaskIds", history, "updatedAt", now()));
        dispatch.enqueueIntegrationValidation(task, candidate);
        return describe(candidate, selectionDigest);
    }

    Map<String, Object> defaultSelection(Map<String, Object> candidate, List<String> available) {
        Map<String, Object> link = map(current(candidate), "integrationValidation");
        List<String> paths = strings(link.get("paths"));
        return !paths.isEmpty() && available.containsAll(paths) ? link : obj("paths", available);
    }

    Map<String, Object> describe(Map<String, Object> candidate, String digest) {
        Map<String, Object> parent = store.get("task", str(candidate, "taskId"));
        Map<String, Object> task = current(candidate);
        Map<String, Object> result = obj("status", "NOT_RUN", "selectionDigest", digest);
        if (!task.isEmpty()) {
            if (digest.equals(map(task, "integrationValidation").get("selectionDigest"))) {
                result = summary(task);
                if ("APPROVED".equals(result.get("status"))) {
                    try { verifiedEvidence(candidate, task, digest); }
                    catch (RuntimeException exception) {
                        result.putAll(obj("status", "INVALIDATED", "error", "组合版本、执行授权或原始证据已失效，请重新验证"));
                    }
                }
            }
            else if (active(task) || "UNKNOWN".equals(task.get("state"))) {
                result.putAll(obj("status", "OTHER_SELECTION", "taskId", task.get("id"), "paths", map(task, "integrationValidation").get("paths")));
            }
        }
        result.putAll(obj("remainingCalls", remainingCalls(parent), "commandCount", strings(map(parent, "contract").get("commands")).size(),
            "routeName", str(map(parent, "routeSnapshot"), "name")));
        return result;
    }

    private int remainingCalls(Map<String, Object> task) {
        Map<String, Object> budget = map(task, "budget");
        return Math.max(0, num(budget, "maxCalls", 0) - num(budget, "usedCalls", 0));
    }

    private Map<String, Object> current(Map<String, Object> candidate) {
        String taskId = str(candidate, "validationTaskId");
        if (taskId.isBlank()) return Map.of();
        Map<String, Object> task = store.get("task", taskId);
        Map<String, Object> link = map(task, "integrationValidation");
        if (!str(candidate, "id").equals(link.get("candidateId")) || !str(candidate, "taskId").equals(link.get("parentTaskId"))
                || !strings(candidate.get("validationTaskIds")).contains(taskId)) throw new ApiException(409, "组合验证与原候选关联不一致");
        return task;
    }

    private boolean active(Map<String, Object> task) {
        if (ACTIVE.contains(str(task, "state"))) return true;
        Map<String, Object> execution = store.get("taskExecution", str(task, "taskExecutionId"));
        return Set.of("QUEUED", "RUNNING").contains(str(execution, "state"));
    }

    void requireIdle(Map<String, Object> candidate) {
        Map<String, Object> task = current(candidate);
        if (!task.isEmpty()) requireSettled(task);
    }

    private void requireSettled(Map<String, Object> task) {
        if (active(task) || "UNKNOWN".equals(task.get("state")) || store.hasUnknownEffects(str(task, "id"))
                || store.hasUnknownTaskExecution(str(task, "id"))) throw new ApiException(409, "组合验证仍在执行或存在未知效果，请先停止并核对原任务");
    }

    private Map<String, Object> summary(Map<String, Object> task) {
        Map<String, Object> link = map(task, "integrationValidation");
        String status = str(task, "state");
        if (active(task)) status = "QUEUED".equals(status) ? "QUEUED" : "RUNNING";
        else if ("COMPLETED".equals(status)) {
            Map<String, Object> execution = store.get("taskExecution", str(task, "taskExecutionId"));
            boolean approved = "SUCCEEDED".equals(execution.get("state")) && !str(task, "version").isBlank()
                && str(task, "version").equals(task.get("preparedIntegrationVersion"))
                && "PASSED".equals(map(task, "verification").get("status")) && "APPROVED".equals(map(task, "review").get("status"));
            status = approved ? "APPROVED" : "INVALIDATED";
        }
        return obj("taskId", task.get("id"), "status", status, "selectionDigest", link.get("selectionDigest"),
            "paths", link.get("paths"), "selectedBlocks", objects(link.get("blocks")),
            "version", str(task, "version"), "stage", str(task, "currentStage"),
            "verification", str(map(task, "verification"), "status"), "review", str(map(task, "review"), "status"),
            "usedCalls", num(map(task, "budget"), "usedCalls", 0), "error", str(task, "error"));
    }

    /**
     * 比对独立副本、约定和原始执行证据，客户端只能引用已完成的原验证任务。
     */
    Map<String, Object> approval(Map<String, Object> candidate, Map<String, Object> preview, Map<String, Object> request) {
        Map<String, Object> task = current(candidate);
        if (task.isEmpty() || !str(task, "id").equals(request.get("validationTaskId"))
                || !str(preview, "selectionDigest").equals(request.get("selectionDigest")) || !"COMPLETED".equals(task.get("state"))) {
            throw new ApiException(409, "所选组合尚未通过必要验证与独立复审，请先验证当前选择");
        }
        return verifiedEvidence(candidate, task, str(preview, "selectionDigest"));
    }

    void requireResult(Map<String, Object> candidate, Map<String, Object> preview, Map<String, Object> request,
            Map<String, Object> approval, Map<String, Object> result) {
        String version = str(approval, "version");
        if (version.isBlank() || !version.equals(result.get("version"))
                || !version.equals(map(map(result, "snapshot"), "source").get("version"))
                || !approval.equals(approval(candidate, preview, request)))
            throw new ApiException(409, "采纳结果与组合验证或独立复审版本不一致，必须核对原现场");
    }

    private Map<String, Object> verifiedEvidence(Map<String, Object> candidate, Map<String, Object> task, String digest) {
        requireSettled(task);
        requireBinding(candidate, task, digest);
        Map<String, Object> execution = store.get("taskExecution", str(task, "taskExecutionId"));
        Map<String, Object> action = store.get("dispatchAction", str(task, "dispatchActionId"));
        String version = str(task, "version");
        if (!"SUCCEEDED".equals(execution.get("state")) || !"SETTLED".equals(action.get("state"))
                || !"SUCCEEDED".equals(action.get("executionState")) || !"USER_INTEGRATION_VALIDATION".equals(execution.get("trigger"))
                || !"COMPLETED".equals(execution.get("taskStateAtEnd")) || !"SUCCESS".equals(execution.get("taskOutcomeAtEnd"))
                || !"SUCCESS".equals(task.get("outcome")) || !version.equals(execution.get("resultVersion"))
                || !map(task, "workspaceSelection").equals(execution.get("workspaceSelection"))
                || !map(task, "workspaceOwnership").equals(execution.get("workspaceOwnership"))
                || !str(task, "id").equals(execution.get("taskId")) || !str(task, "id").equals(action.get("taskId"))
                || !str(execution, "id").equals(action.get("taskExecutionId")) || !str(action, "id").equals(execution.get("dispatchActionId"))
                || !version.equals(task.get("preparedIntegrationVersion")) || !version.equals(runtime.fingerprint(str(map(task, "review"), "workspace")))) {
            throw new ApiException(409, "组合执行回执、准备版本或独立审查副本不一致");
        }
        runtime.requireWorkspaceOwnership(str(task, "id"), str(task, "workspace"), task);
        enforceGates.accept(task);
        List<Map<String, Object>> checks = objects(task.get("evidence"));
        List<String> checksIds = checks.stream().filter(item -> "VERIFICATION".equals(item.get("kind"))).map(item -> str(item, "id")).toList();
        if (checksIds.size() != strings(map(task, "contract").get("commands")).size() || checks.size() != checksIds.size() + 1
                || !"REVIEW".equals(checks.getLast().get("kind")) || str(checks.getLast(), "agentRunId").isBlank())
            throw new ApiException(409, "组合验证与独立复审的原始证据数量或归属不一致");
        return obj("validationTaskId", task.get("id"), "taskExecutionId", execution.get("id"), "selectionDigest", digest,
            "preparationOperationId", task.get("integrationPreparationId"), "version", version, "verificationEvidenceIds", checksIds,
            "reviewEvidenceId", checks.getLast().get("id"), "reviewAgentRunId", checks.getLast().get("agentRunId"));
    }

    void requireBinding(Map<String, Object> candidate, Map<String, Object> task, String digest) {
        Map<String, Object> link = map(task, "integrationValidation");
        Map<String, Object> parent = store.get("task", str(candidate, "taskId"));
        Map<String, Object> action = store.get("dispatchAction", str(task, "dispatchActionId"));
        Map<String, Object> selection = map(task, "workspaceSelection");
        List<String> paths = strings(link.get("paths"));
        List<Map<String, Object>> blocks = RepositoryIntegrationBlocks.requested(link, paths);
        Projection projection = RepositoryIntegrationBlocks.project(runtime, candidate, paths, blocks);
        if (!hasContract(candidate) || !str(task, "id").equals(candidate.get("validationTaskId")) || !str(candidate, "id").equals(link.get("candidateId"))
                || !str(parent, "id").equals(link.get("parentTaskId")) || !str(candidate, "acceptedVersion").equals(link.get("acceptedVersion"))
                || !digest.equals(link.get("selectionDigest")) || !TaskDispatchQueue.authorization(task).equals(action.get("authorization"))
                || !map(map(candidate, "targetSnapshot"), "source").equals(selection.get("source"))
                || !str(map(selection, "source"), "version").equals(link.get("targetVersion"))
                || !"CLONE".equals(selection.get("strategy")) || !Boolean.TRUE.equals(selection.get("includeChanges"))
                || !paths.equals(paths.stream().distinct().sorted().toList()) || paths.isEmpty()
                || !projection.changes().equals(selection.get("integrationChanges"))
                || !projection.partialFiles().equals(objects(link.get("partialFiles")))
                || !strings(candidate.get("predecessorAttemptIds")).equals(link.get("predecessorAttemptIds"))
                || FROZEN_FIELDS.stream().anyMatch(field -> !Objects.equals(parent.get(field), task.get(field)))) {
            throw new ApiException(409, "原候选、验证选择、执行授权或完成约定已变化");
        }
    }

    List<Map<String, Object>> history(Map<String, Object> candidate) {
        List<Map<String, Object>> records = new ArrayList<>();
        for (String taskId : strings(candidate.get("validationTaskIds"))) {
            Map<String, Object> task = store.get("task", taskId);
            Map<String, Object> link = map(task, "integrationValidation");
            if (!str(candidate, "id").equals(link.get("candidateId")) || !str(candidate, "taskId").equals(link.get("parentTaskId")))
                throw new ApiException(409, "组合验证记录不属于原候选");
            records.add(obj("summary", summary(task), "selection", link, "taskExecutionId", task.get("taskExecutionId"),
                "evidence", task.get("evidence"), "issues", task.get("issues"), "createdAt", task.get("createdAt"), "updatedAt", task.get("updatedAt")));
        }
        return records;
    }
}
