package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TaskQueryPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 使用真实公共检索控制器和本机过滤器验证查询路由的认证边界。
 */
class PublicQueryRouteTest {
    private static final String TOKEN = "public-query-http-fixture-token-over-24-characters";
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private ExecutionStore store;
    private WorkspaceRuntime runtime;
    private Path source;
    private PublicQueryService publicQueries;
    private MockMvc mvc;
    private MockMvc unfiltered;
    private McpAccessRegistry grants;
    private boolean gitInitialized;

    @BeforeEach
    void open() throws Exception {
        source = Files.createDirectories(directory.resolve("project")).toRealPath();
        Files.writeString(source.resolve("main.ts"), "needle one\nNEEDLE two\nneedle three\n");
        Path data = Files.createDirectories(directory.resolve("data")).toRealPath();
        store = new ExecutionStore(mapper, data.toString());
        runtime = new WorkspaceRuntime(mapper, data.toString());
        store.put("executionNode", obj("id", "node-a", "version", 1, "enabled", true));
        store.put("repositoryBinding", obj("id", "binding-a", "version", 1, "enabled", true,
            "projectId", "project-a", "executionNodeId", "node-a", "path", source.toString()));
        store.put("project", obj("id", "project-a", "path", source.toString(), "repositoryBindingId", "binding-a", "enabled", true));
        PlanValidator validator = new PlanValidator();
        WorkbenchCatalog catalog = mock(WorkbenchCatalog.class);
        grants = new McpAccessRegistry();
        publicQueries = new PublicQueryService(store, runtime);
        WorkbenchController controller = controller(catalog, validator);
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiErrors()).addFilters(new LocalAccessFilter(TOKEN, grants)).build();
        unfiltered = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiErrors()).build();
    }

    @AfterEach
    void close() throws Exception {
        if (publicQueries != null) publicQueries.close();
        if (store != null) store.close();
    }

    private WorkbenchController controller(WorkbenchCatalog catalog, PlanValidator validator) {
        return new WorkbenchController(store, catalog, mock(WorkbenchEngine.class), runtime,
            mock(ResourceManager.class), validator, mapper, mock(ConfigurableApplicationContext.class), publicQueries);
    }

    private void rebuildControllers() {
        WorkbenchCatalog catalog = mock(WorkbenchCatalog.class);
        PlanValidator validator = new PlanValidator();
        WorkbenchController controller = controller(catalog, validator);
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiErrors())
            .addFilters(new LocalAccessFilter(TOKEN, grants)).build();
        unfiltered = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiErrors()).build();
    }

    private MockHttpServletRequestBuilder local(MockHttpServletRequestBuilder request) {
        return request.with(value -> { value.setRemoteAddr("127.0.0.1"); return value; });
    }

    private MockHttpServletRequestBuilder desktop(MockHttpServletRequestBuilder request) {
        return local(request).header("Authorization", "Bearer " + TOKEN);
    }

    private byte[] body(String requestId, String query, int limit) throws Exception {
        return mapper.writeValueAsBytes(obj("requestId", requestId,
            "condition", QueryCondition.keyword(query, List.of(QueryCondition.SourceKind.PROJECT_FILES), limit).toMap()));
    }

    @Test
    void followupRoutesRequireDesktopAuthorityAndClosedInput() throws Exception {
        String projectPath = "/api/projects/project-a/queries/missing-query/followups";
        String request = mapper.writeValueAsString(obj("requestId", "followup-route-id", "operation", "definition", "candidateId", "candidate", "limit", 100));
        mvc.perform(local(post(projectPath)).contentType("application/json").content(request)).andExpect(status().isUnauthorized());
        unfiltered.perform(local(post(projectPath)).contentType("application/json").content(request)).andExpect(status().isForbidden());
        mvc.perform(desktop(post(projectPath)).contentType("application/json").content(request)).andExpect(status().isNotFound());
        mvc.perform(desktop(post(projectPath + "/async")).contentType("application/json").content(request)).andExpect(status().isNotFound());
        String forged = mapper.writeValueAsString(obj("requestId", "followup-route-id", "operation", "definition", "candidateId", "candidate", "limit", 100, "path", "secret.ts"));
        mvc.perform(desktop(post(projectPath)).contentType("application/json").content(forged)).andExpect(status().isBadRequest());
        mvc.perform(desktop(post("/api/tasks/missing-task/queries/missing-query/followups")).contentType("application/json").content(request)).andExpect(status().isNotFound());
        mvc.perform(desktop(post("/api/tasks/missing-task/queries/missing-query/followups/async")).contentType("application/json").content(request)).andExpect(status().isNotFound());
    }

    @Test
    void desktopBearerReachesQueryRouteAndResponseOmitsAbsoluteSourcePaths() throws Exception {
        String content = mvc.perform(desktop(post("/api/projects/project-a/queries"))
                .contentType(MediaType.APPLICATION_JSON).content(body("route-query-01", "needle", 3)))
            .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.query.status").value("COMPLETED"))
            .andExpect(jsonPath("$.page.candidates").isArray())
            .andReturn().getResponse().getContentAsString();
        org.junit.jupiter.api.Assertions.assertFalse(content.contains(directory.toString()));
        String queryId = str(map(mapper.readValue(content, Map.class), "query"), "id");
        mvc.perform(desktop(get("/api/projects/project-a/queries/" + queryId)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.query.id").value(queryId));
        mvc.perform(desktop(get("/api/projects/project-a/queries/" + queryId + "/candidates"))
                .param("afterOrdinal", "0").param("limit", "2"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.page.candidates").isArray())
            .andExpect(jsonPath("$.page.candidates.length()").value(2));
    }

    @Test
    void projectScopedMcpTokenCannotUseDesktopQueryMappings() throws Exception {
        String scoped = str(grants.issue("project-a"), "token");
        mvc.perform(local(post("/api/projects/project-a/queries")).header("Authorization", "Bearer " + scoped)
                .contentType(MediaType.APPLICATION_JSON).content(body("route-mcp-01", "needle", 3)))
            .andExpect(status().isUnauthorized());
        mvc.perform(local(get("/api/projects/project-a/queries/missing")).header("Authorization", "Bearer " + scoped))
            .andExpect(status().isUnauthorized());
        mvc.perform(local(post("/api/projects/project-a/queries/missing/cancel")).param("expectedRevision", "1")
                .header("Authorization", "Bearer " + scoped))
            .andExpect(status().isUnauthorized());
        mvc.perform(local(post("/api/projects/project-a/queries/async")).header("Authorization", "Bearer " + scoped)
                .contentType(MediaType.APPLICATION_JSON).content(body("route-mcp-async-01", "needle", 3)))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void missingHeaderAndQueryParameterTokenCannotReachQueryMappings() throws Exception {
        mvc.perform(local(post("/api/projects/project-a/queries")).param("token", TOKEN)
                .contentType(MediaType.APPLICATION_JSON).content(body("route-query-02", "needle", 3)))
            .andExpect(status().isUnauthorized());
        mvc.perform(local(get("/api/projects/project-a/queries/missing")))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void controllerRefusesRequestsWithoutFilterIssuedSubject() throws Exception {
        unfiltered.perform(local(post("/api/projects/project-a/queries")).contentType(MediaType.APPLICATION_JSON)
                .content(body("route-query-03", "needle", 3)))
            .andExpect(status().isForbidden());
        unfiltered.perform(local(get("/api/projects/project-a/queries/missing/candidates")))
            .andExpect(status().isForbidden());
        org.junit.jupiter.api.Assertions.assertNull(store.retrievalQueryForRequest("project-a", "route-query-03"));
    }

    @Test
    void desktopBearerCanCreateAndPollAsynchronousQuery() throws Exception {
        String accepted = mvc.perform(desktop(post("/api/projects/project-a/queries/async"))
                .contentType(MediaType.APPLICATION_JSON).content(body("route-query-async-01", "needle", 3)))
            .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.query.status").value("QUEUED"))
            .andReturn().getResponse().getContentAsString();
        String queryId = str(map(mapper.readValue(accepted, Map.class), "query"), "id");
        Map<String, Object> completed = awaitQuery(queryId, Set.of("COMPLETED", "PARTIAL", "FAILED", "INTERRUPTED", "CANCELLED"));
        org.junit.jupiter.api.Assertions.assertEquals("COMPLETED", str(completed, "status"));
        mvc.perform(desktop(get("/api/projects/project-a/queries/" + queryId)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.query.id").value(queryId))
            .andExpect(jsonPath("$.query.status").value("COMPLETED"));
        mvc.perform(desktop(get("/api/projects/project-a/queries/" + queryId + "/candidates"))
                .param("afterOrdinal", "0").param("limit", "3"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.page.candidates.length()" ).value(3));
    }

    @Test
    void desktopCancelRouteChecksRevisionAndWinsCapturePublicationRace() throws Exception {
        CountDownLatch reading = new CountDownLatch(1), releaseRead = new CountDownLatch(1);
        publicQueries.close();
        publicQueries = new PublicQueryService(store, QueryAuthorities.host(store, runtime),
            new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
                @Override public void beforeRead(String relativePath) throws IOException {
                    reading.countDown();
                    try {
                        if (!releaseRead.await(8, TimeUnit.SECONDS)) throw new IOException("route capture release timed out");
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IOException("route capture interrupted", exception);
                    }
                }
            }));
        rebuildControllers();
        try {
            String accepted = mvc.perform(desktop(post("/api/projects/project-a/queries/async"))
                    .contentType(MediaType.APPLICATION_JSON).content(body("route-query-cancel-01", "needle", 3)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            String queryId = str(map(mapper.readValue(accepted, Map.class), "query"), "id");
            org.junit.jupiter.api.Assertions.assertTrue(reading.await(5, TimeUnit.SECONDS));
            Map<String, Object> capturing = currentQuery(queryId);
            org.junit.jupiter.api.Assertions.assertEquals("CAPTURING", str(capturing, "status"));
            long revision = ((Number) capturing.get("revision")).longValue();

            mvc.perform(desktop(post("/api/projects/project-a/queries/" + queryId + "/cancel")
                    .param("expectedRevision", Long.toString(revision - 1))))
                .andExpect(status().isConflict());
            org.junit.jupiter.api.Assertions.assertEquals("CAPTURING", str(currentQuery(queryId), "status"));

            String cancellation = mvc.perform(desktop(post("/api/projects/project-a/queries/" + queryId + "/cancel")
                    .param("expectedRevision", Long.toString(revision))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.cancellationRequested").value(true))
                .andExpect(jsonPath("$.query.status").value("CANCEL_REQUESTED"))
                .andReturn().getResponse().getContentAsString();
            org.junit.jupiter.api.Assertions.assertFalse(cancellation.contains(directory.toString()));
            releaseRead.countDown();
            Map<String, Object> cancelled = awaitQuery(queryId, Set.of("CANCELLED", "FAILED", "INTERRUPTED", "COMPLETED", "PARTIAL"));
            org.junit.jupiter.api.Assertions.assertEquals("CANCELLED", str(cancelled, "status"));
            org.junit.jupiter.api.Assertions.assertTrue(objects(store.retrievalCandidatePage(queryId, 0, 10).get("candidates")).isEmpty());
        } finally {
            releaseRead.countDown();
        }
    }

    @Test
    void taskRoutesUseTaskWorkspaceAuthorityAcrossSyncAsyncReadAndCancel() throws Exception {
        String taskA = prepareTask("task-a");
        String taskB = prepareTask("task-b");
        byte[] request = taskBody("route-task-query-01");
        String created = mvc.perform(desktop(post("/api/tasks/" + taskA + "/queries"))
                .contentType(MediaType.APPLICATION_JSON).content(request))
            .andExpect(status().isOk()).andExpect(jsonPath("$.query.status").value("COMPLETED"))
            .andExpect(jsonPath("$.query.taskId").value(taskA)).andExpect(jsonPath("$.page.candidates.length()") .value(1))
            .andReturn().getResponse().getContentAsString();
        String queryId = str(map(mapper.readValue(created, Map.class), "query"), "id");
        org.junit.jupiter.api.Assertions.assertFalse(created.contains(directory.toString()));
        mvc.perform(desktop(get("/api/tasks/" + taskA + "/queries/" + queryId)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.query.taskId").value(taskA));
        mvc.perform(desktop(get("/api/tasks/" + taskA + "/queries/" + queryId + "/candidates"))
                .param("afterOrdinal", "0").param("limit", "10"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.page.candidates.length()").value(1))
            .andExpect(jsonPath("$.page.candidates[0].attribution.sourceKind").value("TASK_WORKSPACE"));
        mvc.perform(desktop(get("/api/tasks/" + taskB + "/queries/" + queryId)))
            .andExpect(status().isNotFound());

        String queued = mvc.perform(desktop(post("/api/tasks/" + taskA + "/queries/async"))
                .contentType(MediaType.APPLICATION_JSON).content(taskBody("route-task-query-async-01")))
            .andExpect(status().isOk()).andExpect(jsonPath("$.query.taskId").value(taskA))
            .andReturn().getResponse().getContentAsString();
        String asyncId = str(map(mapper.readValue(queued, Map.class), "query"), "id");
        Map<String, Object> completed = awaitTaskQuery(taskA, asyncId, Set.of("COMPLETED", "PARTIAL", "FAILED", "INTERRUPTED", "CANCELLED"));
        org.junit.jupiter.api.Assertions.assertEquals("COMPLETED", str(completed, "status"));
        long revision = num(completed, "revision", -1);
        mvc.perform(desktop(post("/api/tasks/" + taskA + "/queries/" + asyncId + "/cancel").param("expectedRevision", Long.toString(revision - 1))))
            .andExpect(status().isConflict());

        String scoped = str(grants.issue("project-a"), "token");
        mvc.perform(local(post("/api/tasks/" + taskA + "/queries")).header("Authorization", "Bearer " + scoped)
                .contentType(MediaType.APPLICATION_JSON).content(taskBody("route-task-query-mcp-01")))
            .andExpect(status().isUnauthorized());
        unfiltered.perform(local(post("/api/tasks/" + taskA + "/queries")).contentType(MediaType.APPLICATION_JSON).content(taskBody("route-task-query-none-01")))
            .andExpect(status().isForbidden());
        org.junit.jupiter.api.Assertions.assertEquals(0, scalar("SELECT COUNT(*) FROM retrieval_queries WHERE client_request_id IN ('route-task-query-mcp-01','route-task-query-none-01')"));
    }

    private String prepareTask(String taskId) throws Exception {
        Files.createDirectories(source.resolve("src"));
        Files.writeString(source.resolve("src/allowed.java"), "needle inside scope\n");
        Files.writeString(source.resolve("outside.txt"), "needle outside scope\n");
        if (!gitInitialized) {
            git(source, "init"); git(source, "config", "user.name", "task-query-route-fixture");
            git(source, "config", "user.email", "task-query-route-fixture@localhost"); git(source, "add", "."); git(source, "commit", "-m", "task query route fixture");
            gitInitialized = true;
        }
        Map<String, Object> prepared = runtime.prepare(source.toString(), taskId, false);
        Map<String, Object> contract = obj("id", "contract-" + taskId, "version", 1, "confirmed", true,
            "scope", List.of("src/**"), "permissions", List.of("read", "search"));
        Map<String, Object> execution = obj("version", 1, "repositoryBindingId", "binding-a", "executionNodeId", "node-a",
            "bindingVersion", 1, "nodeVersion", 1, "sourcePath", source.toString(),
            "queryPermissions", TaskQueryPolicy.snapshot(contract, 1));
        store.put("task", obj("id", taskId, "projectId", "project-a", "title", taskId, "state", "PAUSED",
            "workspace", str(prepared, "workspace"), "version", str(prepared, "version"), "baseline", str(prepared, "baseline"),
            "execution", execution, "contract", contract));
        return taskId;
    }

    private byte[] taskBody(String requestId) throws Exception {
        return mapper.writeValueAsBytes(obj("requestId", requestId,
            "condition", QueryCondition.keyword("needle", Set.of(QueryCondition.SourceKind.TASK_WORKSPACE), 10).toMap()));
    }

    private Map<String, Object> awaitTaskQuery(String taskId, String queryId, Set<String> terminalStates) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Map<String, Object> current;
        do {
            String body = mvc.perform(desktop(get("/api/tasks/" + taskId + "/queries/" + queryId)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            current = map(mapper.readValue(body, Map.class), "query");
            if (terminalStates.contains(str(current, "status"))) return current;
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        org.junit.jupiter.api.Assertions.fail("task query did not reach a terminal state: " + str(current, "status"));
        return current;
    }

    private int scalar(String sql) throws Exception {
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("data/workbench.sqlite"));
             var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            org.junit.jupiter.api.Assertions.assertTrue(rows.next()); return rows.getInt(1);
        }
    }

    private static void git(Path cwd, String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of("git", "-c", "core.longpaths=true", "-c", "core.hooksPath=/dev/null"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true).start();
        byte[] output = process.getInputStream().readAllBytes();
        org.junit.jupiter.api.Assertions.assertTrue(process.waitFor(20, TimeUnit.SECONDS));
        org.junit.jupiter.api.Assertions.assertEquals(0, process.exitValue(), new String(output, StandardCharsets.UTF_8));
    }

    private Map<String, Object> awaitQuery(String queryId, Set<String> terminalStates) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        Map<String, Object> current;
        do {
            current = currentQuery(queryId);
            if (terminalStates.contains(str(current, "status"))) return current;
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        org.junit.jupiter.api.Assertions.fail("async query did not reach terminal state: " + str(current, "status"));
        return current;
    }

    private Map<String, Object> currentQuery(String queryId) throws Exception {
        String content = mvc.perform(desktop(get("/api/projects/project-a/queries/" + queryId)))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return map(mapper.readValue(content, Map.class), "query");
    }
}
