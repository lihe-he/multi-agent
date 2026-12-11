package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.ManagedProcessLedger.ProcessAccess;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.mcp.McpManager;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 外部等待读取保留原门禁和保护身份，不把历史清单当作当前 OS 核验。
 */
class ExternalWaitDiagnosticsTest {
    private static final String TOKEN = "external-waits-fixture-desktop-token-long-enough";
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ResourceManager resources = new ResourceManager();
    private final McpAccessRegistry grants = new McpAccessRegistry();
    private ExecutionStore store;
    private WorkbenchEngine engine;
    private WorkspaceRuntime runtime;
    private MockMvc mvc;

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(mapper, directory.toString());
        runtime = mock(WorkspaceRuntime.class);
        PlanValidator validator = new PlanValidator();
        WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, validator);
        McpManager mcp = new McpManager(store, mapper, catalog, resources);
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper, mcp);
        WorkbenchController controller = new WorkbenchController(store, catalog, engine, runtime, resources, validator, mapper, mock(ConfigurableApplicationContext.class));
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiErrors())
            .addFilters(new LocalAccessFilter(TOKEN, grants)).build();
        clearInvocations(runtime);
    }

    @AfterEach
    void close() throws Exception {
        if (engine != null) engine.shutdown();
        if (store != null) store.close();
    }

    @Test
    void endpointUsesDesktopAuthenticationOriginLoopbackAndNoStore() throws Exception {
        String projectToken = str(grants.issue("project"), "token");
        mvc.perform(local()).andExpect(status().isUnauthorized());
        mvc.perform(local().param("token", TOKEN)).andExpect(status().isUnauthorized());
        mvc.perform(local().header("Authorization", "Bearer " + projectToken)).andExpect(status().isUnauthorized());
        mvc.perform(authenticated().header("Origin", "https://foreign.example")).andExpect(status().isForbidden());
        mvc.perform(authenticated().with(value -> { value.setRemoteAddr("192.0.2.1"); return value; })).andExpect(status().isForbidden());
        mvc.perform(authenticated()).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.protocolVersion").value(1)).andExpect(jsonPath("$.limit").value(50))
            .andExpect(jsonPath("$.scope").value("LOCAL_MCP_WAITS_AND_PERSISTED_GATES"))
            .andExpect(jsonPath("$.coverage.atomicAcrossSegments").value(false))
            .andExpect(jsonPath("$.coverage.osProcessesProbed").value(false))
            .andExpect(jsonPath("$.coverage.workspaceLocksProbed").value(false));
        verifyNoInteractions(runtime);
    }

    @Test
    void malformedAndOutOfRangeLimitsAreRejected() throws Exception {
        for (String limit : List.of("0", "201", "wrong", "1.5")) {
            mvc.perform(authenticated().param("limit", limit)).andExpect(status().isBadRequest());
        }
        mvc.perform(authenticated().param("limit", "200")).andExpect(status().isOk()).andExpect(jsonPath("$.limit").value(200));
        verifyNoInteractions(runtime);
    }

    @Test
    void persistedTrialMcpGateRetainsCandidateAndOriginalWorkerProvenanceWithoutParameters() throws Exception {
        store.put("mcpOperation", obj("id", "trial-mcp-operation", "taskId", "sample", "projectId", "project", "state", "UNKNOWN",
            "serverId", "server", "identity", "original-service", "configVersion", 3, "dispatchState", "UNKNOWN", "stopState", "UNCONFIRMED",
            "taskExecutionId", "trial-execution", "dispatchActionId", "trial-dispatch", "workspaceWriteLeaseId", "trial-write",
            "agentRunId", "trial-parent", "agentDefinitionTrialId", "trial", "candidateId", "candidate", "candidateDigest", "a".repeat(64),
            "actorKind", "AGENT_DEFINITION_TRIAL", "modelRequestId", "original-request", "toolCallId", "original-tool",
            "workerLeaseId", "original-lease", "workerId", "original-worker", "workerEpoch", 7, "fixedArguments", obj("secret", "PRIVATE_PARAMETER")));
        Map<String, Object> before = store.get("mcpOperation", "trial-mcp-operation");
        String response = mvc.perform(authenticated()).andExpect(status().isOk())
            .andExpect(jsonPath("$.segments.mcpGates.items[0].source.agentDefinitionTrialId").value("trial"))
            .andExpect(jsonPath("$.segments.mcpGates.items[0].source.candidateId").value("candidate"))
            .andExpect(jsonPath("$.segments.mcpGates.items[0].source.candidateDigest").value("a".repeat(64)))
            .andExpect(jsonPath("$.segments.mcpGates.items[0].source.modelRequestId").value("original-request"))
            .andExpect(jsonPath("$.segments.mcpGates.items[0].source.toolCallId").value("original-tool"))
            .andExpect(jsonPath("$.segments.mcpGates.items[0].source.workerLeaseId").value("original-lease"))
            .andExpect(jsonPath("$.segments.mcpGates.items[0].source.workerEpoch").value(7))
            .andReturn().getResponse().getContentAsString();
        assertFalse(response.contains("PRIVATE_PARAMETER"));
        assertEquals(before, store.get("mcpOperation", "trial-mcp-operation"));
        verifyNoInteractions(runtime);
    }

    @Test
    void segmentsAreIndependentlyBoundedAndKeepUnknownHistoricalSourcesWithoutCurrentConfigSubstitution() throws Exception {
        seedPersistedFacts();
        Map<String, Object> before = persistedFacts();
        long events = store.latestEvent();
        String response = mvc.perform(authenticated().param("limit", "1")).andExpect(status().isOk())
            .andExpect(jsonPath("$.segments.serviceHolders.scope").value("LOCAL_MCP_SERVICE_HOLDERS"))
            .andExpect(jsonPath("$.segments.serviceHolders.total").value(0))
            .andExpect(jsonPath("$.segments.serviceWaiters.total").value(0))
            .andExpect(jsonPath("$.segments.retainedTransports.total").value(0))
            .andExpect(jsonPath("$.segments.mcpGates.scope").value("PERSISTED_MCP_OPERATION_GATES"))
            .andExpect(jsonPath("$.segments.mcpGates.total").value(2)).andExpect(jsonPath("$.segments.mcpGates.returned").value(1))
            .andExpect(jsonPath("$.segments.mcpGates.hasMore").value(true))
            .andExpect(jsonPath("$.segments.mcpGates.items[0].operationId").value("new-original-operation"))
            .andExpect(jsonPath("$.segments.mcpGates.items[0].serverConfigVersion").value(4))
            .andExpect(jsonPath("$.segments.mcpGates.items[0].state").value("UNKNOWN"))
            .andExpect(jsonPath("$.segments.mcpGates.items[0].source.definitionVersion").value(3))
            .andExpect(jsonPath("$.segments.processGates.scope").value("PERSISTED_PROCESS_RECOVERY_CANDIDATES"))
            .andExpect(jsonPath("$.segments.processGates.coverage").value("PERSISTED_RECORDS_ONLY_OS_NOT_PROBED"))
            .andExpect(jsonPath("$.segments.processGates.items[0].recordedProcessCount").value(51))
            .andExpect(jsonPath("$.segments.processGates.items[0].recordedProcesses.length()").value(50))
            .andExpect(jsonPath("$.segments.processGates.items[0].processesTruncated").value(true))
            .andExpect(jsonPath("$.segments.workspaceProtections.scope").value("PERSISTED_WORKSPACE_WRITE_PROTECTIONS"))
            .andExpect(jsonPath("$.segments.workspaceProtections.total").value(2))
            .andExpect(jsonPath("$.segments.workspaceProtections.items[0].workspaceWriteLeaseId").value("original-writer"))
            .andExpect(jsonPath("$.segments.workspaceProtections.items[0].state").value("UNKNOWN"))
            .andExpect(jsonPath("$.segments.workspaceProtections.items[0].recordedGrant.lockValid").value(true))
            .andReturn().getResponse().getContentAsString();
        assertFalse(response.contains("PRIVATE_CREDENTIAL"));
        assertFalse(response.contains("https://private.example"));
        assertEquals(before, persistedFacts());
        assertEquals(events, store.latestEvent());
        assertTrue(resources.diagnostics().holders().isEmpty());
        verifyNoInteractions(runtime);
        Map<String, Object> full = map(engine.externalResourceWaits(50), "segments");
        Map<String, Object> oldGate = objects(map(full, "mcpGates").get("items")).get(1);
        assertTrue(oldGate.containsKey("serverConfigVersion"));
        assertEquals(null, oldGate.get("serverConfigVersion"), "Historical version must not be replaced with current version 999");
        assertEquals(before, persistedFacts());
    }

    @Test
    void persistedRecoveryProjectionNeverInvokesProcessAccessAndDoesNotRecreateVolatileWaitsAfterReopen() throws Exception {
        seedPersistedFacts();
        ProcessAccess processAccess = mock(ProcessAccess.class);
        ManagedProcessLedger ledger = new ManagedProcessLedger(store, 100L, "current-core-birth", processAccess);
        Map<String, Object> before = persistedFacts();
        Map<String, Object> segment = ledger.persistedRecoveryCandidates(1);
        assertEquals(1, num(segment, "total", -1));
        assertEquals("UNKNOWN", str(objects(segment.get("items")).getFirst(), "state"));
        verifyNoInteractions(processAccess);
        assertEquals(before, persistedFacts());
        String originalCoreSession = store.coreSessionId();
        engine.shutdown(); engine = null;
        store.close(); store = new ExecutionStore(mapper, directory.toString());
        assertNotEquals(originalCoreSession, store.coreSessionId());
        McpManager reopened = new McpManager(store, mapper, mock(WorkbenchCatalog.class), resources);
        Map<String, Object> reopenedSegments = reopened.externalWaitSegments(50);
        assertEquals(0, num(map(reopenedSegments, "serviceHolders"), "total", -1));
        assertEquals(0, num(map(reopenedSegments, "serviceWaiters"), "total", -1));
        assertEquals(0, num(map(reopenedSegments, "retainedTransports"), "total", -1));
        assertEquals(2, num(map(reopenedSegments, "mcpGates"), "total", -1));
        assertEquals(before, persistedFacts());
    }

    private void seedPersistedFacts() {
        store.put("mcpServer", obj("id", "original-server", "version", 999, "url", "https://private.example/current"));
        store.put("mcpOperation", obj("id", "old-operation-without-version", "serverId", "original-server", "identity", "old-identity", "state", "PREPARED"));
        store.put("mcpOperation", obj("id", "new-original-operation", "serverId", "original-server", "identity", "original-identity", "configVersion", 4,
            "state", "UNKNOWN", "dispatchState", "ACKNOWLEDGED", "stopState", "UNCONFIRMED", "taskId", "original-root", "projectId", "original-project",
            "rootTaskId", "original-root", "taskExecutionId", "original-attempt", "agentRunId", "original-actor", "modelRequestId", "original-request",
            "toolCallId", "original-tool-call", "definitionVersion", 3, "bindingVersion", 4, "workerId", "original-worker", "workerEpoch", 7,
            "result", obj("token", "PRIVATE_CREDENTIAL"), "url", "https://private.example/result"));
        store.put("mcpOperation", obj("id", "settled-operation", "serverId", "original-server", "state", "ACKNOWLEDGED", "stopState", "CONFIRMED"));
        store.put("processSession", obj("id", "original-process-session", "type", "MCP_STDIO", "state", "UNKNOWN", "ownerCoreSessionId", "old-core",
            "ownerCorePid", 9001L, "ownerCoreStartedAt", "old-core-birth", "launchPhase", "PID_RECORDED", "launchReceipt", "RECORDED", "coverage", "OBSERVED_ONLY",
            "taskId", "original-root", "projectId", "original-project", "serverId", "original-server", "serverIdentity", "original-identity", "operationId", "new-original-operation"));
        for (int index = 0; index < 51; index++) {
            store.put("processObservation", obj("id", "original-process-" + index, "sessionId", "original-process-session", "pid", 2000L + index,
                "processStartedAt", "original-birth-" + index, "origin", "ACTUAL_START", "role", "CHILD", "token", "PRIVATE_CREDENTIAL"));
        }
        store.put("workspaceWriteLease", obj("id", "prepared-writer", "state", "PREPARED", "protectionReleased", false));
        store.put("workspaceWriteLease", obj("id", "original-writer", "state", "UNKNOWN", "protectionReleased", false, "taskId", "original-root",
            "projectId", "original-project", "taskExecutionId", "original-attempt", "workerId", "original-worker", "workerEpoch", 7, "scopePath", "original-workspace",
            "grant", obj("state", "HELD", "lockValid", true, "lockPath", "original-writer.lock", "token", "PRIVATE_CREDENTIAL")));
        store.put("workspaceWriteLease", obj("id", "released-unknown-writer", "state", "UNKNOWN", "protectionReleased", true));
    }

    private Map<String, Object> persistedFacts() {
        Map<String, Object> facts = new LinkedHashMap<>();
        for (String kind : List.of("mcpServer", "mcpOperation", "processSession", "processObservation", "workspaceWriteLease")) facts.put(kind, store.list(kind));
        return facts;
    }

    private MockHttpServletRequestBuilder local() {
        return get("/api/resources/external-waits").with(value -> { value.setRemoteAddr("127.0.0.1"); return value; });
    }

    private MockHttpServletRequestBuilder authenticated() { return local().header("Authorization", "Bearer " + TOKEN); }
}
