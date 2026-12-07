package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.util.ArrayList;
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
    private static final Set<String> LEGACY_SUPPORTED = Set.of("read", "search", "write");
    private static final Set<String> SUPPORTED = Set.of("read", "search", "write", "verify");
    private static final Set<String> SAMPLE_STATES = Set.of("PAUSED", "WAITING_INPUT", "FAILED", "AWAITING_ACCEPTANCE", "COMPLETED");
    private static final String LEGACY_COVERAGE_NOTE = "只有原 Worker 的实际工具回执计入能力覆盖；命令、委派和 MCP 未覆盖，未覆盖能力不能发布。";
    private static final String COVERAGE_NOTE = "只有原 Worker 的实际工具回执计入能力覆盖；命令须来自原完成约定白名单且完整成功，委派和 MCP 未覆盖。";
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
            Map<String, Object> candidate = obj("id", requestId, "requestId", requestId, "protocolVersion", 2, "definitionId", definitionId,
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
        List<String> requested = AgentPermissions.capabilities(body.get("permissions"));
        if (!supported(candidate).containsAll(requested) || !requested.contains("read")) throw new ApiException(400, "试运行申请包含尚未支持的能力或缺少 read");
        if (!(body.get("scope") instanceof List<?>)) throw new ApiException(400, "试运行范围必须明确列出");
        List<String> scope = AgentPermissions.scope(body.get("scope"));
        List<String> declared = strings(map(candidate, "definition").get("capabilities"));
        if (!declared.containsAll(requested) || !strings(map(task, "contract").get("permissions")).containsAll(requested)) throw new ApiException(403, "试运行申请超出候选或根任务已有授权");
        Map<String, Object> rootPermissions = obj("capabilities", map(task, "contract").get("permissions"),
            "readScopeLayers", List.of(List.of("**")), "writeScopeLayers", List.of(AgentPermissions.scope(map(task, "contract").get("scope"))));
        Map<String, Object> permissions = AgentPermissions.narrow(rootPermissions, map(candidate, "definition"), obj("capabilities", requested, "scope", scope));
        if (requested.contains("verify")) {
            if (!requested.contains("write") || !AgentPermissions.has(permissions, "verify")
                    || !AgentPermissions.unrestricted(permissions, "read") || !AgentPermissions.unrestricted(permissions, "write")
                    || strings(map(task, "contract").get("commands")).isEmpty()) {
                throw new ApiException(403, "命令试运行需要原根 write、完整文件范围及已确认的验证命令");
            }
        }
        Map<String, Object> route = route(task, candidate), inputs = inputs(task), authorization = authorization(task, route);
        String version = runtime.fingerprint(str(task, "workspace"));
        if (!version.equals(str(task, "version"))) throw new ApiException(409, "样例现场已变化，请先核对实际版本");
        if (!BudgetPolicy.acquire(new LinkedHashMap<>(map(task, "budget")), false)) throw new ApiException(409, "原根开发预算不足，不能使用验证预留试运行");
        Map<String, Object> result = obj("candidateId", candidate.get("id"), "candidateDigest", candidate.get("digest"), "definitionId", candidate.get("definitionId"),
            "expectedBaseVersion", candidate.get("expectedBaseVersion"), "taskId", taskId, "inputs", inputs, "inputDigest", digest(inputs), "inputVersion", version,
            "authorizationDigest", digest(authorization), "route", route, "permissions", permissions, "maxCalls", maxCalls, "requestedScope", scope,
            "declaredCapabilities", candidate.get("declaredCapabilities"), "unsupportedCapabilities", candidate.get("unsupportedCapabilities"),
            "coverageNote", coverageNote(candidate));
        if (protocol(candidate) == 2) result.put("protocolVersion", 2);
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
        Map<String, Object> trial = new LinkedHashMap<>(preview);
        trial.remove("route"); trial.remove("budget"); trial.remove("coverageNote");
        trial.putAll(obj("id", id(), "requestId", requestId(body), "protocolVersion", protocol(candidate(str(preview, "candidateId"))), "projectId", task.get("projectId"),
            "state", "QUEUED", "createdAt", now(), "requestFingerprint", digest(body), "routeSnapshot", preview.get("route"),
            "inputs", inputs(task), "authorization", authorization(task, map(preview, "route")), "budgetBefore", task.get("budget"), "coveredCapabilities", List.of()));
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
        Map<String, Object> route = route(task, candidate);
        Map<String, Object> preview = obj("candidateId", trial.get("candidateId"), "candidateDigest", trial.get("candidateDigest"), "definitionId", trial.get("definitionId"),
            "expectedBaseVersion", trial.get("expectedBaseVersion"), "taskId", trial.get("taskId"), "inputs", trial.get("inputs"), "inputDigest", trial.get("inputDigest"), "inputVersion", trial.get("inputVersion"),
            "authorizationDigest", trial.get("authorizationDigest"), "route", trial.get("routeSnapshot"), "permissions", trial.get("permissions"), "maxCalls", trial.get("maxCalls"),
            "requestedScope", trial.get("requestedScope"), "declaredCapabilities", trial.get("declaredCapabilities"), "unsupportedCapabilities", trial.get("unsupportedCapabilities"), "coverageNote", coverageNote(candidate));
        if (protocol(candidate) == 2) preview.put("protocolVersion", 2);
        if (!str(candidate, "digest").equals(str(trial, "candidateDigest")) || !str(candidate, "definitionId").equals(str(trial, "definitionId"))
                || protocol(candidate) != protocol(trial)
                || num(candidate, "expectedBaseVersion", -1) != num(trial, "expectedBaseVersion", -2) || !str(trial, "previewDigest").equals(digest(preview))
                || !str(trial, "inputDigest").equals(digest(trial.get("inputs"))) || !str(trial, "inputDigest").equals(digest(inputs(task)))
                || !str(trial, "authorizationDigest").equals(digest(trial.get("authorization"))) || !digest(route).equals(digest(trial.get("routeSnapshot")))
                || !str(trial, "authorizationDigest").equals(digest(authorization(task, route(task, candidate))))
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
                || !strings(trial.get("coveredCapabilities")).containsAll(strings(candidate.get("declaredCapabilities")))) throw new ApiException(409, "候选包含未覆盖的能力，命令、委派和 MCP 尚不能发布");
        Map<String, Object> execution = store.get("taskExecution", str(trial, "taskExecutionId")), action = store.get("dispatchAction", str(trial, "dispatchActionId"));
        Map<String, Object> task = store.get("task", str(trial, "taskId")), latestExecution = store.get("taskExecution", str(task, "taskExecutionId")), latestAction = store.get("dispatchAction", str(task, "dispatchActionId"));
        if (!SAMPLE_STATES.contains(str(task, "state")) || store.hasUnknownEffects(str(task, "id")) || store.hasUnknownTaskExecution(str(task, "id"))
                || !"SUCCEEDED".equals(str(latestExecution, "state")) || !"SETTLED".equals(str(latestAction, "state"))
                || !str(task, "id").equals(str(latestExecution, "taskId")) || !str(latestExecution, "id").equals(str(latestAction, "taskExecutionId"))
                || !str(latestAction, "id").equals(str(latestExecution, "dispatchActionId"))) throw new ApiException(409, "样例后续执行尚未完整成功收尾，原试运行不能发布");
        if (!"SUCCEEDED".equals(str(execution, "state")) || !"SETTLED".equals(str(action, "state"))
                || !str(trial, "id").equals(str(execution, "agentDefinitionTrialId")) || !str(trial, "id").equals(str(action, "agentDefinitionTrialId"))
                || !str(execution, "id").equals(str(action, "taskExecutionId")) || !str(trial, "sourceDigest").equals(source(trial))) throw new ApiException(409, "原根执行、证据或试运行来源未完整收尾");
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
        for (String key : List.of("taskExecutionId", "dispatchActionId", "workspaceWriteLeaseId", "agentDefinitionTrialId", "candidateId", "candidateDigest")) {
            String expected = "agentDefinitionTrialId".equals(key) ? str(trial, "id") : str(trial, key);
            if (expected.isBlank() || !expected.equals(str(agent, key)) || !expected.equals(str(operation, key)) || !expected.equals(str(lease, key))
                    || !expected.equals(str(evidence, key)) || !expected.equals(str(snapshot, key)) || !expected.equals(str(snapshotLease, key))
                    || requests.stream().anyMatch(request -> !expected.equals(str(request, key)))) throw new ApiException(409, "试运行原根与候选来源不完整");
        }
        if (!coverage(trial, str(agent, "workspace")).equals(strings(trial.get("coveredCapabilities")))) throw new ApiException(409, "原能力工具回执已经变化");
        if (!str(trial, "resultVersion").equals(str(evidence, "version")) || !str(trial, "resultVersion").equals(str(agent, "resultVersion"))
                || !str(trial, "resultVersion").equals(runtime.fingerprint(str(agent, "workspace")))
                || !AgentPermissions.has(map(trial, "permissions"), "write") && !str(trial, "inputVersion").equals(str(trial, "resultVersion"))
                || !runtime.delegationChanges(str(trial, "baseWorkspace"), str(agent, "workspace"), map(trial, "permissions")).equals(strings(evidence.get("changedPaths")))) throw new ApiException(409, "原试运行成果现场或文件范围回执已变化");
        if (!str(evidence, "toolJournalDigest").equals(journalDigest(str(agent, "workspace")))) throw new ApiException(409, "原工具账本摘要已变化");
        return digest(obj("trialId", trial.get("id"), "candidateDigest", trial.get("candidateDigest"), "inputDigest", trial.get("inputDigest"), "inputVersion", trial.get("inputVersion"),
            "authorizationDigest", trial.get("authorizationDigest"), "previewDigest", trial.get("previewDigest"), "permissions", trial.get("permissions"), "maxCalls", trial.get("maxCalls"),
            "requestedScope", trial.get("requestedScope"), "routeSnapshot", trial.get("routeSnapshot"), "budgetBefore", trial.get("budgetBefore"), "budgetAfter", trial.get("budgetAfter"),
            "agent", agent, "evidence", evidence, "requests", requests,
            "snapshotOperation", snapshot, "snapshotLease", snapshotLease, "modelOperation", operation, "modelLease", lease,
            "coveredCapabilities", trial.get("coveredCapabilities")));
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
                case "run_command" -> protocol(trial) == 2 && commandArgumentsMatch && verifiedCommand(trial, receipt) ? "verify" : "";
                default -> "";
            };
            if (!capability.isBlank() && AgentPermissions.has(map(trial, "permissions"), capability)) covered.add(capability);
        }
        return covered.stream().sorted().toList();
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
        if (version != 1 && version != 2) throw new ApiException(409, "职责试运行协议版本无效");
        return (int) version;
    }

    private static Set<String> supported(Map<String, Object> candidate) {
        return protocol(candidate) == 1 ? LEGACY_SUPPORTED : SUPPORTED;
    }

    private static String coverageNote(Map<String, Object> candidate) {
        return protocol(candidate) == 1 ? LEGACY_COVERAGE_NOTE : COVERAGE_NOTE;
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

    private static Map<String, Object> authorization(Map<String, Object> task, Map<String, Object> route) {
        return obj("contract", task.get("contract"), "execution", task.get("execution"), "locks", task.get("locks"), "route", route,
            "collaboration", task.get("collaboration"), "workflow", task.get("workflow"), "mcpAuthorization", task.get("mcpAuthorization"), "policyVersion", task.get("policyVersion"),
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
        if (protocol(candidate) == 2) content.put("protocolVersion", 2);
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
