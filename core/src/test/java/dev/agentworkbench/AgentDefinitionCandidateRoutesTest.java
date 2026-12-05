package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 本机鉴权、候选创建与即时撤权共用真实控制器和 SQLite，候选不能从旧入口直接发布。
 */
class AgentDefinitionCandidateRoutesTest {
    private static final String TOKEN = "candidate-route-fixture-token-over-24-characters";
    private static final String CANDIDATES = "/api/agent-definition-candidates";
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
    private Map<String, Object> definition;

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(mapper, directory.toString());
        runtime = mock(WorkspaceRuntime.class);
        engine = mock(WorkbenchEngine.class);
        resources = mock(ResourceManager.class);
        application = mock(ConfigurableApplicationContext.class);
        PlanValidator validator = new PlanValidator();
        catalog = new WorkbenchCatalog(store, runtime, validator); catalog.defaults();
        store.put("project", obj("id", "candidate-project"));
        definition = catalog.saveAgentDefinition(obj("id", "candidate-auditor", "name", "Candidate auditor", "role", "researcher",
            "instructions", "Original auditor instructions", "capabilities", List.of("read", "search"), "scope", List.of("src/**"), "maxCalls", 4));
        when(engine.agentDefinitionTrials()).thenReturn(new AgentDefinitionTrials(store, catalog, runtime, mapper));
        grants = new McpAccessRegistry();
        mvc = MockMvcBuilders.standaloneSetup(new WorkbenchController(store, catalog, engine, runtime, resources, validator, mapper, application))
            .setControllerAdvice(new ApiErrors()).addFilters(new LocalAccessFilter(TOKEN, grants)).build();
    }

    @AfterEach
    void close() throws Exception { if (store != null) store.close(); }

    @Test
    void candidateTrialAndPublishMappingsRejectProjectTokensForeignOriginsAndRemotePeers() throws Exception {
        String projectToken = str(grants.issue("candidate-project"), "token");
        for (Map<String, Object> endpoint : List.of(obj("path", CANDIDATES, "post", false), obj("path", CANDIDATES, "post", true),
                obj("path", CANDIDATES + "/missing", "post", false), obj("path", CANDIDATES + "/missing/samples", "post", false),
                obj("path", CANDIDATES + "/missing/trials", "post", false), obj("path", CANDIDATES + "/missing/publish", "post", true),
                obj("path", "/api/tasks/missing/agent-definition-trials/preview", "post", true), obj("path", "/api/tasks/missing/agent-definition-trials", "post", true),
                obj("path", "/api/tasks/missing/agent-definition-trials", "post", false), obj("path", "/api/agent-definition-trials/missing", "post", false),
                obj("path", "/api/agent-definition-trials/missing/cancel", "post", true))) {
            String path = str(endpoint, "path"); boolean mutation = Boolean.TRUE.equals(endpoint.get("post"));
            mvc.perform(request(path, mutation).param("token", TOKEN)).andExpect(status().isUnauthorized());
            mvc.perform(request(path, mutation).header("Authorization", "Bearer " + projectToken)).andExpect(status().isUnauthorized());
            mvc.perform(authenticated(path, mutation).header("Origin", "https://unrelated.example")).andExpect(status().isForbidden());
            mvc.perform(authenticated(path, mutation).with(value -> { value.setRemoteAddr("192.0.2.1"); return value; })).andExpect(status().isForbidden());
        }
        assertTrue(store.list("agentDefinitionCandidate").isEmpty()); assertEquals(definition, store.get("agentDefinition", "candidate-auditor"));
        verifyNoInteractions(runtime, resources, application);
    }

    @Test
    void createReadPageAndSameRequestRecoveryNeverCreateALiveRevision() throws Exception {
        Map<String, Object> body = candidateBody(); String candidateId = str(body, "requestId");
        byte[] encoded = mapper.writeValueAsBytes(body);
        mvc.perform(authenticated(CANDIDATES, true).content(encoded)).andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(candidateId)).andExpect(jsonPath("$.state").value("DRAFT"))
            .andExpect(jsonPath("$.expectedBaseVersion").value(1));
        mvc.perform(authenticated(CANDIDATES, true).content(encoded)).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(candidateId));
        mvc.perform(authenticated(CANDIDATES + "/" + candidateId, false)).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.definition.instructions").value("Candidate fixed instructions"));
        mvc.perform(authenticated(CANDIDATES, false).param("limit", "1")).andExpect(status().isOk())
            .andExpect(jsonPath("$.candidates.length()").value(1)).andExpect(jsonPath("$.next").value(0)).andExpect(jsonPath("$.hasMore").value(false));
        Map<String, Object> changed = new LinkedHashMap<>(body); changed.put("expectedBaseVersion", 0);
        mvc.perform(authenticated(CANDIDATES, true).content(mapper.writeValueAsBytes(changed))).andExpect(status().isConflict());
        assertEquals(1, store.list("agentDefinitionCandidate").size()); assertEquals(definition, store.get("agentDefinition", "candidate-auditor"));
        assertTrue(store.list("agentDefinitionRevision").isEmpty()); verifyNoInteractions(runtime, resources, application);
    }

    @Test
    void malformedCandidateFieldsAndPaginationDoNotProduceCandidates() throws Exception {
        for (String body : List.of("null", "[]", "{", "\"text\"")) mvc.perform(authenticated(CANDIDATES, true).content(body)).andExpect(status().isBadRequest());
        for (Map<String, Object> mutation : List.of(obj("requestId", "../invalid"), obj("expectedBaseVersion", 1.5), obj("extra", true),
                obj("definition", obj("name", "incomplete")), obj("source", "HOST_PUBLISHED"))) {
            Map<String, Object> body = candidateBody(); body.putAll(mutation);
            mvc.perform(authenticated(CANDIDATES, true).content(mapper.writeValueAsBytes(body))).andExpect(status().isBadRequest());
        }
        for (String limit : List.of("0", "31", "1.5", "invalid")) mvc.perform(authenticated(CANDIDATES, false).param("limit", limit)).andExpect(status().isBadRequest());
        mvc.perform(authenticated(CANDIDATES, false).param("before", "-1")).andExpect(status().isBadRequest());
        assertTrue(store.list("agentDefinitionCandidate").isEmpty()); assertEquals(definition, store.get("agentDefinition", "candidate-auditor"));
    }

    @Test
    void legacySaveOnlyAllowsPureDisableAndPreservesHostPublicationMetadata() throws Exception {
        definition.putAll(obj("source", "ROLLBACK", "sourceVersion", 1, "candidateId", UUID.randomUUID().toString(), "trialId", UUID.randomUUID().toString(), "trialSourceDigest", "original-proof"));
        store.put("agentDefinition", definition);
        Map<String, Object> disable = new LinkedHashMap<>(definition); disable.putAll(obj("expectedVersion", 1, "enabled", false));
        mvc.perform(authenticated("/api/agent-definitions", true).content(mapper.writeValueAsBytes(disable))).andExpect(status().isOk())
            .andExpect(jsonPath("$.version").value(2)).andExpect(jsonPath("$.enabled").value(false));
        Map<String, Object> saved = store.get("agentDefinition", "candidate-auditor");
        for (String key : definition.keySet()) if (!List.of("version", "enabled", "updatedAt").contains(key)) assertEquals(definition.get(key), saved.get(key), key);
        Map<String, Object> reenable = new LinkedHashMap<>(saved); reenable.putAll(obj("expectedVersion", 2, "enabled", true));
        mvc.perform(authenticated("/api/agent-definitions", true).content(mapper.writeValueAsBytes(reenable))).andExpect(status().isConflict());
        reenable.put("enabled", false); reenable.put("instructions", "mixed content update");
        mvc.perform(authenticated("/api/agent-definitions", true).content(mapper.writeValueAsBytes(reenable))).andExpect(status().isConflict());
        assertEquals(saved, store.get("agentDefinition", "candidate-auditor")); assertEquals(1, store.list("agentDefinitionRevision").size());
        verifyNoInteractions(runtime, resources, application);
    }

    private Map<String, Object> candidateBody() {
        Map<String, Object> content = new LinkedHashMap<>();
        for (String key : List.of("name", "role", "instructions", "capabilities", "scope", "maxCalls", "projectId", "routeId", "enabled")) content.put(key, definition.get(key));
        content.put("instructions", "Candidate fixed instructions");
        return obj("requestId", UUID.randomUUID().toString(), "definitionId", "candidate-auditor", "expectedBaseVersion", 1, "source", "EDIT", "definition", content);
    }

    private MockHttpServletRequestBuilder request(String path, boolean mutation) {
        MockHttpServletRequestBuilder request = mutation ? post(path).contentType(MediaType.APPLICATION_JSON).content("{}") : get(path);
        return request.with(value -> { value.setRemoteAddr("127.0.0.1"); return value; });
    }

    private MockHttpServletRequestBuilder authenticated(String path, boolean mutation) { return request(path, mutation).header("Authorization", "Bearer " + TOKEN); }
}
