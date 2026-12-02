package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
import dev.agentworkbench.publicsearch.QueryCondition;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.io.IOException;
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
    private PublicQueryService publicQueries;
    private MockMvc mvc;
    private MockMvc unfiltered;
    private McpAccessRegistry grants;

    @BeforeEach
    void open() throws Exception {
        Path source = Files.createDirectories(directory.resolve("project")).toRealPath();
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
