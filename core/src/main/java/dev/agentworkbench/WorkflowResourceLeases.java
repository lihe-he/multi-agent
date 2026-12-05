package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.ResourceManager.Lease;
import dev.agentworkbench.ResourceManager.LeaseSnapshot;
import dev.agentworkbench.ResourceManager.ResourceOwner;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.now;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.strings;

/**
 * 节点逻辑预约与原尝试绑定，未知结果保留容量，只有完整收尾或显式核对后释放。
 */
final class WorkflowResourceLeases {
    private static final Set<String> STATES = Set.of("WAITING", "HELD", "UNKNOWN", "RELEASED");
    private final ExecutionStore store;
    private final WorkflowCatalog workflows;
    private final ResourceManager resources;
    private final ObjectMapper mapper;
    private final Map<String, Lease> held = new ConcurrentHashMap<>();

    WorkflowResourceLeases(ExecutionStore store, WorkflowCatalog workflows, ResourceManager resources, ObjectMapper mapper) {
        this.store = store;
        this.workflows = workflows;
        this.resources = resources;
        this.mapper = mapper;
    }

    /**
     * WAITING 先落库以封闭停用竞争；HELD 的原租约落库后才允许首次节点动作。
     */
    void acquire(String attemptId, BooleanSupplier cancelled) {
        Map<String, Object> record;
        synchronized (store) {
            Map<String, Object> attempt = store.get("workflowNodeAttempt", attemptId);
            Map<String, Object> task = store.get("task", str(attempt, "taskId"));
            Map<String, Object> binding = workflows.binding(map(task, "workflow"), str(attempt, "nodeId"));
            List<Map<String, Object>> bindings = objects(binding.get("resources"));
            if (bindings.isEmpty()) return;
            if (attempt.containsKey("endedAt") || !WorkflowLedger.LIVE.contains(str(attempt, "state"))
                    || store.find("workflowResourceLease", attemptId) != null) throw new ApiException(409, "原节点预约已存在或尝试已经结束，不能重新申请");
            store.requireActiveTaskExecution(task, attempt);
            workflows.stageResources().requireCurrent(bindings, str(task, "projectId"));
            configure(bindings);
            Map<String, Object> agent = store.get("agentRun", str(attempt, "agentRunId"));
            if (!attemptId.equals(str(agent, "workflowNodeAttemptId")) || !str(attempt, "taskId").equals(str(agent, "taskId"))
                    || !str(agent, "operationId").isBlank()) throw new ApiException(409, "节点预约必须先于原节点首次操作");
            record = obj("id", attemptId, "protocolVersion", 1, "scope", "WORKFLOW_NODE_ATTEMPT",
                "taskId", task.get("id"), "projectId", task.get("projectId"), "agentRunId", attempt.get("agentRunId"),
                "workflowRunId", attempt.get("workflowRunId"), "workflowNodeAttemptId", attemptId, "nodeId", attempt.get("nodeId"),
                "snapshotDigest", map(task, "workflow").get("snapshotDigest"), "bindings", bindings, "state", "WAITING", "createdAt", now());
            ExecutionStore.copyTaskExecutionSource(record, attempt);
            validate(record);
            save(record, "WORKFLOW_RESOURCE_WAITING", "原节点整组等待已登记的逻辑容量");
        }
        Lease lease;
        try {
            lease = resources.acquire(owner(record), demand(objects(record.get("bindings"))), cancelled);
        } catch (RuntimeException exception) {
            synchronized (store) {
                if (store.healthy()) {
                    Map<String, Object> original = store.get("workflowResourceLease", attemptId);
                    original.putAll(obj("state", "RELEASED", "neverGranted", true, "releasedAt", now(), "reason", "尚未取得节点预约：" + message(exception)));
                    save(original, "WORKFLOW_RESOURCE_RELEASED", str(original, "reason"));
                }
            }
            throw exception;
        }
        held.put(attemptId, lease);
        synchronized (store) {
            Map<String, Object> original = store.get("workflowResourceLease", attemptId);
            if (!"WAITING".equals(str(original, "state"))) {
                resources.blockAdmission("原节点预约的授予持久边界不一致：" + attemptId);
                throw new ApiException(503, "原节点预约状态不一致，保留容量并停止新派发");
            }
            original.putAll(obj("state", "HELD", "lease", serialized(lease.snapshot()), "grantedAt", lease.snapshot().grantedAt().toString()));
            save(original, "WORKFLOW_RESOURCE_HELD", "原节点预约已持久化，允许首次节点动作");
        }
    }

    /**
     * 调用方须先完成子运行、Worker 和节点终态持久化；未知事实不能用结束时间替代。
     */
    void settled(String attemptId, String state, String reason) {
        synchronized (store) {
            Map<String, Object> record = store.find("workflowResourceLease", attemptId);
            if (record == null || "RELEASED".equals(str(record, "state"))) return;
            validate(record);
            Map<String, Object> attempt = store.get("workflowNodeAttempt", attemptId);
            Map<String, Object> agent = store.get("agentRun", str(record, "agentRunId"));
            if (!attempt.containsKey("endedAt") || !state.equals(str(attempt, "state")) || !state.equals(str(agent, "state"))) {
                unknown(record, "原节点完成或运行收尾尚未完整确认");
                throw new ApiException(409, "节点预约仍持有，原完成边界未完整发布");
            }
            if ("UNKNOWN".equals(state) || "UNKNOWN".equals(str(record, "state")) || store.hasUnknownEffects(str(record, "taskId"))) {
                unknown(record, reason);
                return;
            }
            if (!"HELD".equals(str(record, "state")) || unsettledOperations(str(record, "agentRunId"))) {
                unknown(record, "原节点动作或 Worker 租约尚未完整收尾");
                throw new ApiException(409, "原节点动作尚未完整收尾，逻辑预约继续占用");
            }
            release(record, reason, false);
        }
    }

    /**
     * 原任务的实际停止门禁通过后才由显式核对路径调用；先保存释放再归还原句柄。
     */
    void reconcile(String taskId, String note) {
        synchronized (store) {
            if (note.isBlank()) throw new ApiException(400, "逻辑预约核对需要原任务说明");
            List<Map<String, Object>> records = records(taskId);
            for (Map<String, Object> record : records) if (!"RELEASED".equals(str(record, "state"))) {
                validate(record);
                if (!"UNKNOWN".equals(str(record, "state")) && !store.get("workflowNodeAttempt", str(record, "id")).containsKey("endedAt")) {
                    throw new ApiException(409, "原节点预约仍在执行或收尾，不能直接释放");
                }
                if (unsettledOperations(str(record, "agentRunId"))) throw new ApiException(409, "原节点操作或 Worker 仍缺少停止与核对边界");
                if ("WAITING".equals(str(record, "state"))) {
                    if (held.containsKey(str(record, "id"))) throw new ApiException(409, "等待记录存在未持久授予，需重启后核对原事实");
                    record.put("neverGranted", true);
                } else requireHandle(record);
            }
            for (Map<String, Object> record : records) if (!"RELEASED".equals(str(record, "state"))) release(record, note, true);
        }
    }

    boolean hasUnsettledTask(String taskId) {
        synchronized (store) {
            return records(taskId).stream().anyMatch(record -> "UNKNOWN".equals(str(record, "state"))
                || !"RELEASED".equals(str(record, "state")) && store.get("workflowNodeAttempt", str(record, "id")).containsKey("endedAt"));
        }
    }

    List<Map<String, Object>> records(String taskId) {
        return store.list("workflowResourceLease").stream().filter(record -> taskId.equals(str(record, "taskId"))).toList();
    }

    List<Map<String, Object>> forAttempt(String attemptId) {
        Map<String, Object> record = store.find("workflowResourceLease", attemptId);
        return record == null ? List.of() : List.of(record);
    }

    /**
     * 启动派发前恢复原租约身份；数据不完整时封闭全部资源准入并公开失败原因。
     */
    void recover() {
        synchronized (store) {
            try {
                configure(objects(workflows.stageResources().list("").get("definitions")));
                List<Map<String, Object>> records = store.list("workflowResourceLease");
                List<LeaseSnapshot> snapshots = new ArrayList<>();
                for (Map<String, Object> record : records) {
                    validate(record);
                    if (Set.of("HELD", "UNKNOWN").contains(str(record, "state"))) snapshots.add(snapshot(map(record, "lease")));
                    if ("WAITING".equals(str(record, "state")) && hasNodeOperations(str(record, "agentRunId"))) {
                        throw new ApiException(409, "原等待预约没有持久授予却存在节点派发");
                    }
                }
                for (Map<String, Object> attempt : store.list("workflowNodeAttempt")) {
                    if (!strings(map(attempt, "node").get("resources")).isEmpty() && store.find("workflowResourceLease", str(attempt, "id")) == null
                            && hasNodeOperations(str(attempt, "agentRunId"))) throw new ApiException(409, "已派发的资源节点缺少原预约记录");
                }
                Map<String, Lease> restored = resources.restoreDeclaredLeases(snapshots);
                for (Map<String, Object> record : records) {
                    String state = str(record, "state");
                    if (Set.of("HELD", "UNKNOWN").contains(state)) {
                        held.put(str(record, "id"), restored.get(str(map(record, "lease"), "leaseId")));
                        unknown(record, "核心会话更换，恢复原逻辑预约并保留容量，等待原任务停止和效果核对");
                        markTaskUnknown(record);
                    } else if ("WAITING".equals(state)) {
                        record.putAll(obj("state", "RELEASED", "neverGranted", true, "releasedAt", now(), "reason", "核心退出前没有持久授予，不存在节点派发"));
                        save(record, "WORKFLOW_RESOURCE_RELEASED", str(record, "reason"));
                    }
                }
            } catch (RuntimeException exception) {
                resources.blockAdmission("节点逻辑预约恢复失败：" + message(exception));
            }
        }
    }

    private void validate(Map<String, Object> record) {
        String attemptId = str(record, "id");
        Map<String, Object> attempt = store.get("workflowNodeAttempt", attemptId);
        Map<String, Object> agent = store.get("agentRun", str(attempt, "agentRunId"));
        Map<String, Object> workflow = store.get("workflowRun", str(attempt, "workflowRunId"));
        Map<String, Object> task = store.get("task", str(attempt, "taskId"));
        if (num(record, "protocolVersion", -1) != 1 || !"WORKFLOW_NODE_ATTEMPT".equals(str(record, "scope")) || !STATES.contains(str(record, "state"))
                || !attemptId.equals(str(record, "workflowNodeAttemptId")) || !attemptId.equals(str(agent, "workflowNodeAttemptId"))
                || !str(task, "id").equals(str(workflow, "taskId")) || !str(attempt, "nodeId").equals(str(agent, "workflowNodeId"))) {
            throw new ApiException(409, "原节点逻辑预约的协议或尝试来源不完整");
        }
        for (String field : List.of("taskId", "projectId", "agentRunId", "workflowRunId", "nodeId", "taskExecutionId", "dispatchActionId")) {
            if (!str(record, field).equals(str(attempt, field))) throw new ApiException(409, "原节点逻辑预约来源变化：" + field);
        }
        for (String field : List.of("taskId", "projectId", "workflowRunId", "taskExecutionId", "dispatchActionId")) {
            if (!str(record, field).equals(str(agent, field))) throw new ApiException(409, "原运行与逻辑预约来源不一致：" + field);
        }
        for (String field : List.of("taskId", "projectId", "taskExecutionId", "dispatchActionId")) {
            if (!str(record, field).equals(str(workflow, field))) throw new ApiException(409, "原流程与逻辑预约来源不一致：" + field);
        }
        if (!str(record, "snapshotDigest").equals(str(workflow, "snapshotDigest"))) throw new ApiException(409, "原预约固定流程摘要变化");
        Map<String, Object> snapshot = sourceSnapshot(task, str(record, "snapshotDigest"));
        Map<String, Object> binding = workflows.binding(snapshot, str(attempt, "nodeId"));
        List<Map<String, Object>> bindings = objects(record.get("bindings"));
        if (!(record.get("bindings") instanceof List<?> values) || values.isEmpty() || values.size() != bindings.size()
                || !WorkflowDsl.digest(obj("bindings", bindings), mapper).equals(WorkflowDsl.digest(obj("bindings", binding.get("resources")), mapper))
                || !strings(map(attempt, "node").get("resources")).equals(bindings.stream().map(value -> str(value, "id")).toList())
                || strings(map(attempt, "permissions").get("capabilities")).stream().anyMatch(Set.of("mcp", "delegate")::contains)) {
            throw new ApiException(409, "原节点逻辑预约的固定资源或权限不完整");
        }
        for (Map<String, Object> value : bindings) if (!value.equals(workflows.stageResources().historicalBinding(str(value, "id"), num(value, "version", -1), str(task, "projectId")))) {
            throw new ApiException(409, "原逻辑预约没有对应的登记历史版本");
        }
        if (!str(record, "taskExecutionId").isBlank()) {
            Map<String, Object> execution = store.get("taskExecution", str(record, "taskExecutionId"));
            Map<String, Object> action = store.get("dispatchAction", str(record, "dispatchActionId"));
            if (!str(record, "taskId").equals(str(execution, "taskId")) || !str(record, "taskId").equals(str(action, "taskId"))
                    || !str(execution, "id").equals(str(action, "taskExecutionId")) || !str(action, "id").equals(str(execution, "dispatchActionId"))) {
                throw new ApiException(409, "原逻辑预约缺少根领取来源");
            }
        }
        Instant.parse(str(record, "createdAt"));
        if (Set.of("HELD", "UNKNOWN").contains(str(record, "state")) || record.containsKey("lease")) {
            LeaseSnapshot lease = snapshot(map(record, "lease"));
            if (!lease.owner().equals(owner(record)) || !lease.resources().equals(demand(bindings))
                    || !lease.grantedAt().toString().equals(str(record, "grantedAt"))) throw new ApiException(409, "原逻辑预约与实际 RM 租约不一致");
        }
        if ("WAITING".equals(str(record, "state")) && record.containsKey("lease")) throw new ApiException(409, "等待预约不能包含已授予租约");
        if ("RELEASED".equals(str(record, "state"))) {
            Instant.parse(str(record, "releasedAt"));
            if (!record.containsKey("lease") && !Boolean.TRUE.equals(record.get("neverGranted"))) throw new ApiException(409, "无原租约的释放记录缺少未授予依据");
        }
    }

    private Map<String, Object> sourceSnapshot(Map<String, Object> task, String digest) {
        if (digest.equals(str(map(task, "workflow"), "snapshotDigest"))) return map(task, "workflow");
        return objects(task.get("workflowHistory")).stream().map(history -> map(history, "snapshot"))
            .filter(snapshot -> digest.equals(str(snapshot, "snapshotDigest"))).findFirst()
            .orElseThrow(() -> new ApiException(409, "找不到原逻辑预约固定的流程快照"));
    }

    private void configure(List<Map<String, Object>> bindings) {
        Map<String, Integer> capacities = new LinkedHashMap<>();
        for (Map<String, Object> binding : bindings) capacities.put(StageResourceCatalog.resourceKey(str(binding, "id")), num(binding, "capacity", -1));
        resources.configureDeclaredCapacities(capacities);
    }

    private Map<String, Integer> demand(List<Map<String, Object>> bindings) {
        Map<String, Integer> result = new LinkedHashMap<>();
        for (Map<String, Object> binding : bindings) result.put(StageResourceCatalog.resourceKey(str(binding, "id")), 1);
        return result;
    }

    private ResourceOwner owner(Map<String, Object> record) {
        return ResourceOwner.agent(str(record, "taskId"), str(record, "taskExecutionId"), str(record, "agentRunId"), "");
    }

    private void unknown(Map<String, Object> record, String reason) {
        if ("UNKNOWN".equals(str(record, "state"))) return;
        record.putAll(obj("state", "UNKNOWN", "unknownAt", now(), "reason", reason));
        save(record, "WORKFLOW_RESOURCE_UNKNOWN", reason);
    }

    private void markTaskUnknown(Map<String, Object> record) {
        String taskId = str(record, "taskId");
        store.editTask(taskId, task -> { task.put("state", "UNKNOWN"); task.put("error", "原节点逻辑预约仍保留容量，需核对原进程和外部效果"); },
            "WORKFLOW_RESOURCE_RECOVERY_REQUIRED", "恢复原预约身份，不自动重放节点");
    }

    private void release(Map<String, Object> record, String reason, boolean reconciled) {
        Lease lease = record.containsKey("lease") ? requireHandle(record) : null;
        record.putAll(obj("previousState", record.get("state"), "state", "RELEASED", "releasedAt", now(), "reason", reason));
        if (reconciled) record.put("reconciliation", obj("actor", "USER", "note", reason, "createdAt", now()));
        save(record, "WORKFLOW_RESOURCE_RELEASED", reconciled ? "原任务停止与效果核对后释放原逻辑预约" : "原节点完整收尾后释放逻辑预约");
        if (lease != null) {
            lease.close();
            held.remove(str(record, "id"), lease);
        }
    }

    private Lease requireHandle(Map<String, Object> record) {
        Lease lease = held.get(str(record, "id"));
        if (lease == null || !lease.snapshot().equals(snapshot(map(record, "lease")))) {
            resources.blockAdmission("未找到原节点预约的实际句柄：" + str(record, "id"));
            throw new ApiException(503, "原节点逻辑预约的实际占用未通过核对，停止新准入");
        }
        return lease;
    }

    private boolean hasNodeOperations(String runId) {
        return store.list("operation").stream().anyMatch(operation -> runId.equals(str(operation, "agentRunId")));
    }

    private boolean unsettledOperations(String runId) {
        return store.list("operation").stream().anyMatch(operation -> runId.equals(str(operation, "agentRunId")) && Set.of("PREPARED", "DISPATCHED", "UNKNOWN").contains(str(operation, "state")))
            || store.list("workerLease").stream().anyMatch(lease -> runId.equals(str(lease, "agentRunId")) && Set.of("ACTIVE", "UNKNOWN").contains(str(lease, "state")));
    }

    private void save(Map<String, Object> record, String event, String reason) {
        store.commitRecords(Map.of("workflowResourceLease", List.of(record)), str(record, "taskId"), event, reason);
    }

    private Map<String, Object> serialized(LeaseSnapshot lease) {
        ResourceOwner owner = lease.owner();
        return obj("leaseId", lease.leaseId(), "requestId", lease.requestId(), "owner", obj("ownerId", owner.ownerId(), "taskId", owner.taskId(),
            "taskExecutionId", owner.taskExecutionId(), "agentRunId", owner.agentRunId(), "operationId", owner.operationId()),
            "resources", lease.resources(), "sequence", lease.sequence(), "grantedAt", lease.grantedAt().toString());
    }

    private LeaseSnapshot snapshot(Map<String, Object> lease) {
        if (!lease.keySet().equals(Set.of("leaseId", "requestId", "owner", "resources", "sequence", "grantedAt"))
                || !(lease.get("sequence") instanceof Number sequence) || sequence.longValue() < 1 || sequence.doubleValue() != sequence.longValue()) {
            throw new ApiException(409, "原 RM 租约结构或序号不完整");
        }
        Map<String, Object> source = map(lease, "owner");
        if (!source.keySet().equals(Set.of("ownerId", "taskId", "taskExecutionId", "agentRunId", "operationId"))) throw new ApiException(409, "原 RM 租约主体结构不完整");
        ResourceOwner owner = new ResourceOwner(str(source, "ownerId"), str(source, "taskId"), str(source, "taskExecutionId"), str(source, "agentRunId"), str(source, "operationId"));
        Map<String, Integer> amounts = new LinkedHashMap<>();
        Map<String, Object> values = map(lease, "resources");
        for (var entry : values.entrySet()) {
            if (!(entry.getValue() instanceof Number count) || count.doubleValue() != count.intValue() || count.intValue() != 1) throw new ApiException(409, "原逻辑预约数量无效");
            amounts.put(entry.getKey(), count.intValue());
        }
        if (str(lease, "leaseId").isBlank() || str(lease, "requestId").isBlank() || amounts.isEmpty()) throw new ApiException(409, "原 RM 租约身份或资源为空");
        return new LeaseSnapshot(str(lease, "leaseId"), str(lease, "requestId"), owner, amounts, sequence.longValue(), Instant.parse(str(lease, "grantedAt")));
    }

    private static String message(Exception exception) {
        return exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
    }
}
