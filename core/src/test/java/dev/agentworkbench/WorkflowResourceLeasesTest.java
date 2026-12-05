package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static dev.agentworkbench.Json.id;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 逻辑预约的原子边界、未知恢复和持久失败独立验证，不替代真实 Worker 生命周期验收。
 */
class WorkflowResourceLeasesTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private ExecutionStore store;
    private WorkflowCatalog catalog;
    private WorkflowLedger ledger;
    private ResourceManager resources;
    private WorkflowResourceLeases leases;
    private String resourceId;

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(mapper, directory.toString());
        initialize();
        store.put("project", obj("id", "project"));
        store.put("route", obj("id", "route", "version", 1, "name", "Original route", "engine", "API", "enabled", true,
            "baseUrl", "http://127.0.0.1:18999/v1", "model", "fixture"));
        store.put("agentDefinition", obj("id", "agent", "version", 1, "projectId", "", "routeId", "", "name", "Original actor", "role", "researcher",
            "instructions", "Preserve original evidence", "capabilities", List.of("read", "search"), "scope", List.of("src/**"), "maxCalls", 2, "enabled", true));
        resourceId = id();
        catalog.stageResources().create(obj("id", resourceId, "name", "Shared integration lane", "description", "Logical capacity in this core",
            "capacity", 1, "projectIds", List.of("project")));
    }

    private void initialize() {
        catalog = new WorkflowCatalog(store);
        ledger = new WorkflowLedger(store, catalog, mapper);
        resources = new ResourceManager();
        leases = new WorkflowResourceLeases(store, catalog, resources, mapper);
    }

    @AfterEach
    void close() throws Exception {
        if (store != null) store.close();
    }

    private Map<String, Object> attempt(String taskId) {
        Map<String, Object> node = WorkflowDslTest.node("source", List.of());
        node.put("resources", List.of(resourceId));
        Map<String, Object> version = map(catalog.save(obj("name", "Reservation " + taskId, "projectId", "project", "dsl", WorkflowDslTest.graph(List.of(node)))), "version");
        Map<String, Object> task = obj("id", taskId, "projectId", "project", "state", "RUNNING", "goal", "Original goal", "context", List.of(), "execution", obj(),
            "routeSnapshot", store.get("route", "route"), "locks", obj(), "contract", obj("confirmed", true, "permissions", List.of("read", "search"), "scope", List.of("src/**")),
            "budget", obj("maxCalls", 24, "reserveCalls", 4, "usedCalls", 0), "collaboration", obj("enabled", false, "maxActive", 6), "mcpAuthorization", obj("bindings", List.of()));
        task.put("workflow", catalog.snapshot(task, obj("definitionId", version.get("definitionId"), "version", 1, "digest", version.get("digest"))));
        store.put("task", task);
        Map<String, Object> run = ledger.start(taskId, "original-root-version");
        String preparation = taskId + "-prepare";
        store.put("operation", obj("id", preparation, "taskId", taskId, "kind", "WORKFLOW_ROOT_SNAPSHOT", "state", "ACKNOWLEDGED"));
        ledger.prepared(str(run, "id"), taskId + "-baseline-copy", "original-root-version", preparation);
        return ledger.queue(str(run, "id"), objects(map(map(store.get("task", taskId), "workflow"), "dsl").get("nodes")).getFirst(), List.of());
    }

    @Test
    void competingNodeCancellationDoesNotTouchOriginalHolderOrBudget() throws Exception {
        Map<String, Object> first = attempt("first"), second = attempt("second");
        String firstId = str(first, "id"), secondId = str(second, "id");
        leases.acquire(firstId, () -> false);
        Map<String, Object> original = store.get("workflowResourceLease", firstId);
        assertEquals("HELD", original.get("state"));
        AtomicBoolean cancelled = new AtomicBoolean();
        CompletableFuture<CancellationException> waiting = CompletableFuture.supplyAsync(() ->
            assertThrows(CancellationException.class, () -> leases.acquire(secondId, cancelled::get)));
        try {
            await(() -> !resources.diagnostics().waiters().isEmpty());
            assertEquals("WAITING", store.get("workflowResourceLease", secondId).get("state"));
            assertEquals(409, assertThrows(ApiException.class, () -> catalog.stageResources().setEnabled(resourceId, obj("expectedVersion", 1, "enabled", false))).status());
            assertEquals(0, num(store.get("agentRun", str(second, "agentRunId")), "calls", -1));
            assertTrue(store.list("modelRequest").isEmpty());
            assertEquals(2, store.list("operation").size());
            cancelled.set(true);
            waiting.get(3, TimeUnit.SECONDS);
            assertEquals("RELEASED", store.get("workflowResourceLease", secondId).get("state"));
            assertEquals(true, store.get("workflowResourceLease", secondId).get("neverGranted"));
            assertEquals(original, store.get("workflowResourceLease", firstId));
            assertEquals(1, resources.snapshot().get(StageResourceCatalog.resourceKey(resourceId)));
            assertTrue(resources.diagnostics().waiters().isEmpty());
            ledger.finish(firstId, "CANCELLED", "Known stop before actions");
            leases.settled(firstId, "CANCELLED", "Original node stopped");
            assertEquals("RELEASED", store.get("workflowResourceLease", firstId).get("state"));
            assertTrue(resources.snapshot().isEmpty());
            assertFalse(leases.hasUnsettledTask("first"));
        } finally {
            cancelled.set(true);
        }
    }

    @Test
    void unknownRestoresTheSameLeaseAndBlocksCompetitionUntilOriginalReconciliation() throws Exception {
        Map<String, Object> first = attempt("first");
        String attemptId = str(first, "id");
        leases.acquire(attemptId, () -> false);
        Map<String, Object> originalLease = map(store.get("workflowResourceLease", attemptId), "lease");
        ledger.finish(attemptId, "UNKNOWN", "Original response is unknown");
        leases.settled(attemptId, "UNKNOWN", "Original response is unknown");
        assertTrue(leases.hasUnsettledTask("first"));
        store.close();
        store = new ExecutionStore(mapper, directory.toString());
        initialize();
        leases.recover();
        ledger.recover();
        assertFalse(resources.admission().blocked());
        assertEquals("UNKNOWN", store.get("task", "first").get("state"));
        assertEquals(originalLease, map(store.get("workflowResourceLease", attemptId), "lease"));
        assertEquals(originalLease.get("leaseId"), resources.diagnostics().holders().getFirst().leaseId());
        assertEquals(originalLease.get("requestId"), resources.diagnostics().holders().getFirst().requestId());
        assertEquals(str(first, "agentRunId"), resources.diagnostics().holders().getFirst().owner().agentRunId());
        Map<String, Object> second = attempt("second");
        AtomicBoolean cancelled = new AtomicBoolean();
        CompletableFuture<Void> waiting = CompletableFuture.runAsync(() -> leases.acquire(str(second, "id"), cancelled::get));
        try {
            await(() -> !resources.diagnostics().waiters().isEmpty());
            assertFalse(waiting.isDone());
            assertEquals(originalLease.get("leaseId"), resources.diagnostics().holders().getFirst().leaseId());
            leases.reconcile("first", "Original process absent and external effects checked");
            waiting.get(3, TimeUnit.SECONDS);
            assertEquals("RELEASED", store.get("workflowResourceLease", attemptId).get("state"));
            assertEquals("UNKNOWN", store.get("workflowResourceLease", attemptId).get("previousState"));
            assertNotEquals(originalLease.get("leaseId"), map(store.get("workflowResourceLease", str(second, "id")), "lease").get("leaseId"));
            leases.reconcile("first", "Repeat of original reconciliation");
            assertEquals(1, resources.diagnostics().holders().size());
        } finally {
            cancelled.set(true);
        }
    }

    @Test
    void heldPersistenceFailureNeverDispatchesAndRestartClearsOnlyNeverGrantedIntent() throws Exception {
        Map<String, Object> attempt = attempt("first");
        String attemptId = str(attempt, "id");
        failWrite("HELD");
        assertEquals(503, assertThrows(ApiException.class, () -> leases.acquire(attemptId, () -> false)).status());
        assertFalse(store.healthy());
        assertEquals(1, resources.diagnostics().holders().size());
        store.close();
        store = new ExecutionStore(mapper, directory.toString());
        initialize();
        assertEquals("WAITING", store.get("workflowResourceLease", attemptId).get("state"));
        leases.recover();
        ledger.recover();
        assertFalse(resources.admission().blocked());
        assertTrue(resources.diagnostics().holders().isEmpty());
        assertEquals("RELEASED", store.get("workflowResourceLease", attemptId).get("state"));
        assertEquals(true, store.get("workflowResourceLease", attemptId).get("neverGranted"));
        assertTrue(store.list("operation").stream().noneMatch(operation -> str(attempt, "agentRunId").equals(str(operation, "agentRunId"))));
        assertTrue(store.list("modelRequest").isEmpty());
    }

    @Test
    void releasePersistenceFailureRetainsCapacityAndRestoresOriginalGrant() throws Exception {
        Map<String, Object> attempt = attempt("first");
        String attemptId = str(attempt, "id");
        leases.acquire(attemptId, () -> false);
        Map<String, Object> originalLease = map(store.get("workflowResourceLease", attemptId), "lease");
        ledger.finish(attemptId, "CANCELLED", "Known node stop");
        failWrite("RELEASED");
        assertEquals(503, assertThrows(ApiException.class, () -> leases.settled(attemptId, "CANCELLED", "Known node stop")).status());
        assertEquals(originalLease.get("leaseId"), resources.diagnostics().holders().getFirst().leaseId());
        store.close();
        store = new ExecutionStore(mapper, directory.toString());
        initialize();
        leases.recover();
        assertFalse(resources.admission().blocked());
        assertEquals("UNKNOWN", store.get("workflowResourceLease", attemptId).get("state"));
        assertEquals(originalLease, map(store.get("workflowResourceLease", attemptId), "lease"));
        assertEquals(1, resources.snapshot().get(StageResourceCatalog.resourceKey(resourceId)));
        assertEquals("UNKNOWN", store.get("task", "first").get("state"));
    }

    @Test
    void inconsistentRestorationFencesAdmissionWithoutPartialLeaseRecovery() {
        Map<String, Object> first = attempt("first"), second = attempt("second");
        leases.acquire(str(first, "id"), () -> false);
        Map<String, Object> invalid = store.get("workflowNodeAttempt", str(second, "id"));
        store.put("workflowResourceLease", obj("id", invalid.get("id"), "protocolVersion", 1, "state", "UNKNOWN", "workflowNodeAttemptId", invalid.get("id")));
        ResourceManager restored = new ResourceManager();
        new WorkflowResourceLeases(store, catalog, restored, mapper).recover();
        assertTrue(restored.admission().blocked());
        assertFalse(restored.admission().reason().isBlank());
        assertTrue(restored.diagnostics().holders().isEmpty());
        assertEquals(503, assertThrows(ApiException.class, () -> restored.acquire(Map.of("model", 1), () -> false)).status());
        assertEquals("HELD", store.get("workflowResourceLease", str(first, "id")).get("state"));
    }

    @Test
    void definitionVersionDriftIsRejectedBeforeAnyReservationOrNodeOperation() {
        Map<String, Object> attempt = attempt("first");
        catalog.stageResources().setEnabled(resourceId, obj("expectedVersion", 1, "enabled", false));
        catalog.stageResources().setEnabled(resourceId, obj("expectedVersion", 2, "enabled", true));
        assertEquals(409, assertThrows(ApiException.class, () -> leases.acquire(str(attempt, "id"), () -> false)).status());
        assertTrue(store.list("workflowResourceLease").isEmpty());
        assertTrue(resources.snapshot().isEmpty());
        assertTrue(store.list("modelRequest").isEmpty());
        assertEquals(1, store.list("operation").size());
    }

    private void failWrite(String state) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("workbench.sqlite")); var sql = connection.createStatement()) {
            sql.execute("CREATE TRIGGER reject_reservation_write BEFORE INSERT ON entities WHEN new.kind='workflowResourceLease' AND json_extract(new.body,'$.state')='" + state + "' BEGIN SELECT RAISE(ABORT,'injected reservation persistence failure'); END");
        }
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(condition.getAsBoolean(), "Original reservation boundary was not observed");
    }
}
