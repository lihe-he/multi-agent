package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.ResourceManager.ResourceCycleException;
import dev.agentworkbench.ResourceManager.ResourceOwner;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 本机诊断只呈现实际租约和等待来源，读取不能释放资源或改变根执行。
 */
class ResourceDiagnosticsControllerTest {
    private static final String TOKEN = "resource-diagnostics-fixture-token-over-24-characters";
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ResourceManager resources = new ResourceManager();
    private final McpAccessRegistry grants = new McpAccessRegistry();
    private ExecutionStore store;
    private MockMvc mvc;

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(mapper, directory.toString());
        WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);
        PlanValidator validator = new PlanValidator();
        WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, validator);
        WorkbenchController controller = new WorkbenchController(store, catalog, mock(WorkbenchEngine.class), runtime,
            resources, validator, mapper, mock(ConfigurableApplicationContext.class));
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiErrors())
            .addFilters(new LocalAccessFilter(TOKEN, grants)).build();
    }

    @AfterEach
    void close() throws Exception { if (store != null) store.close(); }

    @Test
    void diagnosticRequiresTheLocalDesktopBearerAndRefusesProjectAccess() throws Exception {
        String projectToken = str(grants.issue("one"), "token");
        mvc.perform(local()).andExpect(status().isUnauthorized());
        mvc.perform(local().param("token", TOKEN)).andExpect(status().isUnauthorized());
        mvc.perform(local().header("Authorization", "Bearer " + projectToken)).andExpect(status().isUnauthorized());
        mvc.perform(authenticated().header("Origin", "https://foreign.example")).andExpect(status().isForbidden());
        mvc.perform(authenticated().with(value -> { value.setRemoteAddr("192.0.2.1"); return value; })).andExpect(status().isForbidden());
        assertTrue(resources.diagnostics().holders().isEmpty());
        assertTrue(resources.diagnostics().waiters().isEmpty());
    }

    @Test
    void boundedSnapshotSeparatesActualHoldersAndDependencyWaitWithoutChangingTheirIdentity() throws Exception {
        ResourceOwner parent = ResourceOwner.agent("root", "original-attempt", "parent", "parent-operation");
        ResourceOwner child = ResourceOwner.agent("root", "original-attempt", "child", "child-operation");
        long events = store.latestEvent();
        try (var tool = resources.acquire(parent, Map.of("tool", 1), () -> false);
             var model = resources.acquire(child, Map.of("model", 1, "route:child", 1), () -> false);
             var wait = resources.dependencyWait(parent, child, "wait_agent")) {
            mvc.perform(authenticated().param("limit", "1")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.protocolVersion").value(1))
                .andExpect(jsonPath("$.scope").value("LOCAL_LEASES_AND_TEAM_DEPENDENCIES"))
                .andExpect(jsonPath("$.holders.total").value(2)).andExpect(jsonPath("$.holders.items.length()").value(1))
                .andExpect(jsonPath("$.holders.items[0].leaseId").value(tool.leaseId()))
                .andExpect(jsonPath("$.holders.items[0].owner.taskExecutionId").value("original-attempt"))
                .andExpect(jsonPath("$.dependencyWaits.items[0].waitId").value(wait.waitId()))
                .andExpect(jsonPath("$.dependencyWaits.items[0].target.agentRunId").value("child"))
                .andExpect(jsonPath("$.waiters.total").value(0)).andExpect(jsonPath("$.used.model").value(1));
            assertEquals(List.of(tool.leaseId(), model.leaseId()), resources.diagnostics().holders().stream().map(lease -> lease.leaseId()).toList());
            assertEquals(events, store.latestEvent());
            assertTrue(store.list("modelRequest").isEmpty());
        }
        mvc.perform(authenticated()).andExpect(status().isOk()).andExpect(jsonPath("$.holders.total").value(0))
            .andExpect(jsonPath("$.dependencyWaits.total").value(0));
    }

    @Test
    void cyclicDependencyRejectionRetainsTheActualLeaseAndOriginalCycleReceipt() throws Exception {
        ResourceOwner owner = ResourceOwner.agent("root", "", "parent", "original-operation");
        try (var lease = resources.acquire(owner, Map.of("write:database", 1), () -> false)) {
            ResourceCycleException rejected = assertThrows(ResourceCycleException.class,
                () -> resources.dependencyWait(owner, owner, "self dependency"));
            mvc.perform(authenticated()).andExpect(status().isOk()).andExpect(jsonPath("$.holders.total").value(1))
                .andExpect(jsonPath("$.holders.items[0].leaseId").value(lease.leaseId()))
                .andExpect(jsonPath("$.dependencyWaits.total").value(0)).andExpect(jsonPath("$.rejectedCycles.total").value(1))
                .andExpect(jsonPath("$.rejectedCycles.items[0].rejectedId").value(rejected.waitId()))
                .andExpect(jsonPath("$.rejectedCycles.items[0].edgeCount").value(1))
                .andExpect(jsonPath("$.rejectedCycles.items[0].edges[0].owner.agentRunId").value("parent"));
            assertEquals(1, resources.snapshot().get("write:database"));
        }
    }

    @Test
    void invalidLimitIsRejectedBeforeReadingTheSnapshot() throws Exception {
        for (String limit : List.of("0", "201", "wrong")) {
            mvc.perform(authenticated().param("limit", limit)).andExpect(status().isBadRequest());
        }
        assertTrue(resources.diagnostics().holders().isEmpty());
    }

    @Test
    void sharedCapacityUsesOriginalGrantAndOwnerWithoutChangingEitherLedger() throws Exception {
        SharedModelCapacityLedger ledger = new SharedModelCapacityLedger(mapper, directory.resolve("shared"));
        store.enableSharedModelCapacity(ledger);
        ResourceOwner owner = ResourceOwner.agent("task", "execution", "run", "operation");
        var grant = resources.acquireModelRequest(owner, "local-route", () -> false);
        try (var remote = grant.remoteLease(); var local = grant.localProcessLease()) {
            String capacityKey = SharedModelCapacityLedger.capacityKey(Map.of("engine", "API", "baseUrl", "https://example.test/v1", "model", "fixture"));
            ledger.tryPrepare(store.sharedDataIdentity(), store.coreSessionId(), capacityKey, remote.snapshot(), "local-route", 7);
            long event = store.latestEvent();
            Map<String, Object> before = ledger.diagnostics(50);
            mvc.perform(shared().header("Authorization", "Bearer " + TOKEN)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.scope").value("SAME_HOST_SHARED_API_CAPACITY"))
                .andExpect(jsonPath("$.ledgerId").value(ledger.ledgerId()))
                .andExpect(jsonPath("$.localDataIdentity").value(store.sharedDataIdentity()))
                .andExpect(jsonPath("$.coreSessionId").value(store.coreSessionId()))
                .andExpect(jsonPath("$.limit").value(50))
                .andExpect(jsonPath("$.modelCapacity").value(2)).andExpect(jsonPath("$.serviceCapacity").value(1))
                .andExpect(jsonPath("$.usedModel").value(1)).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].leaseId").value(remote.leaseId()))
                .andExpect(jsonPath("$.items[0].state").value("PREPARED"))
                .andExpect(jsonPath("$.items[0].routeVersion").value(7));
            assertEquals(before.get("items"), ledger.diagnostics(50).get("items"));
            assertEquals(event, store.latestEvent());
            assertEquals(1, resources.activeModels());
            assertTrue(store.list("modelRequest").isEmpty());
            ledger.abort(store.sharedDataIdentity(), store.coreSessionId(), remote.leaseId(), remote.snapshot());
        }
    }

    @Test
    void sharedCapacityRefusesUntrustedRequestsInvalidLimitsAndDisabledLedger() throws Exception {
        String projectToken = str(grants.issue("one"), "token");
        mvc.perform(shared()).andExpect(status().isUnauthorized());
        mvc.perform(shared().header("Authorization", "Bearer " + projectToken)).andExpect(status().isUnauthorized());
        mvc.perform(shared().header("Authorization", "Bearer " + TOKEN).header("Origin", "https://foreign.example"))
            .andExpect(status().isForbidden());
        for (String limit : List.of("0", "201", "wrong")) {
            mvc.perform(shared().header("Authorization", "Bearer " + TOKEN).param("limit", limit)).andExpect(status().isBadRequest());
        }
        mvc.perform(shared().header("Authorization", "Bearer " + TOKEN)).andExpect(status().isServiceUnavailable());
        assertTrue(resources.diagnostics().holders().isEmpty());
    }

    private MockHttpServletRequestBuilder shared() {
        return get("/api/resources/shared-model-capacity").with(value -> { value.setRemoteAddr("127.0.0.1"); return value; });
    }

    private MockHttpServletRequestBuilder local() {
        return get("/api/resources").with(value -> { value.setRemoteAddr("127.0.0.1"); return value; });
    }

    private MockHttpServletRequestBuilder authenticated() { return local().header("Authorization", "Bearer " + TOKEN); }
}
