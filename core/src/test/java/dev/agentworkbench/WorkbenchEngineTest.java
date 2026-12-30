package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.mcp.McpManager;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import dev.agentworkbench.runtime.ModelCallObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.InetSocketAddress;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(CheckpointFailureEvidence.class)
class WorkbenchEngineTest {
    @TempDir Path directory;
    private ExecutionStore store;
    private WorkspaceRuntime runtime;
    private WorkbenchCatalog catalog;
    private WorkbenchEngine engine;
    private ResourceManager resources;
    private Map<String, Object> project;
    private Map<String, Object> route;
    private final AtomicReference<String> version = new AtomicReference<>("version-1");
    private final AtomicInteger changes = new AtomicInteger(1);

    @BeforeEach
    void prepare() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        resources = new ResourceManager();
        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        runtime = mock(WorkspaceRuntime.class);
        Path source = Files.createDirectories(directory.resolve("source"));
        Path workspace = Files.createDirectories(directory.resolve("workspace"));
        when(runtime.inspect(anyString())).thenReturn(obj("path", source.toString(), "head", "baseline-head", "branch", "main", "dirty", false, "fileCount", 1, "files", List.of("app.js"), "modules", List.of("app")));
        when(runtime.prepare(anyString(), anyString(), anyBoolean())).thenReturn(obj("workspace", workspace.toString(), "baseline", "baseline-head", "version", "version-1"));
        when(runtime.fingerprint(anyString())).thenAnswer(ignored -> version.get());
        when(runtime.diff(anyString())).thenReturn("diff --git a/app.js b/app.js\n+working\n");
        when(runtime.reviewCopy(anyString(), anyString(), anyString())).thenReturn(directory.resolve("review").toString());
        when(runtime.verify(anyString(), anyString(), any(), any())).thenReturn(success("check passed"));
        normalModel();
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); catalog.defaults();
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper, null, Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
        project = catalog.importProject(obj("name", "sample", "path", source.toString()));
        route = catalog.saveRoute(obj("name", "local endpoint", "engine", "API", "model", "fixture", "provider", "fixture", "baseUrl", "http://127.0.0.1:18901/v1", "enabled", true));
    }

    @AfterEach
    void close() throws Exception { if (engine != null) { engine.shutdown(); } if (store != null) { store.close(); } }

    private void normalModel() throws Exception {
        when(runtime.run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any())).thenAnswer(invocation -> {
            BooleanSupplier acquire = invocation.getArgument(8);
            try {
                if (!acquire.getAsBoolean()) { return obj("status", "FAILED", "exitCode", 1, "output", "budget stopped"); }
            } catch (CancellationException exception) {
                return obj("status", "CANCELLED", "exitCode", -1, "output", "root stopped before model dispatch");
            }
            String prompt = invocation.getArgument(3);
            if (prompt.contains("kind=IMPLEMENT") || prompt.contains("kind=REPAIR")) { version.set("version-" + changes.incrementAndGet()); }
            completeModelResponse(acquire);
            return success(prompt.contains("kind=REVIEW") ? "{\"approved\":true,\"issues\":[]}" : "stage evidence");
        });
    }

    private static void completeModelResponse(BooleanSupplier acquire) {
        if (acquire instanceof ModelCallObserver observer) observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED"));
    }

    private void unchangedModel() throws Exception {
        doAnswer(invocation -> {
            BooleanSupplier acquire = invocation.getArgument(8);
            assertTrue(acquire.getAsBoolean());
            completeModelResponse(acquire);
            return success(((String) invocation.getArgument(3)).contains("kind=REVIEW")
                ? "{\"approved\":true,\"issues\":[]}" : "no content change");
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
    }

    private Map<String, Object> task(int maximum, int reserve) {
        return task(maximum, reserve, "implement sample behavior");
    }

    private Map<String, Object> task(int maximum, int reserve, String goal) {
        return catalog.createTask(obj("projectId", project.get("id"), "title", "make sample work", "goal", goal, "mode", "LEAD", "routeId", route.get("id"),
            "contract", obj("scope", List.of("**"), "acceptance", List.of("sample works"), "commands", List.of("node check.js")), "budget", obj("maxCalls", maximum, "reserveCalls", reserve)));
    }

    private Map<String, Object> await(String id, Set<String> states) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            Map<String, Object> task = store.get("task", id);
            if (states.contains(str(task, "state"))) {
                // 原八秒内同时等待根结束回执，文字终态不绕过配置与验收门禁。
                if (Set.of("AWAITING_ACCEPTANCE", "PAUSED", "CANCELLED", "FAILED", "WAITING_INPUT", "UNKNOWN").contains(str(task, "state"))) {
                    try { engine.requireExecutionSettled(id); }
                    catch (ApiException exception) { if (exception.status() != 409) throw exception; Thread.sleep(20); continue; }
                    task = store.get("task", id);
                    if (!states.contains(str(task, "state"))) continue;
                }
                return task;
            }
            Thread.sleep(20);
        }
        fail("Task did not reach expected state: " + store.get("task", id)); return obj();
    }

    private static Map<String, Object> success(String output) { return obj("status", "SUCCEEDED", "exitCode", 0, "output", output, "usage", obj("cost", "UNKNOWN")); }

    private Map<String, Object> partialDelivery(Map<String, Object> snapshot) {
        return obj("expectedState", snapshot.get("state"), "expectedUpdatedAt", snapshot.get("updatedAt"),
            "expectedVersion", str(snapshot, "version"), "confirmedFacts", "已复现输入问题",
            "failedAttempts", "原方案未通过边界测试", "openIssues", "等待计价规则",
            "artifacts", "保留工作区和原始测试记录", "resumeConditions", "明确边界后重跑");
    }

    private Map<String, Object> blockedDelivery(Map<String, Object> snapshot, String reason) {
        var body = partialDelivery(snapshot);
        body.put("reason", reason);
        body.put("expectedTaskExecutionId", str(snapshot, "taskExecutionId"));
        return body;
    }

    @ParameterizedTest
    @CsvSource({"DRAFT,GOAL_INVALID", "WAITING_INPUT,PREREQUISITE_CHANGED", "FAILED,APPROACH_INVALID", "PAUSED,NO_NEW_EVIDENCE"})
    void blockedDeliveryRetainsReasonWithoutStartingOrAccepting(String state, String reason) {
        String taskId = str(task(12, 2), "id");
        var snapshot = store.editTask(taskId, value -> value.put("state", state), null, "");
        var body = blockedDelivery(snapshot, reason);
        long cursor = store.latestEvent();
        var closed = engine.action(taskId, "blocked-delivery", body);
        assertEquals("CLOSED", closed.get("state"));
        assertEquals("BLOCKED", closed.get("outcome"));
        assertEquals(snapshot.get("budget"), closed.get("budget"));
        assertEquals(snapshot.get("plan"), closed.get("plan"));
        assertEquals(reason, map(closed, "blockedDelivery").get("reason"));
        assertEquals(state, map(closed, "blockedDelivery").get("sourceState"));
        assertFalse(closed.containsKey("partialDelivery"));
        assertFalse(closed.containsKey("acceptedAt"));
        assertEquals(closed, engine.action(taskId, "blocked-delivery", body));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "partial-delivery", partialDelivery(snapshot))).status());
        for (String action : List.of("accept", "resume", "approve", "pause", "cancel")) {
            assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, action, obj())).status());
        }
        assertTrue(store.taskDispatchRecords("taskExecution", taskId).isEmpty());
        assertTrue(store.list("repositoryIntegrationCandidate").isEmpty());
        var events = objects(store.events(taskId, cursor, 10).get("events"));
        assertEquals(List.of("BLOCKED_DELIVERY"), events.stream().map(event -> event.get("type")).toList());
        assertNotEquals(taskId, task(12, 2).get("id"));
    }

    @Test
    void blockedDeliveryPauseOnlyAffectsTheDisplayedExecution() {
        String taskId = str(task(12, 2), "id");
        var snapshot = store.editTask(taskId, value -> {
            value.put("state", "RUNNING");
            value.put("taskExecutionId", "current");
        }, null, "");
        var stale = obj("expectedTaskExecutionId", "previous");
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "pause", stale)).status());
        assertEquals(snapshot, store.get("task", taskId));
        var current = obj("expectedTaskExecutionId", "current");
        var paused = engine.action(taskId, "pause", current);
        assertEquals("PAUSED", paused.get("state"));
        assertFalse(paused.containsKey("blockedDelivery"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "pause", current)).status());
        assertEquals(paused, store.get("task", taskId));
    }

    @Test
    void blockedDeliveryRequiresOriginalAttemptAndPreservesTheReviewedVersion() throws Exception {
        String taskId = str(task(12, 2), "id");
        engine.action(taskId, "approve", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        var body = blockedDelivery(ready, "GOAL_INVALID");
        body.put("expectedTaskExecutionId", id());
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "blocked-delivery", body)).status());
        body.put("expectedTaskExecutionId", ready.get("taskExecutionId"));
        version.set("changed");
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "blocked-delivery", body)).status());
        assertEquals(ready, store.get("task", taskId));
        version.set(str(ready, "version"));
        var closed = engine.action(taskId, "blocked-delivery", body);
        assertEquals(ready.get("taskExecutionId"), map(closed, "blockedDelivery").get("taskExecutionId"));
        for (String key : List.of("evidence", "verification", "review", "budget", "version", "workspace")) {
            assertEquals(ready.get(key), closed.get(key), key);
        }
        body.put("reason", "APPROACH_INVALID");
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "blocked-delivery", body)).status());
        body.put("reason", "GOAL_INVALID");
        body.put("expectedTaskExecutionId", id());
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "blocked-delivery", body)).status());
        assertEquals(closed, store.get("task", taskId));
    }

    @Test
    void blockedDeliveryRejectsIncompleteInputAndUnsettledEffects() {
        String taskId = str(task(12, 2), "id");
        var task = store.get("task", taskId);
        var body = blockedDelivery(task, "GOAL_INVALID");
        for (String key : body.keySet()) {
            var incomplete = new LinkedHashMap<>(body);
            incomplete.remove(key);
            assertEquals(400, assertThrows(ApiException.class, () -> engine.action(taskId, "blocked-delivery", incomplete)).status(), key);
        }
        var unknown = blockedDelivery(task, "ACCEPTED");
        assertEquals(400, assertThrows(ApiException.class, () -> engine.action(taskId, "blocked-delivery", unknown)).status());
        assertEquals(400, assertThrows(ApiException.class, () -> engine.action(taskId, "partial-delivery", body)).status());
        store.put("dispatchAction", obj("id", id(), "taskId", taskId, "state", "PENDING"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "blocked-delivery", body)).status());
        assertEquals(task, store.get("task", taskId));
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUEUED", "RUNNING", "WAITING_RESOURCE", "PAUSING", "CANCELLING", "UNKNOWN", "COMPLETED", "CANCELLED"})
    void blockedDeliveryNeverStopsAnActiveOrAcceptedTask(String state) {
        String taskId = str(task(12, 2), "id");
        var before = store.editTask(taskId, value -> value.put("state", state), null, "");
        var body = blockedDelivery(before, "GOAL_INVALID");
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "blocked-delivery", body)).status());
        assertEquals(before, store.get("task", taskId));
    }

    @Test
    void partialDeliveryKeepsEvidenceWithoutAcceptingOrDispatchingAgain() throws Exception {
        String taskId = str(task(12, 2), "id");
        engine.action(taskId, "approve", obj());
        var before = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        var body = partialDelivery(before);
        var executions = store.taskDispatchRecords("taskExecution", taskId);
        long cursor = store.latestEvent();
        var result = engine.action(taskId, "partial-delivery", body);
        assertEquals("CLOSED", result.get("state"));
        assertEquals("PARTIAL", result.get("outcome"));
        assertFalse(result.containsKey("acceptedAt"));
        assertFalse(result.containsKey("acceptanceRecord"));
        assertTrue(store.list("repositoryIntegrationCandidate").isEmpty());
        for (String key : List.of("plan", "budget", "evidence", "review", "verification", "version", "workspace")) {
            assertEquals(before.get(key), result.get(key), key);
        }
        var receipt = map(result, "partialDelivery");
        assertEquals(before.get("taskExecutionId"), receipt.get("taskExecutionId"));
        assertEquals(before.get("version"), receipt.get("version"));
        assertEquals(before.get("updatedAt"), receipt.get("sourceUpdatedAt"));
        assertEquals("AWAITING_ACCEPTANCE", receipt.get("sourceState"));
        assertEquals("USER", receipt.get("actor"));
        assertEquals(body.get("openIssues"), receipt.get("openIssues"));
        assertEquals(result, engine.action(taskId, "partial-delivery", body));
        body.put("artifacts", "替换结果");
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "partial-delivery", body)).status());
        for (String action : List.of("accept", "pause", "cancel", "approve", "resume", "revalidate", "budget")) {
            assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, action, obj())).status(), action);
        }
        assertEquals(executions, store.taskDispatchRecords("taskExecution", taskId));
        assertEquals(result, store.get("task", taskId));
        var events = objects(store.events(taskId, cursor, 10).get("events"));
        assertEquals(List.of("PARTIAL_DELIVERY"), events.stream().map(event -> event.get("type")).toList());
        assertNotEquals(taskId, task(12, 2).get("id"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PAUSED", "WAITING_INPUT", "FAILED"})
    void partialDeliveryClosesExplainedBlockersWithoutWorkspace(String state) {
        String taskId = str(task(12, 2), "id");
        var before = store.editTask(taskId, value -> {
            value.put("state", state);
            value.put("error", "缺少环境");
            value.put("pendingRepair", obj("stage", "repair-1"));
        }, null, "");
        var result = engine.action(taskId, "partial-delivery", partialDelivery(before));
        assertEquals("CLOSED", result.get("state"));
        assertFalse(result.containsKey("pendingRepair"));
        assertEquals("缺少环境", result.get("error"));
        assertEquals(state, map(result, "partialDelivery").get("sourceState"));
        assertTrue(store.taskDispatchRecords("taskExecution", taskId).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"DRAFT", "UNKNOWN", "QUEUED", "RUNNING", "CANCELLING", "PAUSING", "COMPLETED", "CANCELLED"})
    void partialDeliveryRequiresStoppedAndUnacceptedTask(String state) {
        String taskId = str(task(12, 2), "id");
        var before = store.editTask(taskId, value -> value.put("state", state), null, "");
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "partial-delivery", partialDelivery(before))).status());
        assertEquals(before, store.get("task", taskId));
    }

    @Test
    void partialDeliveryRejectsInvalidInputAndChangedSnapshot() {
        String taskId = str(task(12, 2), "id");
        var before = store.editTask(taskId, value -> value.put("state", "PAUSED"), null, "");
        var body = partialDelivery(before);
        for (String key : body.keySet()) {
            var invalid = new LinkedHashMap<>(body);
            invalid.remove(key);
            assertEquals(400, assertThrows(ApiException.class, () -> engine.action(taskId, "partial-delivery", invalid)).status(), key);
            invalid.put(key, List.of("文本"));
            assertEquals(400, assertThrows(ApiException.class, () -> engine.action(taskId, "partial-delivery", invalid)).status(), key);
        }
        for (String text : List.of(" ", "　", "x".repeat(2001))) {
            body.put("openIssues", text);
            assertEquals(400, assertThrows(ApiException.class, () -> engine.action(taskId, "partial-delivery", body)).status());
        }
        body.put("openIssues", "尚未验证");
        body.put("acceptedAt", now());
        assertEquals(400, assertThrows(ApiException.class, () -> engine.action(taskId, "partial-delivery", body)).status());
        body.remove("acceptedAt");
        for (String key : List.of("expectedVersion", "expectedUpdatedAt", "expectedState")) {
            var stale = new LinkedHashMap<>(body);
            stale.put(key, "changed");
            assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "partial-delivery", stale)).status(), key);
        }
        assertEquals(before, store.get("task", taskId));
    }

    @Test
    void partialDeliveryRequiresMatchingFilesAndReleasedWriteProtection() throws Exception {
        String taskId = str(task(12, 2), "id");
        engine.action(taskId, "approve", obj());
        var before = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        version.set("changed");
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "partial-delivery", partialDelivery(before))).status());
        assertEquals(before, store.get("task", taskId));
        version.set(str(before, "version"));
        persistedWriteProtection(taskId);
        var held = store.get("task", taskId);
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "partial-delivery", partialDelivery(held))).status());
        assertEquals(held, store.get("task", taskId));
    }

    @ParameterizedTest
    @CsvSource({"operation,PREPARED", "teamOperation,DISPATCHED", "mcpOperation,UNKNOWN", "modelRequestLease,HELD",
        "modelRequestLease,UNKNOWN", "workerLease,UNKNOWN", "terminalSession,RUNNING", "dispatchAction,PENDING",
        "taskExecution,RUNNING", "workflowResourceLease,HELD", "agentRun,WAITING_CHILDREN", "subtask,RUNNING"})
    void partialDeliveryBlocksUnsettledEffects(String kind, String state) {
        String taskId = str(task(12, 2), "id");
        var before = store.editTask(taskId, value -> value.put("state", "FAILED"), null, "");
        store.put(kind, obj("id", id(), "taskId", taskId, "state", state));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "partial-delivery", partialDelivery(before))).status());
        assertEquals(before, store.get("task", taskId));
    }

    @Test
    void partialDeliveryStaysClosedAfterRestartAndKeepsTheFirstReceipt() throws Exception {
        String taskId = str(task(12, 2), "id");
        var before = store.editTask(taskId, value -> value.put("state", "WAITING_INPUT"), null, "");
        var request = partialDelivery(before);
        var closed = engine.action(taskId, "partial-delivery", request);
        long cursor = store.latestEvent();
        engine.shutdown();
        store.close();
        ObjectMapper mapper = new ObjectMapper();
        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        resources = new ResourceManager();
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper, null, Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
        engine.recover();
        assertEquals(closed, store.get("task", taskId));
        assertEquals(closed, engine.action(taskId, "partial-delivery", request));
        assertTrue(objects(store.events(taskId, cursor, 10).get("events")).isEmpty());
        assertTrue(store.taskDispatchRecords("taskExecution", taskId).isEmpty());
    }

    private String persistedAnalysis(String taskId, String state) {
        Map<String, Object> task = store.get("task", taskId); String sessionId = id();
        store.put("processSession", obj("id", sessionId, "type", "LANGUAGE_ANALYSIS", "taskId", taskId, "projectId", task.get("projectId"),
            "taskExecutionId", str(task, "taskExecutionId"), "dispatchActionId", str(task, "dispatchActionId"),
            "ownerCorePid", ProcessHandle.current().pid(), "ownerCoreStartedAt", ProcessHandle.current().info().startInstant().orElseThrow().toString(), "ownerCoreSessionId", store.coreSessionId(),
            "state", state, "launchPhase", "START_REQUESTED", "launchReceipt", "MISSING", "coverage", "OBSERVED_ONLY", "createdAt", now(),
            "analysisRequestId", "persisted-" + sessionId, "analysisIdentity", obj("snapshotId", "snapshot-1", "generationId", "generation-1", "authorizationVersion", 1)));
        return sessionId;
    }

    private Map<String, Object> persistedWriteProtection(String taskId) {
        Map<String, Object> task = store.get("task", taskId); String leaseId = id();
        Map<String, Object> lease = obj("id", leaseId, "taskId", taskId, "projectId", task.get("projectId"), "taskExecutionId", str(task, "taskExecutionId"),
            "dispatchActionId", str(task, "dispatchActionId"), "scopeKey", "analysis-test-" + leaseId, "state", "HELD", "protectionReleased", false, "ownerCoreSessionId", store.coreSessionId());
        store.put("workspaceWriteLease", lease);
        store.editTask(taskId, value -> value.put("workspaceWriteLeaseId", leaseId), "TEST_WRITE_PROTECTION", "持久门禁夹具，不表示实际OS写入锁");
        for (String kind : List.of("taskExecution", "dispatchAction")) {
            Map<String, Object> source = store.find(kind, str(task, kind.equals("taskExecution") ? "taskExecutionId" : "dispatchActionId"));
            if (source != null) { source.put("workspaceWriteLeaseId", leaseId); store.put(kind, source); }
        }
        return lease;
    }

    private Map<String, Object> awaitRootReceipt(String taskId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            // 任务和结束回执必须来自同一次读取，避免把停止中的快照配给最终回执。
            synchronized (store) {
                var task = store.get("task", taskId);
                var action = store.find("dispatchAction", str(task, "dispatchActionId"));
                if (action != null && action.containsKey("endedAt")) return task;
            }
            Thread.sleep(10);
        }
        fail("Original root did not finish: " + store.get("task", taskId)); return obj();
    }

    @ParameterizedTest
    @ValueSource(strings = {"LAUNCHING", "RUNNING", "STOP_REQUESTED", "UNKNOWN"})
    void persistedAnalysisWithoutAControlCannotPublishAStoppedTask(String state) {
        for (String action : List.of("pause", "cancel")) {
            String taskId = str(task(16, 5, "persisted analysis " + action + " stop gate"), "id"); persistedAnalysis(taskId, state);
            assertTrue(engine.languageAnalysis().hasUnsettledTask(taskId));
            assertEquals("UNKNOWN", engine.action(taskId, action, obj()).get("state"));
            assertNotEquals("CANCELLED", store.get("task", taskId).get("outcome"));
            assertEquals(409, assertThrows(ApiException.class, () -> engine.requireExecutionSettled(taskId)).status());
            assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "reconcile", obj("processesStopped", true, "sideEffectsChecked", true, "note", "A checkbox cannot clear analysis"))).status());
        }
        String other = str(task(16, 5, "unrelated task stop control"), "id"); assertEquals("PAUSED", engine.action(other, "pause", obj()).get("state"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"pause", "cancel"})
    void pendingRootAndWriteProtectionRemainOriginalWhenAnalysisIsUnsettled(String action) {
        String taskId = str(task(16, 5), "id");
        new TaskDispatchQueue(store).enqueue(taskId, "USER_APPROVAL", value -> map(value, "contract").put("confirmed", true));
        Map<String, Object> lease = persistedWriteProtection(taskId), task = store.get("task", taskId);
        Map<String, Object> execution = store.get("taskExecution", str(task, "taskExecutionId")), dispatch = store.get("dispatchAction", str(task, "dispatchActionId"));
        persistedAnalysis(taskId, "LAUNCHING");
        assertEquals("UNKNOWN", engine.action(taskId, action, obj()).get("state"));
        assertEquals(execution, store.get("taskExecution", str(execution, "id"))); assertEquals(dispatch, store.get("dispatchAction", str(dispatch, "id")));
        assertEquals("PENDING", dispatch.get("state")); assertEquals(0, num(dispatch, "dispatchCount", -1));
        assertEquals("UNKNOWN", store.get("workspaceWriteLease", str(lease, "id")).get("state"));
        assertFalse(bool(store.get("workspaceWriteLease", str(lease, "id")), "protectionReleased", true));
        verify(runtime, never()).releaseWorkspaceWrite(anyMap(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"LAUNCHING", "RUNNING", "STOP_REQUESTED", "UNKNOWN"})
    void activeRootFinishesUnknownWhilePersistedAnalysisStillNeedsReconciliation(String state) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        doAnswer(invocation -> {
            BooleanSupplier cancelled = invocation.getArgument(6); ModelCallObserver observer = invocation.getArgument(8);
            try (var scope = observer.acquireApiRequest()) {
                assertTrue(observer.begin(obj())); entered.countDown();
                while (!cancelled.getAsBoolean()) Thread.sleep(10);
                completeModelResponse(observer);
                return obj("status", "CANCELLED", "exitCode", -1, "output", "ordinary model fixture returned");
            }
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
        String taskId = str(task(16, 5), "id"); engine.action(taskId, "approve", obj()); assertTrue(entered.await(3, TimeUnit.SECONDS));
        Map<String, Object> original = store.get("task", taskId); String sessionId = persistedAnalysis(taskId, state);
        engine.action(taskId, "cancel", obj()); Map<String, Object> stopped = awaitRootReceipt(taskId);
        assertEquals("UNKNOWN", stopped.get("state")); assertNotEquals("CANCELLED", stopped.get("outcome"));
        assertEquals(original.get("taskExecutionId"), stopped.get("taskExecutionId")); assertEquals(original.get("dispatchActionId"), stopped.get("dispatchActionId"));
        assertEquals(1, num(store.get("dispatchAction", str(stopped, "dispatchActionId")), "dispatchCount", -1));
        assertEquals("UNKNOWN", store.get("dispatchAction", str(stopped, "dispatchActionId")).get("state"));
        assertTrue(store.list("operation").stream().noneMatch(operation -> taskId.equals(str(operation, "taskId")) && Set.of("PREPARED", "DISPATCHED", "UNKNOWN").contains(str(operation, "state"))));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.requireExecutionSettled(taskId)).status());
        engine.shutdown(); engine = null; store.close();
        resources = new ResourceManager();
        store = new ExecutionStore(new ObjectMapper(), directory.resolve("data").toString());
        assertEquals("LANGUAGE_ANALYSIS", store.get("processSession", sessionId).get("type"));
        assertEquals(original.get("taskExecutionId"), store.get("processSession", sessionId).get("taskExecutionId"));
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        engine = new WorkbenchEngine(store, catalog, runtime, resources, new ObjectMapper(), null, Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
        assertTrue(engine.languageAnalysis().hasUnsettledTask(taskId));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.requireExecutionSettled(taskId)).status());
        assertEquals("UNKNOWN", store.get("task", taskId).get("state"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"pause", "cancel"})
    void analysisAppearingAfterAStopReceiptIsRecheckedBeforeFinalWriteSettlement(String action) throws Exception {
        engine.shutdown(); store.close(); resources = new ResourceManager(); AtomicBoolean inserted = new AtomicBoolean(); AtomicReference<String> leaseId = new AtomicReference<>();
        ObjectMapper mapper = new ObjectMapper();
        store = new ExecutionStore(mapper, directory.resolve("analysis-finally").toString()) {
            @Override public Map<String, Object> editTask(String id, java.util.function.Consumer<Map<String, Object>> edit, String type, String message) {
                Map<String, Object> result = super.editTask(id, edit, type, message);
                if ("STOPPED".equals(type) && inserted.compareAndSet(false, true)) {
                    synchronized (this) { persistedAnalysis(id, "UNKNOWN"); leaseId.set(str(persistedWriteProtection(id), "id")); }
                }
                return result;
            }
        };
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); catalog.defaults();
        project = catalog.importProject(obj("name", "analysis final gate", "path", directory.resolve("source").toString()));
        route = catalog.saveRoute(obj("name", "local final gate", "engine", "API", "model", "fixture", "baseUrl", "http://127.0.0.1:18901/v1", "enabled", true));
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper, null, Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
        CountDownLatch entered = new CountDownLatch(1);
        doAnswer(invocation -> {
            BooleanSupplier cancelled = invocation.getArgument(6); entered.countDown();
            while (!cancelled.getAsBoolean()) Thread.sleep(10);
            return obj("status", "CANCELLED", "exitCode", -1, "output", "ordinary model fixture returned");
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
        String taskId = str(task(16, 5), "id"); engine.action(taskId, "approve", obj()); assertTrue(entered.await(3, TimeUnit.SECONDS));
        Map<String, Object> original = store.get("task", taskId); engine.action(taskId, action, obj());
        Map<String, Object> stopped = awaitRootReceipt(taskId);
        assertTrue(inserted.get()); assertEquals("UNKNOWN", stopped.get("state")); assertNotEquals("CANCELLED", stopped.get("outcome"));
        assertEquals(original.get("taskExecutionId"), stopped.get("taskExecutionId")); assertEquals(original.get("dispatchActionId"), stopped.get("dispatchActionId"));
        assertEquals("UNKNOWN", store.get("taskExecution", str(stopped, "taskExecutionId")).get("state"));
        assertEquals("UNKNOWN", store.get("workspaceWriteLease", leaseId.get()).get("state")); assertFalse(bool(store.get("workspaceWriteLease", leaseId.get()), "protectionReleased", true));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.requireExecutionSettled(taskId)).status());
        verify(runtime, never()).releaseWorkspaceWrite(anyMap(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"CLOSED", "RECONCILED"})
    void settledPersistedAnalysisDoesNotPermanentlyBlockTaskCancellation(String state) {
        String taskId = str(task(16, 5), "id"); persistedAnalysis(taskId, state);
        assertFalse(engine.languageAnalysis().hasUnsettledTask(taskId)); engine.languageAnalysis().requireTaskStopped(taskId);
        assertEquals("CANCELLED", engine.action(taskId, "cancel", obj()).get("state")); engine.requireExecutionSettled(taskId);
    }

    @ParameterizedTest
    @ValueSource(strings = {"LAUNCHING", "RUNNING", "STOP_REQUESTED", "UNKNOWN"})
    void shutdownKeepsPersistentAnalysisAndWriteProtectionUnconfirmed(String state) {
        String taskId = str(task(16, 5, "retain original analysis shutdown protection"), "id"), other = str(task(16, 5, "independent task survives analysis shutdown"), "id");
        new TaskDispatchQueue(store).enqueue(taskId, "USER_APPROVAL", value -> map(value, "contract").put("confirmed", true));
        Map<String, Object> lease = persistedWriteProtection(taskId); String sessionId = persistedAnalysis(taskId, state);
        Map<String, Object> original = store.get("task", taskId), dispatch = store.get("dispatchAction", str(original, "dispatchActionId"));
        store.editTask(taskId, value -> { value.put("state", "PAUSED"); value.put("outcome", "CANCELLED"); }, "TEST_STALE_STOP", "持久会话尚未核对，文字终态不能证明停止");
        engine.shutdown();
        assertEquals("UNKNOWN", store.get("task", taskId).get("state")); assertNotEquals("CANCELLED", store.get("task", taskId).get("outcome"));
        assertEquals(dispatch, store.get("dispatchAction", str(dispatch, "id"))); assertEquals("DRAFT", store.get("task", other).get("state"));
        assertFalse(bool(store.get("workspaceWriteLease", str(lease, "id")), "protectionReleased", true));
        assertEquals("LANGUAGE_ANALYSIS", store.get("processSession", sessionId).get("type")); assertTrue(engine.languageAnalysis().hasUnsettledTask(taskId));
        verify(runtime, never()).releaseWorkspaceWrite(anyMap(), anyString());
    }

    @Test
    void requestOutputRedactsCredentialsBeforeTruncatingAndRestartKeepsUnknown() throws Exception {
        String secret = "trace-secret-0123456789-abcdef";
        route = catalog.saveRoute(obj("id", route.get("id"), "name", "traced", "engine", "API", "model", "fixture", "baseUrl", "http://127.0.0.1:18901/v1", "apiKey", secret));
        doAnswer(invocation -> {
            ModelCallObserver observed = invocation.getArgument(8);
            if (!observed.begin(obj("inputBytes", 20, "inputDigest", "digest", "inputPreview", "x".repeat(5990) + secret))) return obj("status", "FAILED", "exitCode", -1);
            observed.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "outputPreview", "x".repeat(5990) + secret, "outputTruncated", true, "providerRequestId", secret, "usage", obj("inputTokens", 0, "outputTokens", "UNKNOWN")));
            return success("{\"approved\":true,\"issues\":[]}");
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
        String taskId = str(task(16, 5), "id"); engine.action(taskId, "approve", obj());
        await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        var requests = objects(store.modelRequestPage(taskId, "", 0, 30, "", "").get("requests"));
        assertEquals(3, requests.size());
        assertTrue(requests.stream().allMatch(request -> "SUCCEEDED".equals(str(request, "state"))));
        assertTrue(requests.stream().allMatch(request -> "[REDACTED]".equals(str(request, "providerRequestId"))));
        assertTrue(requests.stream().allMatch(request -> str(request, "outputPreview").length() == 6000 && !str(request, "outputPreview").contains("trace-secret")));
        assertTrue(requests.stream().allMatch(request -> str(request, "inputPreview").length() == 6000 && !str(request, "inputPreview").contains("trace-secret")));
        assertTrue(requests.stream().allMatch(request -> !bool(request, "inputTruncated", true)));
        assertTrue(requests.stream().allMatch(request -> bool(request, "outputTruncated", false)));
        String pendingTaskId = str(task(16, 5, "recover pending model observation from an active root"), "id");
        ApiModelRequestFixture.claim(store, pendingTaskId);
        String runId = str(store.queueAgentRun(pendingTaskId, obj("id", "restart", "role", "lead"), "workspace", "version", false), "id");
        store.beginOperation(pendingTaskId, "restart", "MODEL", "workspace", runId);
        RequestObservation pendingObserver = new RequestObservation(store, catalog, pendingTaskId, runId, false, () -> false, new AtomicBoolean(), () -> {}, null, 0);
        assertTrue(pendingObserver.begin(Map.of())); String pending = pendingObserver.activeModelRequestId();
        engine.recover();
        assertEquals("UNKNOWN", str(store.get("modelRequest", pending), "state"));
        assertEquals("SUCCEEDED", str(store.get("modelRequest", str(requests.getFirst(), "id")), "state"));
    }

    @Test
    void mcpReauthorizationUsesExpectedVersionAndPreservesBudget() {
        Map<String, Object> created = task(16, 5); String taskId = str(created, "id");
        Map<String, Object> updated = engine.action(taskId, "mcp-authorization", obj("expectedVersion", 1));
        assertEquals("DRAFT", str(updated, "state"));
        assertEquals(2, num(map(updated, "mcpAuthorization"), "version", 0));
        assertEquals(1, objects(updated.get("mcpAuthorizationHistory")).size());
        assertEquals(8, num(map(updated, "mcpBudget"), "maxCalls", 0));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "mcp-authorization", obj("expectedVersion", 1))).status());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void confirmedMcpActionFlowsFromTaskThroughEngineAndPersistsOnce(boolean loseResponse) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        AtomicInteger externalCalls = new AtomicInteger();
        AtomicReference<Map<String, Integer>> externalResources = new AtomicReference<>();
        HttpServer mcpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mcpServer.createContext("/mcp", exchange -> {
            try {
                Map<String, Object> request = mapper.readValue(exchange.getRequestBody(), new com.fasterxml.jackson.core.type.TypeReference<>() { });
                String method = str(request, "method");
                if (method.startsWith("notifications/")) { exchange.sendResponseHeaders(202, -1); return; }
                if ("tools/call".equals(method) && loseResponse) {
                    externalCalls.incrementAndGet(); externalResources.set(resources.snapshot()); exchange.close(); return;
                }
                Map<String, Object> result = switch (method) {
                    case "initialize" -> obj("protocolVersion", "2025-06-18", "capabilities", obj("tools", obj()), "serverInfo", obj("name", "engine-fixture", "version", "1"));
                    case "tools/list" -> obj("tools", List.of(obj("name", "write_note", "inputSchema", obj("type", "object", "properties", obj("text", obj("type", "string")), "required", List.of("text"), "additionalProperties", false))));
                    case "tools/call" -> {
                        externalCalls.incrementAndGet(); externalResources.set(resources.snapshot());
                        yield obj("content", List.of(obj("type", "text", "text", "written")), "isError", false);
                    }
                    default -> obj();
                };
                byte[] payload = mapper.writeValueAsBytes(obj("jsonrpc", "2.0", "id", request.get("id"), "result", result));
                exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(200, payload.length); exchange.getResponseBody().write(payload);
            } finally { exchange.close(); }
        });
        mcpServer.start();
        try {
            engine.shutdown();
            McpManager manager = new McpManager(store, mapper, catalog, resources);
            Map<String, Object> saved = manager.save(obj("name", "engine fixture", "transport", "HTTP", "url", "http://127.0.0.1:" + mcpServer.getAddress().getPort() + "/mcp",
                "enabled", true, "projectIds", List.of(str(project, "id")), "allowedTools", List.of("write_note")));
            Map<String, Object> discovery = manager.probe(str(saved, "id"));
            Map<String, Object> binding = obj("serverId", saved.get("id"), "name", "write_note", "configVersion", saved.get("version"),
                "definitionVersion", discovery.get("definitionVersion"), "fixedArguments", obj("text", "confirmed"), "timeoutMs", 5000);
            engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper, manager, Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
            when(runtime.runWithMcp(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any(), anyList(), any())).thenAnswer(invocation -> {
                ModelCallObserver observed = invocation.getArgument(8);
                if (!observed.begin(obj("round", 1))) return obj("status", "FAILED", "exitCode", 1, "output", "budget stopped");
                observed.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "finishReason", "tool_calls"));
                String originalRequest = observed.lastRequestId();
                assertFalse(originalRequest.isBlank());
                WorkspaceRuntime.FixedToolInvoker invoker = invocation.getArgument(10);
                List<Map<String, Object>> bindings = invocation.getArgument(9);
                Map<String, Object> dispatched = invoker.invoke(str(bindings.getFirst(), "alias"), originalRequest, "fixture-tool-1");
                if (loseResponse) {
                    assertEquals("UNKNOWN", str(dispatched, "state"));
                    return obj("status", "UNKNOWN", "exitCode", -1, "output", "MCP response was not confirmed");
                }
                assertEquals("ACKNOWLEDGED", str(dispatched, "state"));
                assertEquals(0, resources.activeModels());
                assertTrue(observed.begin(obj("round", 2)));
                assertEquals(1, resources.activeModels(), "The next model request must reacquire capacity");
                observed.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "finishReason", "tool_calls"));
                assertEquals(0, resources.activeModels(), "A complete model response releases its original remote before tool execution");
                var duplicate = invoker.invoke(str(bindings.getFirst(), "alias"), observed.lastRequestId(), "fixture-tool-2");
                assertTrue(bool(duplicate, "deduplicated", false));
                assertEquals(originalRequest, store.list("mcpOperation").getFirst().get("modelRequestId"));
                assertEquals("fixture-tool-1", store.list("mcpOperation").getFirst().get("toolCallId"));
                assertTrue(observed.begin(obj("round", 3)));
                assertEquals(1, resources.activeModels());
                observed.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "finishReason", "stop"));
                assertEquals(0, resources.activeModels());
                version.set("version-" + changes.incrementAndGet());
                return success("implementation stage completed");
            });
            Map<String, Object> created = catalog.createTask(obj("projectId", project.get("id"), "title", "MCP engine path", "goal", "run one confirmed external action",
                "mode", "LEAD", "routeId", route.get("id"), "mcpBindings", List.of(binding), "mcpBudget", obj("maxCalls", 2, "maxDurationMs", 10000),
                "contract", obj("scope", List.of("**"), "acceptance", List.of("action is acknowledged"), "commands", List.of("node check.js")),
                "budget", obj("maxCalls", 16, "reserveCalls", 5)));
            String taskId = str(created, "id"); engine.action(taskId, "approve", obj());
            Map<String, Object> completed = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "UNKNOWN", "WAITING_INPUT"));
            assertEquals(loseResponse ? "UNKNOWN" : "AWAITING_ACCEPTANCE", str(completed, "state"), completed::toString);
            assertEquals(1, externalCalls.get());
            assertEquals(0, externalResources.get().getOrDefault("model", 0));
            assertEquals(0, externalResources.get().getOrDefault("route:" + route.get("id"), 0));
            assertEquals(0, externalResources.get().getOrDefault("process", 0));
            assertEquals(1, externalResources.get().getOrDefault("tool", 0));
            assertTrue(resources.snapshot().values().stream().allMatch(count -> count == 0));
            assertEquals(1, num(map(completed, "mcpBudget"), "usedCalls", 0));
            assertEquals(5000, num(map(completed, "mcpBudget"), "committedDurationMs", 0));
            assertEquals(loseResponse ? "UNKNOWN" : "ACKNOWLEDGED", str(store.list("mcpOperation").getFirst(), "state"));
            if (loseResponse) {
                assertThrows(ApiException.class, () -> engine.action(taskId, "resume", obj()));
                assertThrows(ApiException.class, () -> engine.action(taskId, "accept", obj()));
                engine.shutdown();
                engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper, manager, Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
                var reconciled = engine.action(taskId, "reconcile", obj("processesStopped", true, "sideEffectsChecked", true,
                    "note", "Fixture action observed once; transport stopped", "modelRequestReconciliations", List.of()));
                assertEquals("PAUSED", str(reconciled, "state"));
                assertEquals("RECONCILED", str(store.list("mcpOperation").getFirst(), "state"));
                engine.action(taskId, "resume", obj());
                assertEquals("UNKNOWN", str(await(taskId, Set.of("UNKNOWN", "FAILED", "AWAITING_ACCEPTANCE")), "state"));
                assertEquals(1, externalCalls.get(), "Reconciliation and resume must not replay the external action");
                assertEquals(1, num(map(store.get("task", taskId), "mcpBudget"), "usedCalls", -1));
                assertEquals("RECONCILED", str(store.list("mcpOperation").getFirst(), "state"));
            }
        } finally { mcpServer.stop(0); }
    }

    @Test
    void realStageContractRequiresVerificationReviewAndHumanAcceptance() throws Exception {
        String id = str(task(16, 5), "id"); engine.action(id, "approve", obj());
        Map<String, Object> completed = await(id, Set.of("AWAITING_ACCEPTANCE", "FAILED", "UNKNOWN", "WAITING_INPUT"));
        assertEquals("AWAITING_ACCEPTANCE", str(completed, "state"), () -> completed.toString());
        assertEquals("PASSED", str(map(completed, "verification"), "status")); assertEquals("APPROVED", str(map(completed, "review"), "status"));
        assertTrue(objects(completed.get("evidence")).stream().anyMatch(item -> "BASELINE".equals(str(item, "kind"))));
        var runs = store.list("agentRun");
        assertEquals(3, runs.size());
        assertTrue(runs.stream().allMatch(run -> "SUCCEEDED".equals(str(run, "state")) && id.equals(str(run, "rootTaskId"))));
        assertEquals(num(map(completed, "budget"), "usedCalls", -1), runs.stream().mapToInt(run -> num(run, "calls", 0)).sum());
        assertTrue(runs.stream().allMatch(run -> !str(run, "evidenceId").isBlank() && !str(run, "operationId").isBlank()));
        assertEquals(1, runs.stream().filter(run -> bool(run, "reserved", false)).count());
        verify(runtime).reviewCopy(anyString(), eq(id), eq("version-2"));
        assertEquals("UNDETERMINED", str(completed, "outcome"));
        var accepted = engine.action(id, "accept", obj()); assertEquals("COMPLETED", str(accepted, "state")); assertEquals("SUCCESS", str(accepted, "outcome"));
    }

    @Test
    void rejectedActionWaitsForInputWithoutRunningLaterStages() throws Exception {
        AtomicInteger modelCalls = new AtomicInteger();
        doAnswer(invocation -> {
            BooleanSupplier acquire = invocation.getArgument(8); assertTrue(acquire.getAsBoolean()); modelCalls.incrementAndGet();
            completeModelResponse(acquire);
            return invocation.<String>getArgument(3).contains("kind=IMPLEMENT")
                ? obj("status", "WAITING_INPUT", "exitCode", -1, "output", "MCP definition changed; confirm authorization")
                : success("analysis completed");
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
        String taskId = str(task(16, 5), "id"); engine.action(taskId, "approve", obj());
        var blocked = await(taskId, Set.of("WAITING_INPUT", "FAILED", "UNKNOWN", "AWAITING_ACCEPTANCE"));
        assertEquals("WAITING_INPUT", str(blocked, "state"));
        assertTrue(str(blocked, "error").contains("confirm authorization"));
        assertEquals(2, modelCalls.get());
        assertEquals(2, num(map(blocked, "budget"), "usedCalls", -1));
        assertTrue(objects(blocked.get("evidence")).stream().noneMatch(item -> Set.of("REVIEW", "VERIFICATION").contains(str(item, "kind"))));
        assertTrue(store.list("operation").stream().allMatch(item -> "ACKNOWLEDGED".equals(str(item, "state"))));
    }

    @Test
    void changedContentCannotReusePriorAcceptanceEvidence() throws Exception {
        String id = str(task(16, 5), "id"); engine.action(id, "approve", obj()); await(id, Set.of("AWAITING_ACCEPTANCE"));
        version.set("manual-edit-after-review");
        ApiException rejected = assertThrows(ApiException.class, () -> engine.action(id, "accept", obj()));
        assertEquals(409, rejected.status()); assertEquals("AWAITING_ACCEPTANCE", str(store.get("task", id), "state"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"LEAD", "ROUNDTABLE", "PIPELINE"})
    void writerTimelineBindsOnlyOriginalPlatformReceipts(String mode) throws Exception {
        var task = catalog.createTask(obj("projectId", project.get("id"), "title", "receipt times", "goal", "implement sample behavior",
            "mode", mode, "routeId", route.get("id"), "budget", obj("maxCalls", 32, "reserveCalls", 5),
            "contract", obj("scope", List.of("**"), "acceptance", List.of("sample works"), "commands", List.of("node check.js", "node check.js"))));
        String taskId = str(task, "id");
        engine.action(taskId, "approve", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        var reports = objects(engine.verificationTimeline(ready).get("reports"));
        assertEquals(1, reports.size());
        var report = reports.getFirst();
        assertEquals("BOUND", report.get("state"));
        assertEquals("implement", report.get("stage"));
        var checks = objects(report.get("checks"));
        assertEquals(List.of("AFTER", "AFTER"), checks.stream().map(item -> item.get("timing")).toList());
        assertNotEquals(checks.getFirst().get("evidenceId"), checks.getLast().get("evidenceId"));
        var original = store.get("evidence", str(checks.getFirst(), "evidenceId"));
        var comparisons = objects(engine.verificationTimeline(ready).get("comparisons"));
        assertEquals(List.of("BOTH_PASSED", "BOTH_PASSED"), comparisons.stream().map(entry -> entry.get("result")).toList());
        assertEquals(2, strings(comparisons.getFirst().get("baselineEvidenceIds")).size());
        assertEquals(comparisons.getFirst().get("baselineEvidenceIds"), comparisons.getLast().get("baselineEvidenceIds"));
        store.delete("workerLease", str(original, "workerLeaseId"));
        var uncertain = objects(engine.verificationTimeline(ready).get("comparisons"));
        assertEquals("UNKNOWN", uncertain.getFirst().get("result"));
        assertEquals(comparisons.getLast(), uncertain.getLast());
        var changed = objects(engine.verificationTimeline(ready).get("reports")).getFirst();
        assertEquals("UNKNOWN", objects(changed.get("checks")).getFirst().get("timing"));
        assertEquals(checks.getLast(), objects(changed.get("checks")).getLast());
        store.delete("evidence", str(report, "evidenceId"));
        var missing = objects(engine.verificationTimeline(ready).get("reports")).getFirst();
        assertEquals("UNKNOWN", missing.get("state"));
        assertTrue(objects(missing.get("checks")).isEmpty());
        assertEquals(ready, store.get("task", taskId));
    }

    @ParameterizedTest
    @ValueSource(strings = {"LEAD", "ROUNDTABLE", "PIPELINE"})
    void everyRequiredCommandNeedsItsOwnOriginalReceipt(String mode) throws Exception {
        var task = catalog.createTask(obj("projectId", project.get("id"), "title", "repeat required check", "goal", "implement sample behavior",
            "mode", mode, "routeId", route.get("id"), "budget", obj("maxCalls", 32, "reserveCalls", 5),
            "contract", obj("scope", List.of("**"), "acceptance", List.of("sample works"), "commands", List.of("node check.js", "node check.js"))));
        String taskId = str(task, "id");
        engine.action(taskId, "approve", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        var checks = objects(ready.get("evidence")).stream().filter(item -> "VERIFICATION".equals(item.get("kind"))).toList();
        assertEquals(2, checks.size());
        store.delete("evidence", str(checks.getFirst(), "id"));
        assertAcceptanceBlocked(taskId);

        engine.action(taskId, "revalidate", obj());
        engine.action(taskId, "resume", obj());
        var retried = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals(ready.get("version"), retried.get("version"));
        assertTrue(objects(retried.get("evidence")).containsAll(checks));
        assertEquals("COMPLETED", engine.action(taskId, "accept", obj()).get("state"));
        assertEquals(1, store.list("repositoryIntegrationCandidate").size());
    }

    @ParameterizedTest
    @CsvSource({"verify,version", "review,version", "verify,workingDirectory", "review,workingDirectory",
        "verify,workerLeaseId", "review,workerLeaseId"})
    void acceptanceRequiresOriginalDispatchForEachGate(String stage, String field) throws Exception {
        String taskId = str(task(16, 5), "id");
        engine.action(taskId, "approve", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        var receipt = objects(ready.get("evidence")).stream().filter(item -> stage.equals(item.get("stage"))).findFirst().orElseThrow();
        var operation = store.get("operation", str(receipt, "operationId"));
        assertNotNull(operation.put(field, "previous"));
        store.put("operation", operation);
        assertAcceptanceBlocked(taskId);
    }

    @ParameterizedTest
    @ValueSource(strings = {"verify", "review"})
    void missingOriginalWorkerLeaseBlocksAcceptance(String stage) throws Exception {
        String taskId = str(task(16, 5), "id");
        engine.action(taskId, "approve", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        var receipt = objects(ready.get("evidence")).stream().filter(item -> stage.equals(item.get("stage"))).findFirst().orElseThrow();
        String leaseId = str(receipt, "workerLeaseId");
        assertEquals("RELEASED", store.get("workerLease", leaseId).get("state"));
        store.delete("workerLease", leaseId);
        assertTrue(assertAcceptanceBlocked(taskId).getMessage().contains("Worker 派发租约"));
    }

    @ParameterizedTest
    @CsvSource({"verify,workerLease,workerId", "verify,workerLease,epoch", "review,workerLease,workerId", "review,workerLease,epoch",
        "verify,operation,workerId", "review,operation,workerEpoch", "verify,evidence,workerEpoch", "review,evidence,workerId",
        "review,agentRun,workerId", "review,agentRun,workerEpoch"})
    void acceptanceRequiresTheOriginalWorkerAndEpoch(String stage, String kind, String field) throws Exception {
        String taskId = str(task(16, 5), "id");
        engine.action(taskId, "approve", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        var receipt = objects(ready.get("evidence")).stream().filter(item -> stage.equals(item.get("stage"))).findFirst().orElseThrow();
        var record = "evidence".equals(kind) ? receipt : store.get(kind, str(receipt, kind + "Id"));
        assertNotNull(record.put(field, "workerId".equals(field) ? id() : num(record, field, 0) + 1));
        store.put(kind, record);
        if ("evidence".equals(kind)) store.put("task", ready);
        assertAcceptanceBlocked(taskId);
    }

    @Test
    void confirmedGateReceiptsRemainValidAfterWorkerRestart() throws Exception {
        String taskId = str(task(16, 5), "id");
        engine.action(taskId, "approve", obj());
        await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        var original = engine.workerIdentity();
        engine.shutdown();
        engine = new WorkbenchEngine(store, catalog, runtime, resources, new ObjectMapper(), null, Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
        assertNotEquals(original.get("id"), engine.workerIdentity().get("id"));
        assertNotEquals(original.get("epoch"), engine.workerIdentity().get("epoch"));
        assertEquals("COMPLETED", engine.action(taskId, "accept", obj()).get("state"));
    }

    @ParameterizedTest
    @CsvSource({"verify,workingDirectory", "review,workingDirectory", "verify,operationKind", "review,operationKind",
        "verify,operationType", "review,operationType", "verify,agentRunId", "review,agentRunId"})
    void acceptanceRequiresTheOriginalLeaseAssignment(String stage, String field) throws Exception {
        String taskId = str(task(16, 5), "id");
        engine.action(taskId, "approve", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        var receipt = objects(ready.get("evidence")).stream().filter(item -> stage.equals(item.get("stage"))).findFirst().orElseThrow();
        var lease = store.get("workerLease", str(receipt, "workerLeaseId"));
        String otherAssignment = switch (field) {
            case "workingDirectory" -> "review".equals(stage) ? str(ready, "workspace") : str(map(ready, "review"), "workspace");
            case "operationKind" -> "teamOperation";
            case "operationType" -> "review".equals(stage) ? "VERIFICATION" : "REVIEW";
            default -> id();
        };
        assertNotEquals(otherAssignment, lease.put(field, otherAssignment));
        store.put("workerLease", lease);
        assertTrue(assertAcceptanceBlocked(taskId).getMessage().contains("Worker 派发租约"));
    }

    @Test
    void oneWayGateEvidenceRequiresRevalidationAndRetainsTheOriginal() throws Exception {
        String taskId = str(task(16, 5), "id");
        engine.action(taskId, "approve", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        var check = objects(ready.get("evidence")).stream().filter(item -> "VERIFICATION".equals(item.get("kind"))).findFirst().orElseThrow();
        var operation = store.get("operation", str(check, "operationId"));
        store.delete("workerLease", str(operation, "workerLeaseId"));
        for (String field : List.of("workerLeaseId", "workerId", "workerEpoch", "executionNodeId", "dispatchCount", "workingDirectory")) {
            operation.remove(field);
            check.remove(field);
        }
        check.remove("operationId");
        store.put("operation", operation);
        store.put("evidence", check);
        store.put("task", ready);
        assertAcceptanceBlocked(taskId);
        engine.action(taskId, "revalidate", obj());
        engine.action(taskId, "resume", obj());
        var retried = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertTrue(objects(retried.get("evidence")).contains(check));
        assertEquals(operation, store.get("operation", str(operation, "id")));
        assertEquals("COMPLETED", engine.action(taskId, "accept", obj()).get("state"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missingOperation", "missingRun", "changedResult", "sharedWorkspace", "blockingIssue", "invalidated",
        "nonIndependent", "malformedIssues", "missingLink", "unconfirmedRun", "conflictingConclusions"})
    void latestReviewRequiresIndependentApprovalForTheDeliveredVersion(String defect) throws Exception {
        String taskId = str(task(16, 5), "id");
        engine.action(taskId, "approve", obj());
        var first = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        engine.action(taskId, "revalidate", obj());
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals(first.get("version"), ready.get("version"));
        var latest = objects(ready.get("evidence")).getLast();
        assertEquals("REVIEW", latest.get("kind"));
        switch (defect) {
            case "missingOperation" -> store.delete("operation", str(latest, "operationId"));
            case "missingRun" -> store.delete("agentRun", str(latest, "agentRunId"));
            case "missingLink" -> latest.remove("operationId");
            case "unconfirmedRun" -> {
                var run = store.get("agentRun", str(latest, "agentRunId"));
                run.put("state", "FAILED");
                store.put("agentRun", run);
            }
            case "changedResult" -> latest.put("resultVersion", "edited-after-review");
            case "sharedWorkspace" -> latest.put("reviewWorkspace", ready.get("workspace"));
            case "nonIndependent" -> latest.put("independent", false);
            case "malformedIssues" -> latest.put("output", "{\"approved\":true,\"issues\":[null]}");
            case "conflictingConclusions" -> latest.put("output", "{\"approved\":true,\"issues\":[]}\n{\"approved\":false,\"issues\":[]}");
            case "blockingIssue" -> latest.put("output", "{\"approved\":true,\"issues\":[{\"severity\":\"blocking\"}]}");
            case "invalidated" -> ready.put("invalidatedEvidence", List.of(latest.get("id")));
            default -> fail(defect);
        }
        map(ready, "review").put("output", latest.get("output"));
        store.put("evidence", latest);
        store.put("task", ready);
        assertAcceptanceBlocked(taskId);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"approved\":true,\"issues\":[],\"decision\":\"reject\"}",
        "{\"approved\":true,\"issues\":[],\"summary\":{\"approved\":false}}",
        "{\"approved\":true,\"issues\":[{\"title\":\"style\",\"severity\":\"suggestion\",\"evidence\":\"app.js\",\"blocking\":true}]}",
        "{\"approved\":true,\"issues\":[{\"title\":\"style\",\"severity\":\"suggestion\",\"evidence\":\"app.js\",\"location\":\"\"}]}",
        "{\"approved\":true,\"issues\":[]}\n{\"approved\":false,\"issues\":[]}",
        "{\"approved\":false,\"approved\":true,\"issues\":[]}",
        "```json\n{\"approved\":true,\"issues\":[]}\n```\nChanges required",
        "{\"approved\":true,\"issues\":[{}]}",
        "{\"approved\":true,\"issues\":[{\"title\":\"missing check\",\"severity\":\"critical\",\"evidence\":\"app.js\"}]}",
        "{\"approved\":true,\"issues\":[{\"title\":\"missing check\",\"severity\":\"blocking\",\"severity\":\"suggestion\",\"evidence\":\"app.js\"}]}",
        "{\"approved\":true,\"issues\":[{\"title\":\" \",\"severity\":\"suggestion\",\"evidence\":\"app.js\"}]}",
        "{\"approved\":true,\"issues\":[{\"title\":\"style\",\"severity\":\"suggestion\",\"evidence\":42}]}"
    })
    void ambiguousReviewCannotApproveTheTask(String output) throws Exception {
        var task = reviewWithoutRepairs(output);
        assertEquals("WAITING_INPUT", task.get("state"));
        assertEquals("CHANGES_REQUESTED", map(task, "review").get("status"));
        assertEquals(output, map(task, "review").get("output"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "```", "```json"})
    void singleReviewWithAnEvidencedSuggestionCanBeAccepted(String fence) throws Exception {
        String json = "{\"approved\":true,\"issues\":[{\"title\":\"style\",\"severity\":\"suggestion\",\"evidence\":\"app.js\"}]}";
        var task = reviewWithoutRepairs(fence.isEmpty() ? json : fence + "\r\n" + json + "\r\n```");
        assertEquals("AWAITING_ACCEPTANCE", task.get("state"));
        assertEquals("style", objects(task.get("issues")).getFirst().get("title"));
        assertEquals("COMPLETED", engine.action(str(task, "id"), "accept", obj()).get("state"));
    }

    @Test
    void rejectedReviewRetainsBlockingIssuesAndLegacyTitles() throws Exception {
        var task = reviewWithoutRepairs("{\"approved\":false,\"issues\":[{\"title\":\"missing check\",\"severity\":\"blocking\",\"evidence\":\"app.js\"},{\"title\":\"legacy issue\"}]}");
        assertEquals("WAITING_INPUT", task.get("state"));
        assertEquals(List.of(obj("title", "missing check", "severity", "blocking", "evidence", "app.js"), obj("title", "legacy issue")), task.get("issues"));
    }

    @Test
    void detailedSuggestionPreservesTheReviewersVerificationInstructions() throws Exception {
        var suggestion = obj("title", "naming", "severity", "suggestion", "location", "app.js:5", "reason", "unclear variable",
            "evidence", "const n = 4", "impact", "readability", "suggestion", "use limit", "verification", "node check.js");
        String output = new ObjectMapper().writeValueAsString(obj("approved", true, "summary", "checks passed", "issues", List.of(suggestion)));
        var task = reviewWithoutRepairs(output);
        assertEquals(List.of(suggestion), task.get("issues"));
        assertEquals("COMPLETED", engine.action(str(task, "id"), "accept", obj()).get("state"));
    }

    private Map<String, Object> reviewWithoutRepairs(String output) throws Exception {
        String taskId = str(task(16, 5), "id");
        store.editTask(taskId, task -> task.put("repairRounds", 2), null, "");
        doAnswer(invocation -> {
            BooleanSupplier acquire = invocation.getArgument(8);
            assertTrue(acquire.getAsBoolean());
            completeModelResponse(acquire);
            return success(output);
        }).when(runtime).run(anyMap(), anyString(), anyString(), contains("kind=REVIEW"), anyBoolean(), anyList(), any(), any(), any());
        engine.action(taskId, "approve", obj());
        return await(taskId, Set.of("WAITING_INPUT", "AWAITING_ACCEPTANCE"));
    }

    @Test
    void retryingOnlyTheReviewRetainsAllTwelveRequiredChecks() throws Exception {
        List<String> commands = IntStream.rangeClosed(1, 12).mapToObj(index -> "node check-" + index + ".js").toList();
        var task = catalog.createTask(obj("projectId", project.get("id"), "title", "review retry", "goal", "complete every check",
            "mode", "LEAD", "routeId", route.get("id"), "contract", obj("scope", List.of("**"), "acceptance", List.of("sample works"), "commands", commands)));
        String taskId = str(task, "id");
        AtomicBoolean firstReview = new AtomicBoolean(true);
        doAnswer(invocation -> {
            BooleanSupplier acquire = invocation.getArgument(8);
            assertTrue(acquire.getAsBoolean());
            completeModelResponse(acquire);
            if (firstReview.getAndSet(false)) return obj("status", "WAITING_INPUT", "exitCode", -1, "output", "review paused");
            return success("{\"approved\":true,\"issues\":[]}");
        }).when(runtime).run(anyMap(), anyString(), anyString(), contains("kind=REVIEW"), anyBoolean(), anyList(), any(), any(), any());
        engine.action(taskId, "approve", obj());
        var paused = await(taskId, Set.of("WAITING_INPUT"));
        assertEquals("review", paused.get("currentStage"));
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        var evidence = objects(ready.get("evidence"));
        assertEquals(2, evidence.stream().filter(item -> "REVIEW".equals(item.get("kind"))).count());
        assertEquals(commands, evidence.stream().filter(item -> "VERIFICATION".equals(item.get("kind"))).map(item -> str(item, "command")).toList());
        assertEquals("COMPLETED", engine.action(taskId, "accept", obj()).get("state"));
    }

    @Test
    void missingOriginalDuringReviewPreventsReadyState() throws Exception {
        doAnswer(invocation -> {
            var check = store.list("evidence").stream().filter(item -> "VERIFICATION".equals(item.get("kind"))).findFirst().orElseThrow();
            store.delete("evidence", str(check, "id"));
            return directory.resolve("review").toString();
        }).when(runtime).reviewCopy(anyString(), anyString(), anyString());
        String taskId = str(task(16, 5), "id");
        engine.action(taskId, "approve", obj());
        var result = await(taskId, Set.of("FAILED", "AWAITING_ACCEPTANCE"));
        assertEquals("FAILED", result.get("state"));
        assertTrue(str(result, "error").contains("重新验证"));
        assertFalse(result.containsKey("readyAt"));
    }

    @Test
    void staleTaskApprovalCannotHideANewerRejectedReview() throws Exception {
        String taskId = str(task(16, 5), "id");
        engine.action(taskId, "approve", obj());
        var approved = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        store.editTask(taskId, task -> task.put("repairRounds", 2), null, "");
        doAnswer(invocation -> {
            BooleanSupplier acquire = invocation.getArgument(8);
            assertTrue(acquire.getAsBoolean());
            completeModelResponse(acquire);
            return success("{\"approved\":false,\"issues\":[]}");
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
        engine.action(taskId, "revalidate", obj());
        engine.action(taskId, "resume", obj());
        var rejected = await(taskId, Set.of("WAITING_INPUT"));
        assertEquals(approved.get("version"), rejected.get("version"));
        assertEquals("CHANGES_REQUESTED", map(rejected, "review").get("status"));
        assertEquals("PASSED", objects(rejected.get("evidence")).getLast().get("status"));
        store.editTask(taskId, task -> task.putAll(obj("state", "AWAITING_ACCEPTANCE", "review", approved.get("review"),
            "evidence", approved.get("evidence"))), null, "");
        assertAcceptanceBlocked(taskId);
    }

    private ApiException assertAcceptanceBlocked(String taskId) {
        ApiException rejected = assertThrows(ApiException.class, () -> engine.action(taskId, "accept", obj()));
        assertEquals(409, rejected.status());
        assertTrue(rejected.getMessage().contains("重新验证"));
        var task = store.get("task", taskId);
        assertEquals("AWAITING_ACCEPTANCE", task.get("state"));
        assertFalse(task.containsKey("acceptanceRecord"));
        assertTrue(store.list("repositoryIntegrationCandidate").isEmpty());
        return rejected;
    }

    @Test
    void unknownVerificationCannotPassEvenWithZeroExitCode() throws Exception {
        when(runtime.verify(anyString(), anyString(), any(), any())).thenReturn(obj("status", "UNKNOWN", "exitCode", 0, "output", "child process still alive"));
        String id = str(task(16, 5), "id"); engine.action(id, "approve", obj());
        Map<String, Object> result = await(id, Set.of("UNKNOWN", "FAILED")); assertEquals("UNKNOWN", str(result, "state"));
        assertEquals("UNKNOWN", str(objects(result.get("evidence")).getFirst(), "status"));
        assertThrows(ApiException.class, () -> engine.action(id, "resume", obj()));
        verify(runtime, never()).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
    }

    @Test
    void modelCrashRequiresReconciliationInsteadOfAutomaticReplay() throws Exception {
        doThrow(new IllegalStateException("connection lost after send")).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
        String id = str(task(16, 5), "id"); engine.action(id, "approve", obj());
        assertEquals("UNKNOWN", str(await(id, Set.of("UNKNOWN")), "state"));
        assertThrows(ApiException.class, () -> engine.action(id, "reconcile", obj()));
        Map<String, Object> reconciled = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (reconciled == null && System.nanoTime() < deadline) {
            try { reconciled = engine.action(id, "reconcile", obj("processesStopped", true, "sideEffectsChecked", true,
                "note", "operator verified process tree and filesystem", "modelRequestReconciliations",
                ApiModelRequestFixture.reconciliations(engine.modelRequestLeaseDiagnostics(id, 200), "operator checked the exact original API requests"))); }
            catch (ApiException exception) {
                if (exception.status() != 409 || !exception.getMessage().contains("停止或收尾中")) throw exception;
                assertEquals("UNKNOWN", str(store.get("task", id), "state"));
                Thread.sleep(10);
            }
        }
        assertNotNull(reconciled, "人工核对须等待执行生命周期停止后完成");
        assertEquals(1, store.list("agentRun").size());
        assertEquals("UNKNOWN", str(store.list("agentRun").getFirst(), "state"));
        assertTrue(str(store.list("agentRun").getFirst(), "reason").contains("connection lost"));

        assertEquals("PAUSED", str(reconciled, "state"));
        assertTrue(store.list("operation").stream().filter(operation -> id.equals(str(operation, "taskId"))).noneMatch(operation -> "DISPATCHED".equals(str(operation, "state"))));
    }

    @Test
    void cancellationPropagatesToRunningModelAndPreservesResults() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        doAnswer(invocation -> {
            BooleanSupplier cancelled = invocation.getArgument(6); ModelCallObserver observer = invocation.getArgument(8);
            try (var scope = observer.acquireApiRequest()) {
                assertTrue(observer.begin(obj())); entered.countDown();
                while (!cancelled.getAsBoolean()) { Thread.sleep(10); }
                return obj("status", "UNKNOWN", "exitCode", -1, "output", "stopped waiting for the original model response");
            }
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
        String id = str(task(16, 5), "id"); engine.action(id, "approve", obj()); assertTrue(entered.await(3, TimeUnit.SECONDS));
        engine.action(id, "cancel", obj());
        var cancelled = await(id, Set.of("CANCELLED", "UNKNOWN")); assertEquals("UNKNOWN", str(cancelled, "state"));
        assertEquals("UNKNOWN", store.list("modelRequest").getFirst().get("state"));
        assertEquals("UNKNOWN", store.list("modelRequestLease").getFirst().get("state"));
        assertEquals(1, num(map(cancelled, "budget"), "usedCalls", -1));
        assertTrue(objects(cancelled.get("evidence")).size() >= 2);
        assertEquals("UNKNOWN", str(store.list("agentRun").getFirst(), "state"));
        assertEquals(1, num(store.list("agentRun").getFirst(), "calls", 0));
    }

    @Test
    void malformedReviewDoesNotCountAsApprovalAndRepairsAreBounded() throws Exception {
        doAnswer(invocation -> {
            BooleanSupplier acquire = invocation.getArgument(8); assertTrue(acquire.getAsBoolean());
            String prompt = invocation.getArgument(3);
            if (prompt.contains("kind=IMPLEMENT") || prompt.contains("kind=REPAIR")) { version.set("version-" + changes.incrementAndGet()); }
            completeModelResponse(acquire);
            return success(prompt.contains("kind=REVIEW") ? "Looks approved, everything is fine" : "done");
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
        String id = str(task(16, 5), "id"); engine.action(id, "approve", obj());
        var result = await(id, Set.of("WAITING_INPUT", "FAILED", "UNKNOWN"));
        assertEquals("WAITING_INPUT", str(result, "state")); assertEquals(2, num(result, "repairRounds", -1));
        assertEquals("CHANGES_REQUESTED", str(map(result, "review"), "status"));
        assertEquals(3, objects(result.get("evidence")).stream().filter(item -> "REVIEW".equals(str(item, "kind"))).count());
        assertFalse(result.containsKey("repairReplan"), "每次修复都产生了新的文件版本");
    }

    @ParameterizedTest
    @ValueSource(strings = {"verify", "review"})
    void repeatedFailureReplansOnceWithoutSpendingMoreOrResettingRepairs(String trigger) throws Exception {
        String taskId = str(task(16, 5), "id");
        repeatFailedCheck(trigger);
        engine.action(taskId, "approve", obj());
        var waiting = await(taskId, Set.of("WAITING_INPUT", "FAILED", "UNKNOWN"));
        assertEquals("WAITING_INPUT", waiting.get("state"));
        assertEquals(2, waiting.get("repairRounds"));
        assertFalse(waiting.containsKey("pendingRepair"));
        var replan = map(waiting, "repairReplan");
        assertEquals(trigger, replan.get("trigger"));
        assertEquals(taskId, replan.get("taskId"));
        assertEquals(waiting.get("version"), replan.get("version"));
        assertEquals(waiting.get("taskExecutionId"), replan.get("taskExecutionId"));
        assertEquals(3, strings(replan.get("steps")).size());
        var failures = objects(waiting.get("evidence")).stream().filter(e -> trigger.equals(e.get("stage"))).toList();
        assertEquals(3, failures.size());
        assertEquals(failures.stream().map(e -> e.get("id")).toList(), replan.get("failureEvidenceIds"));
        assertEquals("verify".equals(trigger) ? 4 : 7, map(waiting, "budget").get("usedCalls"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "accept", obj())).status());
        if ("verify".equals(trigger)) {
            var paused = engine.action(taskId, "revalidate", obj());
            assertEquals(replan, paused.get("repairReplan"));
            engine.action(taskId, "resume", obj());
            var retry = await(taskId, Set.of("WAITING_INPUT", "FAILED", "UNKNOWN"));
            assertEquals("WAITING_INPUT", retry.get("state"));
            assertEquals(map(waiting, "budget").get("usedCalls"), map(retry, "budget").get("usedCalls"));
            assertEquals(2, retry.get("repairRounds"));
            assertEquals(replan, retry.get("repairReplan"));
        }
        assertEquals(1, objects(store.events(taskId, 0, 1000).get("events")).stream()
            .filter(event -> "REPAIR_REPLAN".equals(event.get("type"))).count());
    }

    @Test
    void repeatedFailureRequiresMatchingOriginalReceiptsForEveryRequiredCommand() throws Exception {
        repeatFailedCheck("verify");
        var task = catalog.createTask(obj("projectId", project.get("id"), "title", "repeated failures", "goal", "check both samples",
            "mode", "LEAD", "routeId", route.get("id"), "contract", obj("acceptance", List.of("both samples work"),
                "commands", List.of("node verify.js", "node second.js")), "budget", obj("maxCalls", 16, "reserveCalls", 5)));
        String taskId = str(task, "id");
        engine.action(taskId, "approve", obj());
        var waiting = await(taskId, Set.of("WAITING_INPUT", "FAILED", "UNKNOWN"));
        assertEquals("WAITING_INPUT", waiting.get("state"));
        var checks = objects(waiting.get("evidence")).stream().filter(e -> "verify".equals(e.get("stage"))).toList();
        assertEquals(6, checks.size());
        assertEquals(List.of(checks.get(0).get("id"), checks.get(2).get("id"), checks.get(4).get("id")),
            map(waiting, "repairReplan").get("failureEvidenceIds"));
        waiting.remove("repairReplan");
        var changed = checks.get(3);
        assertTrue(RepairReplan.propose(waiting, "verify", item -> item != changed).isEmpty());
        for (var entry : obj("version", "v3", "resultVersion", "v3", "command", "node other.js", "exitCode", 2,
                "output", "additional diagnostic", "environment", obj("java", "other"), "id", checks.getFirst().get("id"),
                "taskExecutionId", "old", "dispatchActionId", "other", "workspaceWriteLeaseId", "other", "handoffRestricted", true).entrySet()) {
            String key = entry.getKey();
            boolean present = changed.containsKey(key);
            var old = changed.put(key, entry.getValue());
            assertTrue(RepairReplan.propose(waiting, "verify", item -> true).isEmpty(), key);
            if (present) changed.put(key, old); else changed.remove(key);
        }
        assertFalse(RepairReplan.propose(waiting, "verify", item -> true).isEmpty());
        waiting.put("invalidatedEvidence", List.of(changed.get("id")));
        assertTrue(RepairReplan.propose(waiting, "verify", item -> true).isEmpty());
    }

    private void repeatFailedCheck(String trigger) throws Exception {
        if ("verify".equals(trigger)) {
            when(runtime.verify(anyString(), anyString(), any(), any())).thenAnswer(ignored -> "version-1".equals(version.get())
                ? success("baseline") : obj("status", "FAILED", "exitCode", 1, "output", "sample assertion failed"));
        }
        doAnswer(invocation -> {
            BooleanSupplier acquire = invocation.getArgument(8);
            assertTrue(acquire.getAsBoolean());
            completeModelResponse(acquire);
            String prompt = invocation.getArgument(3);
            if (prompt.contains("kind=IMPLEMENT")) version.set("version-2");
            return success(prompt.contains("kind=REVIEW") ? "{\"approved\":false,\"issues\":[]}" : "same files");
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
    }

    private String roundtableTask() {
        var task = catalog.createTask(obj("projectId", project.get("id"), "title", "roundtable retry", "goal", "implement sample behavior",
            "mode", "ROUNDTABLE", "routeId", route.get("id"),
            "contract", obj("scope", List.of("app.js"), "acceptance", List.of("sample works"), "commands", List.of("node check.js")),
            "budget", obj("maxCalls", 24, "reserveCalls", 5)));
        return str(task, "id");
    }

    @Test
    void revalidatedRoundtableRepairUsesLatestSuccessfulWriterAfterUnsentRound() throws Exception {
        String taskId = roundtableTask();
        failVerificationBeforeRepair();
        engine.action(taskId, "budget", obj("maxCalls", 9, "reserveCalls", 1));
        var settled = Set.of("WAITING_INPUT", "FAILED", "UNKNOWN", "AWAITING_ACCEPTANCE");
        engine.action(taskId, "approve", obj());
        var waiting = await(taskId, settled);
        assertEquals("WAITING_INPUT", waiting.get("state"));
        assertEquals("repair-1", map(waiting, "pendingRepair").get("stage"));
        assertEquals(8, map(waiting, "budget").get("usedCalls"));

        engine.action(taskId, "budget", obj("maxCalls", 12, "reserveCalls", 1));
        engine.action(taskId, "revalidate", obj());
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, settled);
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"), () -> str(ready, "error"));
        assertEquals(2, ready.get("repairRounds"));
        assertTrue(store.list("modelRequest").stream().noneMatch(request -> "repair-1".equals(request.get("stage"))));
        var prompts = ArgumentCaptor.forClass(String.class);
        verify(runtime, atLeastOnce()).run(anyMap(), anyString(), anyString(), prompts.capture(), anyBoolean(), anyList(), any(), any(), any());
        String repair = prompts.getAllValues().stream().filter(prompt -> prompt.contains("kind=REPAIR")).toList().getLast();
        assertTrue(repair.contains("\"stage\":\"implement\""), repair);
        assertFalse(repair.contains("budget stopped"));
    }

    @Test
    void revalidationRestartsDiscussionOnTheInterruptedImplementationVersion() throws Exception {
        String taskId = roundtableTask();
        var proposals = new ArrayList<String>();
        var implementations = new ArrayList<String>();
        doAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            assertTrue(observer.getAsBoolean());
            String prompt = invocation.getArgument(3);
            String stage = str(store.get("task", taskId), "currentStage");
            completeModelResponse(observer);
            if (stage.startsWith("proposal-")) proposals.add(version.get());
            if ("implement".equals(stage)) {
                implementations.add(prompt);
                if (implementations.size() == 1) {
                    version.set("partial-version");
                    engine.action(taskId, "pause", obj());
                    return success("unfinished-writer");
                }
                version.set("finished-version");
            }
            return success("review".equals(stage) ? "{\"approved\":true,\"issues\":[]}" : stage + "-at-" + version.get());
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());

        var settled = Set.of("PAUSED", "WAITING_INPUT", "FAILED", "UNKNOWN", "AWAITING_ACCEPTANCE");
        engine.action(taskId, "approve", obj());
        assertEquals("PAUSED", await(taskId, settled).get("state"));
        engine.action(taskId, "resume", obj());
        var waiting = await(taskId, settled);
        assertEquals("WAITING_INPUT", waiting.get("state"));
        assertEquals(8, map(waiting, "budget").get("usedCalls"));
        var paused = engine.action(taskId, "revalidate", obj());
        assertEquals(waiting.get("evidence"), paused.get("evidence"));
        assertEquals(waiting.get("budget"), paused.get("budget"));
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, settled);
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"), () -> str(ready, "error"));
        assertEquals(List.of("version-1", "version-1", "version-1", "partial-version", "partial-version", "partial-version"), proposals);
        assertEquals(2, implementations.size());
        String second = implementations.getLast();
        assertTrue(second.contains("synthesis-at-partial-version"));
        assertFalse(second.contains("-at-version-1"));
        assertFalse(second.contains("unfinished-writer"));
    }

    @Test
    void checkpointUndoRestoresTheLastValidRoundtableDiscussion() throws Exception {
        String taskId = roundtableTask();
        Path workspace = Files.createDirectories(store.directory().resolve("workspaces").resolve(taskId).resolve("work"));
        Path file = Files.writeString(workspace.resolve("app.js"), version.get());
        when(runtime.prepare(anyString(), eq(taskId), anyBoolean())).thenReturn(obj("workspace", workspace.toString(),
            "baseline", "baseline-head", "version", version.get()));
        var snapshots = new LinkedHashMap<String, Map<String, Object>>();
        when(runtime.captureCheckpoint(eq(workspace.toString()), eq(taskId), anyMap(), anyMap())).thenAnswer(invocation -> {
            String checkpointId = id();
            var snapshot = obj("id", checkpointId, "taskId", taskId, "workspace", workspace.toString(), "head", "baseline-head",
                "version", Files.readString(file), "metadata", invocation.getArgument(2), "manifestSha256", checkpointId);
            snapshots.put(checkpointId, snapshot);
            return snapshot;
        });
        when(runtime.checkpointManifest(eq(taskId), anyString(), anyString())).thenAnswer(invocation -> snapshots.get(invocation.getArgument(1)));
        when(runtime.checkpointWorkspaceMatches(workspace.toString(), workspace.toString())).thenReturn(true);
        when(runtime.previewCheckpointRestore(eq(workspace.toString()), eq(taskId), anyMap(), anyMap())).thenAnswer(invocation ->
            obj("taskId", taskId, "target", invocation.getArgument(2), "canRestore", true, "changes", List.of(obj("path", "app.js")),
                "current", runtime.captureCheckpoint(workspace.toString(), taskId, obj("kind", "PREVIEW"), obj())));
        when(runtime.restoreCheckpoint(eq(workspace.toString()), eq(taskId), anyString(), anyMap(), any())).thenAnswer(invocation -> {
            Map<String, Object> preview = invocation.getArgument(3);
            version.set(str(map(preview, "target"), "version"));
            Files.writeString(file, version.get());
            return obj("state", "ACKNOWLEDGED", "targetCheckpointId", preview.get("targetCheckpointId"), "resultVersion", version.get(),
                "resultCheckpoint", runtime.captureCheckpoint(workspace.toString(), taskId, obj("kind", "RESTORED"), obj()));
        });
        var implementations = new ArrayList<String>();
        doAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            assertTrue(observer.getAsBoolean());
            completeModelResponse(observer);
            String stage = str(store.get("task", taskId), "currentStage");
            if ("implement".equals(stage)) {
                implementations.add(invocation.getArgument(3));
                version.set("version-" + changes.incrementAndGet());
                Files.writeString(file, version.get());
                if (implementations.size() == 1) engine.action(taskId, "pause", obj());
            }
            return success("review".equals(stage) ? "{\"approved\":true,\"issues\":[]}" : stage + "-at-" + version.get());
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());

        var settled = Set.of("PAUSED", "WAITING_INPUT", "FAILED", "UNKNOWN", "AWAITING_ACCEPTANCE");
        engine.action(taskId, "approve", obj());
        assertEquals("PAUSED", await(taskId, settled).get("state"));
        var target = store.list("checkpoint").stream().filter(record -> "STAGE_END".equals(map(record, "metadata").get("kind"))
            && "synthesis".equals(map(record, "metadata").get("stage"))).findFirst().orElseThrow();
        engine.action(taskId, "revalidate", obj());
        engine.action(taskId, "resume", obj());
        var revised = await(taskId, settled);
        assertEquals("AWAITING_ACCEPTANCE", revised.get("state"), () -> str(revised, "error"));
        assertTrue(implementations.getLast().contains("synthesis-at-version-2"));

        var preview = engine.previewCheckpointUndo(taskId, obj("checkpointId", target.get("id")));
        engine.requestCheckpointUndo(taskId, obj("previewId", preview.get("id")));
        var restored = await(taskId, settled);
        assertEquals("PAUSED", restored.get("state"), () -> str(restored, "error"));
        assertEquals("version-1", Files.readString(file));
        assertEquals(revised.get("budget"), restored.get("budget"));
        assertEquals(revised.get("evidence"), restored.get("evidence"));
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, settled);
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"), () -> str(ready, "error"));
        assertEquals(3, implementations.size());
        assertEquals(implementations.getFirst(), implementations.getLast());
        assertEquals(2, num(map(ready, "budget"), "usedCalls", 0) - num(map(restored, "budget"), "usedCalls", 0));
    }

    @Test
    void roundtableRepairExcludesInvalidatedAndFailedReviewsAfterRevalidation() throws Exception {
        String taskId = roundtableTask();
        var reviewChanged = new AtomicBoolean();
        var attempts = new AtomicInteger();
        List<String> repairs = new ArrayList<>();
        String reviewDirectory = directory.resolve("review").toString();
        when(runtime.fingerprint(anyString())).thenAnswer(invocation ->
            reviewDirectory.equals(invocation.getArgument(0)) && reviewChanged.get() ? "changed-copy" : version.get());
        doAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            assertTrue(observer.getAsBoolean());
            String prompt = invocation.getArgument(3);
            if (prompt.contains("kind=REVIEW")) {
                int attempt = attempts.incrementAndGet();
                if (attempt == 2) {
                    observer.end(obj("state", "FAILED", "remoteOutcome", "RESPONSE_RECEIVED"));
                    return obj("status", "FAILED", "exitCode", 1, "output", "failed-review-answer");
                }
                completeModelResponse(observer);
                if (attempt == 1) {
                    reviewChanged.set(true);
                    return success("invalidated-review-answer");
                }
                if (attempt == 3) return success("{\"approved\":false,\"summary\":\"current-review-summary\",\"issues\":[{\"severity\":\"blocking\",\"title\":\"current-review-blocker\",\"evidence\":\"test\"}]}");
                return success("{\"approved\":true,\"issues\":[]}");
            }
            completeModelResponse(observer);
            if (prompt.contains("kind=IMPLEMENT")) version.set("version-2");
            if (prompt.contains("kind=REPAIR")) {
                repairs.add(prompt);
                version.set("version-3");
            }
            return success("stage completed");
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());

        var settled = Set.of("FAILED", "WAITING_INPUT", "UNKNOWN", "AWAITING_ACCEPTANCE");
        engine.action(taskId, "approve", obj());
        for (int attempt = 1; attempt <= 2; attempt++) {
            assertEquals("FAILED", await(taskId, settled).get("state"));
            reviewChanged.set(false);
            engine.action(taskId, "revalidate", obj());
            engine.action(taskId, "resume", obj());
        }
        var ready = await(taskId, settled);
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"), () -> str(ready, "error"));
        assertEquals(1, repairs.size());
        var history = objects(ready.get("evidence")).stream().map(item -> item.get("output")).toList();
        assertTrue(history.containsAll(List.of("invalidated-review-answer", "failed-review-answer")));
        String repair = repairs.getFirst();
        assertTrue(repair.contains("current-review-blocker"));
        assertTrue(repair.contains("current-review-summary"));
        assertAll(() -> assertFalse(repair.contains("invalidated-review-answer")),
            () -> assertFalse(repair.contains("failed-review-answer")));
    }

    @Test
    void interruptedProposalMustStayOutOfTheRepairPrompt() throws Exception {
        String taskId = roundtableTask();
        AtomicBoolean firstProposal = new AtomicBoolean(true);
        List<String> repairs = new ArrayList<>();
        failVerificationBeforeRepair();
        doAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            assertTrue(observer.getAsBoolean());
            String stage = str(store.get("task", taskId), "currentStage");
            String prompt = invocation.getArgument(3);
            if ("proposal-architect".equals(stage) && firstProposal.getAndSet(false)) {
                observer.end(obj("state", "FAILED", "remoteOutcome", "RESPONSE_RECEIVED"));
                return obj("status", "FAILED", "exitCode", 1, "output", "first-failed-proposal");
            }
            completeModelResponse(observer);
            if (prompt.contains("kind=IMPLEMENT")) version.set("version-2");
            if (prompt.contains("kind=REPAIR")) {
                repairs.add(prompt);
                version.set("version-" + (2 + repairs.size()));
                return success("completed-repair-" + repairs.size());
            }
            if ("review".equals(stage)) {
                if (repairs.size() == 1) return success("{\"approved\":false,\"issues\":[{\"severity\":\"blocking\",\"title\":\"review-blocker\",\"evidence\":\"test\"}]}");
                return success("{\"approved\":true,\"issues\":[]}");
            }
            return success("current-" + stage);
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());

        var settled = Set.of("FAILED", "WAITING_INPUT", "UNKNOWN", "AWAITING_ACCEPTANCE");
        engine.action(taskId, "approve", obj());
        assertEquals("FAILED", await(taskId, settled).get("state"));
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, settled);
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"), () -> str(ready, "error"));
        assertEquals(2, repairs.size());
        assertTrue(repairs.getFirst().contains("original-check-failure"));
        assertTrue(repairs.getFirst().contains("current-implement"));
        assertTrue(repairs.getLast().contains("completed-repair-1"));
        assertTrue(repairs.getLast().contains("review-blocker"));
        assertFalse(repairs.getLast().contains("original-check-failure"));
        for (String prompt : repairs) {
            assertTrue(prompt.contains("平台最新证据与审查"));
            assertTrue(prompt.indexOf("平台最新证据与审查") < prompt.indexOf("根任务目标："));
            assertEquals(prompt.indexOf("根任务目标："), prompt.lastIndexOf("根任务目标："));
            assertTrue(prompt.indexOf("本轮 REPAIR") > prompt.indexOf("根任务目标："));
            assertFalse(prompt.contains("first-failed-proposal"));
            assertFalse(prompt.contains("current-proposal-"));
        }
        assertTrue(objects(ready.get("evidence")).stream().anyMatch(item -> "first-failed-proposal".equals(item.get("output"))));
    }

    @ParameterizedTest
    @CsvSource({"proposal-tester,2", "critique-architect,3", "synthesis,6", "implement,7"})
    void roundtableDispatchRechecksVersionAfterGrant(String targetStage, int previousCalls) throws Exception {
        String taskId = roundtableTask();
        AtomicBoolean granted = new AtomicBoolean();
        AtomicBoolean accepted = new AtomicBoolean();
        doAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            String stage = str(store.get("task", taskId), "currentStage");
            if (!targetStage.equals(stage)) {
                assertTrue(observer.getAsBoolean());
                completeModelResponse(observer);
                return success("earlier stage");
            }
            try (var grant = observer.acquireApiRequest()) {
                granted.set(true);
                version.set("changed-after-grant");
                if (!observer.begin(obj())) return obj("status", "FAILED", "exitCode", 1, "output", "request denied");
                accepted.set(true);
                completeModelResponse(observer);
                return success("stale dispatch");
            }
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
        engine.action(taskId, "approve", obj());
        var waiting = await(taskId, Set.of("WAITING_INPUT", "UNKNOWN", "FAILED", "AWAITING_ACCEPTANCE"));
        assertTrue(granted.get());
        assertFalse(accepted.get());
        assertEquals("WAITING_INPUT", waiting.get("state"));
        assertEquals(previousCalls, map(waiting, "budget").get("usedCalls"));
        assertEquals(previousCalls, store.list("modelRequest").size());
        assertEquals(previousCalls, store.list("modelRequestLease").size());
        assertTrue(resources.diagnostics().holders().isEmpty());
        assertEquals(6, map(store.get("dispatchAction", str(waiting, "dispatchActionId")), "authorization").get("roundtableHandoffVersion"));
    }

    @Test
    void implementationMustNotReceiveFailedRoundtableAttemptAfterSuccessfulRetry() throws Exception {
        String taskId = roundtableTask();
        AtomicBoolean firstProposalAttempt = new AtomicBoolean(true);
        AtomicReference<String> implementationPrompt = new AtomicReference<>();
        doAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            assertTrue(observer.getAsBoolean());
            String stage = str(store.get("task", taskId), "currentStage");
            String prompt = invocation.getArgument(3);
            if ("proposal-architect".equals(stage) && firstProposalAttempt.getAndSet(false)) {
                observer.end(obj("state", "FAILED", "remoteOutcome", "RESPONSE_RECEIVED"));
                return obj("status", "FAILED", "exitCode", 1, "output", "failed-proposal-attempt");
            }
            if ("implement".equals(stage)) implementationPrompt.set(prompt);
            completeModelResponse(observer);
            return success("review".equals(stage) ? "{\"approved\":true,\"issues\":[]}" : "final-" + stage);
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());

        engine.action(taskId, "approve", obj());
        var failed = await(taskId, Set.of("FAILED", "WAITING_INPUT", "UNKNOWN"));
        assertEquals("FAILED", failed.get("state"));
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "WAITING_INPUT", "UNKNOWN"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"), () -> ready.toString());
        assertNotNull(implementationPrompt.get());
        assertTrue(implementationPrompt.get().contains("final-proposal-architect"));
        assertTrue(implementationPrompt.get().contains("final-synthesis"));
        assertFalse(implementationPrompt.get().contains("failed-proposal-attempt"));
    }

    @Test
    void pipelineUsesTheRunInputVersionAndReadPermissionForBaselineChecks() throws Exception {
        version.set("checked-workspace");
        var created = catalog.createTask(obj("projectId", project.get("id"), "title", "pipeline", "goal", "implement sample behavior",
            "mode", "PIPELINE", "routeId", route.get("id"), "contract", obj("scope", List.of("app.js"),
                "acceptance", List.of("sample works"), "commands", List.of("node check.js", "node stable.js"))));
        String taskId = str(created, "id");
        store.editTask(taskId, task -> objects(task.get("plan")).stream().filter(stage -> "IMPLEMENT".equals(stage.get("kind")))
            .findFirst().orElseThrow().put("permissions", List.of("write")), "TEST_STAGE_PERMISSIONS", "写入阶段没有读取能力");
        when(runtime.verify(anyString(), anyString(), any(), any())).thenAnswer(invocation -> {
            if (!"checked-workspace".equals(version.get())) return success("after implementation");
            return "node check.js".equals(invocation.getArgument(1))
                ? obj("status", "FAILED", "exitCode", 1, "output", "initial assertion") : success("initial regression");
        });
        engine.action(taskId, "approve", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "WAITING_INPUT"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        var prompts = ArgumentCaptor.forClass(String.class);
        var calls = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(runtime, times(3)).run(anyMap(), anyString(), anyString(), prompts.capture(), anyBoolean(), anyList(), any(), any(), calls.capture());
        String design = prompts.getAllValues().getFirst();
        String implementation = prompts.getAllValues().get(1);
        assertTrue(design.contains("kind=DESIGN"));
        assertTrue(design.contains("initial assertion") && design.contains("initial regression"));
        assertFalse(implementation.contains("initial assertion") || implementation.contains("initial regression"));
        assertFalse(implementation.contains("写入前"));
        assertFalse(implementation.contains("readVersion"));
        assertTrue(implementation.contains("ABSENT"));
        var session = ((ModelCallObserver) calls.getAllValues().get(1)).tools();
        assertNotNull(session);
        assertFalse(session.usesRootBuiltinTools());
        assertEquals(List.of("write"), session.permissions().get("capabilities"));
        assertEquals(2, map(store.get("dispatchAction", str(ready, "dispatchActionId")), "authorization").get("stagePromptVersion"));
        assertTrue(implementation.contains("保留已有注释"));
        assertFalse(implementation.contains("Java 文档注释"));
    }

    @Test
    void earlierTasksKeepTheirOriginalGoalAndHandoffOrder() throws Exception {
        String taskId = str(task(16, 5, "historical-goal"), "id");
        store.editTask(taskId, value -> value.remove("stagePromptVersion"), "TEST_HISTORY", "升级前创建的任务");
        engine.action(taskId, "approve", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "WAITING_INPUT"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        var prompts = ArgumentCaptor.forClass(String.class);
        verify(runtime, times(3)).run(anyMap(), anyString(), anyString(), prompts.capture(), anyBoolean(), anyList(), any(), any(), any());
        String implementation = prompts.getAllValues().get(1);
        assertTrue(implementation.contains("根任务目标：historical-goal"));
        assertTrue(implementation.indexOf("historical-goal") < implementation.indexOf("已完成阶段交接资料"));
        assertFalse(implementation.contains("本轮 IMPLEMENT"));
        assertFalse(map(store.get("dispatchAction", str(ready, "dispatchActionId")), "authorization").containsKey("stagePromptVersion"));
    }

    @ParameterizedTest
    @CsvSource({
        "proposal-architect,FAILED,false",
        "proposal-architect,WAITING_INPUT,false",
        "proposal-architect,PAUSED,false",
        "critique-architect,FAILED,false",
        "proposal-tester,FAILED,true",
        "critique-architect,FAILED,true"
    })
    void resumedRoundtableUsesOnlySuccessfulAttemptsAtTheOriginalVersion(String retriedStage, String stoppedState,
                                                                        boolean changeWorkspace) throws Exception {
        String taskId = roundtableTask();
        var firstAttempt = new AtomicBoolean(true);
        var critiquePrompts = new ArrayList<String>();
        var synthesisPrompt = new AtomicReference<String>();
        doAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            assertTrue(observer.getAsBoolean());
            String stage = str(store.get("task", taskId), "currentStage");
            if (retriedStage.equals(stage) && firstAttempt.getAndSet(false)) {
                if ("PAUSED".equals(stoppedState)) {
                    // 模型已返回成功，根任务在该阶段完成前暂停，旧回执仍是 PASSED。
                    completeModelResponse(observer);
                    engine.action(taskId, "pause", obj());
                    return success("interrupted-roundtable-output");
                }
                observer.end(obj("state", "FAILED", "remoteOutcome", "RESPONSE_RECEIVED"));
                return obj("status", stoppedState, "exitCode", 1, "output", "interrupted-roundtable-output");
            }
            String prompt = invocation.getArgument(3);
            if (stage.startsWith("critique-")) critiquePrompts.add(prompt);
            if ("synthesis".equals(stage)) synthesisPrompt.set(prompt);
            if ("implement".equals(stage)) version.set("implemented");
            completeModelResponse(observer);
            return success("review".equals(stage) ? "{\"approved\":true,\"issues\":[]}" : "result-" + stage);
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());

        var settled = Set.of("PAUSED", "WAITING_INPUT", "FAILED", "UNKNOWN", "AWAITING_ACCEPTANCE");
        engine.action(taskId, "approve", obj());
        var stopped = await(taskId, settled);
        assertEquals(stoppedState, stopped.get("state"));
        if (changeWorkspace) {
            version.set("changed-workspace");
            engine.action(taskId, "resume", obj());
            var waiting = await(taskId, settled);
            assertEquals("WAITING_INPUT", waiting.get("state"));
            assertEquals(stopped.get("evidence"), waiting.get("evidence"));
            assertEquals(map(stopped, "budget").get("usedCalls"), map(waiting, "budget").get("usedCalls"));
            version.set("version-1");
        }
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, settled);
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"), () -> str(ready, "error"));
        var attempts = objects(ready.get("evidence")).stream().filter(item -> retriedStage.equals(item.get("stage"))).toList();
        assertEquals(2, attempts.size());
        assertEquals("interrupted-roundtable-output", attempts.getFirst().get("output"));
        assertEquals("PAUSED".equals(stoppedState) ? "PASSED" : "FAILED", attempts.getFirst().get("status"));
        assertEquals("PASSED", attempts.getLast().get("status"));
        assertEquals(List.of(stoppedState, "SUCCEEDED"), attempts.stream()
            .map(item -> store.get("agentRun", str(item, "agentRunId")).get("state")).toList());

        assertEquals(3, critiquePrompts.size());
        String synthesis = synthesisPrompt.get();
        assertNotNull(synthesis);
        assertFalse(synthesis.contains("interrupted-roundtable-output"), "综合阶段只接收已完成的提案和质疑");
        for (String prompt : critiquePrompts) {
            assertFalse(prompt.contains("interrupted-roundtable-output"), "质疑阶段只接收已完成的提案");
            assertFalse(prompt.contains("result-critique-"));
        }
        for (String role : List.of("architect", "developer", "tester")) {
            for (String prompt : critiquePrompts) assertTrue(prompt.contains("result-proposal-" + role));
            assertTrue(synthesis.contains("result-proposal-" + role));
            assertTrue(synthesis.contains("result-critique-" + role));
        }
    }

    @ParameterizedTest
    @CsvSource({"operation,evidenceId", "operation,agentRunId", "operation,workingDirectory", "agentRun,operationId",
        "agentRun,workerEpoch", "agentRun,workspace", "workerLease,receiptState", "workerLease,workerId"})
    void resumedProposalRequiresTheOriginalModelAndWorkerReceipts(String recordType, String field) throws Exception {
        String taskId = roundtableTask();
        doAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            assertTrue(observer.getAsBoolean());
            String stage = str(store.get("task", taskId), "currentStage");
            if ("proposal-developer".equals(stage)) {
                observer.end(obj("state", "FAILED", "remoteOutcome", "RESPONSE_RECEIVED"));
                return obj("status", "FAILED", "exitCode", 1, "output", "interrupted");
            }
            completeModelResponse(observer);
            return success("first proposal");
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());

        var settled = Set.of("FAILED", "WAITING_INPUT", "UNKNOWN", "AWAITING_ACCEPTANCE");
        engine.action(taskId, "approve", obj());
        var stopped = await(taskId, settled);
        assertEquals("FAILED", stopped.get("state"));
        var proposal = objects(stopped.get("evidence")).stream()
            .filter(item -> "proposal-architect".equals(item.get("stage"))).findFirst().orElseThrow();
        var record = store.get(recordType, str(proposal, recordType + "Id"));
        assertNotNull(record.remove(field));
        store.put(recordType, record);

        engine.action(taskId, "resume", obj());
        var waiting = await(taskId, settled);
        assertEquals("WAITING_INPUT", waiting.get("state"));
        assertEquals(stopped.get("evidence"), waiting.get("evidence"));
        assertEquals(map(stopped, "budget").get("usedCalls"), map(waiting, "budget").get("usedCalls"));
    }

    @ParameterizedTest
    @CsvSource({"README.md,update the documentation,false", "src/App.java,fix the implementation,true"})
    void writingGuidanceRespectsTheTaskAndScope(String path, String goal, boolean javaScope) throws Exception {
        var created = catalog.createTask(obj("projectId", project.get("id"), "title", "write", "goal", goal, "mode", "LEAD",
            "routeId", route.get("id"), "contract", obj("scope", List.of(path), "acceptance", List.of("sample works"),
                "commands", List.of("node check.js"))));
        String taskId = str(created, "id");
        engine.action(taskId, "approve", obj());
        assertEquals("AWAITING_ACCEPTANCE", await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "WAITING_INPUT")).get("state"));
        var prompts = ArgumentCaptor.forClass(String.class);
        verify(runtime, times(3)).run(anyMap(), anyString(), anyString(), prompts.capture(), anyBoolean(), anyList(), any(), any(), any());
        String implementation = prompts.getAllValues().get(1);
        assertTrue(implementation.contains("授权读取范围"));
        assertTrue(implementation.contains("涉及程序行为时"));
        assertTrue(implementation.contains("保留已有注释"));
        assertEquals(javaScope, implementation.contains("Java 文档注释"));
    }

    @Test
    void implementationExcludesWithdrawnRestrictedAndSubstitutedBaselineChecks() throws Exception {
        var created = catalog.createTask(obj("projectId", project.get("id"), "title", "baseline", "goal", "implement sample behavior",
            "mode", "LEAD", "routeId", route.get("id"), "contract", obj("acceptance", List.of("sample works"),
                "commands", List.of("check withdrawn", "check restricted", "check substituted", "check valid"))));
        String taskId = str(created, "id");
        when(runtime.verify(anyString(), anyString(), any(), any())).thenAnswer(invocation -> success("receipt for " + invocation.getArgument(1)));
        doAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            assertTrue(observer.begin(obj()));
            completeModelResponse(observer);
            store.editTask(taskId, task -> {
                var checks = objects(task.get("evidence"));
                task.put("invalidatedEvidence", List.of(checks.get(0).get("id")));
                checks.get(1).put("handoffRestricted", true);
                store.put("evidence", checks.get(1));
                checks.get(2).put("output", "substituted task copy");
            }, "TEST_BASELINE", "只允许交接仍有效并与原件一致的检查");
            return success("investigation finished");
        }).when(runtime).run(anyMap(), anyString(), anyString(), contains("kind=INVESTIGATE"), anyBoolean(), anyList(), any(), any(), any());
        engine.action(taskId, "approve", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "WAITING_INPUT"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        var prompts = ArgumentCaptor.forClass(String.class);
        verify(runtime, times(3)).run(anyMap(), anyString(), anyString(), prompts.capture(), anyBoolean(), anyList(), any(), any(), any());
        String implementation = prompts.getAllValues().get(1);
        assertTrue(implementation.contains("receipt for check valid"));
        assertFalse(implementation.contains("receipt for check withdrawn"));
        assertFalse(implementation.contains("receipt for check restricted"));
        assertFalse(implementation.contains("substituted task copy"));
    }

    @Test
    void implementationKeepsOnlyBaselineChecksFromConfirmedWorkerLeases() throws Exception {
        var changes = obj("workerId", id(), "epoch", 999, "workingDirectory", directory.resolve("other").toString(),
            "operationKind", "teamOperation", "operationType", "REVIEW", "agentRunId", id(), "receiptState", "UNKNOWN");
        var commands = new ArrayList<>(changes.keySet());
        commands.addAll(List.of("missing", "valid"));
        var created = catalog.createTask(obj("projectId", project.get("id"), "title", "baseline", "goal", "implement sample behavior",
            "mode", "LEAD", "routeId", route.get("id"), "contract", obj("acceptance", List.of("sample works"), "commands", commands)));
        String taskId = str(created, "id");
        when(runtime.verify(anyString(), anyString(), any(), any())).thenAnswer(invocation -> "version-1".equals(version.get())
            ? obj("status", "FAILED", "exitCode", 1, "output", "original failure for " + invocation.getArgument(1))
            : success("current version passed"));
        doAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            assertTrue(observer.begin(obj()));
            completeModelResponse(observer);
            for (var item : objects(store.get("task", taskId).get("evidence"))) {
                String field = str(item, "command"), leaseId = str(item, "workerLeaseId");
                if ("missing".equals(field)) store.delete("workerLease", leaseId);
                if (changes.containsKey(field)) {
                    var lease = store.get("workerLease", leaseId);
                    assertNotEquals(changes.get(field), lease.put(field, changes.get(field)));
                    store.put("workerLease", lease);
                }
            }
            return success("investigation finished");
        }).when(runtime).run(anyMap(), anyString(), anyString(), contains("kind=INVESTIGATE"), anyBoolean(), anyList(), any(), any(), any());
        engine.action(taskId, "approve", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "WAITING_INPUT"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        var prompts = ArgumentCaptor.forClass(String.class);
        verify(runtime, times(3)).run(anyMap(), anyString(), anyString(), prompts.capture(), anyBoolean(), anyList(), any(), any(), any());
        String investigation = prompts.getAllValues().getFirst(), implementation = prompts.getAllValues().get(1);
        assertAll(commands.stream().map(command -> () -> {
            String output = "original failure for " + command;
            assertTrue(investigation.contains(output), command);
            assertEquals("valid".equals(command), implementation.contains(output), command);
        }));
        assertEquals(3, num(map(ready, "budget"), "usedCalls", -1));
        assertEquals("COMPLETED", engine.action(taskId, "accept", obj()).get("state"));
    }

    @Test
    void reviewSeparatesBaselineAndEarlierFailuresFromTheDeliveredVersion() throws Exception {
        when(runtime.verify(anyString(), anyString(), any(), any())).thenAnswer(ignored -> switch (version.get()) {
            case "version-1" -> obj("status", "FAILED", "exitCode", 1, "output", "historical baseline assertion");
            case "version-2" -> obj("status", "FAILED", "exitCode", 1, "output", "previous implementation failure");
            default -> success("all current checks passed");
        });
        String taskId = str(task(16, 5), "id");
        engine.action(taskId, "approve", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "WAITING_INPUT"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        assertEquals("FAILED", ready.get("baselineCheck"));
        var checks = objects(ready.get("evidence")).stream()
            .filter(item -> Set.of("BASELINE", "VERIFICATION").contains(item.get("kind"))).toList();
        assertEquals(List.of("FAILED", "FAILED", "PASSED"), checks.stream().map(item -> item.get("status")).toList());
        var comparisons = objects(engine.verificationTimeline(ready).get("comparisons"));
        assertEquals(List.of("DIFFERENT_FAILURE", "PASSED_AFTER_FAILURE"), comparisons.stream().map(item -> item.get("result")).toList());
        assertEquals(List.of(checks.getFirst().get("id")), comparisons.getLast().get("baselineEvidenceIds"));
        var reports = objects(engine.verificationTimeline(ready).get("reports"));
        assertEquals(List.of("implement", "repair-1"), reports.stream().map(item -> item.get("stage")).toList());
        assertEquals(List.of("FAILED", "PASSED"), reports.stream().map(item -> objects(item.get("checks")).getFirst().get("status")).toList());
        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(runtime, times(4)).run(anyMap(), anyString(), anyString(), prompts.capture(), anyBoolean(), anyList(), any(), any(), any());
        String repair = prompts.getAllValues().get(2);
        assertFalse(repair.contains("historical baseline assertion"));
        assertTrue(repair.contains("previous implementation failure"));
        String review = prompts.getAllValues().getLast();
        assertTrue(review.contains("待审版本：version-3"));
        assertTrue(review.contains("只读文件工具"));
        assertTrue(review.contains("approved"));
        assertTrue(review.contains("all current checks passed"));
        assertFalse(review.contains("historical baseline assertion"));
        assertFalse(review.contains("previous implementation failure"));
        for (var check : checks) {
            assertTrue(review.contains(str(check, "id")));
            assertEquals(check, store.get("evidence", str(check, "id")));
        }
        assertEquals("COMPLETED", engine.action(taskId, "accept", obj()).get("state"));
    }

    @Test
    void repairAndReviewExcludeInvalidatedAndRestrictedEvidenceWithoutChangingHistory() throws Exception {
        String taskId = str(task(16, 5), "id");
        List<Map<String, Object>> history = List.of(
            obj("id", "old-agent", "kind", "AGENT", "output", "withdrawn-agent-output"),
            obj("id", "old-check", "kind", "VERIFICATION", "output", "withdrawn-verification-output"),
            obj("id", "restricted", "kind", "BASELINE", "output", "restricted-check-output", "handoffRestricted", true));
        store.editTask(taskId, task -> {
            task.put("evidence", history);
            task.put("invalidatedEvidence", List.of("old-agent", "old-check"));
        }, "TEST_HISTORY", "保留已失效和受限的历史证据");
        failVerificationBeforeRepair();
        engine.action(taskId, "approve", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "UNKNOWN", "WAITING_INPUT"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        assertEquals(history, objects(ready.get("evidence")).subList(0, history.size()));
        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(runtime, times(4)).run(anyMap(), anyString(), anyString(), prompts.capture(), anyBoolean(), anyList(), any(), any(), any());
        String repair = prompts.getAllValues().get(2);
        String review = prompts.getAllValues().get(3);
        assertTrue(repair.contains("kind=REPAIR") && repair.contains("original-check-failure"));
        assertTrue(review.contains("kind=REVIEW") && review.contains("check passed"));
        for (var item : history) {
            assertFalse(repair.contains(str(item, "output")));
            assertFalse(review.contains(str(item, "output")));
        }
    }

    private void failVerificationBeforeRepair() {
        when(runtime.verify(anyString(), anyString(), any(), any())).thenAnswer(ignored -> "version-2".equals(version.get())
            ? obj("status", "FAILED", "exitCode", 1, "output", "original-check-failure") : success("check passed"));
    }

    private String waitForUnsentRepair() throws Exception {
        return waitForUnsentRepair(false);
    }

    private String waitForUnsentRepair(boolean team) throws Exception {
        failVerificationBeforeRepair();
        var created = catalog.createTask(obj("projectId", project.get("id"), "title", "make sample work", "goal", "implement sample behavior",
            "mode", "LEAD", "routeId", route.get("id"), "collaboration", obj("enabled", team),
            "contract", obj("scope", List.of("**"), "acceptance", List.of("sample works"), "commands", List.of("node check.js")),
            "budget", obj("maxCalls", 3, "reserveCalls", 1)));
        String taskId = str(created, "id");
        engine.action(taskId, "approve", obj());
        var waiting = await(taskId, Set.of("WAITING_INPUT", "FAILED", "UNKNOWN"));
        assertEquals("WAITING_INPUT", waiting.get("state"));
        assertEquals(1, waiting.get("repairRounds"));
        assertEquals(2, map(waiting, "budget").get("usedCalls"));
        assertEquals(2, objects(waiting.get("evidence")).stream().filter(item -> "VERIFICATION".equals(item.get("kind"))).count());
        var first = store.list("agentRun").getFirst();
        assertEquals("repair-1", first.get("stage"));
        assertEquals("BUDGET_EXHAUSTED", first.get("state"));
        assertEquals(0, first.get("calls"));
        return taskId;
    }

    @Test
    void newTaskReportsBothBalances() {
        var created = task(8, 3);
        var budget = map(created, "budget");
        assertEquals(8, budget.get("remainingCalls"));
        assertEquals(5, budget.get("developmentAvailable"));
        assertEquals(budget, store.get("task", str(created, "id")).get("budget"));
    }

    @Test
    void changingBudgetKeepsChargesAndRecalculatesAvailableCalls() {
        String taskId = str(task(8, 3), "id");
        var original = store.editTask(taskId, task -> {
            task.put("state", "PAUSED");
            var budget = map(task, "budget");
            assertTrue(BudgetPolicy.acquire(budget, false));
            assertTrue(BudgetPolicy.acquire(budget, false));
            assertTrue(BudgetPolicy.acquire(budget, true));
            assertTrue(BudgetPolicy.acquire(budget, true));
        }, null, "");
        long event = store.latestEvent();
        assertEquals(400, assertThrows(ApiException.class, () -> engine.action(taskId, "budget", obj("maxCalls", 3, "reserveCalls", 1))).status());
        assertEquals(400, assertThrows(ApiException.class, () -> engine.action(taskId, "budget", obj("maxCalls", 8, "reserveCalls", 8))).status());
        assertEquals(original, store.get("task", taskId));
        assertEquals(event, store.latestEvent());

        var exhausted = engine.action(taskId, "budget", obj("maxCalls", 4, "reserveCalls", 3));
        var empty = map(exhausted, "budget");
        assertEquals(0, empty.get("developmentAvailable"));
        assertEquals(0, empty.get("remainingCalls"));
        assertFalse(BudgetPolicy.acquire(empty, false));
        assertFalse(BudgetPolicy.acquire(empty, true));
        assertEquals(empty, store.get("task", taskId).get("budget"));

        var raised = engine.action(taskId, "budget", obj("maxCalls", 7, "reserveCalls", 3));
        var budget = map(raised, "budget");
        assertEquals(3, budget.get("remainingCalls"));
        assertEquals(2, budget.get("developmentAvailable"));
        var available = new LinkedHashMap<>(budget);
        assertTrue(BudgetPolicy.acquire(available, false));
        assertTrue(BudgetPolicy.acquire(available, false));
        assertFalse(BudgetPolicy.acquire(available, false));
        assertTrue(BudgetPolicy.acquire(available, true));
        assertEquals(0, available.get("remainingCalls"));
        assertEquals(0, available.get("developmentAvailable"));

        var reducedReserve = engine.action(taskId, "budget", obj("maxCalls", 7, "reserveCalls", 1));
        var updated = map(reducedReserve, "budget");
        assertEquals(3, updated.get("remainingCalls"));
        assertEquals(3, updated.get("developmentAvailable"));
        assertEquals(4, updated.get("usedCalls"));
        assertEquals(2, updated.get("usedDevelopmentCalls"));
        assertEquals(2, updated.get("usedReservedCalls"));
        var history = objects(reducedReserve.get("budgetChanges"));
        assertEquals(3, history.size());
        assertEquals(original.get("budget"), history.getFirst().get("previous"));
        assertEquals(empty, history.get(1).get("previous"));
        assertEquals(budget, history.getLast().get("previous"));
    }

    @Test
    void legacyBudgetViewsUseRecordedChargesWithoutRewritingHistory() {
        String taskId = str(task(8, 3), "id");
        var original = store.editTask(taskId, task -> {
            var budget = map(task, "budget");
            budget.put("usedCalls", 2);
            budget.put("usedDevelopmentCalls", 2);
            budget.remove("usedReservedCalls");
            budget.remove("remainingCalls");
            budget.put("developmentAvailable", 0);
        }, null, "");
        var controller = new WorkbenchController(store, catalog, engine, runtime, resources, new PlanValidator(), new ObjectMapper(), null);
        var detail = map(controller.task(taskId), "budget");
        assertEquals(6, detail.get("remainingCalls"));
        assertEquals(3, detail.get("developmentAvailable"));
        assertEquals(detail, objects(controller.state().get("tasks")).getFirst().get("budget"));
        assertEquals(original, store.get("task", taskId));
        var adjusted = controller.action(taskId, "budget", obj("maxCalls", 5, "reserveCalls", 2));
        assertEquals(3, map(adjusted, "budget").get("remainingCalls"));
        assertEquals(1, map(adjusted, "budget").get("developmentAvailable"));
        assertEquals(original.get("budget"), objects(adjusted.get("budgetChanges")).getFirst().get("previous"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void budgetChangeRequiresRecordedUsage(boolean missingBudget) {
        String taskId = str(task(8, 3), "id");
        var original = store.editTask(taskId, task -> {
            if (missingBudget) {
                task.remove("budget");
            } else {
                map(task, "budget").remove("usedCalls");
            }
        }, null, "");
        long event = store.latestEvent();
        var error = assertThrows(ApiException.class, () -> engine.action(taskId, "budget", obj("maxCalls", 5, "reserveCalls", 1)));
        assertEquals(409, error.status());
        assertEquals(original, store.get("task", taskId));
        assertEquals(event, store.latestEvent());
    }

    @Test
    void budgetDeniedRepairResumesOriginalRoundAndInputAfterRestart() throws Exception {
        String taskId = waitForUnsentRepair();
        var first = store.list("agentRun").getFirst();
        engine.shutdown();
        store.close();
        ObjectMapper mapper = new ObjectMapper();
        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        engine = new WorkbenchEngine(store, catalog, runtime, new ResourceManager(), mapper, null, Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
        engine.recover();
        var waiting = store.get("task", taskId);
        assertEquals("WAITING_INPUT", waiting.get("state"));
        assertFalse(map(waiting, "pendingRepair").isEmpty());
        var adjusted = engine.action(taskId, "budget", obj("maxCalls", 4, "reserveCalls", 1));
        assertEquals(waiting.get("pendingRepair"), adjusted.get("pendingRepair"));
        assertEquals(1, map(adjusted, "budget").get("developmentAvailable"));
        assertEquals(2, map(adjusted, "budget").get("remainingCalls"));
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "UNKNOWN", "WAITING_INPUT"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        assertEquals(1, ready.get("repairRounds"));
        assertFalse(ready.containsKey("pendingRepair"));
        assertEquals(4, map(ready, "budget").get("usedCalls"));
        assertEquals(1, map(ready, "budget").get("usedReservedCalls"));
        assertEquals(first, store.get("agentRun", str(first, "id")));
        var retried = store.list("agentRun").stream().filter(run -> "REPAIR".equals(run.get("kind"))).findFirst().orElseThrow();
        assertEquals("repair-1", retried.get("stage"));
        assertEquals(2, retried.get("attempt"));
        assertEquals(1, retried.get("calls"));
        assertNotEquals(first.get("taskExecutionId"), retried.get("taskExecutionId"));
        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(runtime, times(5)).run(anyMap(), anyString(), anyString(), prompts.capture(), anyBoolean(), anyList(), any(), any(), any());
        assertEquals(prompts.getAllValues().get(2), prompts.getAllValues().get(3));
        verify(runtime, times(4)).verify(anyString(), anyString(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"workspace", "evidence"})
    void changedRepairInputRequiresExplicitRevalidation(String change) throws Exception {
        String taskId = waitForUnsentRepair();
        if ("workspace".equals(change)) {
            version.set("external-change");
        } else {
            store.editTask(taskId, task -> task.put("invalidatedEvidence", List.of(objects(task.get("evidence")).getFirst().get("id"))),
                "TEST_INVALIDATED", "修复派发前原始证据已失效");
        }
        engine.action(taskId, "budget", obj("maxCalls", 8, "reserveCalls", 1));
        engine.action(taskId, "resume", obj());
        var stopped = await(taskId, Set.of("AWAITING_ACCEPTANCE", "WAITING_INPUT", "FAILED", "UNKNOWN"));
        assertEquals("WAITING_INPUT", stopped.get("state"));
        assertTrue(str(stopped, "error").contains("重新验证"));
        assertEquals(1, stopped.get("repairRounds"));
        assertEquals(2, store.list("modelRequest").size());
        assertFalse(engine.action(taskId, "revalidate", obj()).containsKey("pendingRepair"));
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "UNKNOWN", "WAITING_INPUT"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        assertEquals("workspace".equals(change) ? 1 : 2, ready.get("repairRounds"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void changedRepairWorkspaceDuringApiWaitReleasesGrantWithoutCharging(boolean team) throws Exception {
        String taskId = waitForUnsentRepair(team);
        var leases = store.list("modelRequestLease");
        var lockHeld = new AtomicBoolean();
        doAnswer(ignored -> {
            if (Thread.holdsLock(catalog) || Thread.holdsLock(store)) lockHeld.set(true);
            return version.get();
        }).when(runtime).fingerprint(anyString());
        engine.action(taskId, "budget", obj("maxCalls", 4, "reserveCalls", 1));
        try (var held = resources.acquire(Map.of("model", 2), () -> false)) {
            engine.action(taskId, "resume", obj());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (!"WAITING_RESOURCE".equals(store.list("agentRun").getFirst().get("state")) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            var run = store.list("agentRun").getFirst();
            assertEquals("WAITING_RESOURCE", run.get("state"));
            assertEquals("repair-1", run.get("stage"));
            assertEquals(2, run.get("attempt"));
            version.set("changed-while-waiting");
        }
        var waiting = await(taskId, Set.of("WAITING_INPUT", "UNKNOWN", "FAILED", "AWAITING_ACCEPTANCE"));
        assertEquals("WAITING_INPUT", waiting.get("state"));
        assertTrue(str(waiting, "error").contains("重新验证"));
        assertEquals("repair-1", map(waiting, "pendingRepair").get("stage"));
        assertEquals(2, map(waiting, "budget").get("usedCalls"));
        assertEquals(2, store.list("modelRequest").size());
        assertEquals(leases, store.list("modelRequestLease"));
        assertTrue(resources.diagnostics().holders().isEmpty());
        assertFalse(lockHeld.get());
    }

    @Test
    void changedRepairAfterExplicitApiGrantIsRejectedBeforeFirstRequest() throws Exception {
        String taskId = waitForUnsentRepair();
        doAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            try (var grant = observer.acquireApiRequest()) {
                version.set("changed-after-grant");
                if (!observer.begin(obj())) return obj("status", "FAILED", "exitCode", 1, "output", "request denied");
                completeModelResponse(observer);
                return success("stale repair");
            }
        }).when(runtime).run(anyMap(), anyString(), anyString(), contains("kind=REPAIR"), anyBoolean(), anyList(), any(), any(), any());
        engine.action(taskId, "budget", obj("maxCalls", 4, "reserveCalls", 1));
        engine.action(taskId, "resume", obj());
        var waiting = await(taskId, Set.of("WAITING_INPUT", "UNKNOWN", "FAILED", "AWAITING_ACCEPTANCE"));
        assertEquals("WAITING_INPUT", waiting.get("state"));
        assertTrue(str(waiting, "error").contains("重新验证"));
        assertEquals(2, store.list("modelRequest").size());
        assertTrue(resources.diagnostics().holders().isEmpty());
    }

    @Test
    void firstRepairCallCanModifyWorkspaceBeforeTheNextCall() throws Exception {
        String taskId = waitForUnsentRepair();
        doAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            for (int call = 0; call < 2; call++) {
                try (var grant = observer.acquireApiRequest()) {
                    if (!observer.begin(obj())) return obj("status", "FAILED", "exitCode", 1, "output", "request denied");
                    completeModelResponse(observer);
                }
                version.set("repaired-" + call);
            }
            return success("fixed");
        }).when(runtime).run(anyMap(), anyString(), anyString(), contains("kind=REPAIR"), anyBoolean(), anyList(), any(), any(), any());
        engine.action(taskId, "budget", obj("maxCalls", 5, "reserveCalls", 1));
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, Set.of("WAITING_INPUT", "UNKNOWN", "FAILED", "AWAITING_ACCEPTANCE"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        assertEquals(5, map(ready, "budget").get("usedCalls"));
        assertEquals(1, ready.get("repairRounds"));
        assertFalse(ready.containsKey("pendingRepair"));
    }

    @Test
    void zeroCallSuccessCannotConsumePendingRepair() throws Exception {
        String taskId = waitForUnsentRepair();
        doReturn(success("missing model call")).when(runtime).run(anyMap(), anyString(), anyString(), contains("kind=REPAIR"), anyBoolean(), anyList(), any(), any(), any());
        engine.action(taskId, "budget", obj("maxCalls", 5, "reserveCalls", 1));
        engine.action(taskId, "resume", obj());
        var waiting = await(taskId, Set.of("WAITING_INPUT", "UNKNOWN", "FAILED", "AWAITING_ACCEPTANCE"));
        assertEquals("UNKNOWN", waiting.get("state"));
        assertEquals("repair-1", map(waiting, "pendingRepair").get("stage"));
        assertEquals(1, waiting.get("repairRounds"));
        assertEquals(2, store.list("modelRequest").size());
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "resume", obj())).status());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellationSettlesRepairOnlyAfterWorkspaceProtection(boolean releaseFailure) throws Exception {
        String taskId = waitForUnsentRepair();
        doAnswer(invocation -> {
            if (releaseFailure) persistedWriteProtection(taskId);
            engine.action(taskId, "cancel", obj());
            return obj("status", "CANCELLED", "exitCode", -1, "output", "cancel before model dispatch");
        }).when(runtime).run(anyMap(), anyString(), anyString(), contains("kind=REPAIR"), anyBoolean(), anyList(), any(), any(), any());
        engine.action(taskId, "budget", obj("maxCalls", 4, "reserveCalls", 1));
        engine.action(taskId, "resume", obj());
        var stopped = await(taskId, Set.of("CANCELLED", "UNKNOWN", "FAILED", "PAUSED"));
        assertEquals(releaseFailure ? "UNKNOWN" : "CANCELLED", stopped.get("state"));
        assertEquals(!releaseFailure, "CANCELLED".equals(stopped.get("outcome")));
        assertEquals(releaseFailure, stopped.containsKey("pendingRepair"));
        assertEquals(2, map(stopped, "budget").get("usedCalls"));
        assertEquals(2, store.list("modelRequest").size());
    }

    @Test
    void failedWriteReleaseClearsCancellationBeforeRootFinish() throws Exception {
        String taskId = waitForUnsentRepair();
        var pendingRepair = store.get("task", taskId).get("pendingRepair");
        var lease = persistedWriteProtection(taskId);
        store.editTask(taskId, task -> task.putAll(obj("state", "CANCELLED", "outcome", "CANCELLED")),
            "STOPPED", "已收到取消回执，写入保护尚未释放");
        var identity = WorkspaceWriteLedger.identity(lease);
        when(runtime.releaseWorkspaceWrite(identity, "")).thenThrow(new IllegalStateException("missing release receipt"));

        ReflectionTestUtils.invokeMethod(engine, "settleWorkspaceWrite", taskId);

        verify(runtime).releaseWorkspaceWrite(identity, "");
        var unknown = store.get("task", taskId);
        assertEquals("UNKNOWN", unknown.get("state"));
        assertNotEquals("CANCELLED", unknown.get("outcome"));
        assertEquals(pendingRepair, unknown.get("pendingRepair"));
        var protection = store.get("workspaceWriteLease", str(lease, "id"));
        assertEquals("UNKNOWN", protection.get("state"));
        assertFalse(bool(protection, "protectionReleased", true));
    }

    @Test
    void restartBetweenCancellationAndRootFinishRequiresReconciliationBeforeRepair() throws Exception {
        String taskId = waitForUnsentRepair();
        engine.shutdown();
        var queue = new TaskDispatchQueue(store);
        var action = queue.enqueue(taskId, "USER_RESUME", ignored -> {});
        assertFalse(queue.claim(str(action, "id"), 1, ignored -> {}).isEmpty());
        store.editTask(taskId, task -> task.putAll(obj("state", "CANCELLED", "outcome", "CANCELLED")), "STOPPED", "停止回执先于根执行收尾");
        store.close();
        var mapper = new ObjectMapper();
        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        engine = new WorkbenchEngine(store, catalog, runtime, new ResourceManager(), mapper, null, Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
        engine.recover();
        var unknown = store.get("task", taskId);
        assertEquals("UNKNOWN", unknown.get("state"));
        assertNotEquals("CANCELLED", unknown.get("outcome"));
        assertEquals("repair-1", map(unknown, "pendingRepair").get("stage"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "resume", obj())).status());
        engine.action(taskId, "reconcile", obj("processesStopped", true, "sideEffectsChecked", true, "note", "fixture checked",
            "modelRequestReconciliations", List.of()));
        engine.action(taskId, "budget", obj("maxCalls", 4, "reserveCalls", 1));
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, Set.of("WAITING_INPUT", "UNKNOWN", "FAILED", "AWAITING_ACCEPTANCE"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        assertEquals(1, ready.get("repairRounds"));
        assertEquals(4, map(ready, "budget").get("usedCalls"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancelledChargedRepairWithoutRootReceiptReconcilesWithoutReplay(boolean resumed) throws Exception {
        String taskId = resumed ? waitForUnsentRepair() : str(task(4, 1), "id");
        if (resumed) engine.action(taskId, "budget", obj("maxCalls", 4, "reserveCalls", 1));
        else failVerificationBeforeRepair();
        var execution = new AtomicReference<Map<String, Object>>();
        var action = new AtomicReference<Map<String, Object>>();
        doAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            if (!observer.begin(obj())) return obj("status", "FAILED", "exitCode", 1, "output", "request denied");
            completeModelResponse(observer);
            version.set("repaired-before-cancel");
            var task = store.get("task", taskId);
            execution.set(store.get("taskExecution", str(task, "taskExecutionId")));
            action.set(store.get("dispatchAction", str(task, "dispatchActionId")));
            engine.action(taskId, "cancel", obj());
            return obj("status", "CANCELLED", "exitCode", -1, "output", "cancel after model response");
        }).when(runtime).run(anyMap(), anyString(), anyString(), contains("kind=REPAIR"), anyBoolean(), anyList(), any(), any(), any());
        engine.action(taskId, resumed ? "resume" : "approve", obj());
        var cancelled = await(taskId, Set.of("CANCELLED", "UNKNOWN", "FAILED", "WAITING_INPUT"));
        assertEquals("CANCELLED", cancelled.get("state"));
        assertFalse(cancelled.containsKey("pendingRepair"));
        assertEquals(3, map(cancelled, "budget").get("usedCalls"));
        engine.shutdown();
        // 还原原根收尾事务提交前的领取记录，保留真实模型请求、预算与停止回执。
        store.commitRecords(Map.of("taskExecution", List.of(execution.get()), "dispatchAction", List.of(action.get())),
            taskId, "TEST_MISSING_ROOT_RECEIPT", "已计费修复取消，缺根执行收尾回执");
        store.close();
        var mapper = new ObjectMapper();
        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        engine = new WorkbenchEngine(store, catalog, runtime, new ResourceManager(), mapper, null, Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
        engine.recover();
        var unknown = store.get("task", taskId);
        assertEquals("UNKNOWN", unknown.get("state"));
        assertNotEquals("CANCELLED", unknown.get("outcome"));
        assertFalse(unknown.containsKey("pendingRepair"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "resume", obj())).status());
        engine.action(taskId, "reconcile", obj("processesStopped", true, "sideEffectsChecked", true, "note", "checked repair effects",
            "modelRequestReconciliations", List.of()));
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, Set.of("WAITING_INPUT", "UNKNOWN", "FAILED", "AWAITING_ACCEPTANCE"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        assertEquals(1, ready.get("repairRounds"));
        assertEquals(4, map(ready, "budget").get("usedCalls"));
        assertEquals(1, store.list("modelRequest").stream().filter(request -> "repair-1".equals(request.get("stage"))).count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"review", "verify"})
    void blockedStageAndRepairShareOneCommitAndPreserveTriggerAfterLongHistory(String trigger) throws Exception {
        String taskId = str(task(16, 5), "id");
        var history = obj("id", "long-history", "kind", "BASELINE", "output", "x".repeat(70001));
        store.editTask(taskId, task -> task.put("evidence", List.of(history)), "TEST_HISTORY", "长日志早于阻断问题");
        String event = "verify".equals(trigger) ? "VERIFICATION_RECORDED" : "REVIEW_RECORDED";
        if ("verify".equals(trigger)) {
            failVerificationBeforeRepair();
        } else {
            var first = new AtomicBoolean(true);
            doAnswer(invocation -> {
                ModelCallObserver observer = invocation.getArgument(8);
                if (!observer.begin(obj())) return obj("status", "FAILED", "exitCode", 1, "output", "request denied");
                completeModelResponse(observer);
                return success(first.getAndSet(false) ? "{\"approved\":false,\"issues\":[{\"title\":\"original-check-failure\",\"severity\":\"blocking\"}]}"
                    : "{\"approved\":true,\"issues\":[]}");
            }).when(runtime).run(anyMap(), anyString(), anyString(), contains("kind=REVIEW"), anyBoolean(), anyList(), any(), any(), any());
        }
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("data/workbench.sqlite"));
             var statement = db.createStatement()) {
            statement.execute("CREATE TABLE stage_receipts(body TEXT)");
            statement.execute("CREATE TRIGGER capture_result AFTER INSERT ON events WHEN NEW.type='" + event + "' BEGIN "
                + "INSERT INTO stage_receipts SELECT body FROM entities WHERE kind='task' AND id=NEW.task_id; END");
            engine.action(taskId, "approve", obj());
            var ready = await(taskId, Set.of("WAITING_INPUT", "UNKNOWN", "FAILED", "AWAITING_ACCEPTANCE"));
            assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
            assertEquals(history, objects(ready.get("evidence")).getFirst());
            ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
            verify(runtime, times("verify".equals(trigger) ? 4 : 5)).run(anyMap(), anyString(), anyString(), prompt.capture(), anyBoolean(), anyList(), any(), any(), any());
            String repair = prompt.getAllValues().stream().filter(input -> input.contains("kind=REPAIR")).findFirst().orElseThrow();
            try (var result = statement.executeQuery("SELECT body FROM stage_receipts ORDER BY rowid LIMIT 1")) {
                assertTrue(result.next());
                var task = new ObjectMapper().readTree(result.getString(1));
                assertAll(() -> assertEquals("repair-1", task.path("pendingRepair").path("stage").asText()),
                    () -> assertEquals(trigger, task.path("pendingRepair").path("trigger").asText()),
                    () -> assertTrue(repair.contains("original-check-failure")));
            }
        }
    }

    @Test
    void resumeCannotSkipPausedReviewRepair() throws Exception {
        String taskId = str(task(16, 5), "id");
        AtomicBoolean firstReview = new AtomicBoolean(true);
        AtomicReference<String> repairInput = new AtomicReference<>();
        doAnswer(invocation -> {
            String prompt = invocation.getArgument(3);
            if (prompt.contains("kind=REPAIR") && repairInput.compareAndSet(null, prompt)) {
                engine.action(taskId, "pause", obj());
                return obj("status", "CANCELLED", "exitCode", -1, "output", "stopped before model request");
            }
            ModelCallObserver observer = invocation.getArgument(8);
            assertTrue(observer.begin(obj()));
            completeModelResponse(observer);
            if (prompt.contains("kind=REVIEW")) {
                return success(firstReview.getAndSet(false) ? "{\"approved\":false,\"issues\":[{\"title\":\"missing-check\"}]}" : "{\"approved\":true,\"issues\":[]}");
            }
            if (prompt.contains("kind=REPAIR")) version.set("repaired");
            return success("done");
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
        engine.action(taskId, "approve", obj());
        var stopped = await(taskId, Set.of("PAUSED", "UNKNOWN", "FAILED"));
        assertEquals("PAUSED", stopped.get("state"));
        assertEquals(3, map(stopped, "budget").get("usedCalls"));
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "UNKNOWN", "WAITING_INPUT"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        assertEquals("repaired", ready.get("version"));
        assertEquals(1, ready.get("repairRounds"));
        assertTrue(repairInput.get().contains("missing-check"));
        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(runtime, times(6)).run(anyMap(), anyString(), anyString(), prompts.capture(), anyBoolean(), anyList(), any(), any(), any());
        assertEquals(repairInput.get(), prompts.getAllValues().get(4));
    }

    @Test
    void unknownAfterFirstRepairCallBlocksResumeAndDoesNotReplayAfterReconciliation() throws Exception {
        String taskId = waitForUnsentRepair();
        engine.action(taskId, "budget", obj("maxCalls", 8, "reserveCalls", 1));
        doAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            assertTrue(observer.begin(obj()));
            completeModelResponse(observer);
            version.set("observed-change");
            return obj("status", "UNKNOWN", "exitCode", -1, "output", "repair result unavailable");
        }).when(runtime).run(anyMap(), anyString(), anyString(), contains("kind=REPAIR"), anyBoolean(), anyList(), any(), any(), any());
        engine.action(taskId, "resume", obj());
        var unknown = await(taskId, Set.of("UNKNOWN", "FAILED", "WAITING_INPUT"));
        assertEquals("UNKNOWN", unknown.get("state"));
        assertFalse(unknown.containsKey("pendingRepair"));
        assertEquals(1, unknown.get("repairRounds"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "resume", obj())).status());
        engine.action(taskId, "reconcile", obj("processesStopped", true, "sideEffectsChecked", true, "note", "fixture checked",
            "modelRequestReconciliations", List.of()));
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "UNKNOWN", "WAITING_INPUT"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        assertEquals(1, store.list("modelRequest").stream().filter(request -> "repair-1".equals(request.get("stage"))).count());
    }

    @Test
    void secondUnsentRepairCanFinishWithoutIncreasingTheLimit() throws Exception {
        when(runtime.verify(anyString(), anyString(), any(), any())).thenAnswer(ignored -> Set.of("version-2", "version-3").contains(version.get())
            ? obj("status", "FAILED", "exitCode", 1, "output", "failure at " + version.get()) : success("check passed"));
        String taskId = str(task(4, 1), "id");
        engine.action(taskId, "approve", obj());
        var waiting = await(taskId, Set.of("WAITING_INPUT", "FAILED", "UNKNOWN"));
        assertEquals("WAITING_INPUT", waiting.get("state"));
        assertEquals(2, waiting.get("repairRounds"));
        assertEquals(3, map(waiting, "budget").get("usedCalls"));
        engine.action(taskId, "budget", obj("maxCalls", 5, "reserveCalls", 1));
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "UNKNOWN", "WAITING_INPUT"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        assertEquals(2, ready.get("repairRounds"));
        assertEquals(5, map(ready, "budget").get("usedCalls"));
        assertEquals(1, store.list("modelRequest").stream().filter(request -> "repair-2".equals(request.get("stage"))).count());
    }

    @Test
    void historicalTaskWithoutPendingRepairContinuesFromVerification() throws Exception {
        String taskId = waitForUnsentRepair();
        store.editTask(taskId, task -> task.remove("pendingRepair"), "TEST_HISTORY", "历史任务仅保留已占用轮次");
        version.set("manual-fix");
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "UNKNOWN", "WAITING_INPUT"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        assertEquals(1, ready.get("repairRounds"));
        assertEquals(3, map(ready, "budget").get("usedCalls"));
        assertTrue(store.list("modelRequest").stream().noneMatch(request -> "repair-1".equals(request.get("stage"))));
    }

    @Test
    void revokedMemoryInvalidatesPreviousReviewAndAgentHandoffDuringRepair() throws Exception {
        var memory = catalog.saveMemory(obj("projectId", project.get("id"), "kind", "RULE", "content", "withdrawn rule", "source", "operator"));
        String taskId = str(task(16, 5), "id");
        engine.action(taskId, "approve", obj());
        var original = await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        List<String> obsolete = objects(original.get("evidence")).stream().filter(item -> Set.of("REVIEW", "AGENT").contains(item.get("kind")))
            .map(item -> str(item, "id")).toList();
        assertEquals(3, obsolete.size());
        catalog.editMemory(str(memory, "id"), obj("status", "DISABLED"));
        engine.action(taskId, "revalidate", obj());
        when(runtime.verify(anyString(), anyString(), any(), any())).thenAnswer(ignored -> "version-3".equals(version.get())
            ? obj("status", "FAILED", "exitCode", 1, "output", "current failure") : success("check passed"));
        engine.action(taskId, "resume", obj());
        var ready = await(taskId, Set.of("AWAITING_ACCEPTANCE", "FAILED", "UNKNOWN", "WAITING_INPUT"));
        assertEquals("AWAITING_ACCEPTANCE", ready.get("state"));
        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(runtime, times(7)).run(anyMap(), anyString(), anyString(), prompts.capture(), anyBoolean(), anyList(), any(), any(), any());
        String repair = prompts.getAllValues().get(5);
        assertTrue(repair.contains("kind=REPAIR") && repair.contains("current failure"));
        assertFalse(repair.contains("withdrawn rule"));
        for (String id : obsolete) {
            assertTrue(strings(ready.get("invalidatedEvidence")).contains(id));
            assertFalse(repair.contains(id));
        }
    }

    @Test
    void cancellationEndsUnsentRepairWithoutChargingAnExtraCall() throws Exception {
        String taskId = waitForUnsentRepair();
        var cancelled = engine.action(taskId, "cancel", obj());
        assertEquals("CANCELLED", cancelled.get("state"));
        assertFalse(cancelled.containsKey("pendingRepair"));
        assertEquals(2, map(cancelled, "budget").get("usedCalls"));
        assertThrows(ApiException.class, () -> engine.action(taskId, "resume", obj()));
    }

    @Test
    void exhaustedDevelopmentBudgetStillUsesReservedVerificationWithoutExceedingRoot() throws Exception {
        String id = str(task(2, 1), "id"); engine.action(id, "approve", obj());
        var result = await(id, Set.of("WAITING_INPUT", "FAILED", "UNKNOWN"));
        assertEquals("WAITING_INPUT", str(result, "state"), () -> result.toString());
        assertEquals(2, num(map(result, "budget"), "usedCalls", -1)); assertEquals(1, num(map(result, "budget"), "usedReservedCalls", -1));
        assertTrue(objects(result.get("evidence")).stream().anyMatch(item -> "VERIFICATION".equals(str(item, "kind"))));
        assertNotEquals("SUCCESS", str(result, "outcome"));
        assertTrue(store.list("agentRun").stream().anyMatch(run -> "BUDGET_EXHAUSTED".equals(str(run, "state")) && num(run, "calls", -1) == 0));
    }

    @Test
    void restartMarksDispatchedOperationsUnknown() throws Exception {
        String id = str(task(16, 5), "id");
        store.editTask(id, task -> task.put("state", "RUNNING"), "TEST", "simulate crash");
        var run = store.queueAgentRun(id, obj("id", "implement", "kind", "IMPLEMENT", "role", "developer"), "workspace", "version-1", false);
        var operation = store.beginOperation(id, "implement", "MODEL", "workspace", str(run, "id"));
        store.markOperation(str(operation, "id"), "DISPATCHED", obj());
        engine.recover();
        assertEquals("UNKNOWN", str(store.get("task", id), "state"));
        assertEquals("UNKNOWN", str(store.get("operation", str(operation, "id")), "state"));
        assertEquals("UNKNOWN", str(store.get("agentRun", str(run, "id")), "state"));
        verify(runtime, never()).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
    }

    @Test
    void cancellingResourceWaitRecordsNoModelDispatchOrBudgetCharge() throws Exception {
        engine.shutdown();
        engine = new WorkbenchEngine(store, catalog, runtime, resources, new ObjectMapper(), null, Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
        try (var held = resources.acquire(Map.of("model", 2), () -> false)) {
            String taskId = str(task(16, 5), "id"); engine.action(taskId, "approve", obj());
            await(taskId, Set.of("WAITING_RESOURCE"));
            assertEquals("WAITING_RESOURCE", str(store.list("agentRun").getFirst(), "state"));
            engine.action(taskId, "cancel", obj());
            var stopped = await(taskId, Set.of("CANCELLED", "UNKNOWN"));
            assertEquals("CANCELLED", str(stopped, "state"));
            assertEquals(0, num(map(stopped, "budget"), "usedCalls", -1));
            assertEquals("CANCELLED", str(store.list("agentRun").getFirst(), "state"));
            assertFalse(str(store.list("agentRun").getFirst(), "operationId").isBlank());
            assertTrue(store.list("modelRequest").isEmpty()); assertTrue(store.list("modelRequestLease").isEmpty());
            verify(runtime, times(1)).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
        }
    }

    @Test
    void stopRequestPublicationCannotOverwriteAFastCancellationReceipt() throws Exception {
        engine.shutdown(); store.close(); resources = new ResourceManager();
        ObjectMapper mapper = new ObjectMapper(); CountDownLatch stoppedReceipt = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean receivedBeforePublication = new java.util.concurrent.atomic.AtomicBoolean();
        store = new ExecutionStore(mapper, directory.resolve("cancel-race").toString()) {
            @Override public Map<String, Object> editTask(String id, java.util.function.Consumer<Map<String, Object>> edit, String type, String message) {
                if ("STOP_REQUESTED".equals(type)) {
                    try { receivedBeforePublication.set(stoppedReceipt.await(500, TimeUnit.MILLISECONDS)); }
                    catch (InterruptedException exception) { Thread.currentThread().interrupt(); throw new IllegalStateException(exception); }
                }
                Map<String, Object> value = super.editTask(id, edit, type, message);
                if ("STOPPED".equals(type)) stoppedReceipt.countDown();
                return value;
            }
        };
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); catalog.defaults();
        project = catalog.importProject(obj("name", "cancel race", "path", directory.resolve("source").toString()));
        route = catalog.saveRoute(obj("name", "local race endpoint", "engine", "API", "model", "fixture", "baseUrl", "http://127.0.0.1:18901/v1", "enabled", true));
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper, null, Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
        try (var held = resources.acquire(Map.of("model", 2), () -> false)) {
            String taskId = str(task(16, 5), "id"); engine.action(taskId, "approve", obj()); await(taskId, Set.of("WAITING_RESOURCE"));
            engine.action(taskId, "cancel", obj()); Map<String, Object> result = await(taskId, Set.of("CANCELLED"));
            assertFalse(receivedBeforePublication.get());
            assertFalse(java.time.Instant.parse(str(result, "stoppedAt")).isBefore(java.time.Instant.parse(str(result, "stopRequestedAt"))));
            assertEquals(0, num(map(result, "budget"), "usedCalls", -1)); assertEquals("CANCELLED", store.list("agentRun").getFirst().get("state"));
            assertTrue(store.list("modelRequest").isEmpty()); assertTrue(store.list("modelRequestLease").isEmpty());
            verify(runtime, times(1)).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
        }
    }

    @Test
    void repeatReviewKeepsEarlierRunIdentityAndIncrementsAttempt() throws Exception {
        String taskId = str(task(16, 5), "id"); engine.action(taskId, "approve", obj());
        await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        var oldReview = store.list("agentRun").stream().filter(run -> "REVIEW".equals(str(run, "kind"))).findFirst().orElseThrow();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (true) {
            engine.action(taskId, "revalidate", obj());
            try { engine.action(taskId, "resume", obj()); break; }
            catch (ApiException exception) {
                if (!exception.getMessage().contains("停止或执行中") || System.nanoTime() > deadline) throw exception;
                Thread.sleep(10);
            }
        }
        await(taskId, Set.of("AWAITING_ACCEPTANCE"));
        var reviews = store.list("agentRun").stream().filter(run -> "REVIEW".equals(str(run, "kind"))).toList();
        assertEquals(2, reviews.size());
        assertEquals(2, num(reviews.getFirst(), "attempt", 0));
        assertEquals(oldReview, store.get("agentRun", str(oldReview, "id")));
        assertEquals("SUCCEEDED", str(reviews.getFirst(), "state"));
    }

    @Test
    void credentialsStaySessionOnlyAndArePinnedToRouteVersion() {
        var first = catalog.saveRoute(obj("id", route.get("id"), "name", "api", "engine", "API", "model", "m1", "baseUrl", "https://provider.example/v1", "apiKey", "old-secret"));
        var second = catalog.saveRoute(obj("id", route.get("id"), "name", "api", "engine", "API", "model", "m2", "baseUrl", "https://another.example/v1", "apiKey", "new-secret"));
        assertEquals("old-secret", catalog.credential(str(route, "id"), num(first, "version", -1)));
        assertEquals("new-secret", catalog.credential(str(route, "id"), num(second, "version", -1)));
        assertFalse(store.get("route", str(route, "id")).toString().contains("secret"));
        assertEquals("[REDACTED] [REDACTED]", catalog.redact("old-secret new-secret"));
    }

    @Test
    void changingEndpointOrProviderDoesNotInheritCredential() {
        var first = catalog.saveRoute(obj("id", route.get("id"), "name", "api", "engine", "API", "model", "m1", "provider", "provider-a", "baseUrl", "https://provider.example/v1", "apiKey", "private-key"));
        var renamed = catalog.saveRoute(obj("id", route.get("id"), "name", "renamed", "engine", "API", "model", "m2", "provider", "provider-a", "baseUrl", "https://provider.example/v1"));
        assertEquals("private-key", catalog.credential(str(route, "id"), num(renamed, "version", -1)));
        var moved = catalog.saveRoute(obj("id", route.get("id"), "name", "moved", "engine", "API", "model", "m2", "provider", "provider-b", "baseUrl", "https://other.example/v1"));
        assertEquals("", catalog.credential(str(route, "id"), num(moved, "version", -1)));
        assertEquals("private-key", catalog.credential(str(route, "id"), num(first, "version", -1)));
        assertFalse(bool(moved, "hasApiKey", true)); assertTrue(moved.containsKey("credentialNotice"));
    }

    @Test
    void nonWindowsProjectPathsRemainCaseSensitive() {
        assertFalse(WorkbenchCatalog.sameProjectPath("/repo/Case", "/repo/case", false));
        assertTrue(WorkbenchCatalog.sameProjectPath("C:\\repo\\Case", "c:\\repo\\case", true));
        assertTrue(WorkbenchCatalog.sameProjectPath("/repo/Case", "/repo/Case", false));
    }

    @Test
    void sameVersionBaselineFailureCannotBeErasedByLaterPassingVerification() throws Exception {
        AtomicInteger checks = new AtomicInteger();
        when(runtime.verify(anyString(), anyString(), any(), any())).thenAnswer(invocation -> checks.getAndIncrement() == 0
            ? obj("status", "FAILED", "exitCode", 1, "output", "flaky baseline assertion") : success("later happened to pass"));
        unchangedModel();
        String id = str(task(16, 5), "id"); engine.action(id, "approve", obj());
        var result = await(id, Set.of("WAITING_INPUT", "FAILED", "UNKNOWN", "AWAITING_ACCEPTANCE"));
        assertEquals("WAITING_INPUT", str(result, "state")); assertEquals("FAILED", str(map(result, "verification"), "status"));
        assertEquals(2, num(result, "repairRounds", -1));
        var reproductions = objects(result.get("evidence")).stream().filter(item -> "REPRODUCTION".equals(item.get("kind"))).toList();
        assertEquals(2, reproductions.size());
        assertEquals(List.of(1, 2), reproductions.stream().map(item -> map(item, "reproduction").get("attempt")).toList());
        assertEquals(4, num(map(result, "budget"), "usedCalls", -1));
        for (var reproduction : reproductions) {
            var operation = store.get("operation", str(reproduction, "operationId"));
            assertEquals(map(operation, "reproduction"), map(reproduction, "reproduction"));
            assertEquals("ACKNOWLEDGED", operation.get("state"));
            assertEquals(id, operation.get("taskId"));
            assertTrue(((Number) reproduction.get("elapsedMs")).longValue() >= 0);
        }
        assertTrue(objects(result.get("evidence")).stream().anyMatch(item -> "BASELINE".equals(str(item, "kind")) && "FAILED".equals(str(item, "status"))));
        assertTrue(objects(result.get("evidence")).stream().anyMatch(item -> "UNSTABLE_SAME_VERSION_BASELINE_FAILED".equals(str(item, "attribution"))));
        var comparisons = objects(engine.verificationTimeline(result).get("comparisons"));
        assertEquals(5, comparisons.size());
        assertTrue(comparisons.stream().allMatch(item -> "SUSPECTED_FLAKY".equals(item.get("result"))));
        var prompts = ArgumentCaptor.forClass(String.class);
        verify(runtime, times(4)).run(anyMap(), anyString(), anyString(), prompts.capture(), anyBoolean(), anyList(), any(), any(), any());
        for (String prompt : prompts.getAllValues()) {
            assertEquals(1, prompt.split("flaky baseline assertion", -1).length - 1);
            if (prompt.contains("kind=REPAIR")) assertTrue(prompt.contains("later happened to pass"));
        }
        assertFalse(objects(result.get("evidence")).stream().anyMatch(item -> "REVIEW".equals(str(item, "kind"))));
        assertThrows(ApiException.class, () -> engine.action(id, "accept", obj()));
        var record = map(reproductions.getFirst(), "reproduction");
        assertTrue(store.beginVerificationReproduction(id, str(record, "sourceEvidenceId"), str(record, "opposingEvidenceId")).isEmpty());
        engine.shutdown();
        engine = null;
        store.close();
        store = new ExecutionStore(new ObjectMapper(), directory.resolve("data").toString());
        assertTrue(store.beginVerificationReproduction(id, str(record, "sourceEvidenceId"), str(record, "opposingEvidenceId")).isEmpty());
        assertEquals(result.get("evidence"), store.get("task", id).get("evidence"));
        assertEquals(result.get("budget"), store.get("task", id).get("budget"));
    }

    @Test
    void passingReproductionPreservesTheFirstFailureAndTheTwoAttemptLimit() throws Exception {
        var checks = new AtomicInteger();
        when(runtime.verify(anyString(), anyString(), any(), any())).thenAnswer(invocation -> {
            int attempt = checks.getAndIncrement();
            return attempt == 1 || attempt == 3 ? obj("status", "FAILED", "exitCode", 1, "output", "intermittent assertion")
                : success("passed on this attempt");
        });
        unchangedModel();
        String id = str(task(16, 5), "id");
        engine.action(id, "approve", obj());
        var result = await(id, Set.of("WAITING_INPUT", "UNKNOWN", "FAILED", "AWAITING_ACCEPTANCE"));
        assertEquals("WAITING_INPUT", result.get("state"));
        assertEquals("FAILED", map(result, "verification").get("status"));
        var repetitions = objects(result.get("evidence")).stream().filter(item -> "REPRODUCTION".equals(item.get("kind"))).toList();
        assertEquals(List.of("PASSED", "FAILED"), repetitions.stream().map(item -> item.get("status")).toList());
        assertEquals(6, checks.get());
        assertEquals(2, num(result, "repairRounds", -1));
        assertEquals(4, num(map(result, "budget"), "usedCalls", -1));
        assertThrows(ApiException.class, () -> engine.action(id, "accept", obj()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"original", "executionTask", "executionDispatch", "dispatchTask", "dispatchExecution", "writeLease"})
    void revalidationChecksEachHistoricalExecutionBeforeReproducing(String source) throws Exception {
        var passing = new AtomicBoolean();
        var changedHistory = new AtomicBoolean();
        var previousExecution = new AtomicReference<String>();
        var checks = new AtomicInteger();
        when(runtime.verify(anyString(), anyString(), any(), any())).thenAnswer(invocation -> {
            checks.incrementAndGet();
            if (passing.get() && !"original".equals(source) && changedHistory.compareAndSet(false, true)) {
                var historical = store.get("taskExecution", previousExecution.get());
                var dispatch = store.get("dispatchAction", str(historical, "dispatchActionId"));
                switch (source) {
                    case "executionTask" -> historical.put("taskId", "another-task");
                    case "executionDispatch" -> historical.put("dispatchActionId", "another-dispatch");
                    case "dispatchTask" -> dispatch.put("taskId", "another-task");
                    case "dispatchExecution" -> dispatch.put("taskExecutionId", "another-execution");
                    case "writeLease" -> historical.put("workspaceWriteLeaseId", "another-lease");
                }
                store.put("taskExecution", historical);
                store.put("dispatchAction", dispatch);
            }
            return passing.get() ? success("passed after revalidation")
                : obj("status", "FAILED", "exitCode", 1, "output", "original failure");
        });
        unchangedModel();
        String id = str(task(16, 5), "id");
        engine.action(id, "approve", obj());
        var original = await(id, Set.of("WAITING_INPUT", "UNKNOWN", "FAILED"));
        assertEquals("WAITING_INPUT", original.get("state"));
        assertEquals(4, checks.get());
        assertFalse(objects(original.get("evidence")).stream().anyMatch(item -> "REPRODUCTION".equals(item.get("kind"))));
        previousExecution.set(str(original, "taskExecutionId"));
        passing.set(true);
        engine.action(id, "revalidate", obj());
        engine.action(id, "resume", obj());
        var retried = await(id, Set.of("WAITING_INPUT", "UNKNOWN", "FAILED", "AWAITING_ACCEPTANCE"));
        assertEquals("WAITING_INPUT", retried.get("state"));
        assertNotEquals(original.get("taskExecutionId"), retried.get("taskExecutionId"));
        var repetitions = objects(retried.get("evidence")).stream().filter(item -> "REPRODUCTION".equals(item.get("kind"))).toList();
        boolean bound = "original".equals(source);
        assertEquals(bound ? 2 : 0, repetitions.size());
        assertEquals(bound ? 7 : 5, checks.get());
        assertEquals(original.get("budget"), retried.get("budget"));
        assertEquals("FAILED", map(retried, "verification").get("status"));
        assertTrue(objects(retried.get("evidence")).containsAll(objects(original.get("evidence"))));
        var comparisons = objects(engine.verificationTimeline(retried).get("comparisons"));
        assertEquals(bound ? 6 : 4, comparisons.size());
        assertEquals(bound ? List.of("SUSPECTED_FLAKY", "SUSPECTED_FLAKY", "SUSPECTED_FLAKY") : List.of("UNKNOWN"),
            comparisons.subList(3, comparisons.size()).stream().map(item -> item.get("result")).toList());
        assertThrows(ApiException.class, () -> engine.action(id, "accept", obj()));
    }

    @Test
    void cancellationDuringReproductionPreservesTheReceiptAndStopsFurtherAttempts() throws Exception {
        var entered = new CountDownLatch(1);
        var checks = new AtomicInteger();
        when(runtime.verify(anyString(), anyString(), any(), any())).thenAnswer(invocation -> {
            int attempt = checks.getAndIncrement();
            if (attempt == 0) return obj("status", "FAILED", "exitCode", 1, "output", "first failure");
            if (attempt == 1) return success("passed once");
            entered.countDown();
            BooleanSupplier cancelled = invocation.getArgument(2);
            while (!cancelled.getAsBoolean()) Thread.sleep(5);
            return obj("status", "CANCELLED", "exitCode", -1, "output", "reproduction cancelled");
        });
        unchangedModel();
        String id = str(task(16, 5), "id");
        engine.action(id, "approve", obj());
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        engine.action(id, "cancel", obj());
        var result = await(id, Set.of("CANCELLED", "UNKNOWN", "FAILED"));
        assertEquals("CANCELLED", result.get("state"));
        var repetitions = objects(result.get("evidence")).stream().filter(item -> "REPRODUCTION".equals(item.get("kind"))).toList();
        assertEquals(1, repetitions.size());
        assertEquals("CANCELLED", repetitions.getFirst().get("status"));
        assertEquals(3, checks.get());
        assertEquals(2, num(map(result, "budget"), "usedCalls", -1));
    }

    @Test
    void sourceChangeDuringReproductionPreservesUnknownAndStopsFurtherAttempts() throws Exception {
        var checks = new AtomicInteger();
        when(runtime.verify(anyString(), anyString(), any(), any())).thenAnswer(invocation -> {
            int attempt = checks.getAndIncrement();
            if (attempt == 0) return obj("status", "FAILED", "exitCode", 1, "output", "first failure");
            if (attempt == 2) version.set("changed-during-reproduction");
            return success("passed once");
        });
        unchangedModel();
        String id = str(task(16, 5), "id");
        engine.action(id, "approve", obj());
        var result = await(id, Set.of("UNKNOWN", "WAITING_INPUT", "FAILED", "AWAITING_ACCEPTANCE"));
        assertEquals("UNKNOWN", result.get("state"));
        var repetitions = objects(result.get("evidence")).stream().filter(item -> "REPRODUCTION".equals(item.get("kind"))).toList();
        assertEquals(1, repetitions.size());
        assertEquals("UNKNOWN", repetitions.getFirst().get("status"));
        assertEquals("changed-during-reproduction", repetitions.getFirst().get("resultVersion"));
        assertEquals(3, checks.get());
        assertEquals(2, num(map(result, "budget"), "usedCalls", -1));
    }

    @Test
    void changingIndependentReviewCopyInvalidatesApproval() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean reviewChanged = new java.util.concurrent.atomic.AtomicBoolean();
        when(runtime.fingerprint(anyString())).thenAnswer(invocation -> ((String) invocation.getArgument(0)).equals(directory.resolve("review").toString()) && reviewChanged.get() ? "tampered-review-content" : version.get());
        doAnswer(invocation -> {
            BooleanSupplier acquire = invocation.getArgument(8); assertTrue(acquire.getAsBoolean());
            String prompt = invocation.getArgument(3);
            if (prompt.contains("kind=IMPLEMENT")) { version.set("version-2"); }
            completeModelResponse(acquire);
            if (prompt.contains("kind=REVIEW")) { reviewChanged.set(true); return success("{\"approved\":true,\"issues\":[]}"); }
            return success("stage completed");
        }).when(runtime).run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any());
        String id = str(task(16, 5), "id"); engine.action(id, "approve", obj());
        var result = await(id, Set.of("FAILED", "UNKNOWN", "AWAITING_ACCEPTANCE"));
        assertEquals("FAILED", str(result, "state")); assertEquals("INVALIDATED", str(map(result, "review"), "status"));
        assertTrue(objects(result.get("evidence")).stream().anyMatch(item -> "REVIEW_WORKSPACE_CHANGED".equals(str(item, "integrity")) && "FAILED".equals(str(item, "status"))));
        assertEquals("version-2", version.get()); assertThrows(ApiException.class, () -> engine.action(id, "accept", obj()));
    }

    @Test
    void revokedMemoryAfterReviewBlocksAcceptanceAndKeepsHistory() throws Exception {
        var memory = catalog.saveMemory(obj("projectId", project.get("id"), "kind", "RULE", "content", "Original confirmed rule", "source", "operator"));
        String id = str(task(16, 5), "id"); engine.action(id, "approve", obj());
        var ready = await(id, Set.of("AWAITING_ACCEPTANCE")); int evidenceCount = objects(ready.get("evidence")).size();
        catalog.editMemory(str(memory, "id"), obj("status", "DISABLED"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(id, "accept", obj())).status());
        var revalidating = engine.action(id, "revalidate", obj());
        assertEquals("PAUSED", str(revalidating, "state")); assertEquals(evidenceCount, objects(revalidating.get("evidence")).size());
        assertTrue(objects(revalidating.get("context")).stream().noneMatch(item -> str(memory, "id").equals(str(item, "id"))));
        assertFalse(strings(revalidating.get("invalidatedEvidence")).isEmpty());
        assertTrue(objects(revalidating.get("evidence")).stream().anyMatch(item -> "REVIEW".equals(str(item, "kind")) && "PASSED".equals(str(item, "status"))));
    }

    @Test
    void editedMemoryAfterReviewRequiresNewContextVersion() throws Exception {
        var memory = catalog.saveMemory(obj("projectId", project.get("id"), "kind", "DECISION", "content", "Original decision", "source", "operator"));
        String id = str(task(16, 5), "id"); engine.action(id, "approve", obj()); await(id, Set.of("AWAITING_ACCEPTANCE"));
        catalog.editMemory(str(memory, "id"), obj("content", "Corrected decision"));
        assertThrows(ApiException.class, () -> engine.action(id, "accept", obj()));
        var refreshed = engine.action(id, "revalidate", obj());
        var context = objects(refreshed.get("context")).stream().filter(item -> str(memory, "id").equals(str(item, "id"))).findFirst().orElseThrow();
        assertEquals(2, num(context, "version", -1)); assertEquals("Corrected decision", str(context, "content"));
        assertTrue(objects(refreshed.get("plan")).stream().filter(stage -> "analysis".equals(str(stage, "id"))).allMatch(stage -> "PENDING".equals(str(stage, "state"))));
    }

    @Test
    void memoryRevocationDuringFinalVersionCheckCannotRaceAcceptance() throws Exception {
        var memory = catalog.saveMemory(obj("projectId", project.get("id"), "kind", "FACT", "content", "Observed fact", "source", "operator"));
        String id = str(task(16, 5), "id"); engine.action(id, "approve", obj()); var ready = await(id, Set.of("AWAITING_ACCEPTANCE"));
        when(runtime.fingerprint(str(ready, "workspace"))).thenAnswer(invocation -> {
            catalog.editMemory(str(memory, "id"), obj("status", "DISABLED")); return version.get();
        });
        assertThrows(ApiException.class, () -> engine.action(id, "accept", obj()));
        assertEquals("AWAITING_ACCEPTANCE", str(store.get("task", id), "state"));
        assertFalse(store.get("task", id).containsKey("acceptanceRecord"));
    }
}
