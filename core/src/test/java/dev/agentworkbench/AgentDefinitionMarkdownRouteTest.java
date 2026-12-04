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
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 使用真实控制器与 SQLite 校验职责模板导入导出的鉴权、预览只读与版本边界。
 */
class AgentDefinitionMarkdownRouteTest {
    private static final String TOKEN = "markdown-route-fixture-token-over-24-characters";
    private static final String ROOT = "/api/agent-definitions";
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
    private String markdown;
    private int definitionCount;

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(mapper, directory.toString());
        runtime = mock(WorkspaceRuntime.class);
        engine = mock(WorkbenchEngine.class);
        resources = mock(ResourceManager.class);
        application = mock(ConfigurableApplicationContext.class);
        PlanValidator validator = new PlanValidator();
        catalog = new WorkbenchCatalog(store, runtime, validator);
        catalog.defaults();
        store.put("project", obj("id", "project-one"));
        catalog.saveAgentDefinition(obj("id", "http-auditor", "name", "HTTP 审计员", "role", "reviewer",
            "instructions", "核对原始资料并保留未知项。", "capabilities", List.of("read", "search"), "scope", List.of("src/**")));
        markdown = str(catalog.exportAgentDefinitionMarkdown("http-auditor"), "markdown");
        definitionCount = store.list("agentDefinition").size();
        grants = new McpAccessRegistry();
        mvc = MockMvcBuilders.standaloneSetup(new WorkbenchController(store, catalog, engine, runtime, resources, validator, mapper, application))
            .setControllerAdvice(new ApiErrors()).addFilters(new LocalAccessFilter(TOKEN, grants)).build();
    }

    @AfterEach
    void close() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    void mappingsRequireLocalCoreBearerAndRejectProjectTokensAndForeignOrigins() throws Exception {
        String projectToken = str(grants.issue("project-one"), "token");
        for (String path : List.of(ROOT + "/http-auditor/markdown", ROOT + "/markdown/preview", ROOT + "/markdown/import")) {
            mvc.perform(request(path).param("token", TOKEN)).andExpect(status().isUnauthorized());
            mvc.perform(request(path).header("Authorization", "Bearer " + projectToken)).andExpect(status().isUnauthorized());
            mvc.perform(authenticated(path).header("Origin", "https://unrelated.example")).andExpect(status().isForbidden());
            mvc.perform(authenticated(path).with(value -> {
                value.setRemoteAddr("192.0.2.1");
                return value;
            })).andExpect(status().isForbidden());
        }
        assertEquals(definitionCount, store.list("agentDefinition").size());
        assertTrue(store.list("agentDefinitionRevision").isEmpty());
        assertNoExecution();
    }

    @Test
    void authenticatedPreviewAndExportRemainReadOnlyAndExposeNoHostBindings() throws Exception {
        long event = store.latestEvent();
        Map<String, Object> original = store.get("agentDefinition", "http-auditor");
        mvc.perform(authenticated(ROOT + "/http-auditor/markdown")).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.fileName").value("http-auditor.md"))
            .andExpect(jsonPath("$.omittedHostBindings[0]").value("projectId"));
        mvc.perform(authenticated(ROOT + "/markdown/preview")).andExpect(status().isOk())
            .andExpect(jsonPath("$.valid").value(true)).andExpect(jsonPath("$.existing.version").value(1))
            .andExpect(jsonPath("$.parsed.scope[0]").value("src/**"))
            .andExpect(jsonPath("$.parsed.routeId").doesNotExist()).andExpect(jsonPath("$.parsed.projectId").doesNotExist());
        mvc.perform(authenticated(ROOT + "/missing/markdown")).andExpect(status().isNotFound());
        assertEquals(original, store.get("agentDefinition", "http-auditor"));
        assertEquals(event, store.latestEvent());
        assertTrue(store.list("agentDefinitionRevision").isEmpty());
        assertNoExecution();
    }

    @Test
    void importRequiresCurrentRevisionAndNeverOverwritesAfterStaleOrMalformedRequests() throws Exception {
        String path = ROOT + "/markdown/import";
        mvc.perform(authenticated(path)).andExpect(status().isConflict());
        mvc.perform(authenticated(path).content(mapper.writeValueAsBytes(obj("markdown", markdown, "expectedVersion", 1))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        mvc.perform(authenticated(path).content(mapper.writeValueAsBytes(obj("markdown", markdown, "expectedVersion", 1))))
            .andExpect(status().isConflict());
        for (Object version : List.of("2", 2.0, false, 0, 2147483648L)) {
            mvc.perform(authenticated(path).content(mapper.writeValueAsBytes(obj("markdown", markdown, "expectedVersion", version))))
                .andExpect(status().isBadRequest());
        }
        mvc.perform(authenticated(path).content(mapper.writeValueAsBytes(obj("markdown", markdown, "expectedVersion", null))))
            .andExpect(status().isBadRequest());
        String newTarget = markdown.replace("id: \"http-auditor\"", "id: \"missing-auditor\"");
        mvc.perform(authenticated(path).content(mapper.writeValueAsBytes(obj("markdown", newTarget, "expectedVersion", 1))))
            .andExpect(status().isConflict());
        assertEquals(2, num(store.get("agentDefinition", "http-auditor"), "version", 0));
        assertEquals(1, store.list("agentDefinitionRevision").size());
        assertEquals(1, num(map(store.list("agentDefinitionRevision").getFirst(), "record"), "version", 0));
        assertEquals(definitionCount, store.list("agentDefinition").size());
        assertNoExecution();
    }

    @Test
    void payloadTypesUnknownFieldsAndUnsafeMarkdownRemainClientErrors() throws Exception {
        for (String path : List.of(ROOT + "/markdown/preview", ROOT + "/markdown/import")) {
            for (String invalidJson : List.of("null", "[]", "{", "\"text\"")) {
                mvc.perform(authenticated(path).content(invalidJson)).andExpect(status().isBadRequest());
            }
            for (Object payload : List.of(
                    obj("markdown", List.of("text")), obj("markdown", markdown, "projectId", 42),
                    obj("markdown", markdown, "projectId", null), obj("markdown", markdown, "extra", "value"),
                    obj("markdown", markdown, "id", null), obj("markdown", markdown, "id", 42),
                    obj("markdown", markdown, "id", "../outside"), obj("markdown", markdown, "id", "other-auditor"),
                    obj("markdown", markdown.replace("name: \"HTTP 审计员\"", "name: null")))) {
                mvc.perform(authenticated(path).content(mapper.writeValueAsBytes(payload))).andExpect(status().isBadRequest());
            }
        }
        mvc.perform(authenticated(ROOT + "/markdown/import").content(mapper.writeValueAsBytes(obj("markdown", markdown, "routeId", List.of("route")))))
            .andExpect(status().isBadRequest());
        assertEquals(definitionCount, store.list("agentDefinition").size());
        assertTrue(store.list("agentDefinitionRevision").isEmpty());
        assertNoExecution();
    }

    @Test
    void callerAssignedFallbackIdentityPreventsDuplicateCreationAfterAnUnknownResponse() throws Exception {
        String withoutId = markdown.replace("id: \"http-auditor\"\n", "");
        Map<String, Object> request = obj("markdown", withoutId, "id", "stable-import-identity");
        mvc.perform(authenticated(ROOT + "/markdown/preview").content(mapper.writeValueAsBytes(request)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.parsed.id").value("stable-import-identity"))
            .andExpect(jsonPath("$.existing").isEmpty());
        mvc.perform(authenticated(ROOT + "/markdown/import").content(mapper.writeValueAsBytes(request)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.id").value("stable-import-identity"))
            .andExpect(jsonPath("$.version").value(1));
        mvc.perform(authenticated(ROOT + "/markdown/import").content(mapper.writeValueAsBytes(request)))
            .andExpect(status().isConflict());
        mvc.perform(authenticated(ROOT + "/markdown/preview").content(mapper.writeValueAsBytes(request)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.existing.id").value("stable-import-identity"))
            .andExpect(jsonPath("$.existing.version").value(1));
        assertEquals(definitionCount + 1, store.list("agentDefinition").size());
        assertTrue(store.list("agentDefinitionRevision").isEmpty());
        assertNoExecution();
    }

    private MockHttpServletRequestBuilder request(String path) throws Exception {
        MockHttpServletRequestBuilder request = path.endsWith("/preview") || path.endsWith("/import")
            ? post(path).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(obj("markdown", markdown)))
            : get(path);
        return request.with(value -> {
            value.setRemoteAddr("127.0.0.1");
            return value;
        });
    }

    private MockHttpServletRequestBuilder authenticated(String path) throws Exception {
        return request(path).header("Authorization", "Bearer " + TOKEN);
    }

    private void assertNoExecution() {
        for (String kind : List.of("task", "operation", "agentRun", "modelRequest", "workflowRun", "workflowNodeAttempt", "workerLease")) {
            assertTrue(store.list(kind).isEmpty(), kind + " must stay empty");
        }
        verifyNoInteractions(engine, runtime, resources, application);
    }
}
