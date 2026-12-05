package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.runtime.WorkspaceRuntime;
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
import static dev.agentworkbench.Json.id;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 登记接口沿用本机认证，读取和配置不能建立实际预约或模型调用。
 */
class StageResourceControllerTest {
    private static final String TOKEN = "stage-resource-fixture-token-over-24-characters";
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ResourceManager resources = new ResourceManager();
    private final McpAccessRegistry grants = new McpAccessRegistry();
    private ExecutionStore store;
    private MockMvc mvc;

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(mapper, directory.toString());
        store.put("project", obj("id", "one"));
        store.put("project", obj("id", "two"));
        WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);
        PlanValidator validator = new PlanValidator();
        WorkbenchController controller = new WorkbenchController(store, new WorkbenchCatalog(store, runtime, validator),
            mock(WorkbenchEngine.class), runtime, resources, validator, mapper, mock(ConfigurableApplicationContext.class));
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiErrors())
            .addFilters(new LocalAccessFilter(TOKEN, grants)).build();
    }

    @AfterEach
    void close() throws Exception {
        if (store != null) store.close();
    }

    @Test
    void registryRequiresDesktopBearerAndLocalOriginForReadsAndWrites() throws Exception {
        String projectToken = str(grants.issue("one"), "token");
        mvc.perform(local(get("/api/stage-resources"))).andExpect(status().isUnauthorized());
        mvc.perform(local(get("/api/stage-resources")).header("Authorization", "Bearer " + projectToken)).andExpect(status().isUnauthorized());
        mvc.perform(auth(get("/api/stage-resources")).header("Origin", "https://foreign.example")).andExpect(status().isForbidden());
        mvc.perform(auth(post("/api/stage-resources")).header("Origin", "https://foreign.example").contentType(MediaType.APPLICATION_JSON)
            .content(mapper.writeValueAsString(input(id())))).andExpect(status().isForbidden());
        assertTrue(store.list("stageResourceDefinition").isEmpty());
        assertTrue(store.list("workflowResourceLease").isEmpty());
    }

    @Test
    void createAndProjectFilteredReadKeepTheSameStableIdWithoutAllocatingResources() throws Exception {
        String resourceId = id();
        mvc.perform(auth(post("/api/stage-resources")).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(input(resourceId))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(resourceId)).andExpect(jsonPath("$.version").value(1));
        mvc.perform(auth(get("/api/stage-resources")).param("projectId", "one")).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.protocolVersion").value(1))
            .andExpect(jsonPath("$.scope").value(StageResourceCatalog.SCOPE)).andExpect(jsonPath("$.definitions[0].id").value(resourceId));
        mvc.perform(auth(get("/api/stage-resources")).param("projectId", "two")).andExpect(status().isOk()).andExpect(jsonPath("$.definitions.length()").value(0));
        mvc.perform(auth(get("/api/stage-resources")).param("projectId", "missing")).andExpect(status().isNotFound());
        assertEquals(1, store.list("stageResourceVersion").size());
        assertTrue(resources.diagnostics().holders().isEmpty());
        assertTrue(resources.diagnostics().waiters().isEmpty());
        assertTrue(store.list("modelRequest").isEmpty());
        assertTrue(store.list("operation").isEmpty());
    }

    @Test
    void lostCreateReceiptCanReadTheOriginalAndToggleRejectsStaleVersionsAndExtraMutationFields() throws Exception {
        String resourceId = id();
        String body = mapper.writeValueAsString(input(resourceId));
        mvc.perform(auth(post("/api/stage-resources")).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk());
        mvc.perform(auth(post("/api/stage-resources")).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isConflict());
        mvc.perform(auth(get("/api/stage-resources"))).andExpect(status().isOk()).andExpect(jsonPath("$.definitions.length()").value(1))
            .andExpect(jsonPath("$.definitions[0].id").value(resourceId));
        String path = "/api/stage-resources/" + resourceId + "/enabled";
        mvc.perform(auth(post(path)).contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":1,\"enabled\":false}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2)).andExpect(jsonPath("$.enabled").value(false));
        mvc.perform(auth(post(path)).contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":1,\"enabled\":true}"))
            .andExpect(status().isConflict());
        mvc.perform(auth(post(path)).contentType(MediaType.APPLICATION_JSON).content("{\"expectedVersion\":2,\"enabled\":true,\"capacity\":4}"))
            .andExpect(status().isBadRequest());
        assertEquals(2, store.list("stageResourceVersion").size());
        assertEquals(1, store.get("stageResourceDefinition", resourceId).get("capacity"));
    }

    @Test
    void failedResourceRecoveryIsVisibleWithoutRemovingOriginalCapacity() throws Exception {
        try (var original = resources.acquire(Map.of("model", 1), () -> false)) {
            resources.blockAdmission("original declared lease failed validation");
            mvc.perform(auth(get("/api/resources"))).andExpect(status().isOk()).andExpect(jsonPath("$.admission.blocked").value(true))
                .andExpect(jsonPath("$.admission.reason").value("original declared lease failed validation"))
                .andExpect(jsonPath("$.holders.items[0].leaseId").value(original.leaseId())).andExpect(jsonPath("$.used.model").value(1));
        }
    }

    private Map<String, Object> input(String resourceId) {
        return obj("id", resourceId, "name", "Shared node lane", "description", "Logical capacity only", "capacity", 1, "projectIds", List.of("one"));
    }

    private MockHttpServletRequestBuilder local(MockHttpServletRequestBuilder request) {
        return request.with(value -> { value.setRemoteAddr("127.0.0.1"); return value; });
    }

    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request) {
        return local(request).header("Authorization", "Bearer " + TOKEN);
    }
}
