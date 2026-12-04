package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.file.Path;
import java.util.LinkedHashMap;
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
 * 真实控制器、鉴权过滤器与 SQLite 共同验证职责历史和回退的 HTTP 契约。
 */
class AgentDefinitionVersionsRouteTest {
    private static final String TOKEN = "version-route-fixture-token-over-24-characters";
    private static final String ROOT = "/api/agent-definitions";
    private static final String DEFINITION_ID = "http-versioned-auditor";
    private static final String BASE = ROOT + "/" + DEFINITION_ID;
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

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(mapper, directory.toString());
        runtime = mock(WorkspaceRuntime.class);
        engine = mock(WorkbenchEngine.class);
        resources = mock(ResourceManager.class);
        application = mock(ConfigurableApplicationContext.class);
        PlanValidator validator = new PlanValidator();
        catalog = new WorkbenchCatalog(store, runtime, validator);
        store.put("project", obj("id", "one"));
        Map<String, Object> first = catalog.saveAgentDefinition(obj("id", DEFINITION_ID, "projectId", "one",
            "name", "Original auditor", "role", "researcher", "instructions", "Inspect original evidence.",
            "capabilities", List.of("read", "search"), "scope", List.of("src/**"), "maxCalls", 2));
        Map<String, Object> edited = new LinkedHashMap<>(first);
        edited.putAll(obj("expectedVersion", 1, "name", "Current auditor", "instructions", "Inspect current evidence.", "enabled", false));
        catalog.saveAgentDefinition(edited);
        grants = new McpAccessRegistry();
        mvc = MockMvcBuilders.standaloneSetup(new WorkbenchController(store, catalog, engine, runtime, resources, validator, mapper, application))
            .setControllerAdvice(new ApiErrors()).addFilters(new LocalAccessFilter(TOKEN, grants)).build();
    }

    @AfterEach
    void close() throws Exception {
        if (store != null) store.close();
    }

    @Test
    void allHistoryMappingsRequireLocalCoreBearerAndRejectProjectTokensOriginsAndRemotePeers() throws Exception {
        String projectToken = str(grants.issue("one"), "token");
        for (String path : List.of(BASE + "/versions", BASE + "/versions/1", BASE + "/rollback")) {
            mvc.perform(request(path).param("token", TOKEN)).andExpect(status().isUnauthorized());
            mvc.perform(request(path).header("Authorization", "Bearer " + projectToken)).andExpect(status().isUnauthorized());
            mvc.perform(authenticated(path).header("Origin", "https://unrelated.example")).andExpect(status().isForbidden());
            mvc.perform(authenticated(path).with(value -> {
                value.setRemoteAddr("192.0.2.1");
                return value;
            })).andExpect(status().isForbidden());
        }
        assertUnchanged();
    }

    @Test
    void authenticatedPagesAndDetailsExposeRealVersionsAndRemainReadOnly() throws Exception {
        long event = store.latestEvent();
        List<Map<String, Object>> history = store.list("agentDefinitionRevision");
        mvc.perform(authenticated(BASE + "/versions").param("limit", "1")).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.definition.id").value(DEFINITION_ID)).andExpect(jsonPath("$.definition.version").value(2))
            .andExpect(jsonPath("$.definition.instructions").value("Inspect current evidence."))
            .andExpect(jsonPath("$.versions.length()").value(1)).andExpect(jsonPath("$.versions[0].current").value(true))
            .andExpect(jsonPath("$.versions[0].archivedAt").doesNotExist()).andExpect(jsonPath("$.hasMore").value(true))
            .andExpect(jsonPath("$.next").value(2));
        mvc.perform(authenticated(BASE + "/versions").param("before", "2").param("limit", "1")).andExpect(status().isOk())
            .andExpect(jsonPath("$.versions[0].version").value(1)).andExpect(jsonPath("$.versions[0].current").value(false))
            .andExpect(jsonPath("$.versions[0].name").value("Original auditor")).andExpect(jsonPath("$.versions[0].archivedAt").isString())
            .andExpect(jsonPath("$.hasMore").value(false)).andExpect(jsonPath("$.next").value(0));
        mvc.perform(authenticated(BASE + "/versions").param("before", "1")).andExpect(status().isOk())
            .andExpect(jsonPath("$.versions.length()").value(0)).andExpect(jsonPath("$.hasMore").value(false)).andExpect(jsonPath("$.next").value(0));
        mvc.perform(authenticated(BASE + "/versions/1")).andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(DEFINITION_ID)).andExpect(jsonPath("$.version").value(1))
            .andExpect(jsonPath("$.instructions").value("Inspect original evidence.")).andExpect(jsonPath("$.scope[0]").value("src/**"))
            .andExpect(jsonPath("$.projectId").value("one")).andExpect(jsonPath("$.enabled").value(true));
        mvc.perform(authenticated(BASE + "/versions/2")).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
        assertEquals(event, store.latestEvent());
        assertEquals(history, store.list("agentDefinitionRevision"));
        assertUnchanged();
    }

    @Test
    void rollbackPublishesANewVersionKeepsDisabledStateAndRequiresTheLatestExpectedVersion() throws Exception {
        mvc.perform(authenticated(BASE + "/rollback")).andExpect(status().isOk())
            .andExpect(jsonPath("$.version").value(3)).andExpect(jsonPath("$.name").value("Original auditor"))
            .andExpect(jsonPath("$.instructions").value("Inspect original evidence.")).andExpect(jsonPath("$.enabled").value(false))
            .andExpect(jsonPath("$.projectId").value("one")).andExpect(jsonPath("$.source").value("ROLLBACK"))
            .andExpect(jsonPath("$.sourceVersion").value(1));
        mvc.perform(authenticated(BASE + "/rollback")).andExpect(status().isConflict());
        mvc.perform(authenticated(BASE + "/versions/2")).andExpect(status().isOk())
            .andExpect(jsonPath("$.name").value("Current auditor")).andExpect(jsonPath("$.source").value("EDIT"));
        assertEquals(3, num(store.get("agentDefinition", DEFINITION_ID), "version", 0));
        assertEquals(2, store.list("agentDefinitionRevision").size());
        assertNoExecution();
    }

    @Test
    void invalidQueryTypesAndMissingVersionsReturnClientErrorsWithoutSaving() throws Exception {
        for (String before : List.of("-1", "fraction", "1.5", "2147483648")) {
            mvc.perform(authenticated(BASE + "/versions").param("before", before)).andExpect(status().isBadRequest());
        }
        for (String limit : List.of("0", "31", "fraction", "1.5", "2147483648")) {
            mvc.perform(authenticated(BASE + "/versions").param("limit", limit)).andExpect(status().isBadRequest());
        }
        for (String version : List.of("0", "-1", "fraction", "1.5", "2147483648")) {
            mvc.perform(authenticated(BASE + "/versions/" + version)).andExpect(status().isBadRequest());
        }
        mvc.perform(authenticated(BASE + "/versions/9")).andExpect(status().isNotFound());
        mvc.perform(authenticated(ROOT + "/missing/versions")).andExpect(status().isNotFound());
        mvc.perform(authenticated(ROOT + "/missing/versions/1")).andExpect(status().isNotFound());
        mvc.perform(authenticated(ROOT + "/missing/rollback")).andExpect(status().isNotFound());
        mvc.perform(authenticated(BASE + "/rollback").content(mapper.writeValueAsBytes(obj("expectedVersion", 2, "version", 9))))
            .andExpect(status().isBadRequest());
        mvc.perform(authenticated(BASE + "/rollback").content(mapper.writeValueAsBytes(obj("expectedVersion", 2, "version", 2))))
            .andExpect(status().isBadRequest());
        assertUnchanged();
    }

    @Test
    void rollbackRejectsUnknownFieldsWrongBodyShapesAndNonIntegerVersions() throws Exception {
        for (String body : List.of("null", "[]", "{", "\"text\"")) {
            mvc.perform(authenticated(BASE + "/rollback").content(body)).andExpect(status().isBadRequest());
        }
        for (Map<String, Object> body : List.of(obj(), obj("expectedVersion", 2), obj("version", 1),
                obj("expectedVersion", 2, "version", 1, "enabled", true), obj("expectedVersion", 2, "version", 1, "source", "EDIT"),
                obj("expectedVersion", 2, "version", 1, "sourceVersion", 1))) {
            mvc.perform(authenticated(BASE + "/rollback").content(mapper.writeValueAsBytes(body))).andExpect(status().isBadRequest());
        }
        for (Object invalid : new Object[] {null, "2", 2.0, 1.5, false, 0, -1, 2147483648L}) {
            mvc.perform(authenticated(BASE + "/rollback").content(mapper.writeValueAsBytes(obj("expectedVersion", invalid, "version", 1))))
                .andExpect(status().isBadRequest());
            mvc.perform(authenticated(BASE + "/rollback").content(mapper.writeValueAsBytes(obj("expectedVersion", 2, "version", invalid))))
                .andExpect(status().isBadRequest());
        }
        assertUnchanged();
    }

    @Test
    void damagedHistoryReturnsConflictForPagesDetailsAndRollbackAndKeepsOriginalRows() throws Exception {
        Map<String, Object> revision = store.list("agentDefinitionRevision").getFirst();
        revision.put("definitionId", "other-definition");
        store.put("agentDefinitionRevision", revision);
        mvc.perform(authenticated(BASE + "/versions")).andExpect(status().isConflict());
        mvc.perform(authenticated(BASE + "/versions/1")).andExpect(status().isConflict());
        mvc.perform(authenticated(BASE + "/rollback")).andExpect(status().isConflict());
        assertEquals(revision, store.get("agentDefinitionRevision", str(revision, "id")));
        assertUnchanged();
    }

    private MockHttpServletRequestBuilder request(String path) throws Exception {
        MockHttpServletRequestBuilder request = path.endsWith("/rollback")
            ? post(path).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(obj("expectedVersion", 2, "version", 1)))
            : get(path);
        return request.with(value -> {
            value.setRemoteAddr("127.0.0.1");
            return value;
        });
    }

    private MockHttpServletRequestBuilder authenticated(String path) throws Exception {
        return request(path).header("Authorization", "Bearer " + TOKEN);
    }

    private void assertUnchanged() {
        assertEquals(2, num(store.get("agentDefinition", DEFINITION_ID), "version", 0));
        assertEquals("Current auditor", str(store.get("agentDefinition", DEFINITION_ID), "name"));
        assertEquals(1, store.list("agentDefinitionRevision").size());
        assertNoExecution();
    }

    private void assertNoExecution() {
        for (String kind : List.of("task", "operation", "agentRun", "modelRequest", "workflowRun", "workflowNodeAttempt", "workerLease")) assertTrue(store.list(kind).isEmpty(), kind);
        verifyNoInteractions(engine, runtime, resources, application);
    }
}
