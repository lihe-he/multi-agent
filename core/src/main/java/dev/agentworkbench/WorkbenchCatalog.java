package dev.agentworkbench;

import dev.agentworkbench.runtime.WorkspaceRuntime;
import dev.agentworkbench.mcp.McpTaskPolicy;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import static dev.agentworkbench.Json.*;

/**
 * 项目、授权路由、记忆及完成约定的本地管理。
 */
@Service
public class WorkbenchCatalog {
    private static final List<String> CONTRACT_PERMISSIONS = List.of("read", "search", "write", "verify");
    private final ExecutionStore store;
    private final WorkspaceRuntime runtime;
    private final PlanValidator validator;
    private final ExecutionNodes nodes;
    private final WorkflowCatalog workflows;
    private final Map<String, String> credentials = new ConcurrentHashMap<>();
    /**
     * 凭据版本和路由数量不改变脱敏集合时，已有摘要准备回执继续有效。
     */
    private long credentialSetGeneration;

    public WorkbenchCatalog(ExecutionStore store, WorkspaceRuntime runtime, PlanValidator validator) {
        this.store = store; this.runtime = runtime; this.validator = validator; this.nodes = new ExecutionNodes(store, runtime); this.workflows = new WorkflowCatalog(store);
    }

    ExecutionNodes nodes() { return nodes; }
    WorkflowCatalog workflows() { return workflows; }

    /**
     * 项目规则来源于当前确认的仓库绑定，切换草稿源目录时重新固定规则。
     */
    List<Map<String, Object>> projectRules(String sourcePath) {
        try {
            Path root = Path.of(sourcePath), rules = root.resolve("AGENTS.md");
            if (!Files.isRegularFile(rules)) return List.of();
            if (Files.isSymbolicLink(rules) || !rules.toRealPath().startsWith(root.toRealPath()) || Files.size(rules) > 128000) throw new ApiException(409, "项目规则越界或超过读取上限，请核对规则文件");
            return List.of(obj("id", "project-rules", "kind", "RULE", "content", Files.readString(rules), "source", "AGENTS.md", "sourcePath", sourcePath, "version", runtime.fingerprint(sourcePath)));
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw new ApiException(409, "项目规则无法读取，请检查权限"); }
    }

    /**
     * 新任务的规则跟随所选提交和源快照，保留实际 ref 与内容来源。
     */
    List<Map<String, Object>> projectRules(String sourcePath, Map<String, Object> selection) {
        if (selection.isEmpty()) return projectRules(sourcePath);
        String content = runtime.workspaceRules(sourcePath, selection);
        if (content.isEmpty()) return List.of();
        if (content.length() > 128000) throw new ApiException(409, "所选项目规则超过读取上限");
        return List.of(obj("id", "project-rules", "kind", "RULE", "content", content, "source", "AGENTS.md", "sourcePath", sourcePath,
            "sourceRef", selection.get("ref"), "baseline", selection.get("baseline"), "version", str(selection, "baseline") + ":" + str(map(selection, "source"), "version")));
    }

    Map<String, Object> workspaceSelection(String sourcePath, Map<String, Object> body, boolean includeChanges, int version) {
        if (!(body.get("workspaceSelection") instanceof Map<?, ?> input) || input.keySet().stream().anyMatch(key -> !(key instanceof String))) throw new ApiException(400, "workspaceSelection 必须为启动选择对象");
        if (body.containsKey("includeChanges") && !(body.get("includeChanges") instanceof Boolean)) throw new ApiException(400, "includeChanges 必须为布尔值");
        return runtime.selectWorkspace(sourcePath, map(body, "workspaceSelection"), includeChanges, version);
    }

    @PostConstruct
    void defaults() {
        nodes.localNode();
        defaultAgentDefinitions();
        workflows.defaults();
        if (!store.list("profile").isEmpty()) { return; }
        for (Map<String, Object> profile : List.of(
            obj("id", "builtin-lead", "name", "研发负责人", "role", "lead", "instructions", "基于证据规划工作，保留未知、失败与交接信息。不得自行降低验收条件。", "capabilities", List.of("read", "search")),
            obj("id", "builtin-architect", "name", "架构分析", "role", "architect", "instructions", "审视模块边界、兼容性与取舍。区分观察、假设、偏好并说明反证条件。", "capabilities", List.of("read", "search")),
            obj("id", "builtin-developer", "name", "实现工程师", "role", "developer", "instructions", "在授权范围内完成需求，尊重项目规则，保持测试与验收完整性。", "capabilities", List.of("read", "search", "write")),
            obj("id", "builtin-tester", "name", "质量工程师", "role", "tester", "instructions", "关注边界、失败路径和回归。检查结果必须绑定版本，不能用偶然成功覆盖失败。", "capabilities", List.of("read", "search")),
            obj("id", "builtin-reviewer", "name", "独立审查者", "role", "reviewer", "instructions", "独立核对需求、差异和验证证据。不能只依赖实现者自报。报告阻断问题及证据。", "capabilities", List.of("read", "search")))) {
            profile.put("version", 1); profile.put("builtin", true); profile.put("createdAt", now());
            store.put("profile", profile);
        }
    }

    private void defaultAgentDefinitions() {
        if (!store.list("agentDefinition").isEmpty()) return;
        for (Map<String, Object> definition : List.of(
                obj("id", "agent-research", "name", "调查副 Agent", "role", "researcher", "instructions", "调查委派范围中的资料，保留原始路径、版本和未知。需要进一步调查时可在根限制内委派。", "capabilities", List.of("read", "search", "delegate")),
                obj("id", "agent-developer", "name", "实现副 Agent", "role", "developer", "instructions", "在独立现场完成有边界的实现，保留已有注释、失败和验证记录。结果由父 Agent 核对采纳，不能代替独立审查。", "capabilities", List.of("read", "search", "write", "verify", "delegate", "mcp")),
                obj("id", "agent-reviewer", "name", "核对副 Agent", "role", "reviewer", "instructions", "只读检查委派成果与原始资料，报告证据、缺口和反证条件；不能把自报完成视为验证。", "capabilities", List.of("read", "search")))) {
            definition.putAll(obj("version", 1, "builtin", true, "projectId", "", "routeId", "", "scope", List.of("**"), "maxCalls", 8, "enabled", true, "createdAt", now(), "updatedAt", now()));
            store.put("agentDefinition", definition);
        }
    }

    public Map<String, Object> saveAgentDefinition(Map<String, Object> input) {
        Map<String, Object> definition = prepareAgentDefinition(input);
        return store.saveAgentDefinition(definition, store.find("agentDefinition", str(definition, "id")));
    }

    Map<String, Object> prepareAgentDefinition(Map<String, Object> input) {
        if (input == null) throw new ApiException(400, "职责定义请求不能为空");
        for (String field : List.of("maxCalls", "expectedVersion")) if (input.containsKey(field) && (!(input.get(field) instanceof Number number) || number.doubleValue() != number.intValue() || number.intValue() < 1)) throw new ApiException(400, field + " 必须为正整数");
        if (input.containsKey("enabled") && !(input.get("enabled") instanceof Boolean)) throw new ApiException(400, "enabled 必须为布尔值");
        String definitionId = str(input, "id").isBlank() ? id() : str(input, "id");
        Map<String, Object> previous = store.find("agentDefinition", definitionId);
        if (previous != null && num(input, "expectedVersion", -1) != num(previous, "version", 1)) throw new ApiException(409, "Agent 定义已变化，请刷新后编辑");
        if (previous != null && num(previous, "version", -1) == Integer.MAX_VALUE) throw new ApiException(409, "Agent 定义版本已达上限，不能继续保存");
        String projectId = str(input, "projectId"), routeId = str(input, "routeId");
        if (!projectId.isBlank()) store.get("project", projectId);
        if (!routeId.isBlank() && !"API".equals(str(store.get("route", routeId), "engine"))) throw new ApiException(400, "动态 Agent 定义只支持 API 路由");
        int maxCalls = num(input, "maxCalls", 8);
        if (maxCalls < 1 || maxCalls > 1000) throw new ApiException(400, "单次副 Agent 调用上限为 1 至 1000");
        Map<String, Object> definition = obj("id", definitionId, "version", previous == null ? 1 : num(previous, "version", 1) + 1,
            "projectId", projectId, "routeId", routeId, "name", required(input, "name", 160), "role", required(input, "role", 64),
            "instructions", required(input, "instructions", 24000), "capabilities", AgentPermissions.capabilities(input.get("capabilities")),
            "scope", AgentPermissions.scope(input.get("scope")), "maxCalls", maxCalls, "enabled", bool(input, "enabled", true), "updatedAt", now(), "source", "EDIT");
        if (previous == null) definition.put("createdAt", now());
        else {
            for (String key : List.of("createdAt", "builtin")) {
                if (previous.containsKey(key)) definition.put(key, previous.get(key));
            }
            if (Boolean.TRUE.equals(previous.get("enabled")) && Boolean.FALSE.equals(definition.get("enabled"))) {
                // 等价权限保留原表示，格式规范化不能阻止损坏历史下的撤权。
                if (AgentPermissions.capabilities(previous.get("capabilities")).equals(definition.get("capabilities"))) {
                    definition.put("capabilities", previous.get("capabilities"));
                }
                if (Set.copyOf(AgentPermissions.scope(previous.get("scope"))).equals(Set.copyOf(strings(definition.get("scope"))))) {
                    definition.put("scope", previous.get("scope"));
                }
            }
        }
        return definition;
    }

    /**
     * 旧发布入口只保留内容和绑定不变的即时停用，其他修订必须经过候选与试运行。
     */
    Map<String, Object> disableAgentDefinition(Map<String, Object> input) {
        synchronized (store) {
            Map<String, Object> definition = prepareAgentDefinition(input), current = store.find("agentDefinition", str(definition, "id"));
            if (current == null || !ExecutionStore.pureAgentDefinitionDisable(current, definition)) {
                throw new ApiException(409, "职责修订需要先创建候选、试运行并明确发布，请使用职责候选入口");
            }
            Map<String, Object> disabled = new LinkedHashMap<>(current);
            for (String field : List.of("version", "updatedAt", "enabled")) disabled.put(field, definition.get(field));
            return store.saveAgentDefinition(disabled, current);
        }
    }

    /**
     * 回退生成新版本，只恢复职责内容，保留当前宿主绑定和启停状态。
     */
    public Map<String, Object> rollbackAgentDefinition(String definitionId, Map<String, Object> input) {
        if (input == null || !input.keySet().equals(Set.of("expectedVersion", "version"))) throw new ApiException(400, "回退仅接受当前版本与历史版本");
        for (String key : List.of("expectedVersion", "version")) {
            Object value = input.get(key);
            if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < 1 || ((Number) value).longValue() > Integer.MAX_VALUE) {
                throw new ApiException(400, key + " 必须为正整数");
            }
        }
        synchronized (store) {
            Map<String, Object> current = map(store.agentDefinitionVersionPage(definitionId, 0, 1), "definition");
            int currentVersion = num(current, "version", -1), historicalVersion = num(input, "version", -1);
            if (num(input, "expectedVersion", -2) != currentVersion) throw new ApiException(409, "Agent 定义已变化，请刷新后回退");
            if (currentVersion == Integer.MAX_VALUE) throw new ApiException(409, "Agent 定义版本已达上限，不能继续保存");
            if (historicalVersion >= currentVersion) throw new ApiException(400, "回退必须选择早于当前的真实历史版本");
            Map<String, Object> historical = store.agentDefinitionVersion(definitionId, historicalVersion);
            Map<String, Object> definition = new LinkedHashMap<>(current);
            for (String key : List.of("name", "role", "instructions", "capabilities", "scope", "maxCalls")) definition.put(key, historical.get(key));
            definition.putAll(obj("version", currentVersion + 1, "updatedAt", now(), "source", "ROLLBACK", "sourceVersion", historicalVersion));
            return store.saveAgentDefinition(definition, current);
        }
    }

    /**
     * 导出指定职责定义为无凭据、无宿主绑定的可移植 Markdown 模板。
     */
    public Map<String, Object> exportAgentDefinitionMarkdown(String definitionId) {
        Map<String, Object> definition = store.get("agentDefinition", definitionId);
        return AgentDefinitionMarkdown.exportMarkdown(definition, this);
    }

    /**
     * 预览校验可移植 Markdown 职责模板，不写入数据库或增加权限。
     */
    public Map<String, Object> previewAgentDefinitionMarkdown(Map<String, Object> body) {
        validateAgentDefinitionMarkdownRequest(body, Set.of("markdown", "projectId", "id"));
        String projectId = str(body, "projectId").trim();
        if (!projectId.isBlank()) {
            store.get("project", projectId);
        }
        Map<String, Object> parsed = parseAgentDefinitionMarkdownRequest(body);
        String targetId = str(parsed, "id");
        Map<String, Object> existing = targetId.isBlank() ? null : store.find("agentDefinition", targetId);
        return obj(
            "valid", true,
            "parsed", parsed,
            "projectId", projectId,
            "existing", existing == null ? null : obj("id", existing.get("id"), "version", existing.get("version"), "name", existing.get("name")),
            "permissionBoundaryNote", "导入仅保存角色职责与能力上限声明；进行中任务保留原快照版本，实际权限仍受根任务完成约定交集约束。"
        );
    }

    /**
     * 导入可移植 Markdown 职责模板；更新已有定义时必须核对 expectedVersion。
     */
    public Map<String, Object> importAgentDefinitionMarkdown(Map<String, Object> body) {
        validateAgentDefinitionMarkdownRequest(body, Set.of("markdown", "projectId", "routeId", "expectedVersion", "id"));
        Map<String, Object> parsed = parseAgentDefinitionMarkdownRequest(body);
        parsed.put("projectId", str(body, "projectId").trim());
        parsed.put("routeId", str(body, "routeId").trim());
        if (body.containsKey("expectedVersion")) {
            Object version = body.get("expectedVersion");
            if (!(version instanceof Integer || version instanceof Long) || ((Number) version).longValue() < 1
                    || ((Number) version).longValue() > Integer.MAX_VALUE) {
                throw new ApiException(400, "expectedVersion 必须为正整数");
            }
            if (str(parsed, "id").isBlank() || store.find("agentDefinition", str(parsed, "id")) == null) {
                throw new ApiException(409, "待更新的 Agent 定义不存在，请重新预览");
            }
            parsed.put("expectedVersion", body.get("expectedVersion"));
        }
        return saveAgentDefinition(parsed);
    }

    private static void validateAgentDefinitionMarkdownRequest(Map<String, Object> body, Set<String> allowedFields) {
        if (body == null || !allowedFields.containsAll(body.keySet()) || !(body.get("markdown") instanceof String)) {
            throw new ApiException(400, "职责模板请求需要 markdown 文字，且不能包含未支持的字段");
        }
        for (String field : List.of("projectId", "routeId", "id")) {
            if (body.containsKey(field) && !(body.get(field) instanceof String)) {
                throw new ApiException(400, field + " 必须为文字");
            }
        }
    }

    private static Map<String, Object> parseAgentDefinitionMarkdownRequest(Map<String, Object> body) {
        Map<String, Object> parsed = new LinkedHashMap<>(AgentDefinitionMarkdown.parse(str(body, "markdown")));
        if (body.containsKey("id")) {
            String definitionId = AgentDefinitionMarkdown.requireDefinitionId(str(body, "id"));
            if (parsed.containsKey("id") && !definitionId.equals(str(parsed, "id"))) {
                throw new ApiException(400, "请求编号与 Markdown 职责模板编号不一致");
            }
            parsed.put("id", definitionId);
        }
        return parsed;
    }

    public Map<String, Object> importProject(Map<String, Object> body) {
        String path = required(body, "path", 4096);
        Map<String, Object> inspected = runtime.inspect(path);
        String actualPath = str(inspected, "path").isBlank() ? Path.of(path).toAbsolutePath().normalize().toString() : str(inspected, "path");
        for (Map<String, Object> existing : store.list("project")) {
            if (sameProjectPath(str(existing, "path"), actualPath, System.getProperty("os.name", "").startsWith("Windows"))) { return nodes.bindImportedProject(existing); }
        }
        Map<String, Object> project = new java.util.LinkedHashMap<>(inspected);
        project.put("id", id()); project.put("path", actualPath);
        project.put("name", str(body, "name").isBlank() ? Path.of(actualPath).getFileName().toString() : required(body, "name", 160));
        project.put("indexedAt", now()); project.put("createdAt", now());
        return nodes.bindImportedProject(project);
    }

    public Map<String, Object> scanProject(String id) {
        Map<String, Object> project = store.get("project", id);
        String oldHead = str(project, "head");
        project.putAll(runtime.inspect(str(project, "path"))); project.put("indexedAt", now());
        store.put("project", project);
        if (!oldHead.equals(str(project, "head")) || bool(project, "dirty", false)) {
            for (Map<String, Object> memory : store.list("memory")) {
                if (id.equals(str(memory, "projectId")) && "ACTIVE".equals(str(memory, "status"))) {
                    memory.put("status", "NEEDS_REVIEW"); memory.put("updatedAt", now()); store.put("memory", memory);
                }
            }
        }
        return project;
    }

    public Map<String, Object> search(String projectId, String query) {
        Map<String, Object> project = store.get("project", projectId);
        if (query.isBlank() || query.length() > 256) { throw new ApiException(400, "请输入 1 至 256 字符的关键词"); }
        return obj("results", runtime.search(str(project, "path"), query, 100), "coverage", "当前可读取文本文件的关键词检索；未配置语义检索，忽略目录与二进制不在覆盖范围", "version", runtime.fingerprint(str(project, "path")), "indexedAt", project.get("indexedAt"));
    }

    public synchronized Map<String, Object> saveRoute(Map<String, Object> body) {
        String routeId = str(body, "id").isBlank() ? id() : str(body, "id");
        Map<String, Object> prior = store.find("route", routeId);
        String engine = required(body, "engine", 32).toUpperCase();
        if (!Set.of("CODEX", "CLAUDE", "API").contains(engine)) { throw new ApiException(400, "未知运行器类型"); }
        Object rawRequireOsSandbox = body.containsKey("requireOsSandbox") ? body.get("requireOsSandbox") : prior == null ? Boolean.FALSE : prior.getOrDefault("requireOsSandbox", Boolean.FALSE);
        if (!(rawRequireOsSandbox instanceof Boolean requireOsSandbox)) { throw new ApiException(400, "requireOsSandbox 必须是布尔值"); }
        if (requireOsSandbox && "API".equals(engine)) { throw new ApiException(400, "操作系统沙箱选项仅适用于原生 CLI 运行器"); }
        Object rawSandboxNetwork = body.containsKey("osSandboxNetwork") ? body.get("osSandboxNetwork")
            : prior == null ? "DENY" : prior.getOrDefault("osSandboxNetwork", "DENY");
        if (!(rawSandboxNetwork instanceof String)) { throw new ApiException(400, "osSandboxNetwork 仅支持 ALLOW 或 DENY"); }
        String sandboxNetwork = ((String) rawSandboxNetwork).toUpperCase();
        if (!Set.of("ALLOW", "DENY").contains(sandboxNetwork)) { throw new ApiException(400, "osSandboxNetwork 仅支持 ALLOW 或 DENY"); }
        String baseUrl = str(body, "baseUrl").trim();
        if ("API".equals(engine)) {
            try {
                URI uri = URI.create(baseUrl);
                if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) { throw new IllegalArgumentException(); }
                if (!"https".equals(uri.getScheme()) && !("http".equals(uri.getScheme()) && Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(uri.getHost()))) { throw new IllegalArgumentException(); }
            } catch (IllegalArgumentException exception) { throw new ApiException(400, "API 地址应使用 HTTPS；本地测试端点可使用 HTTP，不能含凭据或查询参数"); }
        }
        Map<String, Object> route = obj("id", routeId, "name", required(body, "name", 160), "engine", engine,
            "model", str(body, "model").trim(), "provider", str(body, "provider").trim(), "baseUrl", baseUrl,
            "executable", str(body, "executable").trim(), "enabled", bool(body, "enabled", true),
            "requireOsSandbox", requireOsSandbox, "osSandboxNetwork", sandboxNetwork,
            "version", prior == null ? 1 : num(prior, "version", 0) + 1, "updatedAt", now(),
            "budgetType", "API".equals(engine) ? "REQUEST_COUNT" : "SOFT_SESSION_COUNT",
            "capabilityNote", "API".equals(engine) ? "平台工具边界；费用与实际模型行为须通过端点验证" : "可信项目中的原生 CLI；请求数、费用与进程外副作用不可完全观测");
        Set<String> previousCredentials = Set.copyOf(credentials.values());
        if (body.containsKey("apiKey")) {
            String key = str(body, "apiKey");
            if (key.isBlank()) { credentials.keySet().removeIf(identity -> identity.startsWith(routeId + ":")); }
            else { credentials.put(routeId + ":" + route.get("version"), key); }
        } else if (prior != null && sameCredentialIdentity(prior, route)) {
            String oldCredential = credential(routeId, num(prior, "version", 1));
            if (!oldCredential.isBlank()) { credentials.put(routeId + ":" + route.get("version"), oldCredential); }
        } else if (prior != null && !sameCredentialIdentity(prior, route)) {
            route.put("credentialNotice", "运行器、供应商或 API 地址已变化；旧密钥不会自动发送到新端点，请重新提供凭据");
        }
        if (!previousCredentials.equals(Set.copyOf(credentials.values()))) credentialSetGeneration++;
        store.put("route", route);
        return publicRoute(route);
    }

    public List<Map<String, Object>> routes() { return store.list("route").stream().map(this::publicRoute).toList(); }

    public Map<String, Object> publicRoute(Map<String, Object> route) {
        Map<String, Object> safe = new java.util.LinkedHashMap<>(route);
        safe.put("hasApiKey", !credential(str(route, "id"), num(route, "version", 1)).isBlank()); safe.put("credentialStorage", "SESSION_ONLY"); return safe;
    }

    public String credential(String routeId) {
        Map<String, Object> route = store.find("route", routeId);
        return route == null ? "" : credential(routeId, num(route, "version", 1));
    }

    public String credential(String routeId, int version) { return credentials.getOrDefault(routeId + ":" + version, ""); }

    /**
     * 仅实际脱敏凭据集合变化时递增；摘要准备和落盘在目录监视器内核对。
     */
    synchronized long credentialSetGeneration() { return credentialSetGeneration; }

    public String redact(String text) {
        String result = text;
        for (String key : credentials.values()) { if (!key.isBlank()) { result = result.replace(key, "[REDACTED]"); } }
        return result;
    }

    static boolean sameProjectPath(String left, String right, boolean caseInsensitive) { return caseInsensitive ? left.equalsIgnoreCase(right) : left.equals(right); }

    private boolean sameCredentialIdentity(Map<String, Object> before, Map<String, Object> after) {
        return List.of("engine", "provider", "baseUrl").stream().allMatch(field -> str(before, field).equals(str(after, field)));
    }

    public Map<String, Object> probe(String routeId) {
        Map<String, Object> route = store.get("route", routeId);
        Map<String, Object> result = runtime.probe(route);
        synchronized (this) {
            Map<String, Object> current = store.get("route", routeId);
            if (num(current, "version", 1) != num(route, "version", 1)) {
                throw new ApiException(409, "探测期间运行路由已变化，请核对新版本后重新探测");
            }
            current.put("probe", result);
            current.put("probedAt", now());
            store.put("route", current);
        }
        return result;
    }

    public Map<String, Object> saveMemory(Map<String, Object> body) {
        String projectId = required(body, "projectId", 100);
        store.get("project", projectId);
        String kind = str(body, "kind");
        if (!Set.of("FACT", "DECISION", "EXPERIENCE", "RULE", "HYPOTHESIS").contains(kind)) { throw new ApiException(400, "未知知识类型"); }
        Map<String, Object> memory = obj("id", id(), "projectId", projectId, "kind", kind, "content", required(body, "content", 24000),
            "source", str(body, "source"), "version", 1, "status", "ACTIVE", "confirmedBy", "USER", "createdAt", now(), "updatedAt", now());
        return store.put("memory", memory);
    }

    public Map<String, Object> editMemory(String memoryId, Map<String, Object> body) {
        Map<String, Object> memory = store.get("memory", memoryId);
        store.put("memoryRevision", obj("id", id(), "memoryId", memoryId, "record", new java.util.LinkedHashMap<>(memory), "createdAt", now()));
        if (body.containsKey("content")) { memory.put("content", required(body, "content", 24000)); }
        if (body.containsKey("status")) {
            String status = str(body, "status");
            if (!Set.of("ACTIVE", "DISABLED", "NEEDS_REVIEW").contains(status)) { throw new ApiException(400, "未知知识状态"); }
            memory.put("status", status);
        }
        memory.put("version", num(memory, "version", 1) + 1); memory.put("updatedAt", now());
        return store.put("memory", memory);
    }

    public Map<String, Object> saveProfile(Map<String, Object> body) {
        String profileId = str(body, "id").isBlank() ? id() : str(body, "id");
        Map<String, Object> old = store.find("profile", profileId);
        List<String> capabilities = strings(body.get("capabilities"));
        if (!Set.of("read", "search", "write", "verify").containsAll(capabilities)) { throw new ApiException(400, "职责模板不能申请未支持的能力或扩大授权"); }
        if (old != null) { store.put("profileRevision", obj("id", id(), "profileId", profileId, "record", old, "createdAt", now())); }
        Map<String, Object> profile = obj("id", profileId, "name", required(body, "name", 160), "role", required(body, "role", 64),
            "instructions", required(body, "instructions", 24000), "capabilities", capabilities,
            "version", old == null ? 1 : num(old, "version", 1) + 1, "updatedAt", now());
        return store.put("profile", profile);
    }

    public synchronized Map<String, Object> createTask(Map<String, Object> body) {
        return createTask(body, "", false);
    }

    synchronized Map<String, Object> createScheduledTask(Map<String, Object> body, String occurrenceId, String occurrenceLabel) {
        Map<String, Object> scheduled = new java.util.LinkedHashMap<>(body);
        String title = required(scheduled, "title", 180);
        scheduled.put("title", title + " · " + occurrenceLabel);
        return createTask(scheduled, occurrenceId, true);
    }

    private synchronized Map<String, Object> createTask(Map<String, Object> body, String occurrenceId, boolean scheduled) {
        if (body.containsKey("collaboration") && !(body.get("collaboration") instanceof Map<?, ?>)) throw new ApiException(400, "collaboration 必须为对象");
        if (body.containsKey("workflow") && !(body.get("workflow") instanceof Map<?, ?>)) throw new ApiException(400, "workflow 必须为流程选择对象");
        Map<String, Object> project = store.get("project", required(body, "projectId", 100));
        Map<String, Object> execution = nodes.snapshot(str(project, "id"), body, 1);
        Map<String, Object> selection = body.containsKey("workspaceSelection") ? workspaceSelection(str(execution, "sourcePath"), body, bool(body, "includeChanges", false), 1) : Map.of();
        String goal = required(body, "goal", 40000), title = required(body, "title", 200);
        if (!scheduled) checkDuplicateGoal(str(project, "id"), goal);
        Map<String, Object> route = store.get("route", required(body, "routeId", 100));
        boolean hasSelection = body.containsKey("retrievalSelection");
        if (hasSelection) {
            if (!(body.get("retrievalSelection") instanceof List<?> refs) || refs.isEmpty() || refs.size() > 8) {
                throw new ApiException(400, "检索资料须包含 1 至 8 个候选引用");
            }
            if (scheduled || !"API".equals(str(route, "engine")) || !bool(route, "enabled", false)
                    || !Set.of("LEAD", "PIPELINE").contains(str(body, "mode")) || body.containsKey("workflow")
                    || bool(map(body, "collaboration"), "enabled", false)) {
                throw new ApiException(400, "选中的检索资料需要启用的 API 路由及明确的主副或流水线模式，供根任务的首次调查或方案阶段使用");
            }
        }
        Map<String, Object> locks = new java.util.LinkedHashMap<>(map(body, "locks"));
        if (!BudgetPolicy.matchesLocks(route, locks)) { throw new ApiException(409, "所选运行器不满足硬锁定，不能自动解除"); }
        Map<String, Object> requested = map(body, "contract");
        List<String> acceptance = strings(requested.get("acceptance")).stream().filter(item -> !item.isBlank()).toList();
        List<String> commands = strings(requested.get("commands")).stream().filter(item -> !item.isBlank()).toList();
        List<String> scope = contractScope(requested);
        List<String> reviewFiles = reviewFiles(requested, route);
        if (acceptance.isEmpty() || commands.isEmpty()) { throw new ApiException(400, "请至少填写一项验收条件和一条必要验证命令"); }
        if (acceptance.size() > 30 || commands.size() > 12) { throw new ApiException(400, "完成约定过大，请拆分任务"); }
        Map<String, Object> contract = obj("id", id(), "version", 1, "scope", scope, "acceptance", acceptance, "commands", commands,
            "permissions", CONTRACT_PERMISSIONS, "createdAt", now(), "confirmed", false);
        if (!reviewFiles.isEmpty()) contract.put("reviewFiles", reviewFiles);
        var editSteps = editSteps(requested, route, scope);
        if (!editSteps.isEmpty()) {
            if (body.containsKey("workflow")) throw new ApiException(400, "版本化流程的实施节点不能使用固定文件步骤");
            contract.put("editSteps", editSteps);
        }
        int max = num(map(body, "budget"), "maxCalls", 128), reserve = num(map(body, "budget"), "reserveCalls", 6);
        if (max < 2 || max > 1000 || reserve < 1 || reserve >= max) { throw new ApiException(400, "调用上限应为 2 至 1000，验证预留必须大于 0 且小于总额度"); }
        String mode = str(body, "mode").toUpperCase(), reason = "由用户指定协作模式";
        if (mode.isBlank() || "AUTO".equals(mode)) {
            if (goal.matches("(?s).*(架构|方案|比较|取舍|architecture|compare).*")) { mode = "ROUNDTABLE"; reason = "任务含方案取舍：先独立分析、交叉质疑与汇总，再实现验证"; }
            else if (goal.matches("(?s).*(流水线|迁移|按步骤|pipeline|migration).*")) { mode = "PIPELINE"; reason = "目标阶段较明确：按方案、实现、验证、审查门禁顺序交接"; }
            else { mode = "LEAD"; reason = "由负责人协调调查与实现，再执行必要验证和独立审查"; }
        }
        if (!Set.of("LEAD", "ROUNDTABLE", "PIPELINE").contains(mode)) { throw new ApiException(400, "未知协作模式"); }
        List<Map<String, Object>> plan = plan(mode);
        Map<String, Object> result = validator.validate(obj("stages", plan, "permissions", contract.get("permissions"), "maxRoles", 6, "inputs", List.of("contract")));
        if (!bool(result, "valid", false)) { throw new ApiException(400, "计划未通过检查：" + result.get("errors")); }
        List<Map<String, Object>> context = new ArrayList<>();
        if (!hasSelection) {
            for (Map<String, Object> memory : store.list("memory")) {
                if (str(project, "id").equals(str(memory, "projectId")) && "ACTIVE".equals(str(memory, "status"))) {
                    context.add(obj("id", memory.get("id"), "kind", memory.get("kind"), "content", memory.get("content"), "source", memory.get("source"), "version", memory.get("version")));
                }
            }
        }
        context.addAll(projectRules(str(execution, "sourcePath"), selection));
        Map<String, Object> budget = obj("maxCalls", max, "reserveCalls", reserve, "usedCalls", 0,
            "usedDevelopmentCalls", 0, "usedReservedCalls", 0, "type", route.get("budgetType"));
        BudgetPolicy.refreshBalances(budget);
        Map<String, Object> task = obj("id", id(), "schemaVersion", 1, "projectId", project.get("id"), "title", title, "goal", goal,
            "mode", mode, "modeReason", reason, "state", "DRAFT", "outcome", "UNDETERMINED", "createdAt", now(), "updatedAt", now(),
            "contract", contract, "budget", budget,
            "locks", locks, "routeId", route.get("id"), "routeSnapshot", route, "profileSnapshot", store.list("profile"), "policyVersion", "1.1/" + WorkbenchVersion.CURRENT,
            "includeChanges", bool(body, "includeChanges", false), "execution", execution, "plan", plan, "context", context, "evidence", new ArrayList<>(), "issues", new ArrayList<>(),
            "review", obj("status", "NOT_RUN"), "planValidation", result, "workspace", "", "baseline", "", "version", "", "repairRounds", 0);
        if (!selection.isEmpty()) task.put("workspaceSelection", selection);
        task.put("mcpAuthorization", McpTaskPolicy.snapshot(store, str(project, "id"), route, body.get("mcpBindings"), 1));
        if (!editSteps.isEmpty()) requireEditTools(task);
        task.put("mcpBudget", McpTaskPolicy.budget(map(body, "mcpBudget"), Map.of()));
        task.put("collaboration", CollaborationPolicy.snapshot(store, str(project, "id"), route, locks, map(body, "collaboration")));
        if (body.containsKey("workflow")) {
            List<String> permissions = WorkflowCatalog.selectionPermissions(task);
            contract.put("permissions", permissions);
            Map<String, Object> workflow = workflows.snapshot(task, map(body, "workflow")); task.put("workflow", workflow);
            task.put("plan", workflowPlan(workflow));
            task.put("planValidation", validator.validate(obj("stages", task.get("plan"), "permissions", permissions, "maxRoles", 6, "inputs", List.of("contract"))));
            task.put("teamId", id());
        } else if ("ROUNDTABLE".equals(mode)) {
            boolean api = "API".equals(route.get("engine"));
            task.put("roundtableHandoffVersion", api ? RoundtableHandoff.CURRENT_VERSION : 2);
            if (api) task.put("roundtableCorrectionVersion", WorkspaceRuntime.localOllama(route) ? 4 : 2);
            int paragraphLimit = api ? RoundtableCompletion.paragraphLimit(goal) : 0;
            if (paragraphLimit > 0) task.put("roundtableParagraphLimit", paragraphLimit);
        }
        if (!task.containsKey("workflow") && "API".equals(route.get("engine"))) task.put("stagePromptVersion", 2);
        if (bool(map(task, "collaboration"), "enabled", false)) task.put("teamId", id());
        if (!occurrenceId.isBlank()) task.put("scheduleOccurrenceId", occurrenceId);
        String sessionId = str(body, "sessionId");
        if (!sessionId.isBlank()) { store.session(str(project, "id"), sessionId); task.put("sessionId", sessionId); }
        execution.put("queryPermissions", dev.agentworkbench.publicsearch.TaskQueryPolicy.snapshot(contract, num(execution, "version", 0)));
        if (hasSelection) {
            var references = new TaskRetrievalSelections(store, runtime).freeze(str(project, "id"), contract, execution, body.get("retrievalSelection"));
            task.put("retrievalSelection", references);
        }
        return store.createTask(task);
    }

    /**
     * 每个定时触发有独立的执行依据。手工任务优先引导到原记录，只有人工验收后才提示复用成果。
     */
    private void checkDuplicateGoal(String projectId, String goal) {
        var task = store.existingTaskForGoal(projectId, goal);
        if (task.isEmpty()) return;
        String next = switch (str(task, "state")) {
            case "UNKNOWN" -> "请先核对原任务的执行结果";
            case "AWAITING_ACCEPTANCE" -> "请查看原任务的验证与审查结果，确认是否验收";
            case "COMPLETED" -> str(task, "acceptedAt").isBlank() ? "请查看原任务的完成记录" : "原任务已验收，请核对成果是否可复用";
            default -> "请打开原任务查看计划和进度";
        };
        String taskId = str(task, "id");
        throw new DuplicateTaskGoalException(taskId, "已有相同目标任务：" + str(task, "title") + " (" + taskId + ")。" + next + "。");
    }

    private List<String> contractScope(Map<String, Object> input) {
        if (!input.containsKey("scope")) return List.of("**");
        if (!(input.get("scope") instanceof List<?> values) || values.stream().anyMatch(value -> !(value instanceof String))) {
            throw new ApiException(400, "修改范围必须为相对路径清单");
        }
        if (values.size() > 100) throw new ApiException(400, "完成约定过大，请拆分任务");
        return values.isEmpty() ? List.of("**") : AgentPermissions.scope(values);
    }

    /**
     * 独立审查文件是根 API 路由可选的精确相对路径，不扩展任务读取授权。
     */
    static List<String> reviewFiles(Map<String, Object> contract, Map<String, Object> route) {
        if (contract == null || !contract.containsKey("reviewFiles")) return List.of();
        Object raw = contract.get("reviewFiles");
        if (!(raw instanceof List<?> values)) throw new ApiException(400, "审查必读文件必须为相对路径清单");
        if (values.isEmpty()) return List.of();
        if (route == null || !"API".equals(str(route, "engine"))) throw new ApiException(400, "审查必读文件只支持根 API 路由");
        if (values.size() > 12) throw new ApiException(400, "审查必读文件不能超过 12 项");
        Set<String> paths = new LinkedHashSet<>();
        for (Object value : values) {
            String path = exactFile(value, "审查必读文件");
            if (!paths.add(path)) throw new ApiException(400, "审查必读文件路径不能重复");
        }
        return List.copyOf(paths);
    }

    private static String exactFile(Object value, String label) {
        if (!(value instanceof String path) || path.isBlank() || path.length() > 300
                || !path.equals(path.strip()) || path.indexOf('\\') >= 0 || path.indexOf(':') >= 0
                || path.codePoints().anyMatch(Character::isISOControl)
                || path.indexOf('*') >= 0 || path.indexOf('?') >= 0
                || SourceSnapshotCapture.sensitive(path)) {
            throw new ApiException(400, label + "路径无效");
        }
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) throw new ApiException(400, label + "必须为项目内精确文件路径");
        }
        return path;
    }

    /**
     * 实施和每轮修复各自执行用户确认的清单。只有先完整读取的已有文件可以被覆盖。
     */
    static List<Map<String, Object>> editSteps(Map<String, Object> contract, Map<String, Object> route, List<String> scope) {
        if (!contract.containsKey("editSteps")) return List.of();
        if (!(contract.get("editSteps") instanceof List<?> steps) || steps.size() > 24) {
            throw new ApiException(400, "实施与修复的文件步骤须为最多 24 项的清单");
        }
        if (steps.isEmpty()) return List.of();
        if (!"API".equals(route.get("engine"))) throw new ApiException(400, "固定文件步骤只支持 API 路由");
        var reads = new LinkedHashSet<String>();
        var writes = new LinkedHashSet<String>();
        var ordered = new ArrayList<Map<String, Object>>();
        var policy = obj("writeScopeLayers", List.of(scope));
        for (Object value : steps) {
            var step = map(value);
            String label = "文件步骤 " + (ordered.size() + 1);
            if (!step.keySet().equals(Set.of("tool", "path")) || !(step.get("tool") instanceof String tool)
                    || !Set.of("read_file", "write_file").contains(tool)) {
                throw new ApiException(400, label + "须指定 read_file 或 write_file 和相对路径");
            }
            String path = exactFile(step.get("path"), label);
            try {
                Path.of(path);
            } catch (InvalidPathException invalidPath) {
                throw new ApiException(400, label + "的路径在当前平台无效");
            }
            if ("read_file".equals(tool)) {
                if (!reads.add(path)) throw new ApiException(400, label + "重复读取同一文件");
            } else {
                if (!reads.contains(path)) throw new ApiException(400, label + "需要先读取该文件");
                if (!writes.add(path)) throw new ApiException(400, label + "重复写入同一文件");
                if (!AgentPermissions.permits(policy, "write", path)) throw new ApiException(400, label + "超出允许修改的范围");
            }
            ordered.add(Map.of("tool", tool, "path", path));
        }
        if (!"write_file".equals(ordered.getLast().get("tool"))) throw new ApiException(400, "固定文件步骤必须以写入已有文件结束");
        return List.copyOf(ordered);
    }

    private static void requireEditTools(Map<String, Object> task) {
        if (!objects(map(task, "mcpAuthorization").get("bindings")).isEmpty()) {
            throw new ApiException(400, "固定文件步骤与 MCP 固定动作不能同时使用");
        }
        var stage = objects(task.get("plan")).stream().filter(item -> "IMPLEMENT".equals(item.get("kind"))).findFirst().orElseThrow();
        var policy = CollaborationPolicy.rootPermissions(task, stage);
        if (!AgentPermissions.has(policy, "read") || !AgentPermissions.has(policy, "write")) {
            throw new ApiException(400, "固定文件步骤需要开发者同时具有读写能力");
        }
    }

    Map<String, Object> workflowReadiness(Map<String, Object> body) {
        if (!Set.of("projectId", "routeId", "locks", "selection", "scope").containsAll(body.keySet())
                || !(body.get("selection") instanceof Map<?, ?>)
                || body.containsKey("locks") && !(body.get("locks") instanceof Map<?, ?>)) {
            throw new ApiException(400, "流程路由检查需要项目、根路由与固定流程版本");
        }
        String projectId = required(body, "projectId", 100);
        store.get("project", projectId);
        Map<String, Object> route = store.get("route", required(body, "routeId", 100));
        Map<String, Object> contract = obj("permissions", CONTRACT_PERMISSIONS, "scope", contractScope(body));
        return workflows.readiness(obj("projectId", projectId, "routeSnapshot", route, "locks", map(body, "locks"), "contract", contract), map(body, "selection"));
    }

    List<Map<String, Object>> workflowPlan(Map<String, Object> workflow) {
        List<Map<String, Object>> old = plan("LEAD"), stages = new ArrayList<>();
        stages.add(old.getFirst());
        stages.add(stage("workflow", str(workflow, "name") + " · v" + num(workflow, "version", 1), "lead", List.of("baseline"), "WORKFLOW", false));
        Map<String, Object> verify = old.get(3); verify.put("dependencies", List.of("workflow")); verify.put("inputs", List.of("workflow:result"));
        stages.add(verify); stages.add(old.get(4)); stages.add(old.get(5)); return stages;
    }

    List<Map<String, Object>> integrationValidationPlan() {
        return List.of(stage("verify", "组合版本必要验证", "tester", List.of(), "VERIFY", true),
            stage("review", "组合版本独立复审", "reviewer", List.of("verify"), "REVIEW", true));
    }

    private List<Map<String, Object>> plan(String mode) {
        List<Map<String, Object>> stages = new ArrayList<>();
        stages.add(stage("baseline", "隔离基线检查", "tester", List.of(), "BASELINE", true));
        List<String> beforeImplementation;
        if ("ROUNDTABLE".equals(mode)) {
            List<String> proposals = List.of("proposal-architect", "proposal-developer", "proposal-tester");
            for (String role : List.of("architect", "developer", "tester")) { stages.add(stage("proposal-" + role, "独立提案 · " + role, role, List.of("baseline"), "PROPOSAL", true)); }
            List<String> critiques = new ArrayList<>();
            for (String role : List.of("architect", "developer", "tester")) { String id = "critique-" + role; critiques.add(id); stages.add(stage(id, "交叉质疑 · " + role, role, proposals, "CRITIQUE", true)); }
            stages.add(stage("synthesis", "汇总取舍与分歧", "lead", critiques, "SYNTHESIS", true)); beforeImplementation = List.of("synthesis");
        } else {
            String kind = "PIPELINE".equals(mode) ? "DESIGN" : "INVESTIGATE";
            stages.add(stage("analysis", "PIPELINE".equals(mode) ? "方案与交接" : "负责人调查", "lead", List.of("baseline"), kind, true));
            beforeImplementation = List.of("analysis");
        }
        stages.add(stage("implement", "完成需求实现", "developer", beforeImplementation, "IMPLEMENT", false));
        stages.add(stage("verify", "必要验证与失败对照", "tester", List.of("implement"), "VERIFY", true));
        stages.add(stage("review", "独立会话审查", "reviewer", List.of("verify"), "REVIEW", true));
        stages.add(stage("delivery", "整理成果并等待验收", "lead", List.of("review"), "DELIVERY", true));
        return stages;
    }

    private Map<String, Object> stage(String id, String title, String role, List<String> dependencies, String kind, boolean readOnly) {
        return obj("id", id, "title", title, "role", role, "dependencies", dependencies, "kind", kind, "readOnly", readOnly,
            "inputs", dependencies.isEmpty() ? List.of("contract") : dependencies.stream().map(dep -> dep + ":result").toList(),
            "outputs", List.of(id + ":result"), "acceptance", List.of("有可追溯的阶段成果，未确认项明确保留"), "termination", "完成、根取消、预算或 15 分钟工具超时",
            "resources", readOnly ? List.of() : List.of("write:delivery-workspace"), "permissions", readOnly ? List.of("read", "search") : List.of("read", "search", "write"), "state", "PENDING");
    }
}
