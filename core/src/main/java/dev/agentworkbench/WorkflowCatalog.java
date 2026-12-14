package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
 * 流程版本固定 DSL 与职责定义；执行授权仍由任务创建和运行门禁分别核验。
 */
final class WorkflowCatalog {
    private static final Set<String> EDIT_FIELDS = Set.of("id", "expectedVersion", "name", "projectId", "enabled", "dsl");
    private static final Set<String> VERSION_FIELDS = Set.of("definitionId", "version", "digest");
    private static final Set<String> READINESS_FIELDS = Set.of("definitionId", "version", "digest", "nodeRouteIds");
    private static final Set<String> SELECTION_FIELDS = Set.of("definitionId", "version", "digest", "rootRouteVersion", "allowedRouteVersions",
        "allowedRouteIds", "nodeRouteIds", "nodeRouteDigest");
    private static final Set<String> NATIVE_CAPABILITIES = Set.of("read", "search", "write");
    private final ExecutionStore store;
    private final StageResourceCatalog stageResources;
    private final ObjectMapper mapper = new ObjectMapper();

    WorkflowCatalog(ExecutionStore store) { this.store = store; stageResources = new StageResourceCatalog(store); }

    StageResourceCatalog stageResources() { return stageResources; }

    void defaults() {
        Map<String, Map<String, Object>> actors = new LinkedHashMap<>();
        for (String id : List.of("agent-research", "agent-developer", "agent-reviewer")) {
            Map<String, Object> actor = store.find("agentDefinition", id);
            if (actor == null || !bool(actor, "enabled", false) || !str(actor, "projectId").isBlank()
                    || !strings(actor.get("capabilities")).contains("read")) return;
            actors.put(id, actor);
        }
        if (!strings(actors.get("agent-developer").get("capabilities")).contains("write")) return;
        for (String mode : WorkflowTemplates.MODES) {
            if (store.find("workflowDefinition", WorkflowTemplates.id(mode)) == null) {
                save(obj("id", WorkflowTemplates.id(mode), "name", WorkflowTemplates.name(mode), "projectId", "",
                    "dsl", WorkflowTemplates.dsl(mode, actors)), "BUILTIN", "");
            }
            upgradeBuiltinInputs(mode);
        }
    }

    /**
     * 仅为未编辑的内置首版发布显式输入新版，历史版本及任务快照保持原样。
     */
    private void upgradeBuiltinInputs(String mode) {
        String definitionId = WorkflowTemplates.id(mode);
        Map<String, Object> current = store.get("workflowDefinition", definitionId);
        if (num(current, "version", -1) != 1 || !bool(current, "enabled", false) || !bool(current, "builtin", false)) return;
        Map<String, Object> original = version(definitionId, 1);
        if (!"BUILTIN".equals(str(original, "source")) || !str(original, "projectId").isBlank()) return;
        Map<String, Map<String, Object>> actors = new LinkedHashMap<>();
        for (Map<String, Object> actor : objects(original.get("agentDefinitions"))) actors.put(str(actor, "id"), actor);
        if (!actors.keySet().containsAll("ROUNDTABLE".equals(mode) ? List.of("agent-research", "agent-developer", "agent-reviewer")
                : List.of("agent-research", "agent-developer"))) return;
        Map<String, Object> oldDsl = WorkflowDsl.normalize(WorkflowTemplates.dsl(mode, actors));
        if (!digest(oldDsl, objects(original.get("agentDefinitions"))).equals(str(original, "digest"))) return;
        Map<String, Object> nextDsl = WorkflowTemplates.withDeclaredImplementationInputs(map(original, "dsl"));
        save(obj("id", definitionId, "expectedVersion", 1, "name", current.get("name"), "projectId", "", "enabled", true,
            "dsl", nextDsl), "BUILTIN", str(original, "id"));
    }

    Map<String, Object> validate(Map<String, Object> input) {
        try {
            Map<String, Object> normalized = WorkflowDsl.normalize(input);
            requireResources(normalized, "");
            return obj("valid", true, "errors", List.of(), "dsl", normalized,
                "order", WorkflowDsl.order(objects(normalized.get("nodes"))), "dslDigest", WorkflowDsl.digest(normalized, mapper));
        } catch (ApiException exception) { return obj("valid", false, "errors", List.of(exception.getMessage())); }
    }

    Map<String, Object> validateDefinition(Map<String, Object> input) {
        synchronized (store) { return validateDefinitionLocked(input); }
    }

    private Map<String, Object> validateDefinitionLocked(Map<String, Object> input) {
        if (!Set.of("dsl", "projectId").containsAll(input.keySet()) || !(input.get("dsl") instanceof Map<?, ?>)
                || input.containsKey("projectId") && !(input.get("projectId") instanceof String)) throw new ApiException(400, "流程校验需要 DSL 对象和项目归属");
        String projectId = str(input, "projectId"); if (!projectId.isBlank()) store.get("project", projectId);
        Map<String, Object> checked = validate(map(input, "dsl"));
        if (bool(checked, "valid", false)) try {
            checked.put("agentDefinitions", actors(map(checked, "dsl"), projectId));
            requireResources(map(checked, "dsl"), projectId);
        }
        catch (ApiException exception) { checked.put("valid", false); checked.put("errors", List.of(exception.getMessage())); }
        return checked;
    }

    /**
     * 编辑发布新版本，版本冲突和任一存储失败都不留下半个当前版本。
     */
    Map<String, Object> save(Map<String, Object> input) {
        return save(input, "USER", "");
    }

    Map<String, Object> saveGenerated(Map<String, Object> input, Map<String, Object> proposal, String fingerprint, boolean edited) {
        Map<String, Object> publication = new LinkedHashMap<>(proposal);
        publication.putAll(obj("state", "PUBLISHED", "publicationFingerprint", fingerprint, "publishedAt", now()));
        return save(input, edited ? "GENERATED_EDIT" : "GENERATED", str(proposal, "id"), publication);
    }

    private Map<String, Object> save(Map<String, Object> input, String source, String sourceVersionId) {
        return save(input, source, sourceVersionId, Map.of());
    }

    private Map<String, Object> save(Map<String, Object> input, String source, String sourceVersionId, Map<String, Object> publication) {
        synchronized (store) { return saveLocked(input, source, sourceVersionId, publication); }
    }

    private Map<String, Object> saveLocked(Map<String, Object> input, String source, String sourceVersionId, Map<String, Object> publication) {
        if (input == null || !EDIT_FIELDS.containsAll(input.keySet())) throw new ApiException(400, "Workflow 编辑包含未支持的字段");
        if (!(input.get("dsl") instanceof Map<?, ?> record) || record.keySet().stream().anyMatch(key -> !(key instanceof String))) throw new ApiException(400, "Workflow DSL 必须为对象");
        if (input.containsKey("enabled") && !(input.get("enabled") instanceof Boolean)) throw new ApiException(400, "enabled 必须为布尔值");
        String definitionId = str(input, "id").isBlank() ? id() : identifier(input, "id");
        Map<String, Object> previous = store.find("workflowDefinition", definitionId);
        int expected = expected(input, previous == null ? 0 : -1);
        if ((previous == null ? 0 : num(previous, "version", -1)) != expected) throw new ApiException(409, "Workflow 已变化，请刷新并核对版本");
        if (input.containsKey("projectId") && !(input.get("projectId") instanceof String)) throw new ApiException(400, "projectId 必须为项目身份文字");
        Map<String, Object> owner = input.containsKey("projectId") || previous == null ? input : previous;
        String projectId = str(owner, "projectId");
        if (!projectId.isBlank()) {
            identifier(owner, "projectId");
            store.get("project", projectId);
        }
        if (previous != null && !projectId.equals(str(previous, "projectId"))) throw new ApiException(409, "Workflow 的项目归属不能改写，请复制为新流程");
        String name = requiredText(input, "name", 160);
        Map<String, Object> normalized = WorkflowDsl.normalize(map(record));
        List<Map<String, Object>> actors = actors(normalized, projectId);
        requireResources(normalized, projectId);
        int next = expected + 1; String versionId = definitionId + ":v" + next;
        Map<String, Object> definition = obj("id", definitionId, "version", next, "currentVersionId", versionId,
            "name", name, "projectId", projectId, "enabled", bool(input, "enabled", true), "updatedAt", now(),
            "createdAt", previous == null ? now() : previous.get("createdAt"), "builtin", "BUILTIN".equals(source) || previous != null && bool(previous, "builtin", false));
        Map<String, Object> version = obj("id", versionId, "schemaVersion", 1, "definitionId", definitionId, "version", next,
            "projectId", projectId, "name", name, "dsl", normalized, "agentDefinitions", actors, "createdAt", now(), "source", source);
        if (!sourceVersionId.isBlank()) version.put("sourceVersionId", sourceVersionId);
        version.put("digest", digest(normalized, actors));
        if (!publication.isEmpty()) {
            if ("GENERATED".equals(source) && !str(publication, "digest").equals(str(version, "digest"))) throw new ApiException(409, "候选固定的职责内容已变化，请复核后编辑");
            publication.putAll(obj("publishedDefinitionId", definitionId, "publishedVersion", next, "publishedVersionId", versionId));
        }
        store.saveWorkflowVersion(definition, version, expected, publication);
        return obj("definition", definition, "version", version);
    }

    Map<String, Object> rollback(String definitionId, Map<String, Object> input) {
        if (!input.keySet().equals(Set.of("expectedVersion", "version"))) throw new ApiException(400, "回退需要当前版本与原历史版本");
        int expected = expected(input, -1);
        if (!(input.get("version") instanceof Number number) || number.doubleValue() != number.intValue()) throw new ApiException(400, "历史版本必须为整数");
        Map<String, Object> old = version(definitionId, number.intValue()), current = store.get("workflowDefinition", definitionId);
        return save(obj("id", definitionId, "expectedVersion", expected, "name", old.get("name"), "projectId", current.get("projectId"),
            "enabled", current.get("enabled"), "dsl", old.get("dsl")), "ROLLBACK", str(old, "id"));
    }

    /**
     * 任务固定流程、职责和发送路由，节点能力严格取阶段、根授权与职责的交集。
     */
    Map<String, Object> snapshot(Map<String, Object> task, Map<String, Object> selection) {
        synchronized (store) { return snapshotLocked(task, selection); }
    }

    private Map<String, Object> snapshotLocked(Map<String, Object> task, Map<String, Object> selection) {
        if (!SELECTION_FIELDS.containsAll(selection.keySet())) throw new ApiException(400, "流程选择包含未支持的字段");
        Map<String, Object> version = selectedVersion(task, selection);
        if (selection.containsKey("allowedRouteIds")) {
            if (!(selection.get("allowedRouteIds") instanceof List<?> routes) || routes.size() > 64
                    || routes.stream().anyMatch(route -> !(route instanceof String id) || id.isBlank() || id.length() > 100)) throw new ApiException(400, "流程数据发送路由需要明确身份清单");
        }
        Map<String, Integer> confirmed = confirmedRoutes(selection);
        Map<String, Object> rootRoute = map(task, "routeSnapshot");
        Map<String, String> nodeRouteIds = nodeRouteIds(selection, version);
        if (nodeRouteIds.isEmpty() && selection.containsKey("nodeRouteDigest")) throw new ApiException(400, "节点路由摘要需要对应的节点选择");
        RoutePlan plan = resolveRoutes(task, version, nodeRouteIds);
        if (!plan.rootBlocker().isEmpty()) throw new ApiException(409, plan.rootBlocker());
        if (selection.containsKey("rootRouteVersion") && positiveVersion(selection.get("rootRouteVersion")) != num(rootRoute, "version", -1)) {
            throw new ApiException(409, "根运行路由版本已变化，请重新检查流程路由");
        }
        for (NodeRoute node : plan.nodes()) if (!node.blocker().isEmpty()) throw new ApiException(409, node.blocker());
        for (var recipient : plan.extraRoutes().entrySet()) {
            String routeId = recipient.getKey(), name = str(recipient.getValue(), "name");
            if (!confirmed.containsKey(routeId)) throw new ApiException(403, "请按版本明确确认流程向其他路由发送资料：" + name);
            if (confirmed.get(routeId) != num(recipient.getValue(), "version", -1)) throw new ApiException(409, "额外发送路由版本已变化，请重新检查并确认：" + name);
        }
        if (!confirmed.keySet().equals(plan.extraRoutes().keySet()) || !confirmed.isEmpty() && (!selection.containsKey("rootRouteVersion") || !selection.containsKey("digest"))) {
            throw new ApiException(409, "流程版本或发送路由清单已变化，请重新检查并确认");
        }
        if (!nodeRouteIds.isEmpty() && !nodeRouteDigest(task, version, nodeRouteIds, plan).equals(selection.get("nodeRouteDigest"))) {
            throw new ApiException(409, "节点路由选择缺少匹配的确认摘要，请重新检查节点接收者和修改范围");
        }
        List<Map<String, Object>> bindings = new ArrayList<>();
        for (NodeRoute resolved : plan.nodes()) {
            Map<String, Object> node = resolved.node(), actor = resolved.actor(), route = resolved.route();
            Map<String, Object> permissions = resolved.permissions();
            if (!AgentPermissions.has(permissions, "read")) throw new ApiException(403, "节点没有根授权允许的读取能力");
            Map<String, Object> binding = obj("nodeId", node.get("id"), "actor", actor, "routeSnapshot", new LinkedHashMap<>(route), "permissions", permissions);
            List<String> resourceIds = resources(node);
            if (!resourceIds.isEmpty()) {
                String projectId = requiredText(task, "projectId", 100);
                binding.putAll(obj("resources", stageResources.bindings(resourceIds, projectId), "resourceScope", "WORKFLOW_NODE_ATTEMPT"));
            }
            bindings.add(binding);
        }
        Map<String, Object> snapshot = obj("protocolVersion", 1, "definitionId", version.get("definitionId"), "version", version.get("version"),
            "versionId", version.get("id"), "name", version.get("name"), "digest", version.get("digest"), "dsl", version.get("dsl"),
            "agentDefinitions", version.get("agentDefinitions"), "bindings", bindings, "createdAt", now());
        if (bindings.stream().anyMatch(binding -> binding.containsKey("resources"))) snapshot.put("projectId", task.get("projectId"));
        snapshot.put("snapshotDigest", snapshotDigest(snapshot));
        return snapshot;
    }

    /**
     * 只检查路由和职责，按节点展示实际接收者与声明输入，不发起模型调用。
     */
    Map<String, Object> readiness(Map<String, Object> task, Map<String, Object> selection) {
        synchronized (store) { return readinessLocked(task, selection); }
    }

    private Map<String, Object> readinessLocked(Map<String, Object> task, Map<String, Object> selection) {
        if (!selection.keySet().equals(VERSION_FIELDS) && !selection.keySet().equals(READINESS_FIELDS)) {
            throw new ApiException(400, "流程路由检查需要固定版本及摘要");
        }
        Map<String, Object> version = selectedVersion(task, selection);
        Map<String, String> nodeRouteIds = nodeRouteIds(selection, version);
        RoutePlan plan = resolveRoutes(task, version, nodeRouteIds);
        List<String> blockers = new ArrayList<>();
        if (!plan.rootBlocker().isEmpty()) blockers.add(plan.rootBlocker());
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (NodeRoute resolved : plan.nodes()) {
            Map<String, Object> node = resolved.node();
            List<String> inputs = strings(node.get("inputs"));
            List<String> nodeBlockers = new ArrayList<>();
            if (!resolved.blocker().isEmpty()) nodeBlockers.add(resolved.blocker());
            Map<String, Object> preview = obj("id", node.get("id"), "title", node.get("title"), "inputs", inputs,
                "rootInputs", inputs.stream().filter(WorkflowDsl.ROOT_INPUTS::contains).toList(), "blockers", nodeBlockers,
                "nativeRouteSelectable", resolved.nativeRouteSelectable());
            if (resolved.nativeRouteSelectable()) {
                preview.put("nativeRouteNote", "原生 CLI 需要文件读写和搜索权限。根验证阶段执行必要的验证命令。委派和固定 MCP 动作仅供已获授权的 API 节点使用。");
            }
            List<String> resourceIds = resources(node);
            if (!resourceIds.isEmpty()) {
                preview.putAll(obj("resources", List.of(), "resourceScope", "WORKFLOW_NODE_ATTEMPT"));
                try {
                    String projectId = requiredText(task, "projectId", 100);
                    preview.put("resources", stageResources.bindings(resourceIds, projectId));
                } catch (ApiException exception) { nodeBlockers.add(exception.getMessage()); }
            }
            for (String blocker : nodeBlockers) blockers.add(str(node, "title") + "：" + blocker);
            if (resolved.route() != null) preview.put("route", routeIdentity(resolved.route()));
            nodes.add(preview);
        }
        Map<String, Object> result = obj("rootRoute", routeIdentity(map(task, "routeSnapshot")), "blockers", blockers, "nodes", nodes,
            "extraRoutes", plan.extraRoutes().values().stream().map(this::routeIdentity).toList());
        if (!nodeRouteIds.isEmpty()) result.put("nodeRouteDigest", nodeRouteDigest(task, version, nodeRouteIds, plan));
        return result;
    }

    private Map<String, Object> selectedVersion(Map<String, Object> task, Map<String, Object> selection) {
        String definitionId = identifier(selection, "definitionId");
        Map<String, Object> definition = store.get("workflowDefinition", definitionId);
        Map<String, Object> version = version(definitionId, positiveVersion(selection.get("version")));
        if (!str(version, "projectId").isBlank() && !str(task, "projectId").equals(str(version, "projectId"))) throw new ApiException(403, "流程不属于当前项目");
        if (!bool(definition, "enabled", false)) throw new ApiException(409, "流程已停用，请刷新后选择");
        if (selection.containsKey("digest") && !str(selection, "digest").equals(str(version, "digest"))) throw new ApiException(409, "所选流程内容已变化，请刷新后核对");
        WorkflowDsl.requireIndependentProposals(objects(map(version, "dsl").get("nodes")), 409);
        return version;
    }

    private Map<String, String> nodeRouteIds(Map<String, Object> selection, Map<String, Object> version) {
        if (!selection.containsKey("nodeRouteIds")) return Map.of();
        if (!(selection.get("nodeRouteIds") instanceof Map<?, ?> requested) || requested.size() > 64) {
            throw new ApiException(400, "节点路由需要至多 64 项节点到路由的对应关系");
        }
        Map<String, Map<String, Object>> nodes = WorkflowDsl.byId(objects(map(version, "dsl").get("nodes")));
        Map<String, String> selected = new LinkedHashMap<>();
        for (var entry : requested.entrySet()) {
            if (!(entry.getKey() instanceof String nodeId) || !nodes.containsKey(nodeId)) throw new ApiException(400, "所选流程版本中没有对应节点");
            if (!(entry.getValue() instanceof String routeId) || routeId.isBlank() || routeId.length() > 100 || routeId.indexOf('\0') >= 0) {
                throw new ApiException(400, "节点路由需要明确的路由身份");
            }
            selected.put(nodeId, routeId);
        }
        return selected;
    }

    /**
     * 发送确认同时绑定节点归属，避免同一批接收路由之间交换节点后复用原确认。
     */
    private String nodeRouteDigest(Map<String, Object> task, Map<String, Object> version, Map<String, String> nodeRouteIds, RoutePlan plan) {
        Map<String, Object> root = map(task, "routeSnapshot");
        Map<String, String> recipients = new LinkedHashMap<>();
        for (NodeRoute resolved : plan.nodes()) {
            recipients.put(str(resolved.node(), "id"), resolved.route() == null ? "" : str(resolved.route(), "id"));
        }
        Map<String, Integer> extraVersions = new LinkedHashMap<>();
        plan.extraRoutes().forEach((routeId, route) -> extraVersions.put(routeId, num(route, "version", -1)));
        return WorkflowDsl.digest(obj("projectId", task.get("projectId"), "scope", AgentPermissions.scope(map(task, "contract").get("scope")),
            "definitionId", version.get("definitionId"), "version", version.get("version"), "digest", version.get("digest"),
            "rootRouteId", root.get("id"), "rootRouteVersion", root.get("version"), "allowedRouteVersions", extraVersions,
            "nodeRouteIds", nodeRouteIds, "recipients", recipients), mapper);
    }

    /**
     * 创建和换版按当前已确认的协作与 MCP 授权计算根能力。
     */
    static List<String> selectionPermissions(Map<String, Object> task) {
        List<String> permissions = new ArrayList<>(strings(map(task, "contract").get("permissions")));
        permissions.removeAll(List.of("delegate", "mcp"));
        if (bool(map(task, "collaboration"), "enabled", false)) permissions.add("delegate");
        if (!objects(map(task, "mcpAuthorization").get("bindings")).isEmpty()) permissions.add("mcp");
        return permissions;
    }

    /**
     * 任务沿用固定职责版本，启停状态和项目归属以当前发布的职责为准。
     */
    boolean actorAvailable(String definitionId, String projectId) {
        Map<String, Object> live = store.find("agentDefinition", definitionId);
        if (live == null || !bool(live, "enabled", false)) return false;
        String owner = str(live, "projectId");
        return owner.isBlank() || owner.equals(projectId);
    }

    private RoutePlan resolveRoutes(Map<String, Object> task, Map<String, Object> version, Map<String, String> nodeRouteIds) {
        Map<String, Object> root = map(task, "routeSnapshot"), locks = map(task, "locks");
        String rootId = str(root, "id"), projectId = str(task, "projectId");
        Map<String, Object> liveRoot = store.find("route", rootId);
        String rootBlocker = routeBlocker(root, liveRoot, locks, false);
        Map<String, Object> rootPermissions = obj("capabilities", AgentPermissions.capabilities(selectionPermissions(task)),
            "readScopeLayers", List.of(List.of("**")), "writeScopeLayers", List.of(AgentPermissions.scope(map(task, "contract").get("scope"))));
        Map<String, Map<String, Object>> routes = new LinkedHashMap<>(), extraRoutes = new LinkedHashMap<>();
        List<NodeRoute> nodes = new ArrayList<>();
        for (Map<String, Object> node : objects(map(version, "dsl").get("nodes"))) {
            Map<String, Object> actor = actor(version, node);
            if (!actorAvailable(str(actor, "id"), projectId)) {
                nodes.add(new NodeRoute(node, actor, null, Map.of(), false, "节点职责已停用或项目归属变化"));
                continue;
            }
            Map<String, Object> permissions = AgentPermissions.narrow(rootPermissions, actor, obj("capabilities", node.get("permissions"), "scope", node.get("scope")));
            Map<String, Object> nativePermissions = new LinkedHashMap<>(permissions);
            nativePermissions.put("capabilities", strings(permissions.get("capabilities")).stream().filter(NATIVE_CAPABILITIES::contains).toList());
            String nativeBlocker = nativeNodeBlocker(node, actor, nativePermissions);
            String nodeId = str(node, "id"), routeId = nodeRouteIds.getOrDefault(nodeId, str(actor, "routeId"));
            boolean nativeSelected = nodeRouteIds.containsKey(nodeId);
            boolean rootRecipient = routeId.isBlank() || routeId.equals(rootId);
            if (!rootRecipient && !routes.containsKey(routeId)) routes.put(routeId, store.find("route", routeId));
            Map<String, Object> route = rootRecipient ? root : routes.get(routeId);
            String blocker = nativeSelected && !nativeBlocker.isEmpty() ? nativeBlocker : routeBlocker(route, rootRecipient ? liveRoot : route, locks, nativeSelected);
            nodes.add(new NodeRoute(node, actor, route, nativeSelected ? nativePermissions : permissions,
                nativeBlocker.isEmpty() && rootBlocker.isEmpty(), blocker));
            if (!rootRecipient && route != null) extraRoutes.put(routeId, route);
        }
        return new RoutePlan(rootBlocker, nodes, extraRoutes);
    }

    /**
     * 原生实现节点按实际绑定的读写范围运行，平台验证命令由根阶段执行。
     */
    static String nativeNodeBlocker(Map<String, Object> node, Map<String, Object> actor, Map<String, Object> permissions) {
        if (!"IMPLEMENT".equals(node.get("kind"))) return "只有实现节点可以选择原生 CLI";
        if (!(actor.get("routeId") instanceof String routeId) || !routeId.isBlank()) return "节点职责已固定路由，不能改用原生 CLI";
        // 两款原生 CLI 的文件工具均能搜索，缺少任一授权时只能沿用 API 路由。
        if (!strings(permissions.get("capabilities")).containsAll(NATIVE_CAPABILITIES)) return "原生 CLI 需要实际读取、搜索和写入能力";
        for (String kind : List.of("read", "write")) {
            if (!(permissions.get(kind + "ScopeLayers") instanceof List<?> layers) || layers.isEmpty()
                    || layers.stream().anyMatch(layer -> !(layer instanceof List<?>)) || !AgentPermissions.unrestricted(permissions, kind)) {
                return "原生 CLI 需要任务、职责和节点的读写范围均覆盖整个项目（** 或 .）";
            }
        }
        if (AgentPermissions.has(permissions, "delegate") || AgentPermissions.has(permissions, "mcp")) return "原生 CLI 节点不支持实际委派或 MCP 授权";
        if (AgentPermissions.has(permissions, "verify")) return "原生 CLI 节点的验证命令须由根验证阶段执行";
        return "";
    }

    private String routeBlocker(Map<String, Object> route, Map<String, Object> current, Map<String, Object> locks, boolean nativeSelected) {
        if (route == null || current == null || !bool(current, "enabled", false)) return "运行路由已停用或不存在";
        if (nativeSelected) {
            if (!Set.of("CODEX", "CLAUDE").contains(str(route, "engine"))) return "节点路由仅支持 CODEX 或 CLAUDE 原生 CLI";
            if (bool(route, "requireOsSandbox", false) && !"ALLOW".equals(route.get("osSandboxNetwork"))) return "原生 CLI 路由的严格沙箱禁止网络访问";
        } else if (!"API".equals(str(route, "engine"))) return "流程根路由和默认节点需要 API 路由，原生 CLI 仅可按实现节点明确选择";
        if (!BudgetPolicy.matchesLocks(route, locks)) return "运行路由不符合根锁定";
        return "";
    }

    private Map<String, Object> routeIdentity(Map<String, Object> route) {
        return obj("id", str(route, "id"), "version", num(route, "version", 1), "name", str(route, "name"), "engine", str(route, "engine"),
            "provider", str(route, "provider"), "model", str(route, "model"), "baseUrl", "API".equals(str(route, "engine")) ? str(route, "baseUrl") : "",
            "requireOsSandbox", bool(route, "requireOsSandbox", false), "osSandboxNetwork", route.get("osSandboxNetwork") == null ? "DENY" : str(route, "osSandboxNetwork"));
    }

    private Map<String, Integer> confirmedRoutes(Map<String, Object> selection) {
        if (!selection.containsKey("allowedRouteVersions")) return Map.of();
        if (!(selection.get("allowedRouteVersions") instanceof Map<?, ?> routes) || routes.size() > 64) throw new ApiException(400, "额外发送路由需要明确的版本清单");
        Map<String, Integer> confirmed = new LinkedHashMap<>();
        for (var route : routes.entrySet()) {
            if (!(route.getKey() instanceof String id) || id.isBlank() || id.length() > 100) throw new ApiException(400, "额外发送路由身份无效");
            confirmed.put(id, positiveVersion(route.getValue()));
        }
        return confirmed;
    }

    private int positiveVersion(Object value) {
        if (!(value instanceof Number version) || version.doubleValue() != version.intValue() || version.intValue() < 1) throw new ApiException(400, "请选择明确的正整数版本");
        return version.intValue();
    }

    private record NodeRoute(Map<String, Object> node, Map<String, Object> actor, Map<String, Object> route,
                             Map<String, Object> permissions, boolean nativeRouteSelectable, String blocker) { }
    private record RoutePlan(String rootBlocker, List<NodeRoute> nodes, Map<String, Map<String, Object>> extraRoutes) { }

    String snapshotDigest(Map<String, Object> snapshot) {
        Map<String, Object> content = obj("definitionId", snapshot.get("definitionId"), "version", snapshot.get("version"), "digest", snapshot.get("digest"),
            "dsl", snapshot.get("dsl"), "agentDefinitions", snapshot.get("agentDefinitions"), "bindings", snapshot.get("bindings"));
        if (snapshot.containsKey("projectId")) content.put("projectId", snapshot.get("projectId"));
        return WorkflowDsl.digest(content, mapper);
    }

    Map<String, Object> binding(Map<String, Object> snapshot, String nodeId) {
        synchronized (store) {
            if (!str(snapshot, "snapshotDigest").equals(snapshotDigest(snapshot))) throw new ApiException(409, "任务固定流程内容已变化，停止执行并核对");
            requireResourceBindings(snapshot);
            return objects(snapshot.get("bindings")).stream().filter(binding -> nodeId.equals(str(binding, "nodeId"))).findFirst()
                .orElseThrow(() -> new ApiException(409, "流程缺少节点职责与权限快照"));
        }
    }

    List<Map<String, Object>> definitions(String projectId) {
        if (!projectId.isBlank()) store.get("project", projectId);
        return store.list("workflowDefinition").stream().filter(definition -> projectId.isBlank()
            || str(definition, "projectId").isBlank() || projectId.equals(str(definition, "projectId"))).toList();
    }

    List<Map<String, Object>> versions(String definitionId) {
        store.get("workflowDefinition", definitionId);
        return store.list("workflowVersion").stream().filter(version -> definitionId.equals(str(version, "definitionId")))
            .sorted((left, right) -> Integer.compare(num(right, "version", 0), num(left, "version", 0))).toList();
    }

    Map<String, Object> versionPage(String definitionId, int before, int limit) {
        if (before < 0 || limit < 1 || limit > 30) throw new ApiException(400, "流程历史游标或页大小无效");
        List<Map<String, Object>> selected = versions(definitionId).stream().filter(version -> before == 0 || num(version, "version", 0) < before).toList();
        List<Map<String, Object>> page = selected.stream().limit(limit).map(version -> obj("id", version.get("id"), "definitionId", definitionId, "version", version.get("version"),
            "name", version.get("name"), "digest", version.get("digest"), "source", version.get("source"), "sourceVersionId", version.getOrDefault("sourceVersionId", ""),
            "createdAt", version.get("createdAt"), "nodeCount", objects(map(version, "dsl").get("nodes")).size())).toList();
        return obj("versions", page, "hasMore", selected.size() > page.size(), "next", page.isEmpty() ? before : num(page.getLast(), "version", 0));
    }

    Map<String, Object> exported(String definitionId, int number) {
        Map<String, Object> version = version(definitionId, number);
        return obj("formatVersion", 1, "name", version.get("name"), "dsl", version.get("dsl"), "agentDefinitions", version.get("agentDefinitions"), "digest", version.get("digest"));
    }

    /**
     * 导入只引用本机已经核对的职责版本，不能覆盖职责或将工具声明当作授权。
     */
    Map<String, Object> imported(Map<String, Object> input) {
        if (!Set.of("bundle", "projectId").equals(input.keySet()) || !(input.get("bundle") instanceof Map<?, ?>)) throw new ApiException(400, "导入需要流程文件和目标项目");
        Map<String, Object> bundle = map(input, "bundle");
        if (!Set.of("formatVersion", "name", "dsl", "agentDefinitions", "digest").equals(bundle.keySet()) || num(bundle, "formatVersion", -1) != 1
                || !(bundle.get("dsl") instanceof Map<?, ?>) || !(bundle.get("agentDefinitions") instanceof List<?>)) throw new ApiException(400, "不支持的流程文件格式");
        Map<String, Object> dsl = WorkflowDsl.normalize(map(bundle, "dsl")); List<Map<String, Object>> definitions = objects(bundle.get("agentDefinitions"));
        if (!str(bundle, "digest").equals(digest(dsl, definitions))) throw new ApiException(409, "导入文件的 DSL 或职责内容与摘要不符");
        String projectId = str(input, "projectId"); List<Map<String, Object>> local = actors(dsl, projectId);
        if (!digest(dsl, local).equals(str(bundle, "digest"))) throw new ApiException(409, "本机职责版本与导入文件不同，请先导入并核对所需职责");
        return save(obj("name", requiredText(bundle, "name", 160), "projectId", projectId, "dsl", dsl), "IMPORT", "");
    }

    /**
     * 读取历史版本时重查结构、归属和完整摘要，不能用当前定义静默替代。
     */
    Map<String, Object> version(String definitionId, int number) {
        if (number < 1) throw new ApiException(400, "Workflow 版本必须为正整数");
        Map<String, Object> definition = store.get("workflowDefinition", definitionId);
        Map<String, Object> version = store.get("workflowVersion", definitionId + ":v" + number);
        if (!definitionId.equals(str(definition, "id")) || !str(version, "id").equals(definitionId + ":v" + number)
                || !definitionId.equals(str(version, "definitionId")) || num(version, "version", -1) != number
                || !str(definition, "projectId").equals(str(version, "projectId"))) throw new ApiException(409, "Workflow 历史版本归属不完整");
        Map<String, Object> normalized;
        try { normalized = WorkflowDsl.normalizeStored(map(version, "dsl")); }
        catch (ApiException exception) { throw new ApiException(409, "Workflow 历史结构不完整，停止使用并保留原记录"); }
        if (!(version.get("agentDefinitions") instanceof List<?> records) || records.isEmpty() || records.size() > 64
                || records.stream().anyMatch(record -> !(record instanceof Map<?, ?>))) throw new ApiException(409, "Workflow 固定职责清单不完整");
        List<Map<String, Object>> actors = objects(records);
        for (Map<String, Object> actor : actors) validActor(actor);
        if (!str(version, "digest").equals(digest(normalized, actors))) throw new ApiException(409, "Workflow 版本内容已变化，停止使用并保留原记录");
        for (Map<String, Object> node : objects(normalized.get("nodes"))) actor(version, node);
        return version;
    }

    Map<String, Object> actor(Map<String, Object> version, Map<String, Object> node) {
        return objects(version.get("agentDefinitions")).stream().filter(actor -> str(node, "definitionId").equals(str(actor, "id"))
            && num(node, "definitionVersion", -1) == num(actor, "version", -2)).findFirst()
            .orElseThrow(() -> new ApiException(409, "Workflow 缺少固定的职责定义版本"));
    }

    String digest(Map<String, Object> dsl, List<Map<String, Object>> actors) {
        return WorkflowDsl.digest(obj("dsl", dsl, "agentDefinitions", actors), mapper);
    }

    private List<Map<String, Object>> actors(Map<String, Object> normalized, String projectId) {
        synchronized (store) {
            Map<String, Map<String, Object>> pinned = new LinkedHashMap<>();
            for (Map<String, Object> node : objects(normalized.get("nodes"))) {
                String definitionId = str(node, "definitionId"); int number = num(node, "definitionVersion", -1);
                Map<String, Object> live = store.get("agentDefinition", definitionId);
                validActor(live);
                if (!definitionId.equals(str(live, "id"))) throw new ApiException(409, "Workflow 职责定义的存储归属不完整");
                if (!bool(live, "enabled", false)) throw new ApiException(409, "Workflow 的职责定义已停用：" + definitionId);
                Map<String, Object> definition;
                try { definition = store.agentDefinitionVersion(definitionId, number); }
                catch (ApiException exception) {
                    if (exception.status() == 404) throw new ApiException(409, "所选职责历史版本不存在：" + definitionId);
                    throw exception;
                }
                validActor(definition);
                if ((!str(definition, "projectId").isBlank() && !projectId.equals(str(definition, "projectId")))
                        || (!str(live, "projectId").isBlank() && !projectId.equals(str(live, "projectId")))) throw new ApiException(403, "Workflow 不能引用其他项目的职责定义");
                if (!strings(definition.get("capabilities")).containsAll(strings(node.get("permissions")))) throw new ApiException(403, "节点申请了职责定义未提供的能力：" + str(node, "id"));
                if (num(node, "maxCalls", 8) > num(definition, "maxCalls", 8)) throw new ApiException(400, "节点调用上限不能增加职责定义的限制");
                pinned.putIfAbsent(definitionId + ":v" + number, definition);
            }
            return new ArrayList<>(pinned.values());
        }
    }

    private void requireResources(Map<String, Object> normalized, String projectId) {
        for (Map<String, Object> node : objects(normalized.get("nodes"))) {
            List<String> ids = resources(node);
            if (!ids.isEmpty()) stageResources.bindings(ids, projectId);
        }
    }

    private List<String> resources(Map<String, Object> node) {
        return node.containsKey("resources") ? StageResourceCatalog.resourceIds(node.get("resources")) : List.of();
    }

    /**
     * 声明和固定资源逐节点对应；历史读取不借用当前启用版本，也不补写旧快照字段。
     */
    private void requireResourceBindings(Map<String, Object> snapshot) {
        Map<String, Object> normalized;
        try { normalized = WorkflowDsl.normalizeStored(map(snapshot, "dsl")); }
        catch (ApiException exception) { throw new ApiException(409, "任务固定流程结构不完整，请保留原内容核对"); }
        if (!(snapshot.get("bindings") instanceof List<?> values) || values.size() > 64) throw new ApiException(409, "任务固定节点绑定不完整");
        Map<String, Map<String, Object>> nodes = WorkflowDsl.byId(objects(normalized.get("nodes")));
        Set<String> bound = new HashSet<>();
        for (Object value : values) {
            if (!(value instanceof Map<?, ?> record) || !(record.get("nodeId") instanceof String nodeId)
                    || !bound.add(nodeId) || !nodes.containsKey(nodeId)) throw new ApiException(409, "任务固定节点绑定重复或归属无效");
            Map<String, Object> binding = map(record);
            List<String> declared = resources(nodes.get(nodeId));
            if (declared.isEmpty()) {
                if (binding.containsKey("resources") || binding.containsKey("resourceScope")) throw new ApiException(409, "无声明节点不能附加阶段资源绑定");
                continue;
            }
            if (!"WORKFLOW_NODE_ATTEMPT".equals(binding.get("resourceScope"))) throw new ApiException(409, "阶段资源预约范围不完整");
            String projectId;
            try { projectId = requiredText(snapshot, "projectId", 100); }
            catch (ApiException exception) { throw new ApiException(409, "阶段资源缺少原任务项目范围"); }
            List<Map<String, Object>> fixed = stageResources.checkedBindings(binding.get("resources"), projectId);
            if (!declared.equals(fixed.stream().map(resource -> str(resource, "id")).toList())) throw new ApiException(409, "阶段资源声明与原固定绑定不符");
        }
        if (!bound.equals(nodes.keySet())) throw new ApiException(409, "任务固定流程缺少原节点绑定");
    }

    private static void validActor(Map<String, Object> actor) {
        if (!(actor.get("id") instanceof String id) || !id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")
                || !(actor.get("version") instanceof Number version) || version.doubleValue() != version.intValue() || version.intValue() < 1
                || !(actor.get("maxCalls") instanceof Number calls) || calls.doubleValue() != calls.intValue() || calls.intValue() < 1 || calls.intValue() > 1000
                || !(actor.get("enabled") instanceof Boolean) || !(actor.get("projectId") instanceof String) || !(actor.get("routeId") instanceof String)
                || !(actor.get("scope") instanceof List<?> scope) || scope.isEmpty()) throw new ApiException(409, "Workflow 固定职责身份或限制不完整");
        try {
            requiredText(actor, "name", 160); requiredText(actor, "role", 64); requiredText(actor, "instructions", 24000);
            AgentPermissions.capabilities(actor.get("capabilities")); AgentPermissions.scope(actor.get("scope"));
        } catch (ApiException exception) { throw new ApiException(409, "Workflow 固定职责内容或范围不完整"); }
    }

    private static int expected(Map<String, Object> input, int fallback) {
        if (!input.containsKey("expectedVersion") && fallback >= 0) return fallback;
        if (!(input.get("expectedVersion") instanceof Number number) || !Double.isFinite(number.doubleValue())
                || number.doubleValue() != number.longValue() || number.longValue() < 0 || number.longValue() >= Integer.MAX_VALUE) throw new ApiException(400, "expectedVersion 必须为非负整数");
        return number.intValue();
    }

    private static String identifier(Map<String, Object> input, String key) {
        String value = requiredText(input, key, 100);
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")) throw new ApiException(400, key + " 身份格式无效");
        return value;
    }

    private static String requiredText(Map<String, Object> input, String key, int maximum) {
        if (!(input.get(key) instanceof String value) || value.isBlank() || value.length() > maximum || value.indexOf('\0') >= 0) throw new ApiException(400, key + " 必须为有效文字");
        return value.trim();
    }
}
