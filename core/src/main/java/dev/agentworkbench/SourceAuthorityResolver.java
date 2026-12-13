package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.SourceWorkspaceIdentity;
import dev.agentworkbench.runtime.WorkspaceRuntime;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static dev.agentworkbench.Json.obj;

/**
 * 候选：只从本核心仍在执行的 API MODEL 原操作重解算 SOURCE 根阶段权限。
 * 普通原生根 MODEL 沿用同一宿主校验，仅向当前阶段提供固定快照引用与覆盖摘要。
 */
final class SourceAuthorityResolver {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> MODEL_KINDS = Set.of("INVESTIGATE", "DESIGN", "PROPOSAL", "CRITIQUE", "SYNTHESIS", "IMPLEMENT", "REPAIR");
    private static final List<String> NON_ROOT = List.of("subtaskId", "parentRunId", "parentSubtaskId", "definitionId", "workflowRunId", "workflowNodeId", "workflowNodeAttemptId", "workflowAncestorNodeIds");
    private static final List<String> AUTHORIZATION_FIELDS = List.of("contract", "execution", "workspaceSelection", "routeId", "routeSnapshot", "locks", "mcpAuthorization", "collaboration", "policyVersion", "retrievalSelection");
    private final ExecutionStore store;
    private final ClaimSource claims;
    private final PhysicalVerifier physical;
    private final Clock clock;
    private final String policyVersion;
    private final View view;

    /**
     * 宿主钩子必须检查私有 claim、单调时钟与存活状态；不得由 API 参数或数据库摘要实现。
     */
    interface ClaimSource {
        HostClaim requireCurrent(String operationId);
    }

    record HostClaim(Map<String, Object> workerIdentity, String claimDigest) {
        HostClaim {
            workerIdentity = frozenMap(workerIdentity);
            requireDigest(claimDigest);
        }
    }

    record View(int protocolVersion, String optionsDigest, String libraryManifestDigest) {
        View(String optionsDigest, String libraryManifestDigest) { this(1, optionsDigest, libraryManifestDigest); }

        View {
            if (protocolVersion != 1 && protocolVersion != 2) throw denied("SOURCE 分析协议版本无效");
            requireDigest(optionsDigest);
            requireDigest(libraryManifestDigest);
        }

        Map<String, Object> fields() {
            return obj("protocolVersion", protocolVersion, "engine", "typescript", "engineVersion", "5.7.2", "optionsDigest", optionsDigest, "libraryManifestDigest", libraryManifestDigest);
        }
    }

    /**
     * 物理核验只接宿主冻结事实，必须在 store 锁外执行；返回值不产生额外读取权限。
     */
    interface PhysicalVerifier {
        Map<String, Object> verify(PhysicalWorkspace workspace);
    }

    record PhysicalWorkspace(Path dataDirectory, String taskId, String workspace, String claimedRealDirectory, String sourcePath, String inputVersion, Map<String, Object> taskFacts) {
        PhysicalWorkspace {
            taskFacts = frozenMap(taskFacts);
        }
    }

    /**
     * 不可变持久 envelope；构造器私有，摘要只校验字节，消费时仍须从原 operation 重解算。
     */
    static final class Envelope {
        private final Map<String, Object> fields;
        private final String canonicalJson;
        private final String digest;

        private Envelope(Map<String, Object> fields) {
            this.fields = frozenMap(fields);
            this.canonicalJson = canonical(this.fields);
            this.digest = SourceSnapshotMetadata.digest(canonicalJson);
        }

        Map<String, Object> fields() { return fields; }
        String canonicalJson() { return canonicalJson; }
        String digest() { return digest; }
        String operationId() { return text(map(fields, "references"), "operationId"); }
        String taskId() { return text(map(fields, "references"), "taskId"); }
        Map<String, Object> workspace() { return map(fields, "workspace"); }
        Map<String, Object> view() { return map(fields, "view"); }
        String scopeDigest() { return text(fields, "scopeDigest"); }

        boolean permitsRead(String path) {
            if (path == null || path.isBlank() || path.length() > 1024 || path.indexOf('\\') >= 0 || path.startsWith("/") || path.indexOf(':') >= 0
                    || path.codePoints().anyMatch(point -> point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE)
                    || path.chars().anyMatch(Character::isISOControl) || List.of(path.split("/", -1)).stream().anyMatch(part -> part.isEmpty() || part.equals(".") || part.equals("..") || part.equalsIgnoreCase(".git"))) return false;
            Map<String, Object> scope = map(fields, "scope");
            requireLayers(scope.get("readScopeLayers"));
            return AgentPermissions.permits(scope, "read", path);
        }

        boolean permitsSearch(String path) { return permitsRead(path); }
    }

    SourceAuthorityResolver(ExecutionStore store, ClaimSource claims, PhysicalVerifier physical, Clock clock, String policyVersion, View view) {
        this.store = Objects.requireNonNull(store);
        this.claims = Objects.requireNonNull(claims);
        this.physical = Objects.requireNonNull(physical);
        this.clock = Objects.requireNonNull(clock);
        this.policyVersion = nonblank(policyVersion);
        this.view = Objects.requireNonNull(view);
    }

    /**
     * 唯一运行入口只接受宿主 operationId；数据库快照、锁外物理核验及二次数据库复查分离。
     */
    Envelope resolve(String operationId) {
        nonblank(operationId);
        if (Thread.holdsLock(store)) throw denied("SOURCE 物理核验不能从 store 锁内调用");
        State before;
        synchronized (store) { before = readState(operationId); }
        Map<String, Object> identity = frozenMap(physical.verify(before.physical()));
        if (identity.isEmpty()) throw denied("物理现场身份缺失");
        State after;
        synchronized (store) { after = readState(operationId); }
        if (!canonical(before.fields()).equals(canonical(after.fields())) || !before.physical().equals(after.physical())) throw denied("SOURCE 核验期间宿主归属已变化");
        Map<String, Object> fields = new LinkedHashMap<>(after.fields());
        fields.put("workspaceIdentity", identity);
        Map<String, Object> workspace = new LinkedHashMap<>(map(fields, "workspace"));
        workspace.put("identityDigest", SourceSnapshotMetadata.digest(canonical(identity)));
        fields.put("workspace", workspace);
        return new Envelope(fields);
    }

    /**
     * 已登记引用必须与当前原 actor 的完整 envelope 精确相等，不能把旧 digest 当成 bearer token。
     */
    Envelope requireCurrent(Envelope original) {
        Objects.requireNonNull(original);
        Envelope current = resolve(original.operationId());
        if (!original.canonicalJson().equals(current.canonicalJson())) throw denied("SOURCE 原授权身份已变化");
        return current;
    }

    /**
     * 物理核验完成后的提交门禁只重解算宿主事实，可在 store 事务边界持锁调用。
     */
    void requireCurrentFacts(Envelope original) {
        Objects.requireNonNull(original);
        synchronized (store) {
            Map<String, Object> expected = new LinkedHashMap<>(original.fields());
            expected.remove("workspaceIdentity");
            Map<String, Object> workspace = new LinkedHashMap<>(map(expected, "workspace"));
            workspace.remove("identityDigest");
            expected.put("workspace", workspace);
            if (!canonical(expected).equals(canonical(readState(original.operationId()).fields()))) throw denied("SOURCE 提交前原宿主事实已变化");
        }
    }

    /**
     * 重开读取先校验 canonical 字节与摘要，再从存储中的 operationId 重解算全部宿主事实。
     */
    Envelope resolveStored(String canonicalJson, String digest) {
        requireDigest(digest);
        String checked = SourceSnapshotMetadata.canonicalJson(canonicalJson);
        if (!checked.equals(canonicalJson) || !digest.equals(SourceSnapshotMetadata.digest(checked))) throw denied("SOURCE authority 持久字节损坏");
        try {
            Map<String, Object> stored = JSON.readValue(checked, new com.fasterxml.jackson.core.type.TypeReference<>() { });
            Envelope current = resolve(text(map(stored, "references"), "operationId"));
            if (!current.canonicalJson().equals(checked)) throw denied("SOURCE authority 不再属于原宿主运行");
            return current;
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw denied("SOURCE authority 结构无效"); }
    }

    private State readState(String operationId) {
        if (!store.healthy()) throw new ApiException(503, "SOURCE 存储已封闭");
        Instant now = clock.instant();
        Map<String, Object> operation = store.get("operation", operationId);
        equal(text(operation, "id"), operationId);
        equal(text(operation, "kind"), "MODEL");
        equal(text(operation, "state"), "DISPATCHED");
        equal(integer(operation, "dispatchCount"), 1L);
        absentActor(operation);
        Map<String, Object> task = store.get("task", text(operation, "taskId"));
        String taskId = text(task, "id"), projectId = text(task, "projectId"), sessionId = text(task, "sessionId");
        equal(text(task, "state"), "RUNNING");
        equal(text(task, "activeOperation"), operationId);
        if (task.containsKey("workflow") && !map(task, "workflow").isEmpty()) throw denied("SOURCE 暂不支持流程 actor");
        if (task.containsKey("pendingWorkflowGenerationId") || task.containsKey("pendingTerminalId")) throw denied("SOURCE 暂不支持生成或终端根意图");
        Map<String, Object> run = store.get("agentRun", text(operation, "agentRunId"));
        equal(text(run, "taskId"), taskId); equal(text(run, "rootTaskId"), taskId);
        equal(text(run, "projectId"), projectId); equal(text(run, "sessionId"), sessionId);
        equal(text(run, "operationId"), operationId);
        if (!Set.of("RUNNING", "WAITING_TOOL").contains(text(run, "state"))) throw denied("SOURCE 原运行不在模型或工具阶段");
        absentActor(run);
        if (run.containsKey("depth")) equal(integer(run, "depth"), 0L);
        Map<String, Object> teamReference = Map.of();
        equal(task.containsKey("teamId"), run.containsKey("teamId"));
        if (task.containsKey("teamId")) {
            equal(text(run, "teamId"), text(task, "teamId")); equal(integer(run, "depth"), 0L);
            Map<String, Object> team = store.get("team", text(task, "teamId"));
            equal(text(team, "taskId"), taskId); equal(text(team, "projectId"), projectId); equal(text(team, "sessionId"), sessionId);
            teamReference = obj("id", text(team, "id"), "version", positive(team, "version"), "depth", 0);
        } else if (run.containsKey("depth")) throw denied("SOURCE 无团队根不应带派生深度");
        long runAttempt = positive(run, "attempt");
        long recordedRuns = store.list("agentRun").stream().filter(value -> taskId.equals(value.get("taskId")) && text(run, "stage").equals(value.get("stage"))).count();
        equal(runAttempt, recordedRuns);
        Map<String, Object> stage = stage(task, run);
        equal(text(operation, "stage"), text(run, "stage"));
        equal(text(stage, "kind"), text(run, "kind")); equal(text(stage, "role"), text(run, "role"));
        equal(bool(stage, "readOnly"), bool(run, "readOnly"));
        if (!MODEL_KINDS.contains(text(run, "kind"))) throw denied("SOURCE 仅支持 MODEL ROOT_STAGE");
        Map<String, Object> root = store.get("taskExecution", text(task, "taskExecutionId"));
        Map<String, Object> action = store.get("dispatchAction", text(task, "dispatchActionId"));
        for (Map<String, Object> record : List.of(root, action)) {
            equal(text(record, "taskId"), taskId); equal(text(record, "projectId"), projectId); equal(text(record, "sessionId"), sessionId);
            equal(text(record, "ownerCoreSessionId"), store.coreSessionId());
            equal(positive(record, "ownerCorePid"), ProcessHandle.current().pid());
            equal(text(record, "ownerCoreStartedAt"), ProcessHandle.current().info().startInstant().map(Instant::toString).orElseThrow());
            if (record.containsKey("endedAt")) throw denied("SOURCE 原根已收尾");
        }
        equal(text(root, "rootTaskId"), taskId);
        equal(text(root, "state"), "RUNNING"); equal(text(action, "state"), "CLAIMED"); equal(text(action, "kind"), "ROOT_TASK");
        equal(text(root, "dispatchActionId"), text(action, "id")); equal(text(action, "taskExecutionId"), text(root, "id"));
        long rootAttempt = positive(root, "attempt"); equal(rootAttempt, positive(action, "attempt")); equal(integer(action, "dispatchCount"), 1L);
        equal(text(map(task, "taskExecution"), "id"), text(root, "id")); equal(positive(map(task, "taskExecution"), "attempt"), rootAttempt);
        equal(text(map(task, "taskExecution"), "state"), "RUNNING"); equal(text(map(task, "dispatch"), "id"), text(action, "id"));
        equal(text(map(task, "dispatch"), "state"), "CLAIMED"); equal(integer(map(task, "dispatch"), "dispatchCount"), 1L);
        for (Map<String, Object> record : List.of(operation, run)) {
            equal(text(record, "taskExecutionId"), text(root, "id")); equal(text(record, "dispatchActionId"), text(action, "id"));
        }
        if (store.hasUnknownEffects(taskId) || store.hasUnknownTaskExecution(taskId)) throw denied("SOURCE 根执行仍有未知效果");
        Map<String, Object> authorization = new LinkedHashMap<>();
        for (String field : AUTHORIZATION_FIELDS) if (task.containsKey(field)) authorization.put(field, task.get(field));
        Map<String, Object> collaboration = map(task, "collaboration"), originalCollaboration = map(map(action, "authorization"), "collaboration");
        long spawned = integer(collaboration, "spawned"), originalSpawned = integer(originalCollaboration, "spawned");
        if (spawned < 0 || spawned < originalSpawned || spawned > positive(collaboration, "maxTotal")) throw denied("SOURCE 根委派累计数无效");
        bool(collaboration, "enabled");
        if (bool(collaboration, "enabled") && teamReference.isEmpty()) throw denied("SOURCE 协作根缺少原团队归属");
        authorization = authorityPolicy(authorization);
        equal(canonical(authorityPolicy(map(action, "authorization"))), canonical(authorization));
        equal(text(task, "policyVersion"), policyVersion); equal(text(root, "policyVersion"), policyVersion);
        Map<String, Object> contract = map(task, "contract"), execution = map(task, "execution");
        equal(bool(contract, "confirmed"), true);
        positive(contract, "version"); equal(integer(root, "contractVersion"), integer(contract, "version"));
        equal(integer(root, "authorizationVersion"), positive(execution, "version"));
        requireCapabilities(contract.get("permissions"));
        requireScopes(contract.get("scope"));
        equal(canonical(optionalMap(task, "workspaceSelection")), canonical(optionalMap(root, "workspaceSelection")));
        Map<String, Object> route = store.get("route", text(task, "routeId")), routeSnapshot = map(task, "routeSnapshot");
        equal(bool(route, "enabled"), true);
        String engine = text(route, "engine");
        equal(text(routeSnapshot, "engine"), engine);
        equal(text(run, "engine"), engine);
        equal(canonical(routeAuthorization(route)), canonical(routeAuthorization(routeSnapshot)));
        if ("API".equals(engine)) {
            equal(text(run, "model"), text(route, "model"));
        } else {
            if (!Set.of("CODEX", "CLAUDE").contains(engine) || !teamReference.isEmpty() || bool(collaboration, "enabled")
                    || task.containsKey("retrievalSelection") || run.containsKey("agentDefinitionTrialId") || operation.containsKey("agentDefinitionTrialId")) {
                throw denied("原生 SOURCE 输入仅支持普通根模型阶段");
            }
            equal(text(run, "callUnit"), "CLI_SESSION");
            equal(text(run, "state"), "RUNNING");
            equal(string(run, "model"), string(route, "model"));
        }
        equal(string(run, "provider"), string(route, "provider"));
        for (Map<String, Object> record : List.of(routeSnapshot, run, operation)) {
            String idField = record == routeSnapshot ? "id" : "routeId";
            String versionField = record == routeSnapshot ? "version" : "routeVersion";
            equal(text(record, idField), text(route, "id")); equal(positive(record, versionField), positive(route, "version"));
        }
        Map<String, Object> permissions = map(run, "permissions");
        List<String> capabilities = requireCapabilities(permissions.get("capabilities"));
        List<List<String>> read = requireLayers(permissions.get("readScopeLayers"));
        requireLayers(permissions.get("writeScopeLayers"));
        equal(canonical(permissions), canonical(CollaborationPolicy.rootPermissions(task, stage)));
        equal(read, List.of(List.of("**")));
        positive(map(task, "collaboration"), "version");
        List<Map<String, Object>> profiles = objectList(task.get("profileSnapshot"));
        List<Map<String, Object>> profileVersions = new ArrayList<>();
        for (Map<String, Object> profile : profiles) if (text(stage, "role").equals(text(profile, "role"))) {
            positive(profile, "version"); AgentPermissions.capabilities(profile.get("capabilities"));
            profileVersions.add(obj("id", text(profile, "id"), "version", profile.get("version")));
        }
        equal(canonical(obj("items", profileVersions)), canonical(obj("items", run.get("profileVersions"))));
        Map<String, Object> node = store.get("executionNode", text(execution, "executionNodeId"));
        Map<String, Object> binding = store.get("repositoryBinding", text(execution, "repositoryBindingId"));
        equal(text(store.get("executionSettings", "local"), "executionNodeId"), text(node, "id"));
        equal(text(binding, "executionNodeId"), text(node, "id")); equal(text(binding, "projectId"), projectId);
        equal(bool(node, "enabled"), true); equal(bool(binding, "enabled"), true);
        equal(positive(node, "version"), positive(execution, "nodeVersion")); equal(positive(binding, "version"), positive(execution, "bindingVersion"));
        equal(text(binding, "path"), text(execution, "sourcePath"));
        HostClaim host = claims.requireCurrent(operationId);
        if (host == null) throw denied("SOURCE 缺少宿主私有 claim");
        Map<String, Object> identity = host.workerIdentity(), worker = store.get("worker", text(identity, "id"));
        Map<String, Object> lease = store.get("workerLease", text(operation, "workerLeaseId"));
        equal(text(worker, "state"), "RUNNING"); equal(text(lease, "state"), "ACTIVE"); equal(text(lease, "stopState"), "RUNNING");
        future(worker, now); future(lease, now);
        equal(text(lease, "operationKind"), "operation"); equal(text(lease, "operationType"), "MODEL"); equal(text(lease, "subjectId"), taskId);
        equal(text(lease, "operationId"), operationId); equal(text(lease, "agentRunId"), text(run, "id"));
        equal(text(lease, "taskId"), taskId); equal(text(lease, "projectId"), projectId); equal(text(lease, "claimDigest"), host.claimDigest());
        equal(text(lease, "taskExecutionId"), text(root, "id")); equal(text(lease, "dispatchActionId"), text(action, "id"));
        equal(text(node, "workerId"), text(worker, "id")); equal(positive(node, "epoch"), positive(worker, "epoch"));
        equal(text(worker, "executionNodeId"), text(node, "id"));
        for (String field : List.of("id", "executionNodeId", "epoch", "deployment", "pid", "processStartedAt")) equal(required(worker, field), required(identity, field));
        positive(worker, "pid"); Instant.parse(text(worker, "processStartedAt"));
        String deployment = text(worker, "deployment");
        if (!Set.of("CORE_PROCESS", "LOCAL_PROCESS").contains(deployment)) throw denied("SOURCE Worker 部署无效");
        equal(text(execution, "deployment"), deployment);
        positive(execution, "protocolVersion"); equal(integer(execution, "protocolVersion"), 1L);
        equal(integer(worker, "protocolVersion"), (long) WorkerWire.PROTOCOL_VERSION); equal(integer(node, "protocolVersion"), 1L);
        if ("CORE_PROCESS".equals(deployment)) {
            equal(positive(worker, "pid"), ProcessHandle.current().pid());
            equal(text(worker, "processStartedAt"), ProcessHandle.current().info().startInstant().map(Instant::toString).orElseThrow());
        } else {
            for (String field : List.of("corePid", "coreStartedAt", "processSessionId", "parentPid")) equal(required(worker, field), required(identity, field));
            equal(positive(worker, "corePid"), ProcessHandle.current().pid());
            equal(text(worker, "coreStartedAt"), ProcessHandle.current().info().startInstant().map(Instant::toString).orElseThrow());
        }
        for (Map<String, Object> record : List.of(operation, run, lease)) {
            equal(text(record, "workerId"), text(worker, "id")); equal(text(record, "executionNodeId"), text(node, "id"));
            equal(positive(record, record == lease ? "epoch" : "workerEpoch"), positive(worker, "epoch"));
            equal(text(record, "repositoryBindingId"), text(binding, "id")); equal(positive(record, "bindingVersion"), positive(binding, "version"));
            equal(text(record, "deployment"), deployment); equal(positive(record, "executorPid"), positive(worker, "pid"));
            equal(text(record, "processStartedAt"), text(worker, "processStartedAt"));
            if ("LOCAL_PROCESS".equals(deployment)) {
                equal(positive(record, "corePid"), positive(worker, "corePid")); equal(text(record, "processSessionId"), text(worker, "processSessionId"));
            }
        }
        equal(text(run, "workerLeaseId"), text(lease, "id")); equal(integer(lease, "authorizationVersion"), integer(execution, "version"));
        Map<String, Object> writeIdentity = Map.of();
        if (task.containsKey("workspaceWriteLeaseId")) {
            String writeId = text(task, "workspaceWriteLeaseId");
            for (Map<String, Object> record : List.of(root, action, run, operation, lease)) equal(text(record, "workspaceWriteLeaseId"), writeId);
            Map<String, Object> write = store.get("workspaceWriteLease", writeId);
            equal(text(write, "state"), "HELD"); equal(bool(write, "protectionReleased"), false);
            equal(text(write, "taskId"), taskId); equal(text(write, "projectId"), projectId);
            equal(text(write, "taskExecutionId"), text(root, "id")); equal(text(write, "dispatchActionId"), text(action, "id"));
            equal(positive(write, "attempt"), rootAttempt); equal(text(write, "ownerCoreSessionId"), store.coreSessionId());
            equal(text(write, "workerId"), text(worker, "id")); equal(positive(write, "workerEpoch"), positive(worker, "epoch"));
            equal(text(write, "executionNodeId"), text(node, "id")); equal(positive(write, "executorPid"), positive(worker, "pid"));
            equal(text(write, "processStartedAt"), text(worker, "processStartedAt")); equal(integer(write, "authorizationVersion"), integer(execution, "version"));
            equal(text(write, "scopePath"), text(task, "workspace"));
            writeIdentity = WorkspaceWriteLedger.identity(write);
            equal(canonical(map(lease, "workspaceWriteIdentity")), canonical(writeIdentity));
        } else if ("LOCAL_PROCESS".equals(deployment)) throw denied("SOURCE 独立 Worker 根缺少现场写入归属");
        String workspace = text(task, "workspace"), inputVersion = text(run, "inputVersion");
        for (String value : List.of(text(operation, "target"), text(operation, "workingDirectory"), text(run, "workspace"), text(lease, "workingDirectory"))) equal(value, workspace);
        equal(lease.containsKey("workspaceOwnership"), task.containsKey("workspaceOwnership"));
        if (task.containsKey("workspaceOwnership")) equal(canonical(map(lease, "workspaceOwnership")), canonical(map(task, "workspaceOwnership")));
        String claimedRealDirectory = "LOCAL_PROCESS".equals(deployment) ? text(lease, "realWorkingDirectory") : workspace;
        Map<String, Object> scope = obj("capabilities", capabilities, "readScopeLayers", read);
        Map<String, Object> workspaceRef = obj("kind", "TASK_WORKSPACE", "selectionKind", optionalMap(task, "workspaceSelection").isEmpty() ? "TASK_OWNED" : "SELECTED", "taskId", taskId);
        Map<String, Object> refs = obj("operationId", operationId, "taskId", taskId, "rootTaskId", taskId, "projectId", projectId, "sessionId", sessionId,
            "taskExecutionId", text(root, "id"), "rootAttempt", rootAttempt, "dispatchActionId", text(action, "id"), "dispatchVersion", positive(action, "version"),
            "ownerCoreSessionId", store.coreSessionId(), "agentRunId", text(run, "id"), "runAttempt", runAttempt, "stage", text(run, "stage"), "stageKind", text(run, "kind"), "role", text(run, "role"),
            "workerLeaseId", text(lease, "id"), "workerId", text(worker, "id"), "workerEpoch", positive(worker, "epoch"), "claimDigest", host.claimDigest(),
            "executionNodeId", text(node, "id"), "nodeVersion", positive(node, "version"), "repositoryBindingId", text(binding, "id"), "bindingVersion", positive(binding, "version"),
            "authorizationVersion", positive(execution, "version"), "contractId", text(contract, "id"), "contractVersion", positive(contract, "version"),
            "routeId", text(route, "id"), "routeVersion", positive(route, "version"), "policyVersion", policyVersion,
            "collaborationVersion", positive(map(task, "collaboration"), "version"), "profileVersions", profileVersions,
            "workerProcess", obj("deployment", deployment, "pid", positive(worker, "pid"), "processStartedAt", text(worker, "processStartedAt")));
        refs.put("workspaceWriteIdentity", writeIdentity);
        refs.put("rootOwner", obj("pid", positive(root, "ownerCorePid"), "processStartedAt", text(root, "ownerCoreStartedAt")));
        refs.put("claimedRealDirectory", claimedRealDirectory);
        refs.put("team", teamReference);
        if ("LOCAL_PROCESS".equals(deployment)) map(refs, "workerProcess").putAll(obj("corePid", positive(worker, "corePid"), "processSessionId", text(worker, "processSessionId")));
        Map<String, Object> fields = obj("schemaVersion", 1, "actorKind", "ROOT_STAGE", "references", refs, "inputVersion", inputVersion,
            "workspace", workspaceRef, "scope", scope, "scopeDigest", SourceSnapshotMetadata.digest(canonical(scope)), "view", view.fields(),
            "authorizationDigest", SourceSnapshotMetadata.digest(canonical(authorization)), "permissionsDigest", SourceSnapshotMetadata.digest(canonical(permissions)));
        return new State(frozenMap(fields), new PhysicalWorkspace(store.directory(), taskId, workspace, claimedRealDirectory, text(execution, "sourcePath"), inputVersion, task));
    }

    private static Map<String, Object> stage(Map<String, Object> task, Map<String, Object> run) {
        String stageId = text(run, "stage");
        List<Map<String, Object>> matches = objectList(task.get("plan")).stream().filter(value -> stageId.equals(text(value, "id"))).toList();
        if (matches.size() == 1) return matches.getFirst();
        if (matches.isEmpty() && "REPAIR".equals(text(run, "kind")) && stageId.equals("repair-" + positive(task, "repairRounds"))) {
            return obj("id", stageId, "kind", "REPAIR", "role", "developer", "readOnly", false);
        }
        throw denied("SOURCE 阶段不属于原宿主计划或当前修复轮次");
    }

    /**
     * 默认物理核验明确处理 legacy preparation 回执，不能依赖缺 ownership 时的 no-op。
     */
    static PhysicalVerifier physicalVerifier(WorkspaceRuntime runtime) {
        Objects.requireNonNull(runtime);
        return facts -> {
            try {
                Path data = facts.dataDirectory().toRealPath();
                Path expected = data.resolve("workspaces").resolve(facts.taskId()).resolve("work");
                Path workspace = Path.of(facts.workspace()).toAbsolutePath().normalize();
                if (!workspace.equals(expected) || !workspace.toRealPath().equals(expected)) throw denied("SOURCE 现场不属于原任务隔离目录");
                equal(workspace.toRealPath().toString(), facts.claimedRealDirectory());
                Path source = Path.of(facts.sourcePath());
                if (!source.isAbsolute() || !source.toRealPath().toString().equals(facts.sourcePath()) || !Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) throw denied("SOURCE 绑定源目录解析目标已变化");
                String dataKey = SourceWorkspaceIdentity.directoryKey(data), sourceKey = SourceWorkspaceIdentity.directoryKey(source);
                String workspaceKey = SourceWorkspaceIdentity.directoryKey(workspace);
                for (Path current = workspace; !current.equals(data); current = current.getParent()) {
                    BasicFileAttributes attrs = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!attrs.isDirectory() || attrs.isSymbolicLink() || attrs.isOther() || Files.isSymbolicLink(current) || !current.toRealPath().equals(current)) throw denied("SOURCE 现场含链接或 reparse 目录");
                    SourceWorkspaceIdentity.directoryKey(current);
                }
                Map<String, Object> selection = optionalMap(facts.taskFacts(), "workspaceSelection"), ownership = optionalMap(facts.taskFacts(), "workspaceOwnership");
                Path receiptPath = workspace.getParent().resolve(selection.isEmpty() ? "preparation.json" : "selection.json");
                String receiptKey = SourceWorkspaceIdentity.regularFileKey(receiptPath);
                if (Files.size(receiptPath) > 1024 * 1024) throw denied("SOURCE 准备回执超过限额");
                String receiptJson = SourceSnapshotMetadata.canonicalJson(Files.readString(receiptPath));
                if (!selection.isEmpty()) {
                    if (ownership.isEmpty()) throw denied("SOURCE 所选现场缺少原 ownership 回执");
                    runtime.requireWorkspaceOwnership(facts.taskId(), facts.workspace(), facts.taskFacts());
                } else {
                    if (!ownership.isEmpty()) throw denied("SOURCE legacy 现场含不一致的选择归属");
                    BasicFileAttributes prepAttrs = Files.readAttributes(receiptPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!prepAttrs.isRegularFile() || prepAttrs.isOther() || prepAttrs.isSymbolicLink() || prepAttrs.size() > 1024 * 1024) throw denied("SOURCE legacy 回执不是普通有界文件");
                    Map<String, Object> receipt = JSON.readValue(receiptJson, new com.fasterxml.jackson.core.type.TypeReference<>() { });
                    equal(text(receipt, "state"), "READY"); equal(text(receipt, "taskId"), facts.taskId()); equal(text(receipt, "source"), facts.sourcePath());
                    equal(text(receipt, "baseline"), text(facts.taskFacts(), "baseline"));
                }
                if (!Files.isDirectory(workspace.resolve(".git"), LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(workspace.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) throw denied("SOURCE 现场缺少 Git 身份");
                String gitMarkerKey = Files.isDirectory(workspace.resolve(".git"), LinkOption.NOFOLLOW_LINKS)
                    ? SourceWorkspaceIdentity.directoryKey(workspace.resolve(".git")) : SourceWorkspaceIdentity.regularFileKey(workspace.resolve(".git"));
                if (selection.isEmpty() && !Files.isDirectory(workspace.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) throw denied("SOURCE legacy clone 的 Git 身份已变化");
                equal(runtime.fingerprint(facts.workspace()), facts.inputVersion());
                equal(workspaceKey, SourceWorkspaceIdentity.directoryKey(workspace)); equal(sourceKey, SourceWorkspaceIdentity.directoryKey(source));
                equal(dataKey, SourceWorkspaceIdentity.directoryKey(data)); equal(receiptKey, SourceWorkspaceIdentity.regularFileKey(receiptPath));
                equal(receiptJson, SourceSnapshotMetadata.canonicalJson(Files.readString(receiptPath)));
                return obj("taskId", facts.taskId(), "path", workspace.toString(), "fileKey", workspaceKey, "sourcePath", source.toString(), "sourceFileKey", sourceKey,
                    "dataDirectoryFileKey", dataKey, "gitMarkerFileKey", gitMarkerKey, "receiptFileKey", receiptKey, "receiptDigest", SourceSnapshotMetadata.digest(receiptJson),
                    "selection", selection, "ownership", ownership, "inputVersion", facts.inputVersion());
            } catch (ApiException exception) { throw exception; }
            catch (Exception exception) { throw denied("SOURCE 实际现场身份无法核验"); }
        };
    }

    private record State(Map<String, Object> fields, PhysicalWorkspace physical) { }

    private static void absentActor(Map<String, Object> value) {
        for (String field : NON_ROOT) if (value.containsKey(field)) throw denied("SOURCE 暂不支持派生 actor：" + field);
    }

    private static Map<String, Object> routeAuthorization(Map<String, Object> route) {
        Map<String, Object> result = new LinkedHashMap<>(route);
        result.remove("probe"); result.remove("probedAt");
        return result;
    }

    private static Map<String, Object> authorityPolicy(Map<String, Object> authorization) {
        Map<String, Object> result = new LinkedHashMap<>(authorization), collaboration = new LinkedHashMap<>(map(authorization, "collaboration"));
        collaboration.remove("spawned"); result.put("collaboration", collaboration);
        result.put("routeSnapshot", routeAuthorization(map(authorization, "routeSnapshot")));
        return result;
    }

    private static List<String> requireCapabilities(Object value) {
        if (!(value instanceof List<?> list) || list.isEmpty() || list.stream().anyMatch(item -> !(item instanceof String)) || !list.containsAll(List.of("read", "search"))) throw denied("SOURCE 缺少显式 read/search 能力");
        return AgentPermissions.capabilities(value);
    }

    private static List<String> requireScopes(Object value) {
        if (!(value instanceof List<?> list) || list.isEmpty()) throw denied("SOURCE 缺少显式有效范围");
        List<String> result = AgentPermissions.scope(value);
        if (!result.equals(value)) throw denied("SOURCE 范围不是宿主规范化结果");
        return result;
    }

    private static List<List<String>> requireLayers(Object value) {
        if (!(value instanceof List<?> list) || list.isEmpty() || list.size() > 100) throw denied("SOURCE 缺少显式 read/write scope layers");
        List<List<String>> result = new ArrayList<>();
        for (Object layer : list) result.add(requireScopes(layer));
        return List.copyOf(result);
    }

    private static void future(Map<String, Object> record, Instant now) {
        try { if (!now.isBefore(Instant.parse(text(record, "expiresAt")))) throw denied("SOURCE Worker 或租约已过期"); }
        catch (java.time.format.DateTimeParseException exception) { throw denied("SOURCE Worker 或租约时间无效"); }
    }

    private static Object required(Map<String, Object> value, String field) {
        Object item = value.get(field);
        if (item == null) throw denied("SOURCE 缺少宿主字段：" + field);
        return item;
    }

    private static String text(Map<String, Object> value, String field) {
        return nonblank(string(value, field));
    }

    private static String string(Map<String, Object> value, String field) {
        Object item = required(value, field);
        if (!(item instanceof String text)) throw denied("SOURCE 宿主文本字段类型无效：" + field);
        return text;
    }

    private static String nonblank(String value) {
        if (value == null || value.isBlank() || value.length() > 4096) throw denied("SOURCE 宿主身份为空或过长");
        return value;
    }

    private static long integer(Map<String, Object> value, String field) {
        Object item = required(value, field);
        if (!(item instanceof Byte || item instanceof Short || item instanceof Integer || item instanceof Long)) throw denied("SOURCE 宿主整数类型无效：" + field);
        return ((Number) item).longValue();
    }

    private static long positive(Map<String, Object> value, String field) {
        long result = integer(value, field);
        if (result < 1) throw denied("SOURCE 宿主正整数无效：" + field);
        return result;
    }

    private static boolean bool(Map<String, Object> value, String field) {
        if (!(required(value, field) instanceof Boolean result)) throw denied("SOURCE 宿主布尔类型无效：" + field);
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> value, String field) {
        Object item = required(value, field);
        if (!(item instanceof Map<?, ?> result) || result.keySet().stream().anyMatch(key -> !(key instanceof String))) throw denied("SOURCE 宿主对象类型无效：" + field);
        return (Map<String, Object>) result;
    }

    private static Map<String, Object> optionalMap(Map<String, Object> value, String field) {
        return value.containsKey(field) ? map(value, field) : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> objectList(Object value) {
        if (!(value instanceof List<?> list) || list.stream().anyMatch(item -> !(item instanceof Map<?, ?>))) throw denied("SOURCE 宿主对象清单无效");
        return (List<Map<String, Object>>) value;
    }

    private static void requireDigest(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw denied("SOURCE 摘要无效");
    }

    private static void equal(Object left, Object right) {
        if (left instanceof Number a && right instanceof Number b) {
            if (a.longValue() == b.longValue()) return;
        } else if (Objects.equals(left, right)) return;
        throw denied("SOURCE 宿主字段关联不一致");
    }

    private static String canonical(Map<String, Object> value) {
        try { return SourceSnapshotMetadata.canonicalJson(JSON.writeValueAsString(value)); }
        catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw denied("SOURCE authority 无法规范编码"); }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> frozenMap(Map<String, Object> value) {
        Objects.requireNonNull(value);
        return (Map<String, Object>) freeze(value);
    }

    private static Object freeze(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (var entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) throw denied("SOURCE authority 对象键无效");
                result.put(key, freeze(entry.getValue()));
            }
            return Collections.unmodifiableMap(result);
        }
        if (value instanceof List<?> list) return Collections.unmodifiableList(list.stream().map(SourceAuthorityResolver::freeze).toList());
        if (value == null || value instanceof String || value instanceof Boolean || value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) return value;
        throw denied("SOURCE authority 值类型无效");
    }

    private static ApiException denied(String message) { return new ApiException(409, message); }
}
