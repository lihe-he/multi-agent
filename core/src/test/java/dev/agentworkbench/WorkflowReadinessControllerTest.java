package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 使用真实控制器、目录与 SQLite 验证路由检查的 HTTP 边界；不启动 Worker 或模型请求。
 */
class WorkflowReadinessControllerTest {
    private static final String TOKEN = "workflow-readiness-http-fixture-token-over-24-characters";
    private static final List<String> PATHS = List.of("/api/workflows/readiness", "/api/tasks/task/workflow-readiness");
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private ExecutionStore store;
    private WorkbenchCatalog catalog;
    private WorkbenchEngine engine;
    private WorkspaceRuntime runtime;
    private ResourceManager resources;
    private ConfigurableApplicationContext application;
    private McpAccessRegistry grants;
    private MockMvc mvc;
    private Map<String, Object> selection;
    private Map<String, Object> originalTask;
    private long originalEvent;

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(mapper, directory.toString());
        engine = mock(WorkbenchEngine.class); runtime = mock(WorkspaceRuntime.class); resources = mock(ResourceManager.class);
        application = mock(ConfigurableApplicationContext.class); grants = new McpAccessRegistry();
        PlanValidator validator = new PlanValidator(); catalog = new WorkbenchCatalog(store, runtime, validator);
        catalog.defaults();
        store.put("project", obj("id", "one")); store.put("project", obj("id", "two"));
        Map<String, Object> rootRoute = route("root", 1), otherRoute = route("other", 3);
        store.put("route", rootRoute); store.put("route", otherRoute);
        for (String actorId : List.of("agent", "alternate")) store.put("agentDefinition", obj("id", actorId, "version", 1,
            "projectId", "", "routeId", actorId.equals("agent") ? "" : "other", "name", actorId, "role", "researcher",
            "instructions", "Inspect assigned source", "capabilities", List.of("read", "search"), "scope", List.of("src/**"), "maxCalls", 2, "enabled", true));
        Map<String, Object> source = WorkflowDslTest.node("source", List.of()); source.put("inputs", List.of("goal", "context"));
        Map<String, Object> consumer = WorkflowDslTest.node("consumer", List.of("source"));
        consumer.putAll(obj("definitionId", "alternate", "inputs", List.of("source:result", "contract")));
        Map<String, Object> version = map(catalog.workflows().save(obj("name", "HTTP readiness", "projectId", "one",
            "dsl", WorkflowDslTest.graph(List.of(source, consumer)))), "version");
        selection = obj("definitionId", version.get("definitionId"), "version", version.get("version"), "digest", version.get("digest"));
        store.put("task", obj("id", "task", "projectId", "one", "routeSnapshot", rootRoute, "locks", obj(), "goal", "private task goal",
            "context", List.of(obj("content", "private task context")), "budget", obj("usedCalls", 2, "reserveCalls", 1),
            "contract", obj("permissions", List.of("read", "search"), "scope", List.of("src/**"), "acceptance", List.of("private task contract"))));
        originalTask = store.get("task", "task"); originalEvent = store.latestEvent();
        mvc = MockMvcBuilders.standaloneSetup(new WorkbenchController(store, catalog, engine, runtime, resources, validator, mapper, application))
            .setControllerAdvice(new ApiErrors()).addFilters(new LocalAccessFilter(TOKEN, grants)).build();
    }

    @AfterEach
    void close() throws Exception { if (store != null) store.close(); }

    private Map<String, Object> route(String routeId, int version) {
        return obj("id", routeId, "version", version, "name", routeId + " route", "engine", "API", "enabled", true,
            "provider", routeId + " provider", "model", routeId + " model v" + version, "baseUrl", "http://127.0.0.1:18999/v1", "apiKey", "private route credential");
    }

    private Map<String, Object> draft() { return obj("projectId", "one", "routeId", "root", "locks", obj(), "selection", selection); }

    private void addNativeRoute() {
        Map<String, Object> route = route("native", 4);
        route.putAll(obj("engine", "CLAUDE", "executable", "private executable"));
        store.put("route", route);
    }

    private void selectNativeImplementation() {
        addNativeRoute();
        Map<String, Object> actor = store.get("agentDefinition", "agent");
        actor.putAll(obj("id", "implementer", "scope", List.of("**"), "capabilities", List.of("read", "search", "write", "verify", "delegate")));
        store.put("agentDefinition", actor);
        Map<String, Object> node = WorkflowDslTest.node("implement", List.of());
        node.putAll(obj("kind", "IMPLEMENT", "definitionId", actor.get("id"), "scope", actor.get("scope"), "permissions", actor.get("capabilities")));
        Map<String, Object> version = map(catalog.workflows().save(obj("name", "Native HTTP", "dsl", WorkflowDslTest.graph(List.of(node)))), "version");
        selection = obj("definitionId", version.get("definitionId"), "version", version.get("version"), "digest", version.get("digest"),
            "nodeRouteIds", obj("implement", "native"));
        originalEvent = store.latestEvent();
    }

    private MockHttpServletRequestBuilder local(MockHttpServletRequestBuilder request) {
        return request.with(value -> { value.setRemoteAddr("127.0.0.1"); return value; });
    }

    private MockHttpServletRequestBuilder authenticated(String path, Object body) throws Exception {
        return local(post(path)).header("Authorization", "Bearer " + TOKEN).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(body));
    }

    private void assertNoExecutionWrites() {
        assertEquals(originalTask, store.get("task", "task")); assertEquals(originalEvent, store.latestEvent());
        for (String kind : List.of("operation", "teamOperation", "modelRequest", "agentRun", "workflowRun", "workflowNodeAttempt", "taskExecution", "workerLease"))
            assertTrue(store.list(kind).isEmpty(), kind + " must remain empty after readiness");
        verifyNoInteractions(engine, runtime, resources, application);
    }

    @Test
    void bothPostMappingsRequireTheCoreBearerAndRejectProjectScopedMcpTokens() throws Exception {
        String scoped = str(grants.issue("one"), "token");
        for (String path : PATHS) {
            Object body = path.equals(PATHS.getFirst()) ? draft() : selection;
            mvc.perform(local(post(path)).param("token", TOKEN).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(body)))
                .andExpect(status().isUnauthorized()).andExpect(header().string("Cache-Control", "no-store"));
            mvc.perform(local(post(path)).header("Authorization", "Bearer " + scoped).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(body)))
                .andExpect(status().isUnauthorized());
        }
        assertNoExecutionWrites();
    }

    @Test
    void remotePeersAndArbitraryOriginsCannotInspectEitherReadinessMapping() throws Exception {
        for (String path : PATHS) {
            Object body = path.equals(PATHS.getFirst()) ? draft() : selection;
            mvc.perform(authenticated(path, body).header("Origin", "https://other.example")).andExpect(status().isForbidden());
            mvc.perform(authenticated(path, body).with(request -> { request.setRemoteAddr("192.0.2.1"); return request; })).andExpect(status().isForbidden());
        }
        assertNoExecutionWrites();
    }

    @Test
    void authenticatedJsonShowsExactRecipientsAndDeclaredInputsWithoutExecutionOrPrivateContent() throws Exception {
        for (String path : PATHS) {
            String json = mvc.perform(authenticated(path, path.equals(PATHS.getFirst()) ? draft() : selection)).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.rootRoute.id").value("root")).andExpect(jsonPath("$.rootRoute.version").value(1))
                .andExpect(jsonPath("$.nodes[0].route.model").value("root model v1")).andExpect(jsonPath("$.nodes[0].inputs[0]").value("goal"))
                .andExpect(jsonPath("$.nodes[0].rootInputs[1]").value("context")).andExpect(jsonPath("$.nodes[1].inputs[0]").value("source:result"))
                .andExpect(jsonPath("$.nodes[1].rootInputs[0]").value("contract")).andExpect(jsonPath("$.nodes[1].route.id").value("other"))
                .andExpect(jsonPath("$.extraRoutes[0].version").value(3)).andExpect(jsonPath("$.extraRoutes[0].provider").value("other provider"))
                .andExpect(jsonPath("$.blockers").isEmpty()).andExpect(jsonPath("$.rootRoute.apiKey").doesNotExist()).andReturn().getResponse().getContentAsString();
            for (String secret : List.of("private task goal", "private task context", "private task contract", "private route credential")) assertFalse(json.contains(secret));
        }
        assertNoExecutionWrites();
    }

    @Test
    void taskMappingUsesItsFixedRootRevisionWhileDraftMappingUsesCurrentRoute() throws Exception {
        store.put("route", route("root", 2)); originalEvent = store.latestEvent();
        mvc.perform(authenticated(PATHS.get(1), selection)).andExpect(status().isOk()).andExpect(jsonPath("$.rootRoute.version").value(1))
            .andExpect(jsonPath("$.nodes[0].route.model").value("root model v1"));
        mvc.perform(authenticated(PATHS.getFirst(), draft())).andExpect(status().isOk()).andExpect(jsonPath("$.rootRoute.version").value(2))
            .andExpect(jsonPath("$.nodes[0].route.model").value("root model v2"));
        assertNoExecutionWrites();
    }

    @Test
    void draftUsesItsRequestedScopeAndTaskReadinessOnlyUsesTheStoredContract() throws Exception {
        selectNativeImplementation();
        byte[] response = mvc.perform(authenticated(PATHS.getFirst(), draft())).andExpect(status().isOk())
            .andExpect(jsonPath("$.nodes[0].nativeRouteSelectable").value(true)).andExpect(jsonPath("$.nodes[0].nativeRouteNote").isString())
            .andExpect(jsonPath("$.nodes[0].route.engine").value("CLAUDE")).andExpect(jsonPath("$.nodes[0].route.executable").doesNotExist())
            .andExpect(jsonPath("$.extraRoutes[0].id").value("native")).andExpect(jsonPath("$.extraRoutes[0].apiKey").doesNotExist())
            .andExpect(jsonPath("$.blockers").isEmpty()).andReturn().getResponse().getContentAsByteArray();
        String digest = mapper.readTree(response).get("nodeRouteDigest").asText();
        assertTrue(digest.matches("[0-9a-f]{64}"));
        Map<String, Object> body = draft();
        for (List<String> scope : List.of(List.<String>of(), List.of("**"))) {
            body.put("scope", scope);
            mvc.perform(authenticated(PATHS.getFirst(), body)).andExpect(status().isOk()).andExpect(jsonPath("$.nodeRouteDigest").value(digest));
        }
        body.put("scope", List.of("src/**"));
        mvc.perform(authenticated(PATHS.getFirst(), body)).andExpect(status().isOk())
            .andExpect(jsonPath("$.nodes[0].nativeRouteSelectable").value(false)).andExpect(jsonPath("$.blockers").isNotEmpty());
        mvc.perform(authenticated(PATHS.getLast(), selection)).andExpect(status().isOk())
            .andExpect(jsonPath("$.nodes[0].nativeRouteSelectable").value(false)).andExpect(jsonPath("$.blockers").isNotEmpty());
        Map<String, Object> override = new LinkedHashMap<>(selection);
        override.put("scope", List.of("**"));
        mvc.perform(authenticated(PATHS.getLast(), override)).andExpect(status().isBadRequest());
        for (Object invalid : List.of("**", List.of(1), List.of("../other"), List.of(""))) {
            body.put("scope", invalid);
            mvc.perform(authenticated(PATHS.getFirst(), body)).andExpect(status().isBadRequest());
        }
        assertNoExecutionWrites();
        map(originalTask, "contract").putAll(obj("scope", List.of("**"), "permissions", List.of("read", "search", "write", "verify")));
        store.put("task", originalTask);
        originalEvent = store.latestEvent();
        mvc.perform(authenticated(PATHS.getLast(), selection)).andExpect(status().isOk()).andExpect(jsonPath("$.nodeRouteDigest").value(digest))
            .andExpect(jsonPath("$.nodes[0].nativeRouteSelectable").value(true)).andExpect(jsonPath("$.blockers").isEmpty());
        Map<String, Object> confirmed = new LinkedHashMap<>(selection);
        confirmed.putAll(obj("rootRouteVersion", 1, "allowedRouteVersions", obj("native", 4), "nodeRouteDigest", digest));
        assertDoesNotThrow(() -> catalog.workflows().snapshot(store.get("task", "task"), confirmed));
        mvc.perform(authenticated(PATHS.getLast(), confirmed)).andExpect(status().isBadRequest());
        assertNoExecutionWrites();
    }

    @Test
    void nativeNodeRechecksProjectBeforeQueueAndDuringSessionWhileKeepingItsPinnedActor() throws Exception {
        selectNativeImplementation();
        Map<String, Object> task = store.get("task", "task");
        map(task, "contract").putAll(obj("scope", List.of("**"), "permissions", List.of("read", "search", "write"), "confirmed", true));
        map(task, "budget").put("maxCalls", 12);
        task.put("state", "RUNNING");
        Map<String, Object> preview = catalog.workflows().readiness(task, selection);
        Map<String, Object> confirmed = new LinkedHashMap<>(selection);
        confirmed.putAll(obj("rootRouteVersion", 1, "allowedRouteVersions", obj("native", 4), "nodeRouteDigest", preview.get("nodeRouteDigest")));
        Map<String, Object> workflow = catalog.workflows().snapshot(task, confirmed);
        task.put("workflow", workflow);
        store.put("task", task);
        WorkflowLedger ledger = new WorkflowLedger(store, catalog.workflows(), mapper);
        String workflowId = str(ledger.start("task", "baseline"), "id");
        store.put("operation", obj("id", "prepare", "taskId", "task", "kind", "WORKFLOW_ROOT_SNAPSHOT", "state", "ACKNOWLEDGED"));
        ledger.prepared(workflowId, "base-copy", "baseline", "prepare");
        Map<String, Object> node = objects(map(workflow, "dsl").get("nodes")).getFirst();
        Map<String, Object> actor = store.get("agentDefinition", "implementer");
        actor.putAll(obj("version", 2, "projectId", "two", "instructions", "New instructions"));
        store.put("agentDefinition", actor);
        mvc.perform(authenticated(PATHS.getLast(), selection)).andExpect(status().isOk())
            .andExpect(jsonPath("$.nodes[0].nativeRouteSelectable").value(false)).andExpect(jsonPath("$.blockers").isNotEmpty());
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.queue(workflowId, node, List.of())).status());
        assertTrue(store.list("workflowNodeAttempt").isEmpty());
        assertTrue(store.list("agentRun").isEmpty());

        actor.putAll(obj("version", 3, "projectId", "one"));
        store.put("agentDefinition", actor);
        Map<String, Object> attempt = ledger.queue(workflowId, node, List.of());
        assertEquals(1, attempt.get("definitionVersion"));
        Map<String, Object> binding = catalog.workflows().binding(map(store.get("task", "task"), "workflow"), "implement");
        assertEquals("Inspect assigned source", map(binding, "actor").get("instructions"));
        ExecutionWorker worker = mock(ExecutionWorker.class);
        when(worker.current("task")).thenReturn(true);
        try (var workers = Executors.newSingleThreadExecutor()) {
            TeamCoordinator.Session session = new TeamCoordinator(store, catalog, runtime, resources, mapper, null, workers, worker)
                .session("task", str(attempt, "agentRunId"), "node-copy", map(binding, "routeSnapshot"), () -> false);
            assertDoesNotThrow(session::checkCurrent);
            actor.putAll(obj("version", 4, "projectId", "two"));
            store.put("agentDefinition", actor);
            assertTrue(session.stopRequested());
            assertThrows(CancellationException.class, session::checkCurrent);
            assertThrows(CancellationException.class, session::acquireModel);
        }
        assertTrue(store.list("modelRequest").isEmpty());
        assertEquals(2, map(store.get("task", "task"), "budget").get("usedCalls"));
        verifyNoInteractions(resources, runtime);
    }

    @Test
    void createBuiltinTaskRequiresConfirmedRoutesAndNarrowsOnlyTheNativeNodeWithDelegationAndMcp() throws Exception {
        addNativeRoute();
        store.put("project", obj("id", "one", "name", "HTTP fixture", "path", directory.toString()));
        Map<String, Object> version = catalog.workflows().version(WorkflowTemplates.id("LEAD"), 2);
        selection = obj("definitionId", version.get("definitionId"), "version", version.get("version"), "digest", version.get("digest"),
            "nodeRouteIds", obj("implement", "native"));
        Map<String, Object> preview = draft();
        preview.put("scope", List.of("."));
        byte[] response = mvc.perform(authenticated(PATHS.getFirst(), preview)).andExpect(status().isOk())
            .andExpect(jsonPath("$.nodes[1].nativeRouteSelectable").value(true)).andExpect(jsonPath("$.blockers").isEmpty())
            .andReturn().getResponse().getContentAsByteArray();
        Map<String, Object> confirmed = new LinkedHashMap<>(selection);
        confirmed.putAll(obj("rootRouteVersion", 1, "allowedRouteVersions", obj("native", 4)));
        Map<String, Object> contract = obj("scope", List.of("."), "acceptance", List.of("Tests pass"), "commands", List.of("run tests"));
        store.put("mcpServer", obj("id", "server", "name", "Fixture", "identity", "fixture", "version", 1, "enabled", true,
            "projectIds", List.of("one"), "allowedTools", List.of("report"), "health", "AVAILABLE",
            "discovery", obj("definitionVersion", "v1", "tools", List.of(obj("name", "report", "inputSchema", obj("type", "object"))))));
        Map<String, Object> action = obj("serverId", "server", "name", "report", "configVersion", 1, "definitionVersion", "v1", "fixedArguments", obj());
        Map<String, Object> collaboration = obj("enabled", true, "definitionIds", List.of("agent-research", "agent-developer", "agent-reviewer"),
            "definitionVersions", obj("agent-research", 1, "agent-developer", 1, "agent-reviewer", 1));
        Map<String, Object> body = obj("projectId", "one", "routeId", "root", "title", "Native task", "goal", "Implement the agreed changes",
            "contract", contract, "workflow", confirmed, "collaboration", collaboration, "mcpBindings", List.of(action));
        mvc.perform(authenticated("/api/tasks", body)).andExpect(status().isConflict());
        confirmed.put("nodeRouteDigest", mapper.readTree(response).get("nodeRouteDigest").asText());
        confirmed.remove("allowedRouteVersions");
        mvc.perform(authenticated("/api/tasks", body)).andExpect(status().isForbidden());
        confirmed.put("allowedRouteVersions", obj("native", 4));
        contract.put("scope", List.of("src/**"));
        mvc.perform(authenticated("/api/tasks", body)).andExpect(status().isConflict());
        assertEquals(List.of(originalTask), store.list("task"));
        contract.put("scope", List.of("."));
        byte[] result = mvc.perform(authenticated("/api/tasks", body)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("DRAFT"))
            .andExpect(jsonPath("$.workflow.bindings[1].routeSnapshot.id").value("native"))
            .andExpect(jsonPath("$.workflow.bindings[1].routeSnapshot.version").value(4))
            .andExpect(jsonPath("$.plan[2].kind").value("VERIFY")).andReturn().getResponse().getContentAsByteArray();
        Map<String, Object> saved = store.get("task", mapper.readTree(result).get("id").asText());
        assertEquals(true, map(saved, "collaboration").get("enabled"));
        assertEquals("report", objects(map(saved, "mcpAuthorization").get("bindings")).getFirst().get("name"));
        assertTrue(strings(map(saved, "contract").get("permissions")).containsAll(List.of("delegate", "mcp", "verify")));
        Map<String, Object> workflow = map(saved, "workflow");
        assertEquals(version.get("dsl"), workflow.get("dsl"));
        assertEquals(version.get("agentDefinitions"), workflow.get("agentDefinitions"));
        Map<String, Object> analysis = catalog.workflows().binding(workflow, "analysis");
        assertEquals("API", map(analysis, "routeSnapshot").get("engine"));
        assertEquals(List.of("delegate", "read", "search"), map(analysis, "permissions").get("capabilities"));
        Map<String, Object> binding = catalog.workflows().binding(workflow, "implement");
        assertTrue(strings(map(binding, "actor").get("capabilities")).containsAll(List.of("delegate", "mcp", "verify")));
        assertEquals(List.of("read", "search", "write"), map(binding, "permissions").get("capabilities"));
        assertEquals(contract.get("commands"), map(saved, "contract").get("commands"));
        mvc.perform(authenticated("/api/tasks/" + saved.get("id") + "/workflow-readiness", selection)).andExpect(status().isOk())
            .andExpect(jsonPath("$.nodeRouteDigest").value(confirmed.get("nodeRouteDigest"))).andExpect(jsonPath("$.blockers").isEmpty());
        assertTrue(store.list("modelRequest").isEmpty());
        assertTrue(store.list("workflowRun").isEmpty());
        verifyNoInteractions(engine, runtime, resources, application);
    }

    @Test
    void malformedJsonAndInvalidSelectionTypesRemainClientErrorsOnBothMappings() throws Exception {
        for (String path : PATHS) {
            for (String body : List.of("[]", "{", "null", "\"not an object\"")) mvc.perform(local(post(path)).header("Authorization", "Bearer " + TOKEN)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
            for (Object version : List.of("1", 1.5, true, 0)) {
                Map<String, Object> invalid = new java.util.LinkedHashMap<>(selection); invalid.put("version", version);
                Object body = path.equals(PATHS.getFirst()) ? obj("projectId", "one", "routeId", "root", "selection", invalid) : invalid;
                mvc.perform(authenticated(path, body)).andExpect(status().isBadRequest());
            }
            Map<String, Object> missingDigest = new java.util.LinkedHashMap<>(selection); missingDigest.remove("digest");
            Object body = path.equals(PATHS.getFirst()) ? obj("projectId", "one", "routeId", "root", "selection", missingDigest) : missingDigest;
            mvc.perform(authenticated(path, body)).andExpect(status().isBadRequest());
        }
        assertNoExecutionWrites();
    }

    @Test
    void projectAndDigestBoundariesRejectCallerOverridesWithoutChangingStoredTask() throws Exception {
        Map<String, Object> wrongProject = draft(); wrongProject.put("projectId", "two");
        mvc.perform(authenticated(PATHS.getFirst(), wrongProject)).andExpect(status().isForbidden());
        Map<String, Object> override = new java.util.LinkedHashMap<>(selection); override.put("projectId", "two"); override.put("routeId", "other");
        mvc.perform(authenticated(PATHS.get(1), override)).andExpect(status().isBadRequest());
        Map<String, Object> stale = new java.util.LinkedHashMap<>(selection); stale.put("digest", "0".repeat(64));
        mvc.perform(authenticated(PATHS.get(1), stale)).andExpect(status().isConflict());
        mvc.perform(authenticated(PATHS.getFirst(), obj("projectId", "one", "routeId", "root", "selection", stale))).andExpect(status().isConflict());
        mvc.perform(authenticated("/api/tasks/missing/workflow-readiness", selection)).andExpect(status().isNotFound());
        Map<String, Object> unknown = draft(); unknown.put("goal", "caller injection");
        mvc.perform(authenticated(PATHS.getFirst(), unknown)).andExpect(status().isBadRequest());
        assertNoExecutionWrites();
    }
}
