package dev.agentworkbench;

import dev.agentworkbench.ResourceManager.Lease;
import dev.agentworkbench.ResourceManager.LeaseSnapshot;
import dev.agentworkbench.ResourceManager.ModelRequestGrant;
import dev.agentworkbench.ResourceManager.ResourceOwner;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.now;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;

/**
 * 原 API 请求的远端容量随持久事实保留，本地执行作用域单独归还 process。
 */
final class ModelRequestLeases {
    private static final Set<String> STATES = Set.of("HELD", "UNKNOWN", "RELEASED");
    private static final List<String> SOURCE_FIELDS = List.of("operationKind", "operationId", "workspaceWriteLeaseId", "ownerCoreSessionId",
        "workerLeaseId", "workerId", "workerEpoch", "executorPid", "processStartedAt", "corePid", "processSessionId", "executionNodeId",
        "repositoryBindingId", "bindingVersion", "teamId", "subtaskId", "parentRunId", "definitionId", "definitionVersion", "depth",
        "workflowRunId", "workflowNodeId", "workflowNodeAttemptId", "agentDefinitionTrialId", "candidateId", "candidateDigest", "expectedBaseVersion");
    private static final Set<String> NUMBER_FIELDS = Set.of("workerEpoch", "executorPid", "corePid", "bindingVersion", "definitionVersion", "depth", "expectedBaseVersion");
    private final ExecutionStore store;
    private final ResourceManager resources;
    private final SharedModelCapacityLedger sharedCapacity;
    private final Map<String, Lease> held = new ConcurrentHashMap<>();
    private final List<Map<String, Object>> issues = new ArrayList<>();
    private final Set<String> verifiedRecords = ConcurrentHashMap.newKeySet();
    private boolean recoveryAttempted;
    private volatile boolean recovered;
    private volatile String failure = "模型预约尚未恢复";

    ModelRequestLeases(ExecutionStore store, ResourceManager resources) {
        this.store = store;
        this.resources = resources;
        this.sharedCapacity = store.sharedModelCapacity();
    }

    boolean uses(ResourceManager manager) { return resources == manager; }

    /**
     * 完整等待发生在 catalog/store 锁外；尚未绑定的授予不消耗预算。
     */
    GrantScope acquire(String taskId, String runId, BooleanSupplier cancelled) {
        ResourceOwner owner;
        String routeId;
        String capacityKey;
        int routeVersion;
        boolean rootWaiting;
        synchronized (store) {
            requireReady();
            Map<String, Object> run = store.get("agentRun", runId), task = store.get("task", taskId);
            if (!taskId.equals(str(run, "taskId")) || !"API".equals(str(run, "engine"))
                    || !Set.of("RUNNING", "WAITING_RESOURCE", "WAITING_TOOL").contains(str(run, "state"))) {
                throw new ApiException(409, "原 API 运行不能申请模型容量");
            }
            store.requireActiveTaskExecution(task, run);
            routeId = str(run, "routeId");
            capacityKey = str(run, "modelCapacityKey");
            routeVersion = num(run, "routeVersion", 0);
            owner = ResourceOwner.agent(taskId, str(run, "taskExecutionId"), runId, str(run, "operationId"));
            rootWaiting = originalRootModel(task, run) && "RUNNING".equals(str(task, "state"));
            store.agentRunWaiting(runId, "WAITING_RESOURCE");
            if (rootWaiting) store.editTask(taskId, value -> value.put("state", "WAITING_RESOURCE"), "RESOURCE_WAIT", "等待原 API 请求的模型与路由容量");
        }
        SharedPreparation shared = sharedCapacity == null ? null : new SharedPreparation(capacityKey, routeId, routeVersion);
        ModelRequestGrant grant;
        try { grant = resources.acquireModelRequest(owner, routeId, cancelled, shared); }
        catch (ApiException exception) {
            if (sharedCapacity != null && exception.status() >= 500) block("SHARED_MODEL_PREPARATION_FAILED", Map.of());
            throw exception;
        }
        GrantScope scope = new GrantScope(grant, shared);
        try {
            if (cancelled.getAsBoolean()) throw new CancellationException("原 API 执行已停止");
            synchronized (store) {
                requireReady();
                Map<String, Object> run = store.get("agentRun", runId);
                if (!Set.of("RUNNING", "WAITING_RESOURCE", "WAITING_TOOL").contains(str(run, "state"))
                        || !"API".equals(str(run, "engine")) || !routeId.equals(str(run, "routeId")) || !owner.equals(ResourceOwner.agent(taskId, str(run, "taskExecutionId"), runId, str(run, "operationId")))) {
                    throw new ApiException(409, "模型授予与原运行来源不一致");
                }
                Map<String, Object> task = store.get("task", taskId);
                store.requireActiveTaskExecution(task, run);
                if (rootWaiting && (!originalRootModel(task, run) || !Set.of("RUNNING", "WAITING_RESOURCE").contains(str(task, "state")))) throw new ApiException(409, "原根任务已停止等待，不能恢复模型执行");
                store.agentRunWaiting(runId, "RUNNING");
                if (rootWaiting && "WAITING_RESOURCE".equals(str(task, "state"))) store.editTask(taskId, value -> value.put("state", "RUNNING"), "RESOURCE_ACQUIRED", "原 API 请求已取得模型与路由容量");
            }
            return scope;
        } catch (RuntimeException exception) {
            scope.close();
            throw exception;
        }
    }

    private boolean originalRootModel(Map<String, Object> task, Map<String, Object> run) {
        if (!str(run, "teamId").isBlank() || !str(run, "subtaskId").isBlank() || !str(run, "workflowRunId").isBlank()
                || !str(run, "agentDefinitionTrialId").isBlank() || Boolean.TRUE.equals(map(task, "collaboration").get("enabled"))
                || str(run, "operationId").isBlank() || !str(run, "operationId").equals(str(task, "activeOperation"))) return false;
        Map<String, Object> operation = store.get("operation", str(run, "operationId"));
        return "MODEL".equals(str(operation, "kind")) && str(run, "id").equals(str(operation, "agentRunId"))
            && str(task, "taskExecutionId").equals(str(run, "taskExecutionId")) && str(task, "dispatchActionId").equals(str(run, "dispatchActionId"));
    }

    Map<String, Object> prepare(Map<String, Object> request, Map<String, Object> run, GrantScope scope) {
        requireReady();
        if (scope == null || scope.manager != this || scope.closed || scope.bound || scope.reservationId != null) throw new ApiException(409, "原模型授予已关闭或已经绑定请求");
        LeaseSnapshot remote = scope.grant.remoteLease().snapshot(), local = scope.grant.localProcessLease().snapshot();
        Map<String, Object> operation = store.get("operation", str(run, "operationId"));
        Map<String, Object> source = new LinkedHashMap<>();
        for (String field : SOURCE_FIELDS) if (run.containsKey(field)) source.put(field, run.get(field));
        source.put("operationKind", "operation");
        source.put("operationId", operation.get("id"));
        Map<String, Object> execution = store.get("taskExecution", str(run, "taskExecutionId"));
        source.put("ownerCoreSessionId", execution.get("ownerCoreSessionId"));
        String timestamp = now();
        Map<String, Object> record = obj("id", remote.leaseId(), "schemaVersion", 1, "version", 1,
            "modelRequestId", request.get("id"), "taskId", request.get("taskId"), "rootTaskId", request.get("rootTaskId"),
            "projectId", request.get("projectId"), "taskExecutionId", request.get("taskExecutionId"), "dispatchActionId", request.get("dispatchActionId"),
            "agentRunId", request.get("agentRunId"), "routeId", request.get("routeId"), "routeVersion", request.get("routeVersion"),
            "engine", "API", "unit", "API_REQUEST", "state", "HELD", "createdAt", timestamp, "updatedAt", timestamp,
            "source", source, "remoteLease", serialized(remote), "localProcessLease", serialized(local));
        if (scope.shared != null) record.put("sharedCapacity", scope.shared.reference);
        request.put("modelRequestLeaseId", record.get("id"));
        validate(record, request);
        return record;
    }

    /**
     * 调用方只在原 SQLite commit 返回后移交 remote；投影失败仍保留容量并封闭准入。
     */
    void committed(GrantScope scope, Map<String, Object> record) {
        scope.bound = true;
        scope.reservationId = str(record, "id");
        verifiedRecords.add(scope.reservationId);
        try {
            Lease previous = held.putIfAbsent(scope.reservationId, scope.grant.remoteLease());
            if (previous != null && previous != scope.grant.remoteLease()) throw new IllegalStateException("duplicate model reservation handle");
            if (sharedCapacity != null) sharedCapacity.bind(store.sharedDataIdentity(), store.coreSessionId(), record);
        } catch (RuntimeException exception) {
            block("MODEL_RESERVATION_PROJECTION_FAILED", record);
            throw new ApiException(503, "原模型预约已经提交，实际容量投影未完成，停止新准入");
        }
    }

    /**
     * 仅构造原请求事务中的新事实，不执行独立事务或提前关闭句柄。
     */
    Map<String, Object> ended(Map<String, Object> request, Map<String, Object> observation) {
        String leaseId = str(request, "modelRequestLeaseId");
        if (leaseId.isBlank()) return null;
        Map<String, Object> record = store.get("modelRequestLease", leaseId);
        validate(record, store.get("modelRequest", str(request, "id")));
        if (!"HELD".equals(str(record, "state"))) throw new ApiException(409, "原模型预约已离开可接收回执的边界");
        boolean received = "RESPONSE_RECEIVED".equals(str(observation, "remoteOutcome"));
        record.putAll(obj("state", received ? "RELEASED" : "UNKNOWN", "version", num(record, "version", 0) + 1, "updatedAt", now()));
        if (received) record.putAll(obj("releasedAt", now(), "releaseReason", "RESPONSE_RECEIVED"));
        else record.put("unknownAt", now());
        return record;
    }

    void project(List<String> requestIds) {
        for (String requestId : requestIds) {
            Map<String, Object> request = store.get("modelRequest", requestId);
            String leaseId = str(request, "modelRequestLeaseId");
            if (leaseId.isBlank()) continue;
            Map<String, Object> record = store.get("modelRequestLease", leaseId);
            if (!Set.of("RELEASED", "UNKNOWN").contains(str(record, "state"))) continue;
            Lease lease = requireHandle(record);
            try {
                if (record.containsKey("sharedCapacity")) {
                    if (sharedCapacity == null) throw new ApiException(503, "原请求需要共享模型账本");
                    sharedCapacity.project(store.sharedDataIdentity(), record);
                }
                if ("RELEASED".equals(str(record, "state"))) { lease.close(); held.remove(leaseId, lease); }
            }
            catch (RuntimeException exception) { block("MODEL_RESERVATION_RELEASE_FAILED", record); throw new ApiException(503, "原释放事实已保存，容量投影失败，停止新准入"); }
        }
    }

    /**
     * 全批交叉核验通过后只恢复原 remote；历史 local 快照不代表当前进程存活。
     */
    void recover() {
        synchronized (store) {
            if (recoveryAttempted) return;
            recoveryAttempted = true;
            List<Map<String, Object>> records = store.list("modelRequestLease");
            List<LeaseSnapshot> snapshots = new ArrayList<>();
            Set<String> requests = new HashSet<>(), leaseIds = new HashSet<>(), rmRequests = new HashSet<>(), localIds = new HashSet<>();
            try {
                for (Map<String, Object> record : records) {
                    try { validate(record, store.get("modelRequest", str(record, "modelRequestId"))); }
                    catch (RuntimeException exception) {
                        issues.add(issue("MODEL_RESERVATION_RECORD_INVALID", record, "原模型预约或持久来源不完整，需修复后重启核对"));
                        throw exception;
                    }
                    verifiedRecords.add(str(record, "id"));
                    LeaseSnapshot remote = snapshot(map(record, "remoteLease")), local = snapshot(map(record, "localProcessLease"));
                    if (!requests.add(str(record, "modelRequestId")) || !leaseIds.add(remote.leaseId()) || !rmRequests.add(remote.requestId())
                            || !localIds.add(local.leaseId())) throw new ApiException(409, "原模型预约身份重复");
                    if (!"RELEASED".equals(str(record, "state"))) snapshots.add(remote);
                }
                if (leaseIds.stream().anyMatch(localIds::contains)) throw new ApiException(409, "原 remote/local 租约编号冲突");
                for (Map<String, Object> request : store.list("modelRequest")) {
                    if (!"API".equals(str(request, "engine")) || !"API_REQUEST".equals(str(request, "unit"))) continue;
                    String leaseId = str(request, "modelRequestLeaseId");
                    if (!leaseId.isBlank() && (!requests.contains(str(request, "id")) || !leaseIds.contains(leaseId))) {
                        throw new ApiException(409, "原模型请求的预约引用缺失");
                    }
                    if (leaseId.isBlank() && ("DISPATCHING".equals(str(request, "state"))
                            || "UNKNOWN".equals(str(request, "state")) && !"RESPONSE_RECEIVED".equals(str(request, "remoteOutcome")))) {
                        issues.add(issue("LEGACY_MODEL_GRANT_MISSING", request, "历史未决 API 请求没有原授予，需兼容处置，禁止生成替代租约"));
                    }
                }
                boolean legacyBlocked = !issues.isEmpty();
                if (sharedCapacity == null && records.stream().anyMatch(record -> record.containsKey("sharedCapacity"))) {
                    throw new ApiException(503, "原模型预约需要共享账本，不能退回目录内准入");
                }
                if (sharedCapacity != null) sharedCapacity.recover(store.sharedDataIdentity(), store.coreSessionId(), records);
                Map<String, Lease> restored = resources.restoreModelRequestLeases(snapshots);
                held.putAll(restored);
                store.recoverModelRequestReservations(records);
                if (sharedCapacity != null) sharedCapacity.recover(store.sharedDataIdentity(), store.coreSessionId(), store.list("modelRequestLease"));
                recovered = true;
                failure = "";
                if (legacyBlocked) block("LEGACY_MODEL_GRANT_MISSING", Map.of());
            } catch (RuntimeException exception) {
                block("MODEL_RESERVATION_RECOVERY_INVALID", Map.of());
            }
        }
    }

    List<Map<String, Object>> validateReconciliations(String taskId, Object input) {
        synchronized (store) {
            if (!store.healthy() || !recovered || issues.stream().anyMatch(issue -> taskId.equals(str(issue, "taskId")))) {
                throw new ApiException(409, "原任务模型预约来源尚未通过核对");
            }
            List<Map<String, Object>> records = unresolved(taskId);
            if (!(input instanceof List<?> values) || values.size() != records.size() || values.stream().anyMatch(value -> !(value instanceof Map<?, ?>))) {
                throw new ApiException(409, "模型请求核对必须精确列出原任务全部未决预约");
            }
            Map<String, Map<String, Object>> expected = new LinkedHashMap<>();
            for (Map<String, Object> record : records) expected.put(str(record, "id"), record);
            List<Map<String, Object>> checked = new ArrayList<>();
            for (Map<String, Object> value : objects(input)) {
                if (!value.keySet().equals(Set.of("modelRequestId", "modelRequestLeaseId", "expectedVersion", "remoteExecutionChecked", "note"))
                        || !(value.get("modelRequestId") instanceof String) || !(value.get("modelRequestLeaseId") instanceof String)
                        || !(value.get("note") instanceof String) || !Boolean.TRUE.equals(value.get("remoteExecutionChecked")) || str(value, "note").isBlank()
                        || !positiveInteger(value.get("expectedVersion"))) throw new ApiException(409, "模型请求核对缺少逐项确认或原版本");
                Map<String, Object> record = expected.remove(str(value, "modelRequestLeaseId"));
                if (record == null || !str(record, "modelRequestId").equals(str(value, "modelRequestId"))
                        || !samePositiveInteger(record.get("version"), value.get("expectedVersion"))) {
                    throw new ApiException(409, "模型请求核对编号、归属或版本已变化");
                }
                Map<String, Object> request = store.get("modelRequest", str(record, "modelRequestId"));
                validate(record, request);
                if (!"UNKNOWN".equals(str(record, "state")) || !"UNKNOWN".equals(str(request, "state"))) throw new ApiException(409, "原模型请求仍在执行或尚未完成未知收尾");
                requireHandle(record);
                checked.add(new LinkedHashMap<>(value));
            }
            if (!expected.isEmpty()) throw new ApiException(409, "模型请求核对集合不完整");
            return checked;
        }
    }

    void reconcile(String taskId, List<Map<String, Object>> entries) {
        synchronized (store) {
            List<Map<String, Object>> checked = validateReconciliations(taskId, entries);
            List<Map<String, Object>> records = new ArrayList<>();
            for (Map<String, Object> entry : checked) {
                Map<String, Object> record = store.get("modelRequestLease", str(entry, "modelRequestLeaseId"));
                record.putAll(obj("state", "RELEASED", "version", num(record, "version", 0) + 1, "updatedAt", now(), "releasedAt", now(),
                    "releaseReason", "USER_RECONCILED", "reconciliation", obj("actor", "USER", "remoteExecutionChecked", true, "note", str(entry, "note"), "createdAt", now())));
                records.add(record);
            }
            if (records.isEmpty()) return;
            store.commitRecords(Map.of("modelRequestLease", records), taskId, "MODEL_RESERVATIONS_RECONCILED", "原请求逐项人工核对后解除本机容量，远端结果与费用仍未知");
            project(records.stream().map(record -> str(record, "modelRequestId")).toList());
        }
    }

    Map<String, Object> diagnostics(String taskId, int limit) {
        if (limit < 1 || limit > 200) throw new ApiException(400, "模型预约条数应为 1 至 200");
        synchronized (store) {
            if (!taskId.isBlank()) store.get("task", taskId);
            String capturedAt = now();
            List<Map<String, Object>> records = unresolved(taskId).stream().filter(record -> verifiedRecords.contains(str(record, "id")))
                .map(record -> {
                    Map<String, Object> visible = new LinkedHashMap<>(record);
                    visible.remove("sharedCapacity");
                    return visible;
                }).toList();
            List<Map<String, Object>> visibleIssues = issues.stream().filter(issue -> taskId.isBlank() || taskId.equals(str(issue, "taskId"))).toList();
            var admission = resources.admission();
            return obj("protocolVersion", 1, "scope", "PERSISTED_API_MODEL_RESERVATIONS", "capturedAt", capturedAt,
                "coreSessionId", store.coreSessionId(), "taskId", taskId, "admission", obj("blocked", admission.blocked() || !recovered, "reason", admission.blocked() ? admission.reason() : failure),
                "recovery", obj("state", recovered && failure.isBlank() ? "READY" : "BLOCKED", "reason", failure),
                "coverage", obj("atomicWithResourceManager", false, "atomicWithExternalWaits", false, "osProcessesProbed", false, "providerStateProbed", false,
                    "billingProbed", false, "localProcessRestored", false, "scope", "SINGLE_DATA_DIR"),
                "reservations", segment("PERSISTED_UNRELEASED_API_MODEL_RESERVATIONS", capturedAt, records, limit),
                "issues", segment("API_MODEL_RESERVATION_RECOVERY_ISSUES", capturedAt, visibleIssues, limit));
        }
    }

    private Map<String, Object> segment(String scope, String capturedAt, List<Map<String, Object>> records, int limit) {
        List<Map<String, Object>> items = records.stream().limit(limit).toList();
        return obj("scope", scope, "capturedAt", capturedAt, "total", records.size(), "returned", items.size(), "hasMore", records.size() > items.size(), "items", items);
    }

    private List<Map<String, Object>> unresolved(String taskId) {
        return store.list("modelRequestLease").stream().filter(record -> !"RELEASED".equals(str(record, "state")) && (taskId.isBlank() || taskId.equals(str(record, "taskId")))).toList();
    }

    private void validate(Map<String, Object> record, Map<String, Object> request) {
        if (!positiveInteger(record.get("schemaVersion")) || ((Number) record.get("schemaVersion")).longValue() != 1 || !positiveInteger(record.get("version"))
                || ((Number) record.get("version")).longValue() >= Integer.MAX_VALUE || !STATES.contains(str(record, "state"))
                || !"API".equals(str(record, "engine")) || !"API_REQUEST".equals(str(record, "unit"))
                || !(record.get("id") instanceof String) || str(record, "id").isBlank()
                || !(record.get("modelRequestId") instanceof String) || str(record, "modelRequestId").isBlank()
                || !str(record, "id").equals(str(request, "modelRequestLeaseId")) || !str(record, "modelRequestId").equals(str(request, "id"))) {
            throw new ApiException(409, "原模型预约协议或反向引用不完整");
        }
        Map<String, Object> run = store.get("agentRun", str(record, "agentRunId"));
        if (record.containsKey("sharedCapacity")) {
            Map<String, Object> shared = map(record, "sharedCapacity");
            if (!shared.keySet().equals(Set.of("ledgerId", "capacityKey", "dataIdentity", "ownerCoreSessionId"))
                    || shared.values().stream().anyMatch(value -> !(value instanceof String text) || text.isBlank())
                    || !str(run, "modelCapacityKey").equals(str(shared, "capacityKey"))
                    || !str(map(record, "source"), "ownerCoreSessionId").equals(str(shared, "ownerCoreSessionId"))) {
                throw new ApiException(409, "共享容量预约与原运行的固定来源不一致");
            }
        } else if (sharedCapacity != null && !"RELEASED".equals(str(record, "state"))) {
            throw new ApiException(503, "历史未决模型预约缺少共享来源，需先在原版本完成核对");
        }
        for (String field : List.of("taskId", "rootTaskId", "projectId", "taskExecutionId", "dispatchActionId", "agentRunId", "routeId", "engine", "unit")) {
            if (!(record.get(field) instanceof String) || str(record, field).isBlank() || !str(record, field).equals(str(request, field))) throw new ApiException(409, "原请求与预约来源不一致");
        }
        for (String field : List.of("taskId", "rootTaskId", "projectId", "taskExecutionId", "dispatchActionId", "routeId", "engine")) {
            if (!str(record, field).equals(str(run, field))) throw new ApiException(409, "原运行与预约来源不一致");
        }
        for (String field : SOURCE_FIELDS) {
            if (Set.of("operationKind", "operationId", "ownerCoreSessionId").contains(field)) continue;
            if (run.containsKey(field) != request.containsKey(field) || run.containsKey(field) && !run.get(field).equals(request.get(field))) throw new ApiException(409, "原请求与运行的完整来源不一致");
        }
        if (!positiveInteger(record.get("routeVersion")) || !positiveInteger(request.get("routeVersion")) || !positiveInteger(run.get("routeVersion"))
                || num(record, "routeVersion", 0) != num(request, "routeVersion", -1)
                || num(record, "routeVersion", 0) != num(run, "routeVersion", -1) || !"API_REQUEST".equals(str(run, "callUnit"))) throw new ApiException(409, "原模型路由版本或请求单位不完整");
        Map<String, Object> task = store.get("task", str(record, "taskId"));
        if (!str(task, "id").equals(str(record, "rootTaskId")) || !str(task, "projectId").equals(str(record, "projectId"))) throw new ApiException(409, "原模型预约缺少根任务来源");
        Map<String, Object> execution = store.get("taskExecution", str(record, "taskExecutionId")), action = store.get("dispatchAction", str(record, "dispatchActionId"));
        if (!str(record, "taskId").equals(str(execution, "taskId")) || !str(record, "taskId").equals(str(action, "taskId"))
                || !str(record, "projectId").equals(str(execution, "projectId")) || !str(record, "projectId").equals(str(action, "projectId"))
                || !str(record, "rootTaskId").equals(str(execution, "rootTaskId"))
                || !str(action, "id").equals(str(execution, "dispatchActionId")) || !str(execution, "id").equals(str(action, "taskExecutionId"))) throw new ApiException(409, "原模型预约的根领取来源不完整");
        Map<String, Object> source = map(record, "source");
        if (!SOURCE_FIELDS.containsAll(source.keySet()) || !"operation".equals(str(source, "operationKind"))
                || str(source, "ownerCoreSessionId").isBlank() || !str(source, "ownerCoreSessionId").equals(str(execution, "ownerCoreSessionId"))
                || !str(source, "ownerCoreSessionId").equals(str(action, "ownerCoreSessionId"))) throw new ApiException(409, "原模型预约的受信来源不完整");
        Map<String, Object> expectedSource = new LinkedHashMap<>();
        for (String field : SOURCE_FIELDS) if (run.containsKey(field)) expectedSource.put(field, run.get(field));
        expectedSource.put("operationKind", "operation");
        expectedSource.put("operationId", run.get("operationId"));
        expectedSource.put("ownerCoreSessionId", execution.get("ownerCoreSessionId"));
        if (!source.equals(expectedSource)) throw new ApiException(409, "原模型预约缺少完整受信来源");
        for (var entry : source.entrySet()) {
            if (NUMBER_FIELDS.contains(entry.getKey())) {
                if (!(entry.getValue() instanceof Number number) || !Double.isFinite(number.doubleValue()) || number.doubleValue() != number.longValue() || number.longValue() < 0) throw new ApiException(409, "原来源数值无效");
            } else if (!(entry.getValue() instanceof String)) throw new ApiException(409, "原来源类型无效");
            if (!Set.of("operationKind", "ownerCoreSessionId").contains(entry.getKey()) && !entry.getValue().equals(run.get(entry.getKey()))) throw new ApiException(409, "原模型预约来源与运行不一致");
        }
        Map<String, Object> operation = store.get("operation", str(source, "operationId"));
        for (String field : List.of("taskId", "agentRunId", "taskExecutionId", "dispatchActionId")) if (!str(record, field).equals(str(operation, field))) throw new ApiException(409, "原模型预约的操作来源不一致");
        if (!str(source, "workerLeaseId").isBlank()) {
            Map<String, Object> workerLease = store.get("workerLease", str(source, "workerLeaseId"));
            for (String field : List.of("taskId", "agentRunId", "taskExecutionId", "dispatchActionId")) if (!str(record, field).equals(str(workerLease, field))) throw new ApiException(409, "原模型预约的 Worker 领取来源不一致");
            for (String field : List.of("operationKind", "operationId", "workerId")) if (!str(source, field).equals(str(workerLease, field))) throw new ApiException(409, "原 Worker 与操作来源不一致");
            if (num(source, "workerEpoch", -1) != num(workerLease, "epoch", -2)) throw new ApiException(409, "原 Worker epoch 不一致");
            Map<String, Object> worker = store.get("worker", str(source, "workerId"));
            if (num(worker, "epoch", -1) != num(source, "workerEpoch", -2)) throw new ApiException(409, "原 Worker 记录不一致");
            for (String field : List.of("executorPid", "processStartedAt", "corePid", "processSessionId", "executionNodeId", "repositoryBindingId", "bindingVersion")) {
                if (source.containsKey(field) && !source.get(field).equals(workerLease.get(field))) throw new ApiException(409, "原 Worker 领取的进程来源不一致");
            }
            if (!(source.get("executorPid") instanceof Number pid) || pid.longValue() < 1
                    || !(worker.get("pid") instanceof Number workerPid) || pid.longValue() != workerPid.longValue()
                    || !str(source, "processStartedAt").equals(str(worker, "processStartedAt"))) throw new ApiException(409, "原 Worker PID 或出生时间不一致");
        }
        LeaseSnapshot remote = snapshot(map(record, "remoteLease")), local = snapshot(map(record, "localProcessLease"));
        ResourceOwner owner = ResourceOwner.agent(str(record, "taskId"), str(record, "taskExecutionId"), str(record, "agentRunId"), remote.owner().operationId());
        String routeId = str(record, "routeId");
        if (routeId.contains(":") || routeId.codePoints().anyMatch(Character::isWhitespace) || !remote.leaseId().equals(str(record, "id"))
                || remote.leaseId().equals(local.leaseId()) || !remote.requestId().equals(local.requestId()) || !remote.owner().equals(local.owner())
                || !remote.owner().equals(owner) || !remote.owner().operationId().isEmpty() && !remote.owner().operationId().equals(str(source, "operationId"))
                || !remote.grantedAt().equals(local.grantedAt()) || remote.sequence() <= local.sequence()
                || !remote.resources().equals(Map.of("model", 1, "route:" + routeId, 1)) || !local.resources().equals(Map.of("process", 1))) throw new ApiException(409, "原模型双授予与预约来源不一致");
        Instant.parse(str(record, "createdAt")); Instant.parse(str(record, "updatedAt"));
        if ("RELEASED".equals(str(record, "state"))) {
            Instant.parse(str(record, "releasedAt"));
            if ("USER_RECONCILED".equals(str(record, "releaseReason"))) {
                Map<String, Object> reconciliation = map(record, "reconciliation");
                if (!"USER".equals(str(reconciliation, "actor")) || !(reconciliation.get("note") instanceof String) || str(reconciliation, "note").isBlank()) throw new ApiException(409, "原逐项人工核对依据不完整");
                Instant.parse(str(reconciliation, "createdAt"));
            }
            if (!Set.of("RESPONSE_RECEIVED", "USER_RECONCILED").contains(str(record, "releaseReason"))
                    || "RESPONSE_RECEIVED".equals(str(record, "releaseReason")) && !"RESPONSE_RECEIVED".equals(str(request, "remoteOutcome"))
                    || "USER_RECONCILED".equals(str(record, "releaseReason")) && (!"UNKNOWN".equals(str(request, "state")) || !Boolean.TRUE.equals(map(record, "reconciliation").get("remoteExecutionChecked")))) throw new ApiException(409, "原释放依据不完整");
        } else if (!Set.of("DISPATCHING", "UNKNOWN").contains(str(request, "state"))) throw new ApiException(409, "原未决预约与请求终态冲突");
    }

    private Lease requireHandle(Map<String, Object> record) {
        Lease lease = held.get(str(record, "id"));
        if (lease == null || !lease.snapshot().equals(snapshot(map(record, "remoteLease")))) {
            block("MODEL_RESERVATION_HANDLE_MISSING", record);
            throw new ApiException(503, "原模型预约的实际句柄未通过核对，停止新准入");
        }
        return lease;
    }

    private void requireReady() {
        if (!recovered || resources.admission().blocked() || !store.healthy()) throw new ApiException(503, "模型预约恢复或存储未通过核对，停止新准入");
    }

    private void block(String code, Map<String, Object> source) {
        synchronized (store) {
            failure = "原模型预约恢复或容量投影不完整，停止新增派发";
            if (issues.stream().noneMatch(value -> code.equals(str(value, "code")))) issues.add(issue(code, source, failure));
            resources.blockAdmission(failure);
        }
    }

    private Map<String, Object> issue(String code, Map<String, Object> source, String reason) {
        boolean reservation = source.containsKey("remoteLease");
        return obj("code", code, "modelRequestId", reservation ? str(source, "modelRequestId") : str(source, "id"),
            "modelRequestLeaseId", reservation ? str(source, "id") : str(source, "modelRequestLeaseId"), "taskId", str(source, "taskId"), "agentRunId", str(source, "agentRunId"), "routeId", str(source, "routeId"), "reason", reason);
    }

    private static boolean positiveInteger(Object value) {
        if (value instanceof BigInteger number) return number.signum() > 0 && number.bitLength() <= Long.SIZE - 1;
        return value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long
            ? ((Number) value).longValue() > 0 : false;
    }

    private static boolean samePositiveInteger(Object first, Object second) {
        return positiveInteger(first) && positiveInteger(second)
            && ((Number) first).longValue() == ((Number) second).longValue();
    }

    private Map<String, Object> serialized(LeaseSnapshot lease) {
        ResourceOwner owner = lease.owner();
        return obj("leaseId", lease.leaseId(), "requestId", lease.requestId(), "owner", obj("ownerId", owner.ownerId(), "taskId", owner.taskId(),
            "taskExecutionId", owner.taskExecutionId(), "agentRunId", owner.agentRunId(), "operationId", owner.operationId()),
            "resources", lease.resources(), "sequence", lease.sequence(), "grantedAt", lease.grantedAt().toString());
    }

    private LeaseSnapshot snapshot(Map<String, Object> value) {
        if (!value.keySet().equals(Set.of("leaseId", "requestId", "owner", "resources", "sequence", "grantedAt")) || !positiveInteger(value.get("sequence"))
                || !(value.get("leaseId") instanceof String) || !(value.get("requestId") instanceof String) || !(value.get("grantedAt") instanceof String)
                || str(value, "leaseId").isBlank() || str(value, "requestId").isBlank()) throw new ApiException(409, "原模型租约结构不完整");
        Map<String, Object> source = map(value, "owner");
        if (!source.keySet().equals(Set.of("ownerId", "taskId", "taskExecutionId", "agentRunId", "operationId")) || source.values().stream().anyMatch(item -> !(item instanceof String))) throw new ApiException(409, "原模型租约主体结构不完整");
        Map<String, Integer> amounts = new LinkedHashMap<>();
        for (var entry : map(value, "resources").entrySet()) {
            if (!positiveInteger(entry.getValue()) || ((Number) entry.getValue()).longValue() != 1) throw new ApiException(409, "原模型租约数量无效");
            amounts.put(entry.getKey(), 1);
        }
        return new LeaseSnapshot(str(value, "leaseId"), str(value, "requestId"), new ResourceOwner(str(source, "ownerId"), str(source, "taskId"), str(source, "taskExecutionId"), str(source, "agentRunId"), str(source, "operationId")), amounts,
            ((Number) value.get("sequence")).longValue(), Instant.parse(str(value, "grantedAt")));
    }

    final class GrantScope implements AutoCloseable {
        private final ModelRequestLeases manager = ModelRequestLeases.this;
        private final ModelRequestGrant grant;
        private final SharedPreparation shared;
        private boolean bound;
        private boolean closed;
        private String reservationId;

        private GrantScope(ModelRequestGrant grant, SharedPreparation shared) { this.grant = grant; this.shared = shared; }

        @Override
        public synchronized void close() {
            if (closed) return;
            closed = true;
            try { grant.localProcessLease().close(); }
            finally {
                if (!bound) {
                    try { if (shared != null) shared.abort(grant.remoteLease().snapshot()); }
                    catch (RuntimeException exception) { block("SHARED_MODEL_ABORT_FAILED", Map.of()); throw exception; }
                    finally { grant.remoteLease().close(); }
                }
            }
        }
    }

    private final class SharedPreparation implements ResourceManager.ModelReservation {
        private final String dataIdentity;
        private final String capacityKey;
        private final String routeId;
        private final int routeVersion;
        private Map<String, Object> reference;
        private boolean attempted;

        private SharedPreparation(String capacityKey, String routeId, int routeVersion) {
            this.dataIdentity = store.sharedDataIdentity();
            this.capacityKey = capacityKey;
            this.routeId = routeId;
            this.routeVersion = routeVersion;
        }

        @Override
        public boolean tryPrepare(LeaseSnapshot remote) {
            attempted = true;
            reference = sharedCapacity.tryPrepare(dataIdentity, store.coreSessionId(), capacityKey, remote, routeId, routeVersion);
            attempted = reference != null;
            return reference != null;
        }

        @Override
        public void abort(LeaseSnapshot remote) {
            if (!attempted) return;
            sharedCapacity.abort(dataIdentity, store.coreSessionId(), remote.leaseId(), remote);
            attempted = false;
            reference = null;
        }
    }
}
