package dev.agentworkbench;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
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
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 两个原生实现节点依次交接文件和声明输入，API 节点在整合前读取祖先成果。
 */
@ExtendWith(CheckpointFailureEvidence.class)
class WorkflowNativeStageInputTest extends WorkflowNativeStageInputFixture {
    @TempDir Path directory;

    @Test
    void apiRootIntegratesCodexAndClaudeAfterDeclaredHandoffsAndIndependentFileCheck() throws Exception {
        Map<String, Map<String, Object>> attempts = assertSuccessfulWorkflow(startWorkflow("WORKFLOW"));
        for (Map<String, Object> observation : cliObservations()) {
            assertEquals(observation.get("snapshot"), observation.get("stageInputAfterWrite"));
            assertEquals(List.of("initialize", "tools/list", "tools/call", "tools/call"), observation.get("methods"));
        }
        Map<String, Object> first = attempts.get("codex"), second = attempts.get("claude");
        Map<String, Object> evidence = store.get("evidence", str(first, "evidenceId"));
        Map<String, Object> operation = store.get("operation", str(evidence, "operationId"));
        Map<String, Object> lease = store.get("workerLease", str(evidence, "workerLeaseId"));
        Map<String, Object> workflow = store.get("workflowRun", str(first, "workflowRunId"));
        Map<String, Object> agent = store.get("agentRun", str(first, "agentRunId"));
        assertEquals("WORKFLOW_MODEL", operation.get("kind"));
        assertEquals(first.get("inputVersion"), operation.get("inputVersion"));
        assertEquals(first.get("id"), lease.get("workflowNodeAttemptId"));
        assertReuseRejectsReplacement(first, "operation", operation, "inputVersion", second.get("inputVersion"));
        assertReuseRejectsReplacement(first, "workerLease", lease, "workflowNodeAttemptId", second.get("id"));
        assertReuseRejectsReplacement(first, "workflowNodeAttempt", first, "evidenceId", second.get("evidenceId"));
        assertReuseRejectsReplacement(first, "workflowNodeAttempt", first, "resultVersion", second.get("resultVersion"));
        assertReuseRejectsReplacement(first, "workerLease", lease, "operationKind", "mcpOperation");
        assertReuseRejectsReplacement(first, "workerLease", lease, "projectId", "other-project");
        assertReuseRejectsReplacement(first, "workflowRun", workflow, "projectId", "other-project");
        assertReuseRejectsReplacement(first, "workflowNodeAttempt", first, "projectId", "other-project");
        assertReuseRejectsReplacement(first, "agentRun", agent, "projectId", "other-project");
        assertReuseRejectsReplacement(first, "modelRequest", requests(first).getFirst(), "projectId", "other-project");
    }

    private void assertReuseRejectsReplacement(Map<String, Object> attempt, String kind, Map<String, Object> original, String field, Object otherValue) {
        WorkflowLedger ledger = new WorkflowLedger(store, catalog.workflows(), mapper);
        String runId = str(attempt, "workflowRunId"), nodeId = str(attempt, "nodeId");
        Map<String, Object> changed = new LinkedHashMap<>(original);
        assertNotEquals(original.get(field), otherValue);
        changed.put(field, otherValue);
        store.put(kind, changed);
        try {
            assertEquals(409, assertThrows(ApiException.class, () -> ledger.completed(runId, nodeId), kind + "." + field).status());
        } finally {
            store.put(kind, original);
        }
        assertEquals(attempt, ledger.completed(runId, nodeId));
    }

    @Test
    void handshakeWithoutStageConsumptionPreventsReuseAndReplay() throws Exception {
        String taskId = startWorkflow("SKIP");
        Map<String, Object> attempt = assertStoppedAtFirstNode(taskId, "UNKNOWN");
        Map<String, Object> request = requests(attempt).getFirst();
        assertEquals("UNKNOWN", request.get("state"));
        Map<String, Object> receipt = map(request, "nativeReceipt");
        assertEquals("UNKNOWN", receipt.get("executionState"));
        assertEquals("STAGE_INPUT_RECEIPT_MISSING", receipt.get("reason"));
        assertEquals(false, receipt.get("stageInputConsumed"));
        List<Map<String, Object>> observations = cliObservations();
        assertEquals(1, observations.size());
        assertEquals(List.of("initialize", "tools/list"), observations.getFirst().get("methods"));
        assertFalse(str(observations.getFirst(), "stdin").contains(goal));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "resume", obj())).status());
        assertEquals(List.of(attempt), store.list("workflowNodeAttempt"));
        assertEquals(List.of(request), store.list("modelRequest"));
        assertEquals(1, registry.handles.size());
    }

    @Test
    void unresolvedNativeEvidenceWaitsWithoutIntegratingOrStartingAnApiReflection() throws Exception {
        openProtocolFixture("WORKFLOW_NEEDS_EVIDENCE");
        Map<String, Object> published = publishWorkflow();
        Map<String, Object> draft = createDraft(versionReference(published));
        String taskId = str(draft, "id");
        String revisedGoal = "Implement the first line and request independent confirmation";
        Map<String, Object> selected = replaceDraftWorkflow(draft, published, revisedGoal);
        post("/api/tasks/" + taskId + "/approve", obj());
        Map<String, Object> attempt = assertStoppedAtFirstNode(taskId, "WAITING_INPUT");
        Map<String, Object> run = store.get("workflowRun", str(attempt, "workflowRunId"));
        assertEquals(selected.get("snapshotDigest"), run.get("snapshotDigest"));
        assertEquals(revisedGoal, map(map(cliObservations().getFirst(), "snapshot"), "node").get("goal"));
        Map<String, Object> request = requests(attempt).getFirst();
        assertEquals("SUCCEEDED", request.get("state"));
        assertEquals(true, map(request, "nativeReceipt").get("stageInputConsumed"));
        assertEquals(firstLine, Files.readString(Path.of(str(attempt, "workspace"), "source.txt")));
        Map<String, Object> evidence = store.get("evidence", str(attempt, "evidenceId"));
        assertEquals("[NEEDS_EVIDENCE] Missing independent confirmation of codex-evidence-" + marker, evidence.get("output"));
        assertEquals(List.of("source.txt"), evidence.get("changedPaths"));
        Map<String, Object> reflection = map(evidence, "reflection");
        assertEquals("WAITING_INPUT", reflection.get("gateState"));
        assertEquals(false, reflection.get("triggered"));
        assertEquals(0, num(reflection, "passes", -1));
    }

    @Test
    void resumingClaudeReusesTheOriginalCodexHandoffAndChargesBothAttempts() throws Exception {
        openWorkflowFixture(directory);
        codex = nativeRoute("CODEX", "WORKFLOW");
        claude = nativeRoute("CLAUDE", "WORKFLOW_NEEDS_EVIDENCE");
        String taskId = approveWorkflow();
        Map<String, Object> waiting = awaitTask(taskId, Set.of("WAITING_INPUT"));
        String runId = str(waiting, "workflowRunId");
        WorkflowLedger ledger = new WorkflowLedger(store, catalog.workflows(), mapper);
        Map<String, Object> first = ledger.completed(runId, "codex");
        Map<String, Object> second = store.list("workflowNodeAttempt").stream()
            .filter(item -> "claude".equals(item.get("nodeId"))).findFirst().orElseThrow();
        assertEquals("WAITING_INPUT", second.get("state"));
        assertEquals("NOT_INTEGRATED", first.get("integrationState"));
        assertEquals("NOT_INTEGRATED", second.get("integrationState"));
        assertEquals(2, num(map(waiting, "budget"), "usedCalls", -1));
        assertEquals("base\n", Files.readString(Path.of(str(waiting, "workspace"), "source.txt")));
        assertRevokedAndNoPublishedToken(taskId);

        Files.createFile(cliEvidence.resolve("confirmed"));
        post("/api/tasks/" + taskId + "/resume", obj());
        Map<String, Object> finished = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals(runId, finished.get("workflowRunId"));
        Map<String, Object> reused = ledger.completed(runId, "codex");
        for (String field : List.of("id", "agentRunId", "taskExecutionId", "resultVersion", "evidenceId", "proofDigest")) {
            assertEquals(first.get(field), reused.get(field), field);
        }
        Map<String, Object> retried = ledger.completed(runId, "claude");
        assertEquals(2, retried.get("attempt"));
        assertEquals(second.get("inputs"), retried.get("inputs"));
        assertNotEquals(second.get("taskExecutionId"), retried.get("taskExecutionId"));
        assertNotEquals(second.get("workspace"), retried.get("workspace"));
        assertEquals(second, store.get("workflowNodeAttempt", str(second, "id")));
        assertEquals(4, store.list("workflowNodeAttempt").size());
        Map<String, Object> inspection = ledger.completed(runId, "inspect");
        // API 核对节点也有自己的阶段授权，只有前面的三个实现尝试会启动 CLI。
        assertEquals(List.of(first.get("id"), second.get("id"), retried.get("id"), inspection.get("id")),
            registry.identities.stream().map(claim -> claim.get("workflowNodeAttemptId")).toList());
        assertEquals(List.of("CLAUDE", "CLAUDE", "CODEX"), cliObservations().stream().map(observation -> str(observation, "engine")).sorted().toList());
        assertRootGates(finished, 6);
        assertRevokedAndNoPublishedToken(taskId);
        assertEquals("COMPLETED", post("/api/tasks/" + taskId + "/accept", obj()).get("state"));
        assertTrue(serverFailures.isEmpty(), serverFailures.toString());
    }

    @Test
    void cancelStopsTheOriginalNativeProcessAndRevokesItsStageGrant() throws Exception {
        String taskId = startWorkflow("WORKFLOW_WAIT");
        Path ready = cliEvidence.resolve("waiting.ready");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!Files.isRegularFile(ready)) {
            String state = str(store.get("task", taskId), "state");
            if (System.nanoTime() >= deadline || Set.of("FAILED", "UNKNOWN", "WAITING_INPUT", "PAUSED", "CANCELLED", "AWAITING_ACCEPTANCE").contains(state)) {
                fail("The native process did not reach its handshake, task " + state + ", HTTP failures " + serverFailures);
            }
            Thread.sleep(40);
        }
        List<String> identity = Files.readAllLines(ready);
        long pid = Long.parseLong(identity.getFirst());
        String startedAt = identity.get(1);
        try {
            assertFalse(ManagedProcessLedger.observedProcessStopped(pid, startedAt));
            Map<String, Object> worker = engine.workerIdentity();
            ProcessHandle parent = ProcessHandle.of(((Number) worker.get("pid")).longValue()).orElseThrow();
            assertTrue(ManagedProcessLedger.originalDescendants(parent, str(worker, "processStartedAt")).stream().anyMatch(process -> process.pid() == pid));
            Map<String, Object> active = store.list("modelRequest").getFirst();
            assertEquals("DISPATCHING", active.get("state"));
            String leaseId = str(active, "workerLeaseId");
            assertEquals("ACTIVE", store.get("workerLease", leaseId).get("state"));

            post("/api/tasks/" + taskId + "/cancel", obj());
            Map<String, Object> attempt = assertStoppedAtFirstNode(taskId, "CANCELLED");
            assertTrue(ManagedProcessLedger.observedProcessStopped(pid, startedAt));
            Map<String, Object> request = requests(attempt).getFirst();
            assertEquals(active.get("id"), request.get("id"));
            assertEquals(leaseId, request.get("workerLeaseId"));
            assertEquals("CANCELLED", request.get("state"));
            Map<String, Object> receipt = map(request, "nativeReceipt");
            assertEquals("CANCELLED", receipt.get("processState"));
            assertEquals("CANCELLED", receipt.get("executionState"));
            assertEquals(false, receipt.get("stageInputConsumed"));
            Map<String, Object> lease = store.get("workerLease", leaseId);
            assertEquals("RELEASED", lease.get("state"));
            assertEquals("CONFIRMED", lease.get("stopState"));
            assertEquals("ACKNOWLEDGED", store.get("operation", str(lease, "operationId")).get("state"));
            assertTrue(store.list("modelRequestLease").isEmpty());
        } finally {
            if (!ManagedProcessLedger.observedProcessStopped(pid, startedAt)) ManagedProcessLedger.stopObservedProcess(pid, startedAt);
        }
    }

    private Map<String, Object> assertStoppedAtFirstNode(String taskId, String state) throws Exception {
        Map<String, Object> task = awaitTask(taskId, Set.of(state));
        assertEquals(1, store.list("workflowNodeAttempt").size());
        assertEquals(1, store.list("agentRun").size());
        assertEquals(1, store.list("modelRequest").size());
        assertEquals(1, num(map(task, "budget"), "usedCalls", -1));
        Map<String, Object> attempt = store.list("workflowNodeAttempt").getFirst();
        assertEquals("codex", attempt.get("nodeId"));
        assertEquals(state, attempt.get("state"));
        assertEquals(state, store.get("agentRun", str(attempt, "agentRunId")).get("state"));
        assertEquals("NOT_INTEGRATED", attempt.get("integrationState"));
        assertEquals(state, store.get("evidence", str(attempt, "evidenceId")).get("status"));
        Map<String, Object> request = requests(attempt).getFirst();
        assertEquals(codex.get("id"), request.get("routeId"));
        assertEquals("CLI_SESSION", request.get("requestKind"));
        assertEquals(true, map(request, "nativeReceipt").get("stageInputRequired"));
        assertEquals(1, registry.handles.size());
        assertEquals(registry.identities.getFirst().get("stageInputDigest"), map(request, "nativeReceipt").get("stageInputDigest"));
        assertRevokedAndNoPublishedToken(taskId);
        assertEquals("base\n", Files.readString(Path.of(str(task, "workspace"), "source.txt")));
        assertEquals("base\n", Files.readString(source.resolve("source.txt")));
        WorkflowLedger ledger = new WorkflowLedger(store, catalog.workflows(), mapper);
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.completed(str(attempt, "workflowRunId"), "codex")).status());
        assertTrue(serverFailures.isEmpty(), serverFailures.toString());
        return attempt;
    }

    private String startWorkflow(String firstMode) throws Exception {
        openProtocolFixture(firstMode);
        return approveWorkflow();
    }

    private void openProtocolFixture(String firstMode) throws Exception {
        openWorkflowFixture(directory);
        codex = nativeRoute("CODEX", firstMode);
        claude = nativeRoute("CLAUDE", "WORKFLOW");
    }

    private Map<String, Object> nativeRoute(String cliEngine, String mode) throws Exception {
        return post("/api/routes", obj("name", "Workflow " + cliEngine, "engine", cliEngine, "model", "native-fixture", "provider", "fixture",
            "executable", launcher(cliEngine, mode).toString(), "enabled", true));
    }

    /**
     * 已有草稿按原快照换版。新接收者和节点目标须在批准前固定，旧版保留在任务历史中。
     */
    private Map<String, Object> replaceDraftWorkflow(Map<String, Object> draft, Map<String, Object> published, String revisedGoal) throws Exception {
        String taskId = str(draft, "id");
        Map<String, Object> previous = map(draft, "workflow");
        assertEquals(List.of("API", "API", "API"), objects(previous.get("bindings")).stream()
            .map(binding -> map(binding, "routeSnapshot").get("engine")).toList());
        Map<String, Object> dsl = map(published, "dsl");
        objects(dsl.get("nodes")).getFirst().put("goal", revisedGoal);
        Map<String, Object> next = map(post("/api/workflows", obj("id", published.get("definitionId"), "expectedVersion", published.get("version"),
            "name", published.get("name"), "projectId", published.get("projectId"), "dsl", dsl)), "version");
        assertEquals(2, next.get("version"));
        assertNotEquals(previous.get("digest"), next.get("digest"));
        Map<String, Object> updated = post("/api/tasks/" + taskId + "/workflow-selection", obj("selection", confirmedSelection(next, taskId),
            "expectedSnapshotDigest", previous.get("snapshotDigest"), "expectedRunId", str(draft, "workflowRunId")));
        assertEquals("DRAFT", updated.get("state"));
        assertEquals(false, map(updated, "contract").get("confirmed"));
        assertEquals(previous, objects(updated.get("workflowHistory")).getFirst().get("snapshot"));
        Map<String, Object> snapshot = map(updated, "workflow");
        assertEquals(next.get("id"), snapshot.get("versionId"));
        assertEquals(next.get("digest"), snapshot.get("digest"));
        assertNotEquals(previous.get("snapshotDigest"), snapshot.get("snapshotDigest"));
        Map<String, Map<String, Object>> routes = objects(snapshot.get("bindings")).stream()
            .collect(Collectors.toMap(binding -> str(binding, "nodeId"), binding -> map(binding, "routeSnapshot")));
        Map<String, Map<String, Object>> expected = Map.of("codex", codex, "claude", claude, "inspect", root);
        assertEquals(expected.keySet(), routes.keySet());
        for (String nodeId : expected.keySet()) {
            for (String field : List.of("id", "version", "engine", "model")) {
                assertEquals(expected.get(nodeId).get(field), routes.get(nodeId).get(field), nodeId + " " + field);
            }
        }
        assertTrue(store.list("workflowRun").isEmpty());
        assertTrue(store.list("modelRequest").isEmpty());
        return snapshot;
    }
}
