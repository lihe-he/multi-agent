package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * 职责候选只凭固定输入下的实际试运行、完整来源和用户发布决定进入正式职责版本。
 */
final class AgentDefinitionTrials {
    private static final Set<String> CONTENT_FIELDS = Set.of("name", "role", "instructions", "capabilities", "scope", "maxCalls", "projectId", "routeId", "enabled");
    private static final List<String> TRIAL_SOURCE_KEYS = List.of("taskExecutionId", "dispatchActionId", "workspaceWriteLeaseId", "agentDefinitionTrialId", "candidateId", "candidateDigest");
    private static final Set<String> ACTIVE_RUN_STATES = Set.of("RUNNING", "WAITING_RESOURCE", "WAITING_TOOL", "WAITING_CHILDREN", "WAITING_DEPENDENCY");
    private static final Set<String> ACTIVE_OPERATION_STATES = Set.of("PREPARED", "DISPATCHED");
    private static final Set<String> LEGACY_SUPPORTED = Set.of("read", "search", "write");
    private static final Set<String> V2_SUPPORTED = Set.of("read", "search", "write", "verify");
    private static final Set<String> SUPPORTED = Set.of("read", "search", "write", "verify", "delegate");
    private static final Set<String> SAMPLE_STATES = Set.of("PAUSED", "WAITING_INPUT", "FAILED", "AWAITING_ACCEPTANCE", "COMPLETED");
    private static final String LEGACY_COVERAGE_NOTE = "只有原 Worker 的实际工具回执计入能力覆盖；命令、委派和 MCP 未覆盖，未覆盖能力不能发布。";
    private static final String V2_COVERAGE_NOTE = "只有原 Worker 的实际工具回执计入能力覆盖；命令须来自原完成约定白名单且完整成功，委派和 MCP 未覆盖。";
    private static final String COVERAGE_NOTE = "只有原 Worker 的实际工具与单层直接委派等待回执计入能力覆盖；命令须来自原完成约定白名单且完整成功，MCP 未覆盖。";
    private final ExecutionStore store;
    private final WorkbenchCatalog catalog;
    private final WorkspaceRuntime runtime;
    private final ObjectMapper mapper;

    AgentDefinitionTrials(ExecutionStore store, WorkbenchCatalog catalog, WorkspaceRuntime runtime, ObjectMapper mapper) {
        this.store = store; this.catalog = catalog; this.runtime = runtime; this.mapper = mapper;
    }

    static String requestId(Map<String, Object> body) {
        if (body == null || !(body.get("requestId") instanceof String value) || !value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw new ApiException(400, "需要稳定的 UUID 请求编号");
        }
        return value;
    }

    Map<String, Object> create(Map<String, Object> body) {
        String requestId = requestId(body), fingerprint = digest(body);
        synchronized (store) {
            Map<String, Object> original = store.find("agentDefinitionCandidate", requestId);
            if (original != null) {
                if (!fingerprint.equals(str(original, "requestFingerprint"))) throw new ApiException(409, "候选请求编号已用于不同内容");
                return candidate(requestId);
            }
            String source = str(body, "source"), definitionId = AgentDefinitionMarkdown.requireDefinitionId(str(body, "definitionId"));
            int base = integer(body.get("expectedBaseVersion"), 0, Integer.MAX_VALUE);
            Map<String, Object> current = store.find("agentDefinition", definitionId);
            if ((current == null ? 0 : num(current, "version", -1)) != base || base == Integer.MAX_VALUE) throw new ApiException(409, "正式职责基准已变化或不能再增加版本");
            Map<String, Object> values;
            Set<String> common = Set.of("requestId", "definitionId", "expectedBaseVersion", "source");
            Set<String> allowed = new LinkedHashSet<>(common);
            if ("EDIT".equals(source)) {
                allowed.add("definition");
                if (!(body.get("definition") instanceof Map<?, ?>) || !map(body, "definition").keySet().equals(CONTENT_FIELDS)) throw new ApiException(400, "候选需要完整职责内容与宿主绑定");
                values = new LinkedHashMap<>(map(body, "definition"));
            } else if ("MARKDOWN".equals(source)) {
                allowed.addAll(List.of("markdown", "projectId", "routeId"));
                if (!(body.get("markdown") instanceof String markdown) || !(body.get("projectId") instanceof String) || !(body.get("routeId") instanceof String)) throw new ApiException(400, "Markdown 候选需要模板与明确绑定");
                values = new LinkedHashMap<>(AgentDefinitionMarkdown.parse(markdown));
                if (values.containsKey("id") && !definitionId.equals(str(values, "id"))) throw new ApiException(400, "模板编号与目标职责不一致");
                values.remove("id");
                values.put("projectId", body.get("projectId")); values.put("routeId", body.get("routeId"));
            } else if ("ROLLBACK".equals(source)) {
                allowed.add("sourceVersion");
                int historical = integer(body.get("sourceVersion"), 1, Integer.MAX_VALUE);
                if (current == null || historical >= base) throw new ApiException(400, "回退需要早于当前版本的实际职责历史");
                values = content(current);
                Map<String, Object> old = store.agentDefinitionVersion(definitionId, historical);
                for (String key : List.of("name", "role", "instructions", "capabilities", "scope", "maxCalls")) values.put(key, old.get(key));
            } else throw new ApiException(400, "候选来源必须为 EDIT、MARKDOWN 或 ROLLBACK");
            if (!body.keySet().equals(allowed)) throw new ApiException(400, "候选包含缺失或未支持的字段");
            for (String key : List.of("projectId", "routeId")) if (!(values.get(key) instanceof String)) throw new ApiException(400, key + " 必须为文字");
            for (String key : List.of("name", "role", "instructions")) if (!(values.get(key) instanceof String)) throw new ApiException(400, key + " 必须为文字");
            values.put("id", definitionId);
            if (base > 0) values.put("expectedVersion", base);
            Map<String, Object> normalized = content(catalog.prepareAgentDefinition(values));
            List<String> declared = strings(normalized.get("capabilities"));
            Map<String, Object> candidate = obj("id", requestId, "requestId", requestId, "protocolVersion", 3, "definitionId", definitionId,
                "expectedBaseVersion", base, "source", source, "definition", normalized, "state", "DRAFT", "createdAt", now(),
                "sequence", store.list("agentDefinitionCandidate").size() + 1, "requestFingerprint", fingerprint,
                "declaredCapabilities", declared, "unsupportedCapabilities", declared.stream().filter(cap -> !SUPPORTED.contains(cap)).toList());
            if ("ROLLBACK".equals(source)) candidate.put("sourceVersion", body.get("sourceVersion"));
            candidate.put("digest", candidateDigest(candidate));
            store.put("agentDefinitionCandidate", candidate);
            return candidate;
        }
    }

    Map<String, Object> candidate(String candidateId) {
        Map<String, Object> candidate = store.get("agentDefinitionCandidate", candidateId);
        if (!candidateId.equals(str(candidate, "id")) || !str(candidate, "digest").equals(candidateDigest(candidate))) throw new ApiException(409, "职责候选内容或来源已损坏");
        List<String> declared = AgentPermissions.capabilities(map(candidate, "definition").get("capabilities"));
        if (!declared.equals(strings(candidate.get("declaredCapabilities")))
                || !declared.stream().filter(capability -> !supported(candidate).contains(capability)).toList().equals(strings(candidate.get("unsupportedCapabilities")))) throw new ApiException(409, "候选能力声明摘要与实际内容不一致");
        return candidate;
    }

    Map<String, Object> page(String definitionId, int before, int limit) {
        if (before < 0 || limit < 1 || limit > 30) throw new ApiException(400, "候选游标或页大小无效");
        List<Map<String, Object>> selected = store.list("agentDefinitionCandidate").stream()
            .filter(value -> (definitionId.isBlank() || definitionId.equals(str(value, "definitionId"))) && (before == 0 || num(value, "sequence", 0) < before))
            .sorted((left, right) -> Integer.compare(num(right, "sequence", 0), num(left, "sequence", 0))).toList();
        List<Map<String, Object>> values = selected.stream().limit(limit).map(value -> candidate(str(value, "id"))).toList();
        boolean more = selected.size() > values.size();
        return obj("candidates", values, "hasMore", more, "next", more ? values.getLast().get("sequence") : 0);
    }

    Map<String, Object> samples(String candidateId) {
        Map<String, Object> candidate = candidate(candidateId);
        List<Map<String, Object>> samples = new ArrayList<>();
        for (Map<String, Object> task : store.list("task")) {
            if (samples.size() == 30) break;
            try {
                requireSample(task, candidate);
                samples.add(obj("id", task.get("id"), "title", task.get("title"), "state", task.get("state"), "projectId", task.get("projectId"),
                    "version", task.get("version"), "routeName", map(task, "routeSnapshot").get("name"), "budget", task.get("budget")));
            } catch (ApiException unavailable) { }
        }
        return obj("tasks", samples);
    }

    Map<String, Object> preview(String taskId, Map<String, Object> body) {
        if (body == null || !body.keySet().equals(Set.of("candidateId", "permissions", "scope", "maxCalls"))) throw new ApiException(400, "试运行预览需要候选、权限、范围和调用上限");
        Map<String, Object> candidate = candidate(str(body, "candidateId")), task = store.get("task", taskId);
        requireDraft(candidate); requireBase(candidate); requireSample(task, candidate);
        int maxCalls = integer(body.get("maxCalls"), 1, num(map(candidate, "definition"), "maxCalls", 0));
        int version = protocol(candidate);
        List<String> requested = AgentPermissions.capabilities(body.get("permissions"));
        if (!supported(candidate).containsAll(requested) || !requested.contains("read")) throw new ApiException(400, "试运行申请包含尚未支持的能力或缺少 read");
        if (!(body.get("scope") instanceof List<?>)) throw new ApiException(400, "试运行范围必须明确列出");
        List<String> scope = AgentPermissions.scope(body.get("scope"));
        List<String> declared = strings(map(candidate, "definition").get("capabilities"));
        List<String> rootAuthorized = rootAuthorizedCapabilities(task, version);
        if (!declared.containsAll(requested) || !rootAuthorized.containsAll(requested)) throw new ApiException(403, "试运行申请超出候选或根任务已有授权");
        Map<String, Object> rootPermissions = obj("capabilities", rootAuthorized,
            "readScopeLayers", List.of(List.of("**")), "writeScopeLayers", List.of(AgentPermissions.scope(map(task, "contract").get("scope"))));
        Map<String, Object> permissions = AgentPermissions.narrow(rootPermissions, map(candidate, "definition"), obj("capabilities", requested, "scope", scope));
        if (requested.contains("verify")) {
            if (!requested.contains("write") || !AgentPermissions.has(permissions, "verify")
                    || !AgentPermissions.unrestricted(permissions, "read") || !AgentPermissions.unrestricted(permissions, "write")
                    || strings(map(task, "contract").get("commands")).isEmpty()) {
                throw new ApiException(403, "命令试运行需要原根 write、完整文件范围及已确认的验证命令");
            }
        }
        if (version >= 3 && requested.contains("delegate")) {
            requireDelegationReady(task, permissions);
        }
        Map<String, Object> route = route(task, candidate), inputs = inputs(task), authorization = authorization(task, route, version);
        String workspaceVersion = runtime.fingerprint(str(task, "workspace"));
        if (!workspaceVersion.equals(str(task, "version"))) throw new ApiException(409, "样例现场已变化，请先核对实际版本");
        if (!BudgetPolicy.acquire(new LinkedHashMap<>(map(task, "budget")), false)) throw new ApiException(409, "原根开发预算不足，不能使用验证预留试运行");
        Map<String, Object> result = obj("candidateId", candidate.get("id"), "candidateDigest", candidate.get("digest"), "definitionId", candidate.get("definitionId"),
            "expectedBaseVersion", candidate.get("expectedBaseVersion"), "taskId", taskId, "inputs", inputs, "inputDigest", digest(inputs), "inputVersion", workspaceVersion,
            "authorizationDigest", digest(authorization), "route", route, "permissions", permissions, "maxCalls", maxCalls, "requestedScope", scope,
            "declaredCapabilities", candidate.get("declaredCapabilities"), "unsupportedCapabilities", candidate.get("unsupportedCapabilities"),
            "coverageNote", coverageNote(candidate));
        if (version >= 2) result.put("protocolVersion", version);
        if (version >= 3) result.put("rootAuthorizedCapabilities", rootAuthorized);
        result.put("previewDigest", digest(result));
        result.put("budget", task.get("budget"));
        return result;
    }

    Map<String, Object> prepare(String taskId, Map<String, Object> body) {
        requestId(body);
        if (!body.keySet().equals(Set.of("requestId", "candidateId", "expectedPreviewDigest", "permissions", "scope", "maxCalls", "confirmed")) || !Boolean.TRUE.equals(body.get("confirmed"))) {
            throw new ApiException(400, "试运行需要明确确认本次固定输入、路由、权限与预算");
        }
        Map<String, Object> preview = preview(taskId, obj("candidateId", body.get("candidateId"), "permissions", body.get("permissions"), "scope", body.get("scope"), "maxCalls", body.get("maxCalls")));
        if (!str(preview, "previewDigest").equals(str(body, "expectedPreviewDigest"))) throw new ApiException(409, "原试运行预览已变化，请重新核对并确认");
        Map<String, Object> task = store.get("task", taskId);
        int version = protocol(candidate(str(preview, "candidateId")));
        Map<String, Object> trial = new LinkedHashMap<>(preview);
        trial.remove("route"); trial.remove("budget"); trial.remove("coverageNote");
        trial.putAll(obj("id", id(), "requestId", requestId(body), "protocolVersion", version, "projectId", task.get("projectId"),
            "state", "QUEUED", "createdAt", now(), "requestFingerprint", digest(body), "routeSnapshot", preview.get("route"),
            "inputs", inputs(task), "authorization", authorization(task, map(preview, "route"), version), "budgetBefore", task.get("budget"), "coveredCapabilities", List.of()));
        if (version >= 3) {
            trial.put("collaborationSpawnedBefore", num(map(task, "collaboration"), "spawned", 0));
        }
        return trial;
    }

    Map<String, Object> original(String taskId, Map<String, Object> body) {
        String requestId = requestId(body);
        Map<String, Object> original = store.list("agentDefinitionTrial").stream().filter(value -> taskId.equals(str(value, "taskId")) && requestId.equals(str(value, "requestId"))).findFirst().orElse(null);
        if (original != null && !digest(body).equals(str(original, "requestFingerprint"))) throw new ApiException(409, "试运行请求编号已用于不同输入");
        return original;
    }

    void requireCurrent(Map<String, Object> trial, boolean active) {
        Map<String, Object> candidate = candidate(str(trial, "candidateId")), task = store.get("task", str(trial, "taskId"));
        requireDraft(candidate); requireBase(candidate);
        catalog.nodes().requireCurrent(task);
        runtime.requireWorkspaceOwnership(str(task, "id"), str(task, "workspace"), task);
        int version = protocol(candidate);
        Map<String, Object> route = route(task, candidate);
        Map<String, Object> preview = obj("candidateId", trial.get("candidateId"), "candidateDigest", trial.get("candidateDigest"), "definitionId", trial.get("definitionId"),
            "expectedBaseVersion", trial.get("expectedBaseVersion"), "taskId", trial.get("taskId"), "inputs", trial.get("inputs"), "inputDigest", trial.get("inputDigest"), "inputVersion", trial.get("inputVersion"),
            "authorizationDigest", trial.get("authorizationDigest"), "route", trial.get("routeSnapshot"), "permissions", trial.get("permissions"), "maxCalls", trial.get("maxCalls"),
            "requestedScope", trial.get("requestedScope"), "declaredCapabilities", trial.get("declaredCapabilities"), "unsupportedCapabilities", trial.get("unsupportedCapabilities"), "coverageNote", coverageNote(candidate));
        if (version >= 2) preview.put("protocolVersion", version);
        if (version >= 3) preview.put("rootAuthorizedCapabilities", trial.get("rootAuthorizedCapabilities"));
        if (!str(candidate, "digest").equals(str(trial, "candidateDigest")) || !str(candidate, "definitionId").equals(str(trial, "definitionId"))
                || version != protocol(trial)
                || version >= 3 && !rootAuthorizedCapabilities(task, version).equals(strings(trial.get("rootAuthorizedCapabilities")))
                || version >= 3 && (!hasNonNegativeInteger(trial, "collaborationSpawnedBefore")
                    || num(map(task, "collaboration"), "spawned", -1) < num(trial, "collaborationSpawnedBefore", 0))
                || num(candidate, "expectedBaseVersion", -1) != num(trial, "expectedBaseVersion", -2) || !str(trial, "previewDigest").equals(digest(preview))
                || !str(trial, "inputDigest").equals(digest(trial.get("inputs"))) || !str(trial, "inputDigest").equals(digest(inputs(task)))
                || !str(trial, "authorizationDigest").equals(digest(trial.get("authorization"))) || !digest(route).equals(digest(trial.get("routeSnapshot")))
                || !str(trial, "authorizationDigest").equals(digest(authorization(task, route(task, candidate), version)))
                || !str(trial, "inputVersion").equals(runtime.fingerprint(str(task, "workspace")))) throw new ApiException(409, "试运行候选、输入、路由或授权已经变化");
        if (active) {
            if (!str(trial, "id").equals(str(task, "pendingAgentDefinitionTrialId")) || !Set.of("QUEUED", "RUNNING").contains(str(trial, "state"))) throw new ApiException(409, "原试运行已结束或失去根执行归属");
            store.requireActiveTaskExecution(task, trial);
        }
    }

    void finish(String trialId, Map<String, Object> evidence) {
        synchronized (store) {
            Map<String, Object> trial = store.get("agentDefinitionTrial", trialId), task = store.get("task", str(trial, "taskId"));
            if (!"RUNNING".equals(str(trial, "state"))) throw new ApiException(409, "试运行已经结束");
            trial.putAll(obj("state", "SUCCEEDED", "evidenceId", evidence.get("id"), "resultVersion", evidence.get("version"),
                "coveredCapabilities", evidence.get("coveredCapabilities"), "budgetAfter", task.get("budget"), "endedAt", now()));
            if (protocol(trial) >= 3) {
                trial.put("collaborationSpawnedAfter", num(map(task, "collaboration"), "spawned", 0));
            }
            trial.put("sourceDigest", source(trial));
            store.put("agentDefinitionTrial", trial);
        }
    }

    Map<String, Object> detail(String trialId) {
        Map<String, Object> trial = store.get("agentDefinitionTrial", trialId), result = new LinkedHashMap<>(trial);
        result.put("cancelable", cancelable(trial));
        result.put("publishable", false); result.put("publishBlockedReason", "试运行尚未完整成功收尾");
        if (!str(trial, "evidenceId").isBlank()) result.put("evidence", store.get("evidence", str(trial, "evidenceId")));
        result.put("requests", requests(trial));
        if (protocol(trial) >= 3) {
            result.put("subtasks", subtaskDetails(trial));
        }
        if ("SUCCEEDED".equals(str(trial, "state"))) {
            try { requirePublishable(trial); result.put("publishable", true); result.put("publishBlockedReason", ""); }
            catch (ApiException blocked) { result.put("publishBlockedReason", blocked.getMessage()); }
        }
        return result;
    }

    boolean cancelable(Map<String, Object> trial) {
        Map<String, Object> task = store.get("task", str(trial, "taskId"));
        Map<String, Object> execution = store.find("taskExecution", str(trial, "taskExecutionId"));
        Map<String, Object> action = store.find("dispatchAction", str(trial, "dispatchActionId"));
        return execution != null && action != null && str(trial, "id").equals(str(task, "pendingAgentDefinitionTrialId"))
            && str(task, "id").equals(str(execution, "taskId")) && str(task, "id").equals(str(action, "taskId"))
            && str(task, "taskExecutionId").equals(str(execution, "id")) && str(task, "dispatchActionId").equals(str(action, "id"))
            && str(execution, "id").equals(str(action, "taskExecutionId")) && str(action, "id").equals(str(execution, "dispatchActionId"))
            && str(trial, "id").equals(str(execution, "agentDefinitionTrialId")) && str(trial, "id").equals(str(action, "agentDefinitionTrialId"))
            && Set.of("QUEUED", "RUNNING").contains(str(execution, "state")) && Set.of("PENDING", "CLAIMED").contains(str(action, "state"));
    }

    Map<String, Object> trials(String taskId, String candidateId, String requestId) {
        if (!taskId.isBlank()) store.get("task", taskId);
        if (!candidateId.isBlank()) candidate(candidateId);
        return obj("trials", store.list("agentDefinitionTrial").stream().filter(value -> (taskId.isBlank() || taskId.equals(str(value, "taskId")))
            && (candidateId.isBlank() || candidateId.equals(str(value, "candidateId"))) && (requestId.isBlank() || requestId.equals(str(value, "requestId"))))
            .limit(30).toList());
    }

    Map<String, Object> publish(String candidateId, Map<String, Object> body) {
        requestId(body);
        if (!body.keySet().equals(Set.of("requestId", "trialId", "expectedCandidateDigest", "expectedBaseVersion", "expectedSourceDigest"))) throw new ApiException(400, "发布只接受原候选、试运行和预期摘要");
        synchronized (store) {
            Map<String, Object> candidate = candidate(candidateId);
            String fingerprint = digest(body);
            if ("PUBLISHED".equals(str(candidate, "state"))) {
                if (!fingerprint.equals(str(candidate, "publicationFingerprint"))) throw new ApiException(409, "此候选已经通过另一发布请求发布");
                if (!str(candidate, "publicationReceiptDigest").equals(digest(candidate.get("publicationReceipt")))) throw new ApiException(409, "原职责发布回执损坏，不能以当前正式版本替代");
                return map(candidate, "publicationReceipt");
            }
            if (!str(candidate, "digest").equals(str(body, "expectedCandidateDigest")) || num(candidate, "expectedBaseVersion", -1) != integer(body.get("expectedBaseVersion"), 0, Integer.MAX_VALUE)) throw new ApiException(409, "原候选或基准版本不一致");
            Map<String, Object> trial = store.get("agentDefinitionTrial", str(body, "trialId"));
            if (!candidateId.equals(str(trial, "candidateId")) || !str(trial, "sourceDigest").equals(str(body, "expectedSourceDigest"))) throw new ApiException(409, "试运行不属于原候选或证据摘要已变化");
            requirePublishable(trial);
            String definitionId = str(candidate, "definitionId");
            Map<String, Object> current = store.find("agentDefinition", definitionId), definition = new LinkedHashMap<>(map(candidate, "definition"));
            definition.putAll(obj("id", definitionId, "version", num(candidate, "expectedBaseVersion", 0) + 1, "updatedAt", now(),
                "source", "ROLLBACK".equals(str(candidate, "source")) ? "ROLLBACK" : "EDIT"));
            if (current == null) definition.put("createdAt", now());
            else for (String key : List.of("createdAt", "builtin")) if (current.containsKey(key)) definition.put(key, current.get(key));
            if ("ROLLBACK".equals(str(candidate, "source"))) definition.put("sourceVersion", candidate.get("sourceVersion"));
            definition.putAll(obj("candidateId", candidateId, "trialId", trial.get("id"), "trialSourceDigest", trial.get("sourceDigest")));
            Map<String, Object> receipt = obj("candidateId", candidateId, "trialId", trial.get("id"), "definition", definition);
            candidate.put("publicationRequestId", body.get("requestId"));
            return store.publishAgentDefinition(candidate, definition, num(candidate, "expectedBaseVersion", -1), receipt, fingerprint);
        }
    }

    private void requirePublishable(Map<String, Object> trial) {
        if (!"SUCCEEDED".equals(str(trial, "state"))) throw new ApiException(409, "只有完整成功的原试运行可以发布");
        requireCurrent(trial, false);
        Map<String, Object> candidate = candidate(str(trial, "candidateId"));
        if (!strings(candidate.get("declaredCapabilities")).equals(strings(trial.get("declaredCapabilities")))
                || !strings(candidate.get("unsupportedCapabilities")).equals(strings(trial.get("unsupportedCapabilities")))
                || !strings(candidate.get("unsupportedCapabilities")).isEmpty()
                || !strings(trial.get("coveredCapabilities")).containsAll(strings(candidate.get("declaredCapabilities")))) throw new ApiException(409, uncoveredMessage(candidate));
        Map<String, Object> execution = store.get("taskExecution", str(trial, "taskExecutionId")), action = store.get("dispatchAction", str(trial, "dispatchActionId"));
        Map<String, Object> task = store.get("task", str(trial, "taskId")), latestExecution = store.get("taskExecution", str(task, "taskExecutionId")), latestAction = store.get("dispatchAction", str(task, "dispatchActionId"));
        if (!SAMPLE_STATES.contains(str(task, "state")) || store.hasUnknownEffects(str(task, "id")) || store.hasUnknownTaskExecution(str(task, "id"))
                || !"SUCCEEDED".equals(str(latestExecution, "state")) || !"SETTLED".equals(str(latestAction, "state"))
                || !str(task, "id").equals(str(latestExecution, "taskId")) || !str(latestExecution, "id").equals(str(latestAction, "taskExecutionId"))
                || !str(latestAction, "id").equals(str(latestExecution, "dispatchActionId"))) throw new ApiException(409, "样例后续执行尚未完整成功收尾，原试运行不能发布");
        if (!"SUCCEEDED".equals(str(execution, "state")) || !"SETTLED".equals(str(action, "state"))
                || !str(trial, "id").equals(str(execution, "agentDefinitionTrialId")) || !str(trial, "id").equals(str(action, "agentDefinitionTrialId"))
                || !str(execution, "id").equals(str(action, "taskExecutionId")) || !str(trial, "sourceDigest").equals(source(trial))) throw new ApiException(409, "原根执行、证据或试运行来源未完整收尾");
        if (protocol(trial) >= 3) {
            requireDelegatedDefinitionsCurrent(trial, task);
        }
    }

    private String source(Map<String, Object> trial) {
        Map<String, Object> agent = store.get("agentRun", str(trial, "agentRunId")), evidence = store.get("evidence", str(trial, "evidenceId"));
        List<Map<String, Object>> requests = requests(trial);
        if (!"SUCCEEDED".equals(str(agent, "state")) || !"AGENT_DEFINITION_TRIAL".equals(str(agent, "kind")) || agent.containsKey("definitionId")
                || !str(trial, "id").equals(str(agent, "agentDefinitionTrialId")) || !"PASSED".equals(str(evidence, "status"))
                || !"AGENT_DEFINITION_TRIAL".equals(str(evidence, "kind")) || !str(agent, "id").equals(str(evidence, "agentRunId"))
                || !str(trial, "id").equals(str(evidence, "agentDefinitionTrialId")) || !str(trial, "inputVersion").equals(str(evidence, "inputVersion"))
                || !str(trial, "candidateDigest").equals(str(evidence, "candidateDigest")) || str(evidence, "output").isBlank()
                || !digest(trial.get("permissions")).equals(digest(agent.get("permissions"))) || requests.isEmpty() || requests.size() != num(agent, "calls", -1)
                || requests.size() > num(trial, "maxCalls", 0) || requests.stream().anyMatch(request -> !"SUCCEEDED".equals(str(request, "state"))
                    || !str(trial, "taskId").equals(str(request, "taskId")) || !str(trial, "id").equals(str(request, "agentDefinitionTrialId"))
                    || !str(map(trial, "routeSnapshot"), "id").equals(str(request, "routeId")) || num(map(trial, "routeSnapshot"), "version", -1) != num(request, "routeVersion", -2)
                    || "CONTEXT_COMPACTION".equals(str(request, "requestKind")) && !"APPLIED".equals(str(map(request, "contextCompaction"), "status")))) throw new ApiException(409, "试运行缺少真实成功请求、固定权限或候选原证据");
        Map<String, Object> operation = store.get("operation", str(evidence, "operationId")), lease = store.get("workerLease", str(evidence, "workerLeaseId"));
        Map<String, Object> snapshot = store.get("operation", str(trial, "snapshotOperationId")), snapshotLease = store.get("workerLease", str(snapshot, "workerLeaseId"));
        if (!"AGENT_DEFINITION_TRIAL_MODEL".equals(str(operation, "kind")) || !"ACKNOWLEDGED".equals(str(operation, "state"))
                || !str(agent, "id").equals(str(operation, "agentRunId")) || !str(evidence, "id").equals(str(operation, "evidenceId"))
                || !"RELEASED".equals(str(lease, "state")) || !"CONFIRMED".equals(str(lease, "stopState"))
                || !str(operation, "id").equals(str(lease, "operationId")) || !str(evidence, "workerId").equals(str(lease, "workerId"))
                || !str(agent, "operationId").equals(str(operation, "id")) || !str(trial, "id").equals(str(lease, "subjectId"))
                || !str(agent, "workspace").equals(str(operation, "target")) || !str(agent, "workspace").equals(str(lease, "workingDirectory"))
                || !str(map(trial, "routeSnapshot"), "id").equals(str(agent, "routeId")) || num(map(trial, "routeSnapshot"), "version", -1) != num(agent, "routeVersion", -2)) throw new ApiException(409, "试运行缺少原 Worker、操作和停止确认");
        if (!"AGENT_DEFINITION_TRIAL_SNAPSHOT".equals(str(snapshot, "kind")) || !"ACKNOWLEDGED".equals(str(snapshot, "state"))
                || !"RELEASED".equals(str(snapshotLease, "state")) || !"CONFIRMED".equals(str(snapshotLease, "stopState"))
                || !str(agent, "id").equals(str(snapshot, "agentRunId")) || !str(agent, "id").equals(str(snapshotLease, "agentRunId"))
                || !str(snapshot, "id").equals(str(snapshotLease, "operationId")) || !str(snapshot, "workerId").equals(str(snapshotLease, "workerId"))
                || num(snapshot, "workerEpoch", -1) != num(snapshotLease, "epoch", -2) || !str(trial, "id").equals(str(snapshotLease, "subjectId"))
                || !str(map(trial, "inputs"), "workspace").equals(str(snapshot, "target")) || !str(snapshot, "target").equals(str(snapshotLease, "workingDirectory"))
                || !str(trial, "workspace").equals(str(snapshot, "workspace")) || !str(trial, "baseWorkspace").equals(str(snapshot, "baseWorkspace"))
                || !str(agent, "workspace").equals(str(trial, "workspace")) || !str(trial, "inputVersion").equals(str(snapshot, "inputVersion"))
                || !str(trial, "inputVersion").equals(runtime.fingerprint(str(snapshot, "baseWorkspace")))) throw new ApiException(409, "原独立副本准备操作与 Worker 来源不完整");
        for (String key : TRIAL_SOURCE_KEYS) {
            String expected = "agentDefinitionTrialId".equals(key) ? str(trial, "id") : str(trial, key);
            if (expected.isBlank() || !expected.equals(str(agent, key)) || !expected.equals(str(operation, key)) || !expected.equals(str(lease, key))
                    || !expected.equals(str(evidence, key)) || !expected.equals(str(snapshot, key)) || !expected.equals(str(snapshotLease, key))
                    || requests.stream().anyMatch(request -> !expected.equals(str(request, key)))) throw new ApiException(409, "试运行原根与候选来源不完整");
        }
        if (!coverage(trial, str(agent, "workspace"), true).equals(strings(trial.get("coveredCapabilities")))) throw new ApiException(409, "原能力工具回执已经变化");
        if (!str(trial, "resultVersion").equals(str(evidence, "version")) || !str(trial, "resultVersion").equals(str(agent, "resultVersion"))
                || !str(trial, "resultVersion").equals(runtime.fingerprint(str(agent, "workspace")))
                || !AgentPermissions.has(map(trial, "permissions"), "write") && !str(trial, "inputVersion").equals(str(trial, "resultVersion"))
                || !runtime.delegationChanges(str(trial, "baseWorkspace"), str(agent, "workspace"), map(trial, "permissions")).equals(strings(evidence.get("changedPaths")))) throw new ApiException(409, "原试运行成果现场或文件范围回执已变化");
        if (!str(evidence, "toolJournalDigest").equals(journalDigest(str(agent, "workspace")))) throw new ApiException(409, "原工具账本摘要已变化");
        DelegationAudit delegation = auditDelegation(trial, str(agent, "workspace"), requests, true);
        Map<String, Object> summary = obj("trialId", trial.get("id"), "candidateDigest", trial.get("candidateDigest"), "inputDigest", trial.get("inputDigest"), "inputVersion", trial.get("inputVersion"),
            "authorizationDigest", trial.get("authorizationDigest"), "previewDigest", trial.get("previewDigest"), "permissions", trial.get("permissions"), "maxCalls", trial.get("maxCalls"),
            "requestedScope", trial.get("requestedScope"), "routeSnapshot", trial.get("routeSnapshot"), "budgetBefore", trial.get("budgetBefore"), "budgetAfter", trial.get("budgetAfter"),
            "agent", agent, "evidence", evidence, "requests", requests,
            "snapshotOperation", snapshot, "snapshotLease", snapshotLease, "modelOperation", operation, "modelLease", lease,
            "coveredCapabilities", trial.get("coveredCapabilities"));
        if (protocol(trial) >= 3) {
            summary.putAll(obj("protocolVersion", protocol(trial),
                "collaborationSpawnedBefore", trial.get("collaborationSpawnedBefore"),
                "collaborationSpawnedAfter", trial.get("collaborationSpawnedAfter"),
                "subtasks", delegation.subtaskProofs(),
                "teamOperations", delegation.teamOperationProofs()));
        }
        return digest(summary);
    }

    String journalDigest(String workspace) {
        Map<String, Object> journal = new LinkedHashMap<>(runtime.fileToolJournal(workspace));
        journal.put("operations", objects(journal.get("operations")).stream().sorted((left, right) -> str(left, "id").compareTo(str(right, "id"))).toList());
        return WorkflowDsl.digest(journal, mapper);
    }

    /**
     * 覆盖只计数受控副本内已确认且绑定真实模型工具调用的原工具账本。
     */
    List<String> coverage(Map<String, Object> trial, String workspace) {
        return coverage(trial, workspace, false);
    }

    private List<String> coverage(Map<String, Object> trial, String workspace, boolean requireSpawnedAfterRecorded) {
        Set<String> covered = new LinkedHashSet<>();
        List<Map<String, Object>> requests = requests(trial);
        Map<String, Object> journal;
        try { journal = runtime.fileToolJournal(workspace); }
        catch (RuntimeException failure) { throw new ApiException(409, "原试运行工具账本无法完整核对"); }
        for (Map<String, Object> receipt : objects(journal.get("operations"))) {
            if (!"CONFIRMED".equals(str(receipt, "state"))) continue;
            Map<String, Object> request = requests.stream().filter(value -> str(value, "id").equals(str(receipt, "modelRequestId"))).findFirst()
                .orElseThrow(() -> new ApiException(409, "工具回执缺少原试运行请求"));
            String tool = str(receipt, "tool");
            if (!"SUCCEEDED".equals(str(request, "state"))) throw new ApiException(409, "工具回执缺少成功模型的原工具身份");
            Map<String, Object> source = objects(request.get("toolCallSources")).stream()
                .filter(value -> str(receipt, "toolCallId").equals(str(value, "toolCallId")) && tool.equals(str(value, "toolName")))
                .findFirst().orElseThrow(() -> new ApiException(409, "工具回执缺少成功模型的原工具身份"));
            boolean commandArgumentsMatch = !"run_command".equals(tool) || commandArgumentsMatch(source, receipt);
            String capability = switch (tool) {
                case "read_file", "inspect_file", "list_files" -> "read";
                case "search_files" -> "search";
                case "write_file", "delete_file" -> "write";
                case "run_command" -> protocol(trial) >= 2 && commandArgumentsMatch && verifiedCommand(trial, receipt) ? "verify" : "";
                default -> "";
            };
            if (!capability.isBlank() && AgentPermissions.has(map(trial, "permissions"), capability)) covered.add(capability);
        }
        DelegationAudit delegation = auditDelegation(trial, workspace, requests, requireSpawnedAfterRecorded);
        covered.addAll(delegation.coveredCapabilities());
        return covered.stream().sorted().toList();
    }

    private record DelegationAudit(Set<String> coveredCapabilities, List<Map<String, Object>> subtaskProofs, List<Map<String, Object>> teamOperationProofs) { }

    /**
     * 核验试运行单层直接委派、等待回执、采纳团队操作及子任务执行链的完整性。
     */
    private DelegationAudit auditDelegation(Map<String, Object> trial, String parentWorkspace, List<Map<String, Object>> parentRequests, boolean requireSpawnedAfterRecorded) {
        String trialId = str(trial, "id");
        String taskId = str(trial, "taskId");
        String parentRunId = str(trial, "agentRunId");
        Map<String, Object> task = store.get("task", taskId);
        Map<String, Object> parentRun = store.get("agentRun", parentRunId);
        int version = protocol(trial);
        boolean delegatePermitted = version >= 3 && AgentPermissions.has(map(trial, "permissions"), "delegate");
        List<Map<String, Object>> allTaskSubtasks = store.list("subtask").stream()
            .filter(item -> taskId.equals(str(item, "taskId")))
            .toList();
        List<Map<String, Object>> allTaskRuns = store.list("agentRun").stream()
            .filter(item -> taskId.equals(str(item, "taskId")))
            .toList();
        List<Map<String, Object>> trialSubtasks = allTaskSubtasks.stream()
            .filter(item -> trialId.equals(str(item, "agentDefinitionTrialId")) || parentRunId.equals(str(item, "parentRunId")))
            .sorted(Comparator.comparing((Map<String, Object> item) -> str(item, "createdAt")).thenComparing(item -> str(item, "id")))
            .toList();
        Set<String> trialSubtaskIds = new LinkedHashSet<>();
        for (Map<String, Object> subtask : trialSubtasks) {
            trialSubtaskIds.add(str(subtask, "id"));
        }
        if (allTaskSubtasks.stream().anyMatch(item -> !trialSubtaskIds.contains(str(item, "id")) && trialSubtaskIds.contains(str(item, "parentSubtaskId")))) {
            throw new ApiException(409, "职责候选试运行存在越层递归委派");
        }
        List<Map<String, Object>> relatedRuns = allTaskRuns.stream()
            .filter(item -> !parentRunId.equals(str(item, "id"))
                && (trialId.equals(str(item, "agentDefinitionTrialId"))
                    || parentRunId.equals(str(item, "parentRunId"))
                    || trialSubtaskIds.contains(str(item, "subtaskId"))))
            .toList();
        Set<String> trialRunIds = new LinkedHashSet<>();
        trialRunIds.add(parentRunId);
        for (Map<String, Object> childRun : relatedRuns) {
            trialRunIds.add(str(childRun, "id"));
        }
        if (allTaskRuns.stream().anyMatch(item -> !trialRunIds.contains(str(item, "id")) && trialRunIds.contains(str(item, "parentRunId")))) {
            throw new ApiException(409, "职责候选试运行存在越层后代运行");
        }
        boolean hasTrialMessages = store.list("teamMessage").stream()
            .anyMatch(message -> trialRunIds.contains(str(message, "sender")) || trialRunIds.contains(str(message, "recipient")));
        if (hasTrialMessages) {
            throw new ApiException(409, "职责候选试运行包含未授权的共享团队消息");
        }
        List<Map<String, Object>> teamOperations = store.list("teamOperation").stream()
            .filter(item -> trialId.equals(str(item, "agentDefinitionTrialId"))
                || trialRunIds.contains(str(item, "agentRunId"))
                || trialSubtaskIds.contains(str(item, "target")))
            .sorted(Comparator.comparing((Map<String, Object> item) -> str(item, "createdAt")).thenComparing(item -> str(item, "id")))
            .toList();
        if (!delegatePermitted) {
            if (!trialSubtasks.isEmpty() || !relatedRuns.isEmpty() || !teamOperations.isEmpty()) {
                throw new ApiException(409, "未授权委派的试运行包含副任务或团队操作记录");
            }
            if (version >= 3) {
                verifySpawnedCounter(trial, task, 0, requireSpawnedAfterRecorded);
            }
            return new DelegationAudit(Set.of(), List.of(), List.of());
        }
        verifySpawnedCounter(trial, task, trialSubtasks.size(), requireSpawnedAfterRecorded);
        if (relatedRuns.size() != trialSubtasks.size()) {
            throw new ApiException(409, "试运行副任务与子 AgentRun 数量不一致");
        }
        if (str(parentRun, "teamId").isBlank() || !str(parentRun, "teamId").equals(str(task, "teamId")) || num(parentRun, "depth", -1) != 0) {
            throw new ApiException(409, "试运行父运行缺少根团队归属或层级");
        }
        List<Map<String, Object>> fixedDefinitions = objects(map(task, "collaboration").get("definitions"));
        Set<String> delegateCallKeys = new LinkedHashSet<>();
        Map<String, Map<String, Object>> subtasksById = new LinkedHashMap<>();
        Map<String, Integer> delegateSequences = new LinkedHashMap<>();
        Set<String> succeededSubtasksWithWriteReceipt = new LinkedHashSet<>();
        Set<String> covered = new LinkedHashSet<>();
        List<Map<String, Object>> subtaskProofs = new ArrayList<>();
        for (Map<String, Object> subtask : trialSubtasks) {
            String subtaskId = str(subtask, "id");
            String childRunId = str(subtask, "agentRunId");
            subtasksById.put(subtaskId, subtask);
            if (!taskId.equals(str(subtask, "taskId")) || !taskId.equals(str(subtask, "rootTaskId"))
                    || !parentRunId.equals(str(subtask, "parentRunId")) || !str(subtask, "parentSubtaskId").isBlank()
                    || !str(parentRun, "teamId").equals(str(subtask, "teamId")) || num(subtask, "depth", -1) != 1
                    || !subtask.containsKey("endedAt") || ACTIVE_RUN_STATES.contains(str(subtask, "state"))
                    || "UNKNOWN".equals(str(subtask, "state"))) {
                throw new ApiException(409, "试运行直接副任务归属、层级或终态不完整");
            }
            requireTrialSource(trial, subtask);
            String delegateKey = str(subtask, "requestId") + ":" + str(subtask, "toolCallId");
            if (!delegateCallKeys.add(delegateKey)) {
                throw new ApiException(409, "试运行副任务的模型调用来源重复");
            }
            Map<String, Object> delegateRequest = parentRequests.stream()
                .filter(request -> str(request, "id").equals(str(subtask, "requestId")) && "SUCCEEDED".equals(str(request, "state")))
                .findFirst()
                .orElseThrow(() -> new ApiException(409, "试运行副任务缺少父运行的成功委派请求"));
            String delegationArgumentsDigest = str(subtask, "delegationArgumentsDigest");
            boolean hasDelegateToolCall = objects(delegateRequest.get("toolCallSources")).stream()
                .anyMatch(source -> str(subtask, "toolCallId").equals(str(source, "toolCallId"))
                    && "delegate_agent".equals(str(source, "toolName"))
                    && delegationArgumentsDigest.equals(str(source, "argumentsDigest")));
            if (!delegationArgumentsDigest.matches("[0-9a-f]{64}") || !hasDelegateToolCall) {
                throw new ApiException(409, "试运行副任务缺少原 delegate_agent 工具身份或参数摘要");
            }
            delegateSequences.put(subtaskId, num(delegateRequest, "sequence", 0));
            Map<String, Object> fixedDefinition = fixedDefinitions.stream()
                .filter(definition -> str(subtask, "definitionId").equals(str(definition, "id")))
                .findFirst()
                .orElseThrow(() -> new ApiException(409, "试运行副任务引用了非固定的职责定义"));
            Map<String, Object> fixedRoute = map(fixedDefinition, "routeSnapshot");
            int childMaxCalls = num(subtask, "maxCalls", 0);
            if (num(subtask, "definitionVersion", -1) != num(fixedDefinition, "version", -2)
                    || !str(subtask, "role").equals(str(fixedDefinition, "role"))
                    || !str(subtask, "routeId").equals(str(fixedRoute, "id"))
                    || num(subtask, "routeVersion", -1) != num(fixedRoute, "version", -2)
                    || !"API".equals(str(subtask, "engine")) || !"API".equals(str(fixedRoute, "engine"))
                    || !BudgetPolicy.matchesLocks(fixedRoute, map(task, "locks"))
                    || childMaxCalls < 1 || childMaxCalls > num(fixedDefinition, "maxCalls", 8)) {
                throw new ApiException(409, "试运行副任务的定义版本、固定路由或调用上限不符");
            }
            Map<String, Object> expectedChildPermissions = narrowedTrialChildPermissions(map(trial, "permissions"), fixedDefinition, map(subtask, "request"));
            Map<String, Object> childPermissions = map(subtask, "permissions");
            if (AgentPermissions.has(childPermissions, "delegate") || AgentPermissions.has(childPermissions, "mcp")
                    || !digest(expectedChildPermissions).equals(digest(childPermissions))) {
                throw new ApiException(409, "试运行副任务权限未按单层交集严格收窄");
            }
            for (String dependencyId : strings(subtask.get("dependsOn"))) {
                if (subtaskId.equals(dependencyId) || !trialSubtaskIds.contains(dependencyId)) {
                    throw new ApiException(409, "试运行副任务依赖越出同父直接委派集合");
                }
            }
            String childWorkspace = str(subtask, "workspace");
            if (!childWorkspace.isBlank() && (childWorkspace.equals(str(task, "workspace")) || childWorkspace.equals(parentWorkspace))) {
                throw new ApiException(409, "试运行副任务未与根现场及父试运行副本隔离");
            }
            Map<String, Object> childRun = relatedRuns.stream()
                .filter(run -> childRunId.equals(str(run, "id")))
                .findFirst()
                .orElseThrow(() -> new ApiException(409, "试运行副任务缺少对应子 AgentRun"));
            if (!"SUBAGENT".equals(str(childRun, "kind")) || !subtaskId.equals(str(childRun, "subtaskId"))
                    || !parentRunId.equals(str(childRun, "parentRunId")) || num(childRun, "depth", -1) != 1
                    || !str(parentRun, "teamId").equals(str(childRun, "teamId"))
                    || !str(subtask, "state").equals(str(childRun, "state"))
                    || !str(subtask, "definitionId").equals(str(childRun, "definitionId"))
                    || num(subtask, "definitionVersion", -1) != num(childRun, "definitionVersion", -2)
                    || !str(subtask, "routeId").equals(str(childRun, "routeId"))
                    || num(subtask, "routeVersion", -1) != num(childRun, "routeVersion", -2)
                    || !digest(childPermissions).equals(digest(childRun.get("permissions")))) {
                throw new ApiException(409, "试运行子 AgentRun 与副任务账本不一致");
            }
            requireTrialSource(trial, childRun);
            List<Map<String, Object>> childRequests = store.list("modelRequest").stream()
                .filter(request -> childRunId.equals(str(request, "agentRunId")))
                .sorted(Comparator.comparingInt(request -> num(request, "sequence", 0)))
                .toList();
            if (childRequests.size() != num(childRun, "calls", -1) || childRequests.size() > childMaxCalls) {
                throw new ApiException(409, "试运行子请求计数或调用上限不符");
            }
            for (Map<String, Object> childRequest : childRequests) {
                if ("DISPATCHING".equals(str(childRequest, "state")) || "UNKNOWN".equals(str(childRequest, "state"))
                        || !taskId.equals(str(childRequest, "taskId"))
                        || !str(subtask, "routeId").equals(str(childRequest, "routeId"))
                        || num(subtask, "routeVersion", -1) != num(childRequest, "routeVersion", -2)) {
                    throw new ApiException(409, "试运行子请求未收尾或路由来源不符");
                }
                requireTrialSource(trial, childRequest);
            }
            List<Map<String, Object>> childOperations = store.list("operation").stream()
                .filter(operation -> childRunId.equals(str(operation, "agentRunId")))
                .sorted(Comparator.comparing((Map<String, Object> item) -> str(item, "createdAt")).thenComparing(item -> str(item, "id")))
                .toList();
            List<Map<String, Object>> childOperationProofs = new ArrayList<>();
            for (Map<String, Object> childOperation : childOperations) {
                String opKind = str(childOperation, "kind");
                if (!Set.of("SUBAGENT_SNAPSHOT", "SUBAGENT_DEPENDENCIES", "SUBAGENT_MODEL").contains(opKind)
                        || ACTIVE_OPERATION_STATES.contains(str(childOperation, "state"))
                        || "UNKNOWN".equals(str(childOperation, "state"))) {
                    throw new ApiException(409, "试运行子操作类型或终态不完整");
                }
                requireTrialSource(trial, childOperation);
                Map<String, Object> childLease = null;
                if (!str(childOperation, "workerLeaseId").isBlank()) {
                    childLease = store.get("workerLease", str(childOperation, "workerLeaseId"));
                    if (!"operation".equals(str(childLease, "operationKind"))
                            || !str(childOperation, "id").equals(str(childLease, "operationId"))
                            || !childRunId.equals(str(childLease, "agentRunId"))
                            || !subtaskId.equals(str(childLease, "subjectId"))
                            || !"RELEASED".equals(str(childLease, "state"))
                            || !"CONFIRMED".equals(str(childLease, "stopState"))) {
                        throw new ApiException(409, "试运行子操作 Worker 租约未完整释放确认");
                    }
                    requireTrialSource(trial, childLease);
                }
                childOperationProofs.add(obj("operation", childOperation, "lease", childLease));
            }
            List<Map<String, Object>> waitReceipts = objects(subtask.get("waitReceipts"));
            String expectedWaitArgsDigest = SourceRetrievalDiagnostics.canonicalDigest(obj("subtaskId", subtaskId));
            for (Map<String, Object> waitReceipt : waitReceipts) {
                Map<String, Object> waitRequest = parentRequests.stream()
                    .filter(request -> str(request, "id").equals(str(waitReceipt, "requestId")) && "SUCCEEDED".equals(str(request, "state")))
                    .findFirst()
                    .orElseThrow(() -> new ApiException(409, "副任务等待回执缺少父运行的成功请求"));
                if (num(waitRequest, "sequence", 0) <= num(delegateRequest, "sequence", 0)) {
                    throw new ApiException(409, "副任务等待回执次序早于委派请求");
                }
                boolean matchingWaitCall = objects(waitRequest.get("toolCallSources")).stream()
                    .anyMatch(source -> str(waitReceipt, "toolCallId").equals(str(source, "toolCallId"))
                        && "wait_agent".equals(str(source, "toolName"))
                        && expectedWaitArgsDigest.equals(str(source, "argumentsDigest")));
                if (!matchingWaitCall || !str(subtask, "state").equals(str(waitReceipt, "agentState"))
                        || !str(subtask, "resultVersion").equals(str(waitReceipt, "resultVersion"))
                        || !str(subtask, "evidenceId").equals(str(waitReceipt, "evidenceId"))) {
                    throw new ApiException(409, "副任务等待回执与原模型调用或结束事实不符");
                }
            }
            Map<String, Object> childEvidence = null;
            String childJournalDigest = "";
            if ("SUCCEEDED".equals(str(subtask, "state"))) {
                if (str(subtask, "evidenceId").isBlank() || childWorkspace.isBlank() || str(subtask, "baseWorkspace").isBlank()
                        || childRequests.isEmpty() || childRequests.stream().anyMatch(request -> !"SUCCEEDED".equals(str(request, "state"))
                            || "CONTEXT_COMPACTION".equals(str(request, "requestKind")) && !"APPLIED".equals(str(map(request, "contextCompaction"), "status")))) {
                    throw new ApiException(409, "成功试运行副任务缺少证据、独立副本或成功请求");
                }
                childEvidence = store.get("evidence", str(subtask, "evidenceId"));
                if (!"PASSED".equals(str(childEvidence, "status")) || !"SUBAGENT".equals(str(childEvidence, "kind"))
                        || !childRunId.equals(str(childEvidence, "agentRunId")) || !subtaskId.equals(str(childEvidence, "subtaskId"))
                        || str(childEvidence, "output").isBlank()
                        || !str(subtask, "resultVersion").equals(str(childEvidence, "version"))
                        || !str(subtask, "resultVersion").equals(str(childRun, "resultVersion"))
                        || !str(subtask, "resultVersion").equals(runtime.fingerprint(childWorkspace))
                        || !AgentPermissions.has(childPermissions, "write") && !str(subtask, "inputVersion").equals(str(subtask, "resultVersion"))
                        || !runtime.delegationChanges(str(subtask, "baseWorkspace"), childWorkspace, childPermissions).equals(strings(childEvidence.get("changedPaths")))) {
                    throw new ApiException(409, "成功试运行副任务证据或现场文件范围核对失败");
                }
                requireTrialSource(trial, childEvidence);
                String childEvidenceId = str(childEvidence, "id");
                String modelOpId = str(childEvidence, "operationId");
                boolean hasSnapshotOp = childOperations.stream().anyMatch(op -> "SUBAGENT_SNAPSHOT".equals(str(op, "kind"))
                    && "ACKNOWLEDGED".equals(str(op, "state")) && !str(op, "workerLeaseId").isBlank()
                    && parentWorkspace.equals(str(op, "target")));
                boolean hasModelOp = childOperations.stream().anyMatch(op -> modelOpId.equals(str(op, "id"))
                    && "SUBAGENT_MODEL".equals(str(op, "kind")) && "ACKNOWLEDGED".equals(str(op, "state"))
                    && !str(op, "workerLeaseId").isBlank() && childEvidenceId.equals(str(op, "evidenceId"))
                    && childWorkspace.equals(str(op, "target")));
                boolean hasDependencyOp = strings(subtask.get("dependsOn")).isEmpty()
                    || childOperations.stream().anyMatch(op -> "SUBAGENT_DEPENDENCIES".equals(str(op, "kind"))
                        && "ACKNOWLEDGED".equals(str(op, "state")) && !str(op, "workerLeaseId").isBlank());
                if (!hasSnapshotOp || !hasModelOp || !hasDependencyOp) {
                    throw new ApiException(409, "成功试运行副任务缺少完整准备与模型 Worker 回执");
                }
                if (auditChildToolJournal(childWorkspace, childRequests, childPermissions)) {
                    succeededSubtasksWithWriteReceipt.add(subtaskId);
                }
                childJournalDigest = journalDigest(childWorkspace);
                if (!waitReceipts.isEmpty()) {
                    covered.add("delegate");
                }
            } else if (!str(subtask, "evidenceId").isBlank()) {
                childEvidence = store.get("evidence", str(subtask, "evidenceId"));
                requireTrialSource(trial, childEvidence);
                if (!childWorkspace.isBlank()) {
                    childJournalDigest = journalDigest(childWorkspace);
                }
            }
            subtaskProofs.add(obj("subtask", subtask, "agentRun", childRun, "evidence", childEvidence,
                "requests", childRequests, "operations", childOperationProofs, "toolJournalDigest", childJournalDigest));
        }
        List<Map<String, Object>> teamOperationProofs = new ArrayList<>();
        for (Map<String, Object> teamOperation : teamOperations) {
            String targetId = str(teamOperation, "target");
            Map<String, Object> targetSubtask = subtasksById.get(targetId);
            if (!"ADOPT_SUBAGENT".equals(str(teamOperation, "kind")) || !parentRunId.equals(str(teamOperation, "agentRunId"))
                    || targetSubtask == null || !AgentPermissions.has(map(trial, "permissions"), "write")
                    || ACTIVE_OPERATION_STATES.contains(str(teamOperation, "state"))
                    || "UNKNOWN".equals(str(teamOperation, "state"))) {
                throw new ApiException(409, "试运行团队采纳操作归属或终态无效");
            }
            requireTrialSource(trial, teamOperation);
            Map<String, Object> adoptRequest = parentRequests.stream()
                .filter(request -> str(request, "id").equals(str(teamOperation, "requestId")) && "SUCCEEDED".equals(str(request, "state")))
                .findFirst()
                .orElseThrow(() -> new ApiException(409, "试运行采纳操作缺少父运行的成功请求"));
            String expectedAdoptArgsDigest = SourceRetrievalDiagnostics.canonicalDigest(obj("subtaskId", targetId));
            boolean matchingAdoptCall = objects(adoptRequest.get("toolCallSources")).stream()
                .anyMatch(source -> str(teamOperation, "toolCallId").equals(str(source, "toolCallId"))
                    && "adopt_agent_changes".equals(str(source, "toolName"))
                    && expectedAdoptArgsDigest.equals(str(source, "argumentsDigest")));
            if (!matchingAdoptCall || num(adoptRequest, "sequence", 0) <= delegateSequences.getOrDefault(targetId, Integer.MAX_VALUE)) {
                throw new ApiException(409, "试运行采纳操作与原模型工具调用不符");
            }
            Map<String, Object> teamLease = null;
            if (!str(teamOperation, "workerLeaseId").isBlank()) {
                teamLease = store.get("workerLease", str(teamOperation, "workerLeaseId"));
                if (!"teamOperation".equals(str(teamLease, "operationKind"))
                        || !str(teamOperation, "id").equals(str(teamLease, "operationId"))
                        || !parentRunId.equals(str(teamLease, "agentRunId"))
                        || !targetId.equals(str(teamLease, "subjectId"))
                        || !parentWorkspace.equals(str(teamLease, "workingDirectory"))
                        || !"RELEASED".equals(str(teamLease, "state"))
                        || !"CONFIRMED".equals(str(teamLease, "stopState"))) {
                    throw new ApiException(409, "试运行采纳操作 Worker 租约未完整释放确认");
                }
                requireTrialSource(trial, teamLease);
            }
            if ("ACKNOWLEDGED".equals(str(teamOperation, "state"))) {
                Map<String, Object> facts = map(teamOperation, "facts");
                Map<String, Object> observation = map(teamOperation, "observation");
                if (teamLease == null || !"SUCCEEDED".equals(str(targetSubtask, "state"))
                        || !"ADOPTED".equals(str(targetSubtask, "integrationState"))
                        || !AgentPermissions.has(map(targetSubtask, "permissions"), "write")
                        || !parentWorkspace.equals(str(facts, "targetWorkspace"))
                        || !str(targetSubtask, "resultVersion").equals(str(facts, "resultVersion"))
                        || !"ACKNOWLEDGED".equals(str(observation, "state"))
                        || str(observation, "resultVersion").isBlank()) {
                    throw new ApiException(409, "试运行采纳成功回执与副任务成果不一致");
                }
                List<String> writtenPaths = strings(observation.get("writtenPaths"));
                if (!writtenPaths.isEmpty()) {
                    boolean validPaths = writtenPaths.stream().allMatch(path ->
                        AgentPermissions.permits(map(trial, "permissions"), "write", path)
                            && AgentPermissions.permits(map(targetSubtask, "permissions"), "write", path));
                    if (!validPaths || !succeededSubtasksWithWriteReceipt.contains(targetId)) {
                        throw new ApiException(409, "试运行采纳写入路径越界或缺少副任务原写入账本");
                    }
                    covered.add("write");
                }
            }
            teamOperationProofs.add(obj("teamOperation", teamOperation, "lease", teamLease));
        }
        return new DelegationAudit(covered, subtaskProofs, teamOperationProofs);
    }

    private boolean auditChildToolJournal(String childWorkspace, List<Map<String, Object>> childRequests, Map<String, Object> childPermissions) {
        Map<String, Object> journal;
        try {
            journal = runtime.fileToolJournal(childWorkspace);
        } catch (RuntimeException failure) {
            throw new ApiException(409, "试运行副任务工具账本无法完整核对");
        }
        boolean confirmedWrite = false;
        for (Map<String, Object> receipt : objects(journal.get("operations"))) {
            if (!"CONFIRMED".equals(str(receipt, "state"))) {
                continue;
            }
            String tool = str(receipt, "tool");
            Map<String, Object> request = childRequests.stream()
                .filter(value -> str(value, "id").equals(str(receipt, "modelRequestId")) && "SUCCEEDED".equals(str(value, "state")))
                .findFirst()
                .orElseThrow(() -> new ApiException(409, "副任务工具回执缺少对应成功模型请求"));
            boolean matchingSource = objects(request.get("toolCallSources")).stream()
                .anyMatch(source -> str(receipt, "toolCallId").equals(str(source, "toolCallId")) && tool.equals(str(source, "toolName")));
            if (!matchingSource) {
                throw new ApiException(409, "副任务工具回执缺少原工具调用身份");
            }
            if (Set.of("write_file", "delete_file").contains(tool)) {
                if (!AgentPermissions.has(childPermissions, "write")) {
                    throw new ApiException(409, "只读副任务包含写入工具回执");
                }
                confirmedWrite = true;
            }
        }
        return confirmedWrite;
    }

    private void verifySpawnedCounter(Map<String, Object> trial, Map<String, Object> task, int subtaskCount, boolean requireSpawnedAfterRecorded) {
        if (!hasNonNegativeInteger(trial, "collaborationSpawnedBefore")) {
            throw new ApiException(409, "试运行缺少委派前的累计配额记录");
        }
        int before = num(trial, "collaborationSpawnedBefore", -1);
        int expectedAfter = before + subtaskCount;
        int currentSpawned = num(map(task, "collaboration"), "spawned", -1);
        if (requireSpawnedAfterRecorded) {
            if (!hasNonNegativeInteger(trial, "collaborationSpawnedAfter") || num(trial, "collaborationSpawnedAfter", -1) != expectedAfter) {
                throw new ApiException(409, "试运行委派计数与实际创建的直接副任务数量不一致");
            }
            if (currentSpawned < expectedAfter
                    || str(trial, "taskExecutionId").equals(str(task, "taskExecutionId")) && currentSpawned != expectedAfter) {
                throw new ApiException(409, "样例根任务累计委派计数与试运行记录不一致");
            }
        } else if (currentSpawned != expectedAfter) {
            throw new ApiException(409, "试运行收束时的累计委派计数与直接副任务数量不一致");
        }
    }

    private void requireTrialSource(Map<String, Object> trial, Map<String, Object> entity) {
        for (String key : TRIAL_SOURCE_KEYS) {
            String expected = "agentDefinitionTrialId".equals(key) ? str(trial, "id") : str(trial, key);
            if (expected.isBlank() || !expected.equals(str(entity, key))) {
                throw new ApiException(409, "试运行副任务或操作缺少原根与候选来源");
            }
        }
    }

    private void requireDelegatedDefinitionsCurrent(Map<String, Object> trial, Map<String, Object> task) {
        String trialId = str(trial, "id");
        List<Map<String, Object>> subtasks = store.list("subtask").stream()
            .filter(item -> trialId.equals(str(item, "agentDefinitionTrialId")))
            .toList();
        for (Map<String, Object> subtask : subtasks) {
            Map<String, Object> liveDefinition = store.find("agentDefinition", str(subtask, "definitionId"));
            Map<String, Object> liveRoute = store.find("route", str(subtask, "routeId"));
            if (liveDefinition == null || !bool(liveDefinition, "enabled", false)
                    || num(liveDefinition, "version", -1) != num(subtask, "definitionVersion", -2)
                    || liveRoute == null || !bool(liveRoute, "enabled", false)
                    || !"API".equals(str(liveRoute, "engine"))
                    || num(liveRoute, "version", -1) != num(subtask, "routeVersion", -2)
                    || !BudgetPolicy.matchesLocks(liveRoute, map(task, "locks"))) {
                throw new ApiException(409, "试运行依赖的副 Agent 定义或固定路由已变化、停用或不满足根锁定");
            }
        }
    }

    private List<Map<String, Object>> subtaskDetails(Map<String, Object> trial) {
        String trialId = str(trial, "id");
        if (trialId.isBlank()) {
            return List.of();
        }
        return store.list("subtask").stream()
            .filter(item -> trialId.equals(str(item, "agentDefinitionTrialId")))
            .sorted(Comparator.comparing((Map<String, Object> item) -> str(item, "createdAt")).thenComparing(item -> str(item, "id")))
            .map(item -> {
                Map<String, Object> visible = new LinkedHashMap<>(item);
                visible.remove("workspace");
                visible.remove("baseWorkspace");
                visible.remove("request");
                String evidenceId = str(item, "evidenceId");
                if (!evidenceId.isBlank() && store.find("evidence", evidenceId) != null) {
                    visible.put("evidence", store.get("evidence", evidenceId));
                }
                String childRunId = str(item, "agentRunId");
                List<Map<String, Object>> childRequests = childRunId.isBlank() ? List.of() : store.list("modelRequest").stream()
                    .filter(request -> childRunId.equals(str(request, "agentRunId")))
                    .sorted(Comparator.comparingInt(request -> num(request, "sequence", 0)))
                    .toList();
                visible.put("requests", childRequests);
                return visible;
            })
            .toList();
    }

    private boolean verifiedCommand(Map<String, Object> trial, Map<String, Object> receipt) {
        Map<String, Object> command = map(receipt, "commandReceipt");
        Object exitCode = command.get("exitCode");
        return "SUCCEEDED".equals(command.get("status")) && exitCode instanceof Number number && number.intValue() == 0
            && Boolean.TRUE.equals(command.get("outputComplete")) && Boolean.FALSE.equals(command.get("truncated"))
            && Boolean.FALSE.equals(command.get("stdoutTruncated")) && Boolean.FALSE.equals(command.get("stderrTruncated"))
            && command.get("command") instanceof String value
            && strings(map(map(trial, "inputs"), "contract").get("commands")).contains(value);
    }

    private boolean commandArgumentsMatch(Map<String, Object> source, Map<String, Object> receipt) {
        Object command = map(receipt, "commandReceipt").get("command");
        if (!(command instanceof String)) return false;
        try {
            return str(source, "argumentsDigest").equals(SourceRetrievalDiagnostics.canonicalDigest(obj("command", command)));
        } catch (RuntimeException malformedDigest) {
            return false;
        }
    }

    private static int protocol(Map<String, Object> record) {
        Object value = record.get("protocolVersion");
        if (value == null) return 1;
        if (!(value instanceof Integer || value instanceof Long)) throw new ApiException(409, "职责试运行协议版本无效");
        long version = ((Number) value).longValue();
        if (version != 1 && version != 2 && version != 3) throw new ApiException(409, "职责试运行协议版本无效");
        return (int) version;
    }

    private static Set<String> supported(Map<String, Object> candidate) {
        return switch (protocol(candidate)) {
            case 1 -> LEGACY_SUPPORTED;
            case 2 -> V2_SUPPORTED;
            default -> SUPPORTED;
        };
    }

    private static String coverageNote(Map<String, Object> candidate) {
        return switch (protocol(candidate)) {
            case 1 -> LEGACY_COVERAGE_NOTE;
            case 2 -> V2_COVERAGE_NOTE;
            default -> COVERAGE_NOTE;
        };
    }

    private static String uncoveredMessage(Map<String, Object> candidate) {
        return switch (protocol(candidate)) {
            case 1 -> "候选包含未覆盖的能力，命令、委派和 MCP 尚不能发布";
            case 2 -> "候选包含未覆盖的能力，未验证能力、委派和 MCP 尚不能发布";
            default -> "候选包含未覆盖的能力，未验证能力与 MCP 尚不能发布";
        };
    }

    private static List<String> rootAuthorizedCapabilities(Map<String, Object> task, int protocolVersion) {
        List<String> contractPermissions = strings(map(task, "contract").get("permissions"));
        if (protocolVersion < 3) {
            return contractPermissions;
        }
        Set<String> capabilities = new LinkedHashSet<>(contractPermissions);
        if (bool(map(task, "collaboration"), "enabled", false) && !str(task, "teamId").isBlank()) {
            capabilities.add("delegate");
        } else {
            capabilities.remove("delegate");
        }
        return AgentPermissions.capabilities(new ArrayList<>(capabilities));
    }

    private void requireDelegationReady(Map<String, Object> task, Map<String, Object> permissions) {
        Map<String, Object> policy = map(task, "collaboration");
        if (!AgentPermissions.has(permissions, "delegate") || !bool(policy, "enabled", false) || str(task, "teamId").isBlank()
                || num(policy, "maxDepth", 0) < 1 || num(policy, "maxActive", 0) < 2 || objects(policy.get("definitions")).isEmpty()) {
            throw new ApiException(403, "委派试运行需要样例已启用协作团队、固定副 Agent 定义与并发深度配额");
        }
        if (num(policy, "spawned", 0) >= num(policy, "maxTotal", 0)) {
            throw new ApiException(409, "样例根任务累计委派配额已用尽，不能执行委派试运行");
        }
        boolean hasUsableDefinition = objects(policy.get("definitions")).stream()
            .anyMatch(definition -> delegationDefinitionUsable(task, permissions, definition));
        if (!hasUsableDefinition) {
            throw new ApiException(409, "样例没有启用且满足根锁定的固定 API 副 Agent 定义");
        }
    }

    private boolean delegationDefinitionUsable(Map<String, Object> task, Map<String, Object> parentPermissions, Map<String, Object> definition) {
        Map<String, Object> liveDefinition = store.find("agentDefinition", str(definition, "id"));
        Map<String, Object> snapshot = map(definition, "routeSnapshot");
        Map<String, Object> liveRoute = store.find("route", str(snapshot, "id"));
        if (liveDefinition == null || !bool(liveDefinition, "enabled", false)
                || num(liveDefinition, "version", -1) != num(definition, "version", -2)
                || liveRoute == null || !bool(liveRoute, "enabled", false)
                || !"API".equals(str(snapshot, "engine")) || num(liveRoute, "version", -1) != num(snapshot, "version", -2)
                || !BudgetPolicy.matchesLocks(snapshot, map(task, "locks"))) {
            return false;
        }
        Map<String, Object> narrowed = narrowedTrialChildPermissions(parentPermissions, definition, obj("scope", definition.get("scope")));
        return !strings(narrowed.get("capabilities")).isEmpty();
    }

    private static Map<String, Object> narrowedTrialChildPermissions(Map<String, Object> parentPermissions, Map<String, Object> definition, Map<String, Object> request) {
        Map<String, Object> narrowed = AgentPermissions.narrow(parentPermissions, definition, request);
        List<String> capabilities = strings(narrowed.get("capabilities")).stream()
            .filter(capability -> !Set.of("delegate", "mcp").contains(capability))
            .toList();
        narrowed.put("capabilities", capabilities);
        return narrowed;
    }

    private static boolean hasNonNegativeInteger(Map<String, Object> record, String key) {
        Object value = record.get(key);
        return (value instanceof Integer || value instanceof Long) && ((Number) value).longValue() >= 0 && ((Number) value).longValue() <= Integer.MAX_VALUE;
    }

    private List<Map<String, Object>> requests(Map<String, Object> trial) {
        if (str(trial, "agentRunId").isBlank()) return List.of();
        return store.list("modelRequest").stream().filter(request -> str(trial, "agentRunId").equals(str(request, "agentRunId")))
            .sorted((left, right) -> Integer.compare(num(left, "sequence", 0), num(right, "sequence", 0))).toList();
    }

    private void requireSample(Map<String, Object> task, Map<String, Object> candidate) {
        if (!SAMPLE_STATES.contains(str(task, "state")) || !bool(map(task, "contract"), "confirmed", false) || str(task, "workspace").isBlank()
                || task.containsKey("retrievalSelection") || store.hasUnknownEffects(str(task, "id")) || store.hasUnknownTaskExecution(str(task, "id"))) throw new ApiException(409, "样例需要已确认、已有准备现场且完整收尾的根任务");
        String projectId = str(map(candidate, "definition"), "projectId");
        if (!projectId.isBlank() && !projectId.equals(str(task, "projectId"))) throw new ApiException(403, "候选不属于样例项目");
        for (String kind : List.of("agentRun", "operation", "workerLease")) {
            if (store.list(kind).stream().anyMatch(value -> str(task, "id").equals(str(value, "taskId")) && Set.of("RUNNING", "WAITING_RESOURCE", "WAITING_TOOL", "WAITING_CHILDREN", "WAITING_DEPENDENCY", "PREPARED", "DISPATCHED", "ACTIVE").contains(str(value, "state")))) throw new ApiException(409, "样例原运行或 Worker 尚未完整收尾");
        }
        if (!str(task, "taskExecutionId").isBlank()) {
            Map<String, Object> action = store.get("dispatchAction", str(task, "dispatchActionId"));
            if (!Set.of("SETTLED", "WITHDRAWN").contains(str(action, "state"))) throw new ApiException(409, "样例原派发尚未结束");
        }
        catalog.nodes().requireCurrent(task); runtime.requireWorkspaceOwnership(str(task, "id"), str(task, "workspace"), task);
    }

    private Map<String, Object> route(Map<String, Object> task, Map<String, Object> candidate) {
        String requestedRoute = str(map(candidate, "definition"), "routeId");
        Map<String, Object> selected = map(task, "routeSnapshot");
        if (!requestedRoute.isBlank() && !requestedRoute.equals(str(selected, "id"))) {
            selected = objects(map(task, "collaboration").get("definitions")).stream().map(value -> map(value, "routeSnapshot"))
                .filter(value -> requestedRoute.equals(str(value, "id"))).findFirst().orElseGet(() -> objects(map(task, "workflow").get("bindings")).stream()
                    .map(value -> map(value, "routeSnapshot")).filter(value -> requestedRoute.equals(str(value, "id"))).findFirst()
                    .orElseThrow(() -> new ApiException(403, "候选路由不是样例根任务已确认的接收路由")));
        }
        Map<String, Object> live = store.get("route", str(selected, "id"));
        if (!"API".equals(str(selected, "engine")) || !bool(live, "enabled", false) || num(live, "version", -1) != num(selected, "version", -2)
                || !BudgetPolicy.matchesLocks(selected, map(task, "locks"))) throw new ApiException(409, "原接收路由已变化、停用或不满足根锁定");
        return selected;
    }

    private static Map<String, Object> inputs(Map<String, Object> task) {
        return obj("goal", task.get("goal"), "contract", task.get("contract"), "context", task.get("context"), "workspaceSelection", task.get("workspaceSelection"),
            "baseline", task.get("baseline"), "version", task.get("version"), "workspace", task.get("workspace"));
    }

    private static Map<String, Object> authorization(Map<String, Object> task, Map<String, Object> route, int protocolVersion) {
        Object collaboration = task.get("collaboration");
        if (protocolVersion >= 3 && collaboration instanceof Map<?, ?>) {
            Map<String, Object> fixedCollaboration = new LinkedHashMap<>(map(task, "collaboration"));
            fixedCollaboration.remove("spawned");
            collaboration = fixedCollaboration;
        }
        return obj("contract", task.get("contract"), "execution", task.get("execution"), "locks", task.get("locks"), "route", route,
            "collaboration", collaboration, "workflow", task.get("workflow"), "mcpAuthorization", task.get("mcpAuthorization"), "policyVersion", task.get("policyVersion"),
            "userStopRequestId", task.get("userStopRequestId"),
            "budgetLimits", obj("maxCalls", map(task, "budget").get("maxCalls"), "reserveCalls", map(task, "budget").get("reserveCalls")));
    }

    private void requireBase(Map<String, Object> candidate) {
        Map<String, Object> current = store.find("agentDefinition", str(candidate, "definitionId"));
        if ((current == null ? 0 : num(current, "version", -1)) != num(candidate, "expectedBaseVersion", -2)) throw new ApiException(409, "正式职责版本已变化，需要新候选与试运行");
    }

    private static void requireDraft(Map<String, Object> candidate) { if (!"DRAFT".equals(str(candidate, "state"))) throw new ApiException(409, "职责候选已经发布"); }
    private String candidateDigest(Map<String, Object> candidate) {
        Map<String, Object> content = obj("definitionId", candidate.get("definitionId"), "expectedBaseVersion", candidate.get("expectedBaseVersion"),
            "source", candidate.get("source"), "sourceVersion", candidate.get("sourceVersion"), "definition", candidate.get("definition"));
        if (protocol(candidate) >= 2) content.put("protocolVersion", protocol(candidate));
        return digest(content);
    }
    private String digest(Object value) { return WorkflowDsl.digest(obj("value", value), mapper); }
    private static Map<String, Object> content(Map<String, Object> definition) {
        Map<String, Object> content = new LinkedHashMap<>();
        for (String key : CONTENT_FIELDS) content.put(key, definition.get(key));
        return content;
    }
    private static int integer(Object value, int minimum, int maximum) {
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < minimum || ((Number) value).longValue() > maximum) throw new ApiException(400, "版本或调用数必须为有效整数");
        return ((Number) value).intValue();
    }
}
