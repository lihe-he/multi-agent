package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class SharedModelRequestLeasesTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    private final class Fixture implements AutoCloseable {
        final Path data;
        final ExecutionStore store;
        final ResourceManager resources = new ResourceManager();
        final ModelRequestLeases reservations;
        final WorkbenchCatalog catalog;

        Fixture(String name) throws Exception {
            data = directory.resolve("data-" + name);
            store = new ExecutionStore(mapper, data.toString(), sharedDirectory().toString());
            catalog = new WorkbenchCatalog(store, new WorkspaceRuntime(mapper, data.toString()), new PlanValidator());
            reservations = store.installModelRequestLeases(resources);
            reservations.recover();
        }

        String run(String taskId, Map<String, Object> route) {
            store.put("project", obj("id", "project"));
            store.createTask(obj("id", taskId, "projectId", "project", "state", "DRAFT", "routeId", route.get("id"),
                "routeSnapshot", route, "evidence", new ArrayList<>(), "contract", obj("confirmed", true),
                "budget", obj("maxCalls", 5, "reserveCalls", 1, "usedCalls", 0, "usedDevelopmentCalls", 0, "usedReservedCalls", 0)));
            ApiModelRequestFixture.claim(store, taskId);
            String runId = str(store.queueAgentRun(taskId, obj("id", "implement", "kind", "IMPLEMENT", "role", "developer"), "workspace", "version", false), "id");
            store.beginOperation(taskId, "implement", "MODEL", "workspace", runId);
            return runId;
        }

        RequestObservation observer(String taskId, String runId) {
            return observer(taskId, runId, () -> false);
        }

        RequestObservation observer(String taskId, String runId, BooleanSupplier cancelled) {
            return new RequestObservation(store, catalog, taskId, runId, false, cancelled, new AtomicBoolean(), () -> { }, null, 0);
        }

        List<Map<String, Object>> reconciliations(String taskId) {
            return ApiModelRequestFixture.reconciliations(reservations.diagnostics(taskId, 200), "已核对原远端请求，解除原预约，执行结果与费用仍未知");
        }

        int sharedUsed() {
            return num(store.sharedModelCapacity().diagnostics(200), "usedModel", -1);
        }

        List<Map<String, Object>> sharedItems() {
            return objects(store.sharedModelCapacity().diagnostics(200).get("items"));
        }

        @Override
        public void close() throws Exception {
            store.close();
        }
    }

    private static final class PendingGrant implements AutoCloseable {
        final AtomicBoolean cancelled = new AtomicBoolean();
        final RequestObservation observer;
        final CompletableFuture<AutoCloseable> future;

        PendingGrant(Fixture fixture, String taskId, String runId) {
            observer = fixture.observer(taskId, runId, cancelled::get);
            future = CompletableFuture.supplyAsync(observer::acquireApiRequest);
        }

        AutoCloseable granted() throws Exception {
            return future.get(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws Exception {
            cancelled.set(true);
            try {
                future.get(5, TimeUnit.SECONDS).close();
            } catch (ExecutionException exception) {
                Throwable cause = exception.getCause();
                if (cause instanceof CancellationException) return;
                if (cause instanceof ApiException stopped && stopped.status() == 409) return;
                throw exception;
            }
        }
    }

    private static final class ModelService implements AutoCloseable {
        final HttpServer server;
        final HttpClient client = HttpClient.newHttpClient();
        final AtomicInteger requests = new AtomicInteger();

        ModelService() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    exchange.getRequestBody().readAllBytes();
                    requests.incrementAndGet();
                    byte[] body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
        }

        String baseUrl(String service) {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/" + service + "/v1";
        }

        void request(String service) throws Exception {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl(service) + "/chat/completions"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{\"model\":\"fixture\"}")).build();
            assertEquals(200, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
        }

        @Override
        public void close() {
            server.stop(0);
            client.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1", "/v1/", "/v1/chat/completions"})
    void endpointAndModelShareOneServiceDespiteDifferentDirectoryRouteAndProvider(String secondPath) throws Exception {
        try (Fixture first = new Fixture("same-first"); Fixture second = new Fixture("same-second")) {
            String firstRun = first.run("task", route("route-first", "first-provider", "http://127.0.0.1:48123/v1", "fixture"));
            String secondRun = second.run("task", route("route-second", "second-provider", "http://127.0.0.1:48123" + secondPath, "fixture"));
            assertNotEquals(first.store.sharedDataIdentity(), second.store.sharedDataIdentity());
            assertEquals(first.store.sharedModelCapacity().ledgerId(), second.store.sharedModelCapacity().ledgerId());
            assertEquals(first.store.get("agentRun", firstRun).get("modelCapacityKey"), second.store.get("agentRun", secondRun).get("modelCapacityKey"));
            RequestObservation firstObserver = first.observer("task", firstRun);
            try (AutoCloseable firstScope = firstObserver.acquireApiRequest()) {
                assertTrue(firstObserver.begin(Map.of()));
                try (PendingGrant pending = new PendingGrant(second, "task", secondRun)) {
                    await(() -> !second.resources.diagnostics().waiters().isEmpty());
                    assertFalse(pending.future.isDone());
                    assertNoRequestOrBudget(second, "task", secondRun);
                    assertEquals(1, second.sharedUsed());
                    try (var allProcesses = second.resources.acquire(Map.of("process", 4), () -> false)) {
                        assertEquals(4, second.resources.snapshot().get("process"));
                        assertFalse(pending.future.isDone(), "共享服务等待不持续持有本地 process");
                    }
                    complete(firstObserver);
                    try (AutoCloseable secondScope = pending.granted()) {
                        assertTrue(pending.observer.begin(Map.of()));
                        assertEquals(1, second.sharedUsed());
                        pending.observer.end(obj("state", "FAILED", "httpStatus", 500, "remoteOutcome", "RESPONSE_RECEIVED"));
                    }
                    assertEquals(0, second.sharedUsed());
                    assertTrue(second.resources.diagnostics().holders().isEmpty());
                }
            }
            assertTrue(first.resources.diagnostics().holders().isEmpty());
        }
    }

    @Test
    void thirdDirectoryWaitsForGlobalTwoWithoutSendingHttpOrSpendingBudgetOrHoldingProcess() throws Exception {
        try (ModelService service = new ModelService(); Fixture first = new Fixture("global-first");
             Fixture second = new Fixture("global-second"); Fixture third = new Fixture("global-third")) {
            String firstRun = first.run("task", route("route-first", "provider", service.baseUrl("first"), "fixture"));
            String secondRun = second.run("task", route("route-second", "provider", service.baseUrl("second"), "fixture"));
            String thirdRun = third.run("task", route("route-third", "provider", service.baseUrl("third"), "fixture"));
            RequestObservation firstObserver = first.observer("task", firstRun), secondObserver = second.observer("task", secondRun);
            try (AutoCloseable firstScope = firstObserver.acquireApiRequest(); AutoCloseable secondScope = secondObserver.acquireApiRequest()) {
                assertTrue(firstObserver.begin(Map.of()));
                service.request("first");
                assertTrue(secondObserver.begin(Map.of()));
                service.request("second");
                assertEquals(2, third.sharedUsed());
                AtomicBoolean cancelled = new AtomicBoolean();
                RequestObservation thirdObserver = third.observer("task", thirdRun, cancelled::get);
                CompletableFuture<Boolean> waiting = CompletableFuture.supplyAsync(() -> {
                    try (AutoCloseable scope = thirdObserver.acquireApiRequest()) {
                        if (!thirdObserver.begin(Map.of())) return false;
                        service.request("third");
                        complete(thirdObserver);
                        return true;
                    } catch (Exception exception) {
                        throw new IllegalStateException(exception);
                    }
                });
                try {
                    await(() -> !third.resources.diagnostics().waiters().isEmpty());
                    assertFalse(waiting.isDone());
                    assertEquals(2, service.requests.get(), "第三个核心等待时没有发出额外 HTTP");
                    assertNoRequestOrBudget(third, "task", thirdRun);
                    try (var allProcesses = third.resources.acquire(Map.of("process", 4), () -> false)) {
                        assertEquals(4, third.resources.snapshot().get("process"));
                        assertFalse(waiting.isDone());
                    }
                    complete(firstObserver);
                    assertTrue(waiting.get(5, TimeUnit.SECONDS));
                    assertEquals(3, service.requests.get());
                    assertEquals(1, third.sharedUsed());
                    assertEquals(1, num(map(third.store.get("task", "task"), "budget"), "usedCalls", -1));
                    assertTrue(third.resources.diagnostics().holders().isEmpty());
                } finally {
                    cancelled.set(true);
                    if (!waiting.isDone()) {
                        try { waiting.get(5, TimeUnit.SECONDS); }
                        catch (ExecutionException exception) { assertInstanceOf(CancellationException.class, exception.getCause().getCause()); }
                    }
                }
                complete(secondObserver);
                assertEquals(0, third.sharedUsed());
            }
        }
    }

    @Test
    void cancellingSharedCapacityWaitRemovesOnlyTheWaiterAndNeverCommitsItsRequest() throws Exception {
        try (Fixture owner = new Fixture("cancel-owner"); Fixture waiter = new Fixture("cancel-waiter")) {
            String ownerRun = owner.run("task", route("owner-route", "first-provider", "http://127.0.0.1:48123/v1", "fixture"));
            String waiterRun = waiter.run("task", route("waiter-route", "second-provider", "http://127.0.0.1:48123/v1", "fixture"));
            RequestObservation observer = owner.observer("task", ownerRun);
            try (AutoCloseable scope = observer.acquireApiRequest()) {
                assertTrue(observer.begin(Map.of()));
                List<Map<String, Object>> original = owner.sharedItems();
                try (PendingGrant pending = new PendingGrant(waiter, "task", waiterRun)) {
                    await(() -> !waiter.resources.diagnostics().waiters().isEmpty());
                    pending.cancelled.set(true);
                    ExecutionException failure = assertThrows(ExecutionException.class, pending::granted);
                    assertInstanceOf(CancellationException.class, failure.getCause());
                }
                assertTrue(waiter.resources.diagnostics().waiters().isEmpty());
                assertTrue(waiter.resources.diagnostics().holders().isEmpty());
                assertNoRequestOrBudget(waiter, "task", waiterRun);
                assertEquals(original, owner.sharedItems());
                complete(observer);
            }
        }
    }

    @Test
    void failedLocalBeginTransactionAbortsPreparedSharedReservationWithoutAnyBudgetOrRequest() throws Exception {
        try (Fixture fixture = new Fixture("begin-failure")) {
            String runId = fixture.run("task", defaultRoute("route"));
            RequestObservation observer = fixture.observer("task", runId);
            String leaseId;
            try (AutoCloseable scope = observer.acquireApiRequest()) {
                Map<String, Object> prepared = fixture.sharedItems().getFirst();
                leaseId = str(prepared, "leaseId");
                assertEquals("PREPARED", prepared.get("state"));
                execute(fixture.data.resolve("workbench.sqlite"), "CREATE TRIGGER reject_begin BEFORE INSERT ON entities WHEN new.kind='modelRequestLease' BEGIN SELECT RAISE(ABORT,'injected local begin failure'); END");
                assertEquals(503, assertThrows(ApiException.class, () -> observer.begin(Map.of())).status());
                assertEquals("PREPARED", sharedRow(leaseId).get("state"));
            }
            assertFalse(fixture.store.healthy());
            assertNoRequestOrBudget(fixture, "task", runId);
            assertEquals(0, fixture.sharedUsed());
            assertEquals("RELEASED", sharedRow(leaseId).get("state"));
            assertEquals("UNBOUND_ABORTED", sharedRow(leaseId).get("releaseReason"));
            assertTrue(fixture.resources.diagnostics().holders().isEmpty());
        }
    }

    @Test
    void budgetDenialReturnsPreparedSharedCapacityWithoutInventingARequest() throws Exception {
        try (Fixture fixture = new Fixture("budget-denied")) {
            String runId = fixture.run("task", defaultRoute("route"));
            fixture.store.editTask("task", task -> map(task, "budget").putAll(obj("maxCalls", 1, "reserveCalls", 1)), null, "");
            RequestObservation observer = fixture.observer("task", runId);
            String leaseId;
            try (AutoCloseable scope = observer.acquireApiRequest()) {
                leaseId = str(fixture.sharedItems().getFirst(), "leaseId");
                assertFalse(observer.begin(Map.of()));
            }
            assertTrue(fixture.store.healthy());
            assertNoRequestOrBudget(fixture, "task", runId);
            assertEquals(0, fixture.sharedUsed());
            assertEquals("UNBOUND_ABORTED", sharedRow(leaseId).get("releaseReason"));
            assertTrue(fixture.resources.diagnostics().holders().isEmpty());
        }
    }

    @Test
    void unknownSurvivesOwnerCloseAndReopenAndOnlyOriginalIdentityAndVersionReleaseItOnce() throws Exception {
        String requestId, leaseId, originalCore;
        Map<String, Object> originalRemote, originalShared;
        List<Map<String, Object>> entries;
        try (Fixture owner = new Fixture("unknown-owner")) {
            String runId = owner.run("task", defaultRoute("owner-route"));
            originalCore = owner.store.coreSessionId();
            RequestObservation observer = owner.observer("task", runId);
            try (AutoCloseable scope = observer.acquireApiRequest()) {
                assertTrue(observer.begin(Map.of()));
                requestId = observer.activeModelRequestId();
                leaseId = observer.activeModelRequestLeaseId();
            }
            Map<String, Object> record = owner.store.get("modelRequestLease", leaseId);
            originalRemote = map(record, "remoteLease");
            originalShared = map(record, "sharedCapacity");
            entries = owner.reconciliations("task");
            assertEquals("UNKNOWN", record.get("state"));
            assertEquals("UNKNOWN", sharedRow(leaseId).get("state"));
            assertEquals(1, owner.sharedUsed());
            assertEquals(0, owner.resources.snapshot().getOrDefault("process", 0));
        }
        try (Fixture waiter = new Fixture("unknown-waiter")) {
            String waiterRun = waiter.run("task", defaultRoute("other-route"));
            try (PendingGrant pending = new PendingGrant(waiter, "task", waiterRun)) {
                await(() -> !waiter.resources.diagnostics().waiters().isEmpty());
                assertEquals(1, waiter.sharedUsed());
                assertFalse(pending.future.isDone(), "原核心退出不释放 UNKNOWN");
                assertNoRequestOrBudget(waiter, "task", waiterRun);
                try (Fixture reopened = new Fixture("unknown-owner")) {
                    assertNotEquals(originalCore, reopened.store.coreSessionId());
                    assertFalse(reopened.resources.admission().blocked());
                    Map<String, Object> record = reopened.store.get("modelRequestLease", leaseId);
                    assertEquals(originalRemote, map(record, "remoteLease"));
                    assertEquals(originalShared, map(record, "sharedCapacity"));
                    assertEquals(originalCore, map(record, "source").get("ownerCoreSessionId"));
                    assertEquals(entries, reopened.reconciliations("task"));
                    assertEquals(leaseId, reopened.resources.diagnostics().holders().getFirst().leaseId());
                    assertEquals(0, reopened.resources.snapshot().getOrDefault("process", 0));
                    Map<String, Object> stale = new LinkedHashMap<>(entries.getFirst());
                    stale.put("expectedVersion", num(record, "version", 0) - 1);
                    assertEquals(409, assertThrows(ApiException.class, () -> reopened.reservations.reconcile("task", List.of(stale))).status());
                    Map<String, Object> wrongRequest = new LinkedHashMap<>(entries.getFirst());
                    wrongRequest.put("modelRequestId", "another-request");
                    assertEquals(409, assertThrows(ApiException.class, () -> reopened.reservations.reconcile("task", List.of(wrongRequest))).status());
                    assertEquals(1, reopened.sharedUsed());
                    reopened.reservations.reconcile("task", entries);
                    Map<String, Object> released = sharedRow(leaseId);
                    assertEquals("RELEASED", released.get("state"));
                    assertEquals("USER_RECONCILED", released.get("releaseReason"));
                    assertEquals(409, assertThrows(ApiException.class, () -> reopened.reservations.reconcile("task", entries)).status());
                    assertEquals(released, sharedRow(leaseId));
                    assertEquals("UNKNOWN", reopened.store.get("modelRequest", requestId).get("state"));
                    assertEquals("UNKNOWN", map(reopened.store.get("modelRequest", requestId), "usage").get("cost"));
                    assertEquals(1, num(map(reopened.store.get("task", "task"), "budget"), "usedCalls", -1));
                    assertTrue(reopened.resources.diagnostics().holders().isEmpty());
                }
                try (AutoCloseable available = pending.granted()) {
                    assertEquals(1, waiter.sharedUsed());
                    assertNoRequestOrBudget(waiter, "task", waiterRun);
                }
                assertEquals(0, waiter.sharedUsed());
            }
        }
    }

    @Test
    void foreignDirectoryCannotReconcileOrProjectAnOwnersOriginalUnknownEvenWithTheSameTaskId() throws Exception {
        try (Fixture owner = new Fixture("foreign-owner"); Fixture foreign = new Fixture("foreign-other")) {
            String ownerRun = owner.run("task", defaultRoute("owner-route"));
            foreign.run("task", defaultRoute("foreign-route"));
            RequestObservation observer = owner.observer("task", ownerRun);
            String leaseId;
            try (AutoCloseable scope = observer.acquireApiRequest()) {
                assertTrue(observer.begin(Map.of()));
                leaseId = observer.activeModelRequestLeaseId();
            }
            Map<String, Object> original = owner.store.get("modelRequestLease", leaseId);
            List<Map<String, Object>> originalShared = owner.sharedItems();
            assertEquals(409, assertThrows(ApiException.class, () -> foreign.reservations.reconcile("task", owner.reconciliations("task"))).status());
            assertEquals(409, assertThrows(ApiException.class, () -> foreign.store.sharedModelCapacity().project(foreign.store.sharedDataIdentity(), original)).status());
            assertEquals(409, assertThrows(ApiException.class, () -> foreign.store.sharedModelCapacity().recover(foreign.store.sharedDataIdentity(), foreign.store.coreSessionId(), List.of(original))).status());
            assertEquals(originalShared, owner.sharedItems());
            assertEquals(original, owner.store.get("modelRequestLease", leaseId));
            assertTrue(foreign.store.list("modelRequestLease").isEmpty());
            owner.reservations.reconcile("task", owner.reconciliations("task"));
            assertEquals(0, foreign.sharedUsed());
        }
    }

    @Test
    void failedSharedBindKeepsTheCommittedRequestAndPreparedSlotUntilOwnerRecovery() throws Exception {
        String requestId, leaseId;
        Map<String, Object> originalRemote;
        try (Fixture owner = new Fixture("bind-failure")) {
            String runId = owner.run("task", defaultRoute("owner-route"));
            RequestObservation observer = owner.observer("task", runId);
            try (AutoCloseable scope = observer.acquireApiRequest()) {
                rejectSharedState("HELD");
                assertEquals(503, assertThrows(ApiException.class, () -> observer.begin(Map.of())).status());
                Map<String, Object> request = owner.store.list("modelRequest").getFirst();
                requestId = str(request, "id");
                leaseId = str(request, "modelRequestLeaseId");
                originalRemote = map(owner.store.get("modelRequestLease", leaseId), "remoteLease");
                assertEquals("", observer.activeModelRequestId());
                assertEquals("DISPATCHING", request.get("state"));
                assertEquals("HELD", owner.store.get("modelRequestLease", leaseId).get("state"));
                assertEquals("PREPARED", sharedRow(leaseId).get("state"));
                assertEquals(1, num(map(owner.store.get("task", "task"), "budget"), "usedCalls", -1));
                assertTrue(owner.resources.admission().blocked());
            }
            assertEquals(1, owner.resources.activeModels(), "本地已提交后关闭作用域不能撤销 PREPARED");
            assertEquals(0, owner.resources.snapshot().getOrDefault("process", 0));
            assertEquals(1, owner.sharedUsed());
            assertEquals("PREPARED", sharedRow(leaseId).get("state"));
        }
        execute(sharedDatabase(), "DROP TRIGGER reject_shared_projection");
        try (Fixture reopened = new Fixture("bind-failure"); Fixture other = new Fixture("bind-other")) {
            assertFalse(reopened.resources.admission().blocked());
            assertEquals("UNKNOWN", reopened.store.get("modelRequest", requestId).get("state"));
            assertEquals("UNKNOWN", reopened.store.get("modelRequestLease", leaseId).get("state"));
            assertEquals(originalRemote, map(reopened.store.get("modelRequestLease", leaseId), "remoteLease"));
            assertEquals("UNKNOWN", sharedRow(leaseId).get("state"));
            String otherRun = other.run("task", defaultRoute("other-route"));
            try (PendingGrant pending = new PendingGrant(other, "task", otherRun)) {
                await(() -> !other.resources.diagnostics().waiters().isEmpty());
                assertFalse(pending.future.isDone());
                reopened.reservations.reconcile("task", reopened.reconciliations("task"));
                try (AutoCloseable available = pending.granted()) { assertEquals(1, other.sharedUsed()); }
                assertEquals(0, other.sharedUsed());
            }
        }
    }

    @Test
    void failedSharedReleaseKeepsCapacityAfterLocalResponseAndOwnerRecoveryProjectsTheOriginalRelease() throws Exception {
        String requestId, leaseId;
        try (Fixture owner = new Fixture("release-failure")) {
            String runId = owner.run("task", defaultRoute("owner-route"));
            RequestObservation observer = owner.observer("task", runId);
            AutoCloseable scope = observer.acquireApiRequest();
            assertTrue(observer.begin(Map.of()));
            requestId = observer.activeModelRequestId();
            leaseId = observer.activeModelRequestLeaseId();
            rejectSharedState("RELEASED");
            assertEquals(503, assertThrows(ApiException.class, () -> complete(observer)).status());
            assertEquals("SUCCEEDED", owner.store.get("modelRequest", requestId).get("state"));
            assertEquals("RELEASED", owner.store.get("modelRequestLease", leaseId).get("state"));
            assertEquals("HELD", sharedRow(leaseId).get("state"));
            assertTrue(owner.resources.admission().blocked());
            assertEquals(409, assertThrows(ApiException.class, scope::close).status());
            assertEquals(1, owner.resources.activeModels());
            assertEquals(0, owner.resources.snapshot().getOrDefault("process", 0));
            try (Fixture other = new Fixture("release-other")) {
                String otherRun = other.run("task", defaultRoute("other-route"));
                try (PendingGrant pending = new PendingGrant(other, "task", otherRun)) {
                    await(() -> !other.resources.diagnostics().waiters().isEmpty());
                    assertFalse(pending.future.isDone());
                    assertNoRequestOrBudget(other, "task", otherRun);
                    assertEquals(1, other.sharedUsed());
                }
            }
        }
        execute(sharedDatabase(), "DROP TRIGGER reject_shared_projection");
        try (Fixture reopened = new Fixture("release-failure")) {
            assertFalse(reopened.resources.admission().blocked());
            assertEquals("SUCCEEDED", reopened.store.get("modelRequest", requestId).get("state"));
            assertEquals("RELEASED", sharedRow(leaseId).get("state"));
            assertEquals("RESPONSE_RECEIVED", sharedRow(leaseId).get("releaseReason"));
            assertEquals(0, reopened.sharedUsed());
            assertTrue(reopened.resources.diagnostics().holders().isEmpty());
            assertEquals(1, num(map(reopened.store.get("task", "task"), "budget"), "usedCalls", -1));
            Map<String, Object> released = sharedRow(leaseId);
            reopened.store.sharedModelCapacity().recover(reopened.store.sharedDataIdentity(), reopened.store.coreSessionId(), reopened.store.list("modelRequestLease"));
            assertEquals(released, sharedRow(leaseId), "相同原释放事实重复投影不增加版本");
        }
    }

    @Test
    void onlyReopeningOriginalDirectoryRecoversAnOrphanPreparedReservationWithNoLocalCommit() throws Exception {
        String leaseId;
        try (Fixture owner = new Fixture("orphan-owner")) {
            String runId = owner.run("task", defaultRoute("owner-route"));
            owner.observer("task", runId).acquireApiRequest();
            leaseId = str(owner.sharedItems().getFirst(), "leaseId");
            assertEquals("PREPARED", sharedRow(leaseId).get("state"));
            assertNoRequestOrBudget(owner, "task", runId);
        }
        try (Fixture other = new Fixture("orphan-other")) {
            String otherRun = other.run("task", defaultRoute("other-route"));
            assertEquals("PREPARED", sharedRow(leaseId).get("state"));
            try (PendingGrant pending = new PendingGrant(other, "task", otherRun)) {
                await(() -> !other.resources.diagnostics().waiters().isEmpty());
                assertFalse(pending.future.isDone(), "其他 DATA_DIR 的恢复不得清理原孤儿预留");
                try (Fixture reopened = new Fixture("orphan-owner")) {
                    assertFalse(reopened.resources.admission().blocked());
                    assertTrue(reopened.store.list("modelRequest").isEmpty());
                    assertTrue(reopened.store.list("modelRequestLease").isEmpty());
                    assertEquals("RELEASED", sharedRow(leaseId).get("state"));
                    assertEquals("OWNER_RECOVERY_UNBOUND", sharedRow(leaseId).get("releaseReason"));
                }
                try (AutoCloseable available = pending.granted()) { assertEquals(1, other.sharedUsed()); }
                assertEquals(0, other.sharedUsed());
            }
        }
    }

    @Test
    void busySharedDatabaseRetriesOutsideLocalProcessHoldAndCancelsWithoutCommitting() throws Exception {
        try (Fixture fixture = new Fixture("busy-shared")) {
            String runId = fixture.run("task", defaultRoute("route"));
            try (var database = DriverManager.getConnection("jdbc:sqlite:" + sharedDatabase()); var sql = database.createStatement()) {
                sql.execute("BEGIN IMMEDIATE");
                try (PendingGrant pending = new PendingGrant(fixture, "task", runId)) {
                    await(() -> !fixture.resources.diagnostics().waiters().isEmpty());
                    assertFalse(pending.future.isDone());
                    try (var allProcesses = fixture.resources.acquire(Map.of("process", 4), () -> false)) {
                        assertEquals(4, fixture.resources.snapshot().get("process"));
                        assertFalse(pending.future.isDone());
                        assertFalse(fixture.resources.admission().blocked());
                    }
                    assertNoRequestOrBudget(fixture, "task", runId);
                } finally {
                    sql.execute("ROLLBACK");
                }
            }
            assertEquals(0, fixture.sharedUsed());
            assertTrue(fixture.resources.diagnostics().holders().isEmpty());
            assertTrue(fixture.resources.diagnostics().waiters().isEmpty());
            assertTrue(fixture.store.healthy());
        }
    }

    @Test
    void finishingRunWithoutReceiptProjectsUnknownAfterTheOriginalLocalTransaction() throws Exception {
        try (Fixture fixture = new Fixture("run-fallback")) {
            String runId = fixture.run("task", defaultRoute("route"));
            try (var scope = fixture.reservations.acquire("task", runId, () -> false)) {
                String requestId = fixture.store.beginModelRequest("task", runId, false, Map.of(), scope);
                String leaseId = str(fixture.store.get("modelRequest", requestId), "modelRequestLeaseId");
                fixture.store.finishAgentRun(runId, "UNKNOWN", "原执行结束，未取得完整回执");
                assertEquals("UNKNOWN", fixture.store.get("modelRequestLease", leaseId).get("state"));
                assertEquals("UNKNOWN", sharedRow(leaseId).get("state"));
                assertEquals(1, fixture.sharedUsed());
                assertEquals(1, fixture.resources.activeModels());
                Map<String, Object> publicRecord = objects(map(fixture.reservations.diagnostics("task", 200), "reservations").get("items")).getFirst();
                assertFalse(publicRecord.containsKey("sharedCapacity"), "目录内 v1 回执保持原字段，跨目录来源由共享诊断提供");
            }
            assertEquals(0, fixture.resources.snapshot().getOrDefault("process", 0));
        }
    }

    @Test
    void failedFallbackProjectionKeepsLocalUnknownAndRemoteUntilOwnerRecovery() throws Exception {
        String leaseId;
        try (Fixture fixture = new Fixture("fallback-failure")) {
            String runId = fixture.run("task", defaultRoute("route"));
            try (var scope = fixture.reservations.acquire("task", runId, () -> false)) {
                String requestId = fixture.store.beginModelRequest("task", runId, false, Map.of(), scope);
                leaseId = str(fixture.store.get("modelRequest", requestId), "modelRequestLeaseId");
                rejectSharedState("UNKNOWN");
                assertEquals(503, assertThrows(ApiException.class,
                    () -> fixture.store.finishAgentRun(runId, "UNKNOWN", "缺少原模型回执")).status());
                assertEquals("UNKNOWN", fixture.store.get("agentRun", runId).get("state"));
                assertEquals("UNKNOWN", fixture.store.get("modelRequestLease", leaseId).get("state"));
                assertEquals("HELD", sharedRow(leaseId).get("state"));
                assertTrue(fixture.resources.admission().blocked());
                assertEquals(1, fixture.resources.activeModels());
            }
        }
        execute(sharedDatabase(), "DROP TRIGGER reject_shared_projection");
        try (Fixture reopened = new Fixture("fallback-failure")) {
            assertFalse(reopened.resources.admission().blocked());
            assertEquals("UNKNOWN", sharedRow(leaseId).get("state"));
            assertEquals(1, reopened.sharedUsed());
            assertEquals(0, reopened.resources.snapshot().getOrDefault("process", 0));
        }
    }

    private Path sharedDirectory() {
        return directory.resolve("shared-capacity");
    }

    private Path sharedDatabase() {
        return sharedDirectory().resolve("model-capacity.sqlite");
    }

    private Map<String, Object> route(String routeId, String provider, String baseUrl, String model) {
        return obj("id", routeId, "version", 7, "engine", "API", "provider", provider, "baseUrl", baseUrl, "model", model);
    }

    private Map<String, Object> defaultRoute(String routeId) {
        return route(routeId, "fixture-provider", "http://127.0.0.1:48123/v1", "fixture");
    }

    private void complete(RequestObservation observer) {
        observer.end(obj("state", "SUCCEEDED", "httpStatus", 200, "remoteOutcome", "RESPONSE_RECEIVED"));
    }

    private void assertNoRequestOrBudget(Fixture fixture, String taskId, String runId) {
        assertTrue(fixture.store.list("modelRequest").isEmpty());
        assertTrue(fixture.store.list("modelRequestLease").isEmpty());
        assertEquals(0, num(map(fixture.store.get("task", taskId), "budget"), "usedCalls", -1));
        assertEquals(0, num(fixture.store.get("agentRun", runId), "calls", -1));
    }

    private Map<String, Object> sharedRow(String leaseId) throws Exception {
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + sharedDatabase());
             var query = database.prepareStatement("SELECT reservation.body FROM shared_model_reservations AS reservation WHERE reservation.lease_id=?")) {
            query.setString(1, leaseId);
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next(), "原共享预约记录必须保留");
                return mapper.readValue(rows.getString(1), new TypeReference<Map<String, Object>>() { });
            }
        }
    }

    private void rejectSharedState(String state) throws Exception {
        execute(sharedDatabase(), "CREATE TRIGGER reject_shared_projection BEFORE INSERT ON shared_model_reservations WHEN new.state='" + state + "' BEGIN SELECT RAISE(ABORT,'injected shared projection failure'); END");
    }

    private void execute(Path database, String statement) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database); var sql = connection.createStatement()) {
            sql.execute(statement);
        }
    }

    private void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean(), "等待现场未在期限内出现");
    }
}
