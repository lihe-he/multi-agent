package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.math.BigInteger;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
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

class ModelRequestLeasesTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    private final class Fixture implements AutoCloseable {
        final Path data;
        final ExecutionStore store;
        final ResourceManager resources = new ResourceManager();
        final ModelRequestLeases reservations;
        final WorkbenchCatalog catalog;

        Fixture(String name) throws Exception {
            data = directory.resolve(name);
            store = new ExecutionStore(mapper, data.toString());
            catalog = new WorkbenchCatalog(store, new WorkspaceRuntime(mapper, data.toString()), new PlanValidator());
            reservations = store.installModelRequestLeases(resources);
            reservations.recover();
        }

        String run(String taskId, String routeId) {
            store.put("project", obj("id", "project"));
            Map<String, Object> route = obj("id", routeId, "version", 7, "engine", "API", "model", "fixture");
            store.createTask(obj("id", taskId, "projectId", "project", "state", "DRAFT", "routeId", routeId,
                "routeSnapshot", route, "evidence", new ArrayList<>(), "contract", obj("confirmed", true),
                "budget", obj("maxCalls", 5, "reserveCalls", 1, "usedCalls", 0, "usedDevelopmentCalls", 0, "usedReservedCalls", 0)));
            ApiModelRequestFixture.claim(store, taskId);
            String runId = str(store.queueAgentRun(taskId, obj("id", "implement", "kind", "IMPLEMENT", "role", "developer"), "workspace", "version", false), "id");
            store.beginOperation(taskId, "implement", "MODEL", "workspace", runId);
            return runId;
        }

        RequestObservation observer(String taskId, String runId) {
            return new RequestObservation(store, catalog, taskId, runId, false, () -> false, new AtomicBoolean(), () -> {}, null, 0);
        }

        List<Map<String, Object>> entries(String taskId) {
            return objects(map(reservations.diagnostics(taskId, 200), "reservations").get("items")).stream()
                .map(record -> obj("modelRequestId", record.get("modelRequestId"), "modelRequestLeaseId", record.get("id"),
                    "expectedVersion", record.get("version"), "remoteExecutionChecked", true, "note", "已逐项检查原远端请求，解除本机预约，费用仍未知")).toList();
        }

        @Override public void close() throws Exception { store.close(); }
    }

    @Test
    void requestBudgetAndPairedGrantsCommitTogetherThenOnlyCompleteReceiptReleasesRemote() throws Exception {
        try (Fixture fixture = new Fixture("response")) {
            String runId = fixture.run("task", "route-original");
            RequestObservation observer = fixture.observer("task", runId);
            try (AutoCloseable scope = observer.acquireApiRequest()) {
                assertEquals(1, fixture.resources.activeModels());
                assertEquals(1, fixture.resources.snapshot().get("process"));
                assertTrue(fixture.store.list("modelRequest").isEmpty());
                assertEquals(0, num(map(fixture.store.get("task", "task"), "budget"), "usedCalls", -1));
                assertTrue(observer.begin(obj("inputDigest", "a".repeat(64), "inputBytes", 17)));
                Map<String, Object> request = fixture.store.get("modelRequest", observer.activeModelRequestId());
                Map<String, Object> record = fixture.store.get("modelRequestLease", observer.activeModelRequestLeaseId());
                assertEquals(request.get("id"), record.get("modelRequestId"));
                assertEquals(record.get("id"), request.get("modelRequestLeaseId"));
                assertEquals(7, num(record, "routeVersion", -1));
                assertEquals(1, num(fixture.store.get("agentRun", runId), "calls", -1));
                assertEquals(1, num(map(fixture.store.get("task", "task"), "budget"), "usedCalls", -1));
                assertEquals(map(record, "remoteLease").get("requestId"), map(record, "localProcessLease").get("requestId"));
                assertNotEquals(map(record, "remoteLease").get("leaseId"), map(record, "localProcessLease").get("leaseId"));
                assertTrue(((Number) map(record, "localProcessLease").get("sequence")).longValue() < ((Number) map(record, "remoteLease").get("sequence")).longValue());
                observer.end(obj("state", "FAILED", "httpStatus", 500, "remoteOutcome", "RESPONSE_RECEIVED"));
                assertEquals(0, fixture.resources.activeModels());
                assertEquals(1, fixture.resources.snapshot().get("process"), "remote response does not close the local scope");
                assertEquals("RELEASED", fixture.store.get("modelRequestLease", str(record, "id")).get("state"));
                assertEquals("FAILED", fixture.store.get("modelRequest", str(request, "id")).get("state"));
            }
            assertTrue(fixture.resources.diagnostics().holders().isEmpty());
        }
    }

    @ParameterizedTest
    @CsvSource({"task,PAUSING", "task,CANCELLING", "task,UNKNOWN", "task,PAUSED", "task,CANCELLED", "task,COMPLETED", "task,FAILED",
        "taskExecution,CANCELLED", "dispatchAction,CANCELLED"})
    void beginRejectsAStopPublishedAfterTheOriginalGrantWithoutCommittingARequest(String sourceKind, String stoppedState) throws Exception {
        try (Fixture fixture = new Fixture("stopped-" + sourceKind + "-" + stoppedState)) {
            String runId = fixture.run("task", "route-original");
            RequestObservation observer = fixture.observer("task", runId);
            Map<String, Object> stoppedTask;
            try (AutoCloseable scope = observer.acquireApiRequest()) {
                assertEquals(1, fixture.resources.activeModels());
                assertEquals(1, fixture.resources.snapshot().get("process"));
                var originalGrants = fixture.resources.diagnostics().holders();
                Map<String, Object> task = fixture.store.get("task", "task");
                String sourceId;
                if ("task".equals(sourceKind)) sourceId = "task";
                else if ("taskExecution".equals(sourceKind)) sourceId = str(task, "taskExecutionId");
                else sourceId = str(task, "dispatchActionId");
                Map<String, Object> stoppedSource = fixture.store.get(sourceKind, sourceId);
                stoppedSource.put("state", stoppedState); fixture.store.put(sourceKind, stoppedSource);
                stoppedTask = fixture.store.get("task", "task");
                Map<String, Object> originalRun = fixture.store.get("agentRun", runId);
                assertEquals(409, assertThrows(ApiException.class, () -> observer.begin(Map.of())).status());
                assertEquals(stoppedSource, fixture.store.get(sourceKind, sourceId));
                assertEquals(stoppedTask, fixture.store.get("task", "task"));
                assertEquals(originalRun, fixture.store.get("agentRun", runId));
                assertEquals(originalGrants, fixture.resources.diagnostics().holders());
                assertEquals("", observer.activeModelRequestId());
                assertEquals("", observer.activeModelRequestLeaseId());
            }
            assertEquals(stoppedTask, fixture.store.get("task", "task"));
            assertTrue(fixture.store.list("modelRequest").isEmpty());
            assertTrue(fixture.store.list("modelRequestLease").isEmpty());
            assertEquals(0, num(map(fixture.store.get("task", "task"), "budget"), "usedCalls", -1));
            assertEquals(0, num(fixture.store.get("agentRun", runId), "calls", -1));
            assertTrue(fixture.resources.diagnostics().holders().isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"task", "agentRun", "modelRequest", "modelRequestLease"})
    void beginWriteFailureRollsBackBothFactsAndBudgetAndClosesUnboundGrant(String entityKind) throws Exception {
        try (Fixture fixture = new Fixture("begin-" + entityKind)) {
            String runId = fixture.run("task", "route-original");
            RequestObservation observer = fixture.observer("task", runId);
            try (AutoCloseable scope = observer.acquireApiRequest()) {
                try (var database = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite")); var sql = database.createStatement()) {
                    sql.execute("CREATE TRIGGER reject_begin BEFORE INSERT ON entities WHEN new.kind='" + entityKind + "' BEGIN SELECT RAISE(ABORT,'injected'); END");
                }
                assertEquals(503, assertThrows(ApiException.class, () -> observer.begin(Map.of())).status());
            }
            assertFalse(fixture.store.healthy());
            assertTrue(fixture.store.list("modelRequest").isEmpty());
            assertTrue(fixture.store.list("modelRequestLease").isEmpty());
            assertEquals(0, num(map(fixture.store.get("task", "task"), "budget"), "usedCalls", -1));
            assertEquals(0, num(fixture.store.get("agentRun", runId), "calls", -1));
            assertTrue(fixture.resources.diagnostics().holders().isEmpty());
        }
    }

    @Test
    void missingEndKeepsOriginalRemoteAndLateSuccessCannotReplaceUnknown() throws Exception {
        try (Fixture fixture = new Fixture("missing-end")) {
            String runId = fixture.run("task", "route-original");
            RequestObservation observer = fixture.observer("task", runId);
            String requestId, leaseId;
            try (AutoCloseable scope = observer.acquireApiRequest()) {
                assertTrue(observer.begin(Map.of()));
                requestId = observer.activeModelRequestId(); leaseId = observer.activeModelRequestLeaseId();
            }
            assertEquals("UNKNOWN", fixture.store.get("modelRequest", requestId).get("state"));
            assertEquals("UNKNOWN", fixture.store.get("modelRequestLease", leaseId).get("state"));
            assertEquals(1, fixture.resources.activeModels());
            assertEquals(0, fixture.resources.snapshot().getOrDefault("process", 0));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.store.finishModelRequest(requestId, obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED"))).status());
            assertEquals(leaseId, fixture.resources.diagnostics().holders().getFirst().leaseId());
            assertEquals(1, num(map(fixture.store.get("task", "task"), "budget"), "usedCalls", -1));
        }
    }

    @Test
    void missingObservationCannotAcquireOrDebitASecondRequest() throws Exception {
        try (Fixture fixture = new Fixture("missing-before-next")) {
            String runId = fixture.run("task", "route-original");
            RequestObservation observer = fixture.observer("task", runId);
            assertTrue(observer.begin(Map.of()));
            assertEquals(409, assertThrows(ApiException.class, observer::acquireApiRequest).status());
            assertEquals(1, fixture.store.list("modelRequest").size());
            assertEquals("UNKNOWN", fixture.store.list("modelRequest").getFirst().get("state"));
            assertEquals(1, fixture.resources.activeModels());
            assertEquals(0, fixture.resources.snapshot().getOrDefault("process", 0));
            assertEquals(1, num(map(fixture.store.get("task", "task"), "budget"), "usedCalls", -1));
        }
    }

    @Test
    void endWriteFailureRetainsCommittedRemoteAndReopenUsesTheOriginalSnapshot() throws Exception {
        String requestId, leaseId;
        Map<String, Object> originalRemote;
        try (Fixture fixture = new Fixture("end-failure")) {
            String runId = fixture.run("task", "route-original");
            RequestObservation observer = fixture.observer("task", runId);
            AutoCloseable scope = observer.acquireApiRequest();
            assertTrue(observer.begin(Map.of())); requestId = observer.activeModelRequestId(); leaseId = observer.activeModelRequestLeaseId();
            originalRemote = map(fixture.store.get("modelRequestLease", leaseId), "remoteLease");
            try (var database = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite")); var sql = database.createStatement()) {
                sql.execute("CREATE TRIGGER reject_end BEFORE INSERT ON entities WHEN new.kind='modelRequestLease' AND json_extract(new.body,'$.state')='RELEASED' BEGIN SELECT RAISE(ABORT,'injected'); END");
            }
            assertEquals(503, assertThrows(ApiException.class, () -> observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED"))).status());
            assertThrows(ApiException.class, scope::close);
            assertEquals("DISPATCHING", fixture.store.get("modelRequest", requestId).get("state"));
            assertEquals("HELD", fixture.store.get("modelRequestLease", leaseId).get("state"));
            assertEquals(1, fixture.resources.activeModels());
            assertEquals(0, fixture.resources.snapshot().getOrDefault("process", 0));
        }
        try (var store = new ExecutionStore(mapper, directory.resolve("end-failure").toString())) {
            ResourceManager replacement = new ResourceManager();
            store.installModelRequestLeases(replacement).recover();
            assertFalse(replacement.admission().blocked());
            assertEquals("UNKNOWN", store.get("modelRequest", requestId).get("state"));
            assertEquals("UNKNOWN", store.get("modelRequestLease", leaseId).get("state"));
            assertEquals(originalRemote, map(store.get("modelRequestLease", leaseId), "remoteLease"));
            assertEquals(leaseId, replacement.diagnostics().holders().getFirst().leaseId());
            assertEquals(0, replacement.snapshot().getOrDefault("process", 0));
        }
    }

    @Test
    void finishRunFallbackParticipatesInTheOriginalTransaction() throws Exception {
        try (Fixture fixture = new Fixture("fallback")) {
            String runId = fixture.run("task", "route-original");
            RequestObservation observer = fixture.observer("task", runId);
            try (AutoCloseable scope = observer.acquireApiRequest()) {
                assertTrue(observer.begin(Map.of()));
                try (var database = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite")); var sql = database.createStatement()) {
                    sql.execute("CREATE TRIGGER reject_run_end BEFORE INSERT ON entities WHEN new.kind='agentRun' AND json_extract(new.body,'$.state')='UNKNOWN' BEGIN SELECT RAISE(ABORT,'injected'); END");
                }
                assertEquals(503, assertThrows(ApiException.class, () -> fixture.store.finishAgentRun(runId, "UNKNOWN", "missing worker receipt")).status());
                assertEquals("DISPATCHING", fixture.store.list("modelRequest").getFirst().get("state"));
                assertEquals("HELD", fixture.store.list("modelRequestLease").getFirst().get("state"));
                assertEquals("RUNNING", fixture.store.get("agentRun", runId).get("state"));
            } catch (ApiException storageUnavailable) { assertEquals(503, storageUnavailable.status()); }
            assertEquals(1, fixture.resources.activeModels());
            assertEquals(0, fixture.resources.snapshot().getOrDefault("process", 0));
        }
    }

    @Test
    void reconciliationValidatesTheWholeTaskSetAndReleasesOnlyItsOriginalRemoteWithoutRefund() throws Exception {
        try (Fixture fixture = new Fixture("reconcile")) {
            for (String taskId : List.of("first", "second")) {
                String runId = fixture.run(taskId, "route-" + taskId);
                RequestObservation observer = fixture.observer(taskId, runId);
                try (AutoCloseable scope = observer.acquireApiRequest()) { assertTrue(observer.begin(Map.of())); }
            }
            assertEquals(2, fixture.resources.activeModels());
            List<Map<String, Object>> entries = fixture.entries("first");
            var wrongVersion = new LinkedHashMap<>(entries.getFirst()); wrongVersion.put("expectedVersion", 999);
            var decimalVersion = new LinkedHashMap<>(entries.getFirst()); decimalVersion.put("expectedVersion", 2.0d);
            long overflowingVersionValue = ((Number) entries.getFirst().get("expectedVersion")).longValue() + (1L << 32);
            var overflowingVersion = new LinkedHashMap<>(entries.getFirst()); overflowingVersion.put("expectedVersion", overflowingVersionValue);
            var largeIntegerVersion = new LinkedHashMap<>(entries.getFirst()); largeIntegerVersion.put("expectedVersion", BigInteger.valueOf(overflowingVersionValue));
            var wrongNote = new LinkedHashMap<>(entries.getFirst()); wrongNote.put("note", 1);
            for (Object invalid : List.of(List.of(), List.of(wrongVersion), List.of(decimalVersion), List.of(overflowingVersion),
                    List.of(largeIntegerVersion), fixture.entries("second"), List.of("bad-entry"), List.of(wrongNote))) {
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.reservations.validateReconciliations("first", invalid)).status());
            }
            assertEquals(2, fixture.resources.activeModels());
            fixture.reservations.reconcile("first", fixture.reservations.validateReconciliations("first", entries));
            assertEquals(1, fixture.resources.activeModels());
            assertEquals("second", fixture.resources.diagnostics().holders().getFirst().owner().taskId());
            Map<String, Object> firstRequest = fixture.store.list("modelRequest").stream().filter(value -> "first".equals(str(value, "taskId"))).findFirst().orElseThrow();
            assertEquals("UNKNOWN", firstRequest.get("state")); assertEquals("UNKNOWN", map(firstRequest, "usage").get("cost"));
            assertEquals(1, num(map(fixture.store.get("task", "first"), "budget"), "usedCalls", -1));
            Map<String, Object> released = fixture.store.get("modelRequestLease", str(firstRequest, "modelRequestLeaseId"));
            assertEquals("RELEASED", released.get("state")); assertEquals("USER_RECONCILED", released.get("releaseReason"));
            assertEquals(3, num(released, "version", -1)); assertFalse(str(released, "releasedAt").isBlank());
            assertEquals("USER", map(released, "reconciliation").get("actor"));
            assertEquals(true, map(released, "reconciliation").get("remoteExecutionChecked"));
            assertEquals(entries.getFirst().get("note"), map(released, "reconciliation").get("note"));
            assertFalse(str(map(released, "reconciliation"), "createdAt").isBlank());
            assertTrue(fixture.entries("first").isEmpty());
        }
    }

    @Test
    void reconciliationRequiresAnExplicitEmptyArrayWhenTaskHasNoUnresolvedReservations() throws Exception {
        try (Fixture fixture = new Fixture("empty-reconcile")) {
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.reservations.validateReconciliations("task", null)).status());
            assertTrue(fixture.reservations.validateReconciliations("task", List.of()).isEmpty());
        }
    }

    @Test
    void legacyUnresolvedRequestBlocksAdmissionButAllowsAnotherVerifiedTaskToReconcile() throws Exception {
        try (Fixture fixture = new Fixture("legacy")) {
            String runId = fixture.run("healthy", "route-healthy");
            RequestObservation observer = fixture.observer("healthy", runId);
            try (AutoCloseable scope = observer.acquireApiRequest()) { assertTrue(observer.begin(Map.of())); }
            fixture.store.put("modelRequest", obj("id", "old-request", "taskId", "legacy-task", "agentRunId", "old-run", "routeId", "old-route",
                "engine", "API", "unit", "API_REQUEST", "state", "UNKNOWN"));
        }
        try (var store = new ExecutionStore(mapper, directory.resolve("legacy").toString())) {
            ResourceManager replacement = new ResourceManager(); ModelRequestLeases reservations = store.installModelRequestLeases(replacement); reservations.recover();
            assertTrue(replacement.admission().blocked()); assertEquals(1, replacement.activeModels());
            Map<String, Object> diagnostics = reservations.diagnostics("healthy", 200);
            assertEquals("BLOCKED", map(diagnostics, "recovery").get("state"));
            assertEquals(0, num(map(diagnostics, "issues"), "total", -1));
            Map<String, Object> record = objects(map(diagnostics, "reservations").get("items")).getFirst();
            List<Map<String, Object>> entries = List.of(obj("modelRequestId", record.get("modelRequestId"), "modelRequestLeaseId", record.get("id"),
                "expectedVersion", record.get("version"), "remoteExecutionChecked", true, "note", "已核对本任务原请求"));
            reservations.reconcile("healthy", entries);
            assertEquals(0, replacement.activeModels()); assertTrue(replacement.admission().blocked(), "task reconciliation never clears the global legacy gate");
            assertEquals("UNKNOWN", store.get("modelRequest", "old-request").get("state"));
            assertFalse(store.get("modelRequest", "old-request").containsKey("modelRequestLeaseId"));
            assertEquals(1, num(map(reservations.diagnostics("", 200), "issues"), "total", -1));
        }
    }
    @Test
    void grantCancellationChecksStayOutsideTheStoreLockAndUnboundCloseReturnsBothParts() throws Exception {
        try (Fixture fixture = new Fixture("cancel-lock")) {
            String runId = fixture.run("task", "route-original");
            AtomicBoolean checked = new AtomicBoolean();
            try (var scope = fixture.reservations.acquire("task", runId, () -> {
                assertFalse(Thread.holdsLock(fixture.store)); checked.set(true); return false;
            })) {
                assertEquals(1, fixture.resources.activeModels());
                assertEquals(1, fixture.resources.snapshot().get("process"));
            }
            assertTrue(checked.get()); assertTrue(fixture.resources.diagnostics().holders().isEmpty());
            assertTrue(fixture.store.list("modelRequest").isEmpty());
            assertEquals(0, num(map(fixture.store.get("task", "task"), "budget"), "usedCalls", -1));
        }
    }

    @Test
    void grantsFromAnotherLedgerCannotCommitThisStoresRequestOrBudget() throws Exception {
        try (Fixture original = new Fixture("scope-original"); Fixture another = new Fixture("scope-another")) {
            String originalRun = original.run("task", "route-original"), anotherRun = another.run("task", "route-original");
            try (var scope = original.reservations.acquire("task", originalRun, () -> false)) {
                assertEquals(409, assertThrows(ApiException.class, () -> another.store.beginModelRequest("task", anotherRun, false, Map.of(), scope)).status());
                assertTrue(another.store.list("modelRequest").isEmpty());
                assertEquals(0, num(map(another.store.get("task", "task"), "budget"), "usedCalls", -1));
            }
            assertTrue(original.resources.diagnostics().holders().isEmpty());
        }
    }

    @Test
    void stopAfterCapacityGrantCancelsAndReleasesBothUnboundLeases() throws Exception {
        try (Fixture fixture = new Fixture("cancel-before-binding")) {
            String runId = fixture.run("task", "route-original");
            var observer = new RequestObservation(fixture.store, fixture.catalog, "task", runId, false,
                () -> fixture.resources.activeModels() > 0, new AtomicBoolean(), () -> {}, null, 0);
            assertThrows(CancellationException.class, observer::acquireApiRequest);
            assertTrue(fixture.resources.diagnostics().holders().isEmpty());
            assertTrue(fixture.store.list("modelRequestLease").isEmpty());
            assertTrue(fixture.store.list("modelRequest").isEmpty());
            assertEquals(0, num(fixture.store.get("agentRun", runId), "calls", -1));
            assertEquals(0, num(map(fixture.store.get("task", "task"), "budget"), "usedCalls", -1));
        }
    }

    @Test
    void budgetDenialLeavesNoRequestAndClosesBothUnboundGrants() throws Exception {
        try (Fixture fixture = new Fixture("denied")) {
            String runId = fixture.run("task", "route-original");
            fixture.store.editTask("task", task -> map(task, "budget").putAll(obj("maxCalls", 1, "reserveCalls", 1)), null, "");
            RequestObservation observer = fixture.observer("task", runId);
            try (AutoCloseable scope = observer.acquireApiRequest()) { assertFalse(observer.begin(Map.of())); }
            assertTrue(fixture.store.list("modelRequest").isEmpty()); assertTrue(fixture.store.list("modelRequestLease").isEmpty());
            assertEquals(0, num(map(fixture.store.get("task", "task"), "budget"), "usedCalls", -1));
            assertTrue(fixture.resources.diagnostics().holders().isEmpty());
        }
    }

    @Test
    void reconcileWriteFailureDoesNotReleaseEitherTasksOriginalRemote() throws Exception {
        try (Fixture fixture = new Fixture("reconcile-failure")) {
            for (String taskId : List.of("first", "second")) {
                RequestObservation observer = fixture.observer(taskId, fixture.run(taskId, "route-" + taskId));
                try (AutoCloseable scope = observer.acquireApiRequest()) { assertTrue(observer.begin(Map.of())); }
            }
            List<Map<String, Object>> entries = fixture.entries("first");
            List<String> originalIds = fixture.resources.diagnostics().holders().stream().map(ResourceManager.LeaseSnapshot::leaseId).sorted().toList();
            try (var database = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite")); var sql = database.createStatement()) {
                sql.execute("CREATE TRIGGER reject_reconcile BEFORE INSERT ON entities WHEN new.kind='modelRequestLease' AND json_extract(new.body,'$.state')='RELEASED' BEGIN SELECT RAISE(ABORT,'injected'); END");
            }
            assertEquals(503, assertThrows(ApiException.class, () -> fixture.reservations.reconcile("first", entries)).status());
            assertEquals(originalIds, fixture.resources.diagnostics().holders().stream().map(ResourceManager.LeaseSnapshot::leaseId).sorted().toList());
            assertTrue(fixture.store.list("modelRequestLease").stream().allMatch(record -> "UNKNOWN".equals(str(record, "state"))));
            assertTrue(fixture.store.list("modelRequest").stream().allMatch(request -> "UNKNOWN".equals(str(request, "state"))));
            assertEquals(1, num(map(fixture.store.get("task", "first"), "budget"), "usedCalls", -1));
        }
    }

    @Test
    void corruptPairRejectsTheWholeRecoveryBatchWithoutRestoringTheOtherValidRemote() throws Exception {
        try (Fixture fixture = new Fixture("corrupt")) {
            for (String taskId : List.of("first", "second")) {
                RequestObservation observer = fixture.observer(taskId, fixture.run(taskId, "route-" + taskId));
                try (AutoCloseable scope = observer.acquireApiRequest()) { assertTrue(observer.begin(Map.of())); }
            }
            Map<String, Object> record = fixture.store.list("modelRequestLease").stream().filter(value -> "first".equals(str(value, "taskId"))).findFirst().orElseThrow();
            map(record, "localProcessLease").put("requestId", "different-original-request"); fixture.store.put("modelRequestLease", record);
        }
        try (var store = new ExecutionStore(mapper, directory.resolve("corrupt").toString())) {
            ResourceManager replacement = new ResourceManager(); ModelRequestLeases reservations = store.installModelRequestLeases(replacement); reservations.recover();
            assertTrue(replacement.admission().blocked()); assertTrue(replacement.diagnostics().holders().isEmpty());
            assertEquals("BLOCKED", map(reservations.diagnostics("", 200), "recovery").get("state"));
            assertEquals(409, assertThrows(ApiException.class, () -> reservations.validateReconciliations("second", List.of())).status());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reopenedFinishRecoversBeforeItsTransactionAndNeverAcceptsLateSuccess(boolean finishRequest) throws Exception {
        String runId, requestId, leaseId;
        try (Fixture fixture = new Fixture("lazy-finish-" + finishRequest)) {
            runId = fixture.run("task", "route-original"); RequestObservation observer = fixture.observer("task", runId);
            observer.acquireApiRequest(); assertTrue(observer.begin(Map.of()));
            requestId = observer.activeModelRequestId(); leaseId = observer.activeModelRequestLeaseId();
        }
        try (var store = new ExecutionStore(mapper, directory.resolve("lazy-finish-" + finishRequest).toString())) {
            ResourceManager replacement = new ResourceManager(); store.installModelRequestLeases(replacement);
            if (finishRequest) {
                assertEquals(409, assertThrows(ApiException.class, () -> store.finishModelRequest(requestId, obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED"))).status());
            } else store.finishAgentRun(runId, "UNKNOWN", "core reopened without original response");
            assertTrue(store.healthy()); assertEquals("UNKNOWN", store.get("modelRequest", requestId).get("state"));
            assertEquals("UNKNOWN", store.get("modelRequestLease", leaseId).get("state"));
            assertEquals(leaseId, replacement.diagnostics().holders().getFirst().leaseId());
            assertEquals(0, replacement.snapshot().getOrDefault("process", 0));
        }
    }

    @Test
    void legacyCompleteResponsesAndOldSuccessfulOrFailedRowsDoNotReserveUnknownRemoteCapacity() throws Exception {
        try (var store = new ExecutionStore(mapper, directory.resolve("legacy-complete").toString())) {
            store.put("modelRequest", obj("id", "unknown-response", "engine", "API", "unit", "API_REQUEST", "state", "UNKNOWN", "remoteOutcome", "RESPONSE_RECEIVED"));
            store.put("modelRequest", obj("id", "old-success", "engine", "API", "unit", "API_REQUEST", "state", "SUCCEEDED"));
            store.put("modelRequest", obj("id", "old-failure", "engine", "API", "unit", "API_REQUEST", "state", "FAILED"));
            ResourceManager resources = new ResourceManager(); ModelRequestLeases reservations = store.installModelRequestLeases(resources); reservations.recover();
            assertFalse(resources.admission().blocked()); assertEquals(0, resources.activeModels());
            assertEquals(0, num(map(reservations.diagnostics("", 200), "issues"), "total", -1));
            assertEquals(3, store.list("modelRequest").size()); assertTrue(store.list("modelRequestLease").isEmpty());
            assertFalse(store.get("modelRequest", "old-success").containsKey("remoteOutcome"));
            assertFalse(store.get("modelRequest", "old-failure").containsKey("remoteOutcome"));
        }
    }

    @Test
    void diagnosticsPaginationIsReadOnlyAndDoesNotClaimExternalOrLocalProcessCoverage() throws Exception {
        try (Fixture fixture = new Fixture("diagnostics")) {
            for (String taskId : List.of("first", "second")) {
                RequestObservation observer = fixture.observer(taskId, fixture.run(taskId, "route-" + taskId));
                try (AutoCloseable scope = observer.acquireApiRequest()) { assertTrue(observer.begin(Map.of())); }
            }
            List<Map<String, Object>> before = fixture.store.list("modelRequestLease");
            List<ResourceManager.LeaseSnapshot> holders = fixture.resources.diagnostics().holders();
            Map<String, Object> diagnostics = fixture.reservations.diagnostics("", 1);
            assertEquals(Set.of("protocolVersion", "scope", "capturedAt", "coreSessionId", "taskId", "admission", "recovery", "coverage", "reservations", "issues"), diagnostics.keySet());
            assertEquals("", diagnostics.get("taskId")); assertEquals(2, num(map(diagnostics, "reservations"), "total", -1));
            assertEquals(1, num(map(diagnostics, "reservations"), "returned", -1)); assertEquals(true, map(diagnostics, "reservations").get("hasMore"));
            assertEquals(obj("atomicWithResourceManager", false, "atomicWithExternalWaits", false, "osProcessesProbed", false, "providerStateProbed", false,
                "billingProbed", false, "localProcessRestored", false, "scope", "SINGLE_DATA_DIR"), map(diagnostics, "coverage"));
            assertEquals(before, fixture.store.list("modelRequestLease")); assertEquals(holders, fixture.resources.diagnostics().holders());
            assertEquals("first", fixture.reservations.diagnostics("first", 200).get("taskId"));
            for (int limit : new int[] {0, 201}) assertEquals(400, assertThrows(ApiException.class, () -> fixture.reservations.diagnostics("", limit)).status());
        }
    }

    @Test
    void schemaEighteenUpgradeKeepsOriginalCompletedRequestAndAddsOnlyTheNewLedgerIndexes() throws Exception {
        Path data = directory.resolve("schema-eighteen");
        Map<String, Object> original = obj("id", "original-complete", "engine", "API", "unit", "API_REQUEST", "state", "SUCCEEDED", "routeVersion", 4);
        try (var store = new ExecutionStore(mapper, data.toString())) { store.put("modelRequest", original); }
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var sql = database.createStatement()) { sql.execute("PRAGMA user_version=18"); }
        try (var store = new ExecutionStore(mapper, data.toString())) {
            assertEquals(original, store.get("modelRequest", "original-complete")); assertTrue(store.list("modelRequestLease").isEmpty());
            ResourceManager resources = new ResourceManager(); store.installModelRequestLeases(resources).recover(); assertFalse(resources.admission().blocked());
            try (var database = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var sql = database.createStatement()) {
                try (var version = sql.executeQuery("PRAGMA user_version")) { assertTrue(version.next()); assertEquals(ExecutionStore.SCHEMA_VERSION, version.getInt(1)); }
                try (var indexes = sql.executeQuery("SELECT count(*) FROM sqlite_master AS schema_index WHERE schema_index.type='index' AND schema_index.name IN ('entities_model_lease_request','entities_model_lease_task_state')")) {
                    assertTrue(indexes.next()); assertEquals(2, indexes.getInt(1));
                }
            }
        }
    }

}
