package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import dev.agentworkbench.publicsearch.QueryCondition;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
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
    private MockMvc mvc;
    private MockMvc unfiltered;
    private McpAccessRegistry grants;

    @BeforeEach
    void open() throws Exception {
        Path source = Files.createDirectories(directory.resolve("project")).toRealPath();
        Files.writeString(source.resolve("main.ts"), "needle one\nNEEDLE two\nneedle three\n");
        Path data = Files.createDirectories(directory.resolve("data")).toRealPath();
        store = new ExecutionStore(mapper, data.toString());
        WorkspaceRuntime runtime = new WorkspaceRuntime(mapper, data.toString());
        store.put("executionNode", obj("id", "node-a", "version", 1, "enabled", true));
        store.put("repositoryBinding", obj("id", "binding-a", "version", 1, "enabled", true,
            "projectId", "project-a", "executionNodeId", "node-a", "path", source.toString()));
        store.put("project", obj("id", "project-a", "path", source.toString(), "repositoryBindingId", "binding-a", "enabled", true));
        PlanValidator validator = new PlanValidator();
        WorkbenchCatalog catalog = mock(WorkbenchCatalog.class);
        grants = new McpAccessRegistry();
        WorkbenchController controller = new WorkbenchController(store, catalog, mock(WorkbenchEngine.class), runtime,
            mock(ResourceManager.class), validator, mapper, mock(ConfigurableApplicationContext.class));
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiErrors()).addFilters(new LocalAccessFilter(TOKEN, grants)).build();
        unfiltered = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiErrors()).build();
    }

    @AfterEach
    void close() throws Exception { if (store != null) store.close(); }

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
}
