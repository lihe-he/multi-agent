package dev.agentworkbench;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 普通根任务从本机 HTTP 创建和批准，原 Worker 的每个 CLI 会话必须消费自己的阶段输入。
 */
@ExtendWith(CheckpointFailureEvidence.class)
class NativeRootStageInputTest extends NativeStageInputFixture {
    private static final Set<String> IDENTITY_FIELDS = Set.of("taskId", "projectId", "agentRunId", "taskExecutionId", "dispatchActionId",
        "stageId", "kind", "role", "readOnly", "inputVersion", "routeId", "routeVersion", "engine", "permissions");
    @TempDir Path directory;

    @BeforeEach
    void open() throws Exception {
        openRootFixture(directory, "import assert from 'node:assert/strict'; import {readFileSync} from 'node:fs'; const text=readFileSync('source.txt','utf8'); assert.ok(text==='base\\n'||/^native-root-goal-[a-f0-9-]{36}\\n$/.test(text)); console.log('native root source verified');\n", false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CODEX", "CLAUDE"})
    void normalHttpLeadLifecycleConsumesEachOriginalStageAndReviewsAnIndependentCopy(String cliEngine) throws Exception {
        String marker = "native-root-goal-" + UUID.randomUUID();
        Map<String, Object> task = createTask(cliEngine, "NORMAL", marker);
        String taskId = str(task, "id");
        assertEquals("DRAFT", task.get("state")); assertFalse(bool(map(task, "contract"), "confirmed", true));
        post("/api/tasks/" + taskId + "/approve", obj());
        Map<String, Object> finished = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals(3, assertSuccessfulStages(finished, marker, cliEngine, true).size());
        assertEquals("PASSED", map(finished, "verification").get("status"));
        assertEquals("APPROVED", map(finished, "review").get("status"));
        assertEquals(marker + "\n", Files.readString(Path.of(str(finished, "workspace")).resolve("source.txt"), StandardCharsets.UTF_8));
        assertEquals("base\n", Files.readString(source.resolve("source.txt"), StandardCharsets.UTF_8));
        assertTrue(serverFailures.isEmpty(), serverFailures.toString());
        assertEquals("COMPLETED", post("/api/tasks/" + taskId + "/accept", obj()).get("state"));
    }

    @Test
    void previousPolicyDraftRetainsItsOriginalNativeInputAfterApproval() throws Exception {
        String marker = "native-root-goal-" + UUID.randomUUID();
        String taskId = str(createTask("CODEX", "NORMAL", marker), "id");
        String originalPolicy = "1.1/0.2.0-alpha.76";
        assertNotEquals(originalPolicy, store.get("task", taskId).get("policyVersion"));
        store.editTask(taskId, task -> task.put("policyVersion", originalPolicy), null, "");
        post("/api/tasks/" + taskId + "/approve", obj());
        Map<String, Object> finished = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals(3, assertSuccessfulStages(finished, marker, "CODEX", false).size());
        Map<String, Object> task = store.get("task", taskId);
        assertEquals(originalPolicy, task.get("policyVersion"));
        assertEquals(originalPolicy, store.get("taskExecution", str(task, "taskExecutionId")).get("policyVersion"));
        assertEquals(originalPolicy, map(store.get("dispatchAction", str(task, "dispatchActionId")), "authorization").get("policyVersion"));
        assertTrue(SourceAnalysisServiceFixture.sourceCaptureStates(store.directory()).isEmpty());
        assertEquals("COMPLETED", post("/api/tasks/" + taskId + "/accept", obj()).get("state"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CODEX", "CLAUDE"})
    void advertisedButUnconsumedStageInputMakesTheFirstNativeSessionUnknown(String cliEngine) throws Exception {
        String marker = "native-root-goal-" + UUID.randomUUID();
        String taskId = str(createTask(cliEngine, "SKIP", marker), "id");
        post("/api/tasks/" + taskId + "/approve", obj());
        Map<String, Object> stopped = awaitTask(taskId, Set.of("UNKNOWN"));
        assertEquals(1, store.list("agentRun").size()); assertEquals(1, store.list("modelRequest").size());
        Map<String, Object> modelRequest = store.list("modelRequest").getFirst();
        assertEquals("UNKNOWN", modelRequest.get("state")); assertEquals("CLI_SESSION", modelRequest.get("requestKind"));
        Map<String, Object> receipt = map(modelRequest, "nativeReceipt");
        assertEquals("UNKNOWN", receipt.get("executionState")); assertEquals("STAGE_INPUT_RECEIPT_MISSING", receipt.get("reason"));
        assertEquals(true, receipt.get("stageInputRequired")); assertEquals(false, receipt.get("stageInputConsumed"));
        List<Map<String, Object>> observations = cliObservations(); assertEquals(1, observations.size());
        assertFalse(str(observations.getFirst(), "stdin").contains(marker));
        assertEquals(List.of("initialize", "tools/list"), observations.getFirst().get("methods"));
        assertEquals("base\n", Files.readString(Path.of(str(stopped, "workspace")).resolve("source.txt"), StandardCharsets.UTF_8));
        assertEquals(1, registry.handles.size()); assertRevokedAndNoPublishedToken(taskId);
        assertTrue(serverFailures.isEmpty(), serverFailures.toString());
    }

    @ParameterizedTest
    @CsvSource({
        "CLAUDE, CODEX, SKIP, false, STAGE_INPUT_RECEIPT_MISSING",
        "CLAUDE, CODEX, MISSING_TERMINAL, true, MISSING_TURN_TERMINAL",
        "CODEX, CLAUDE, MISSING_TERMINAL, true, MALFORMED_JSON"
    })
    void unknownSessionAfterCleanExitKeepsAnotherTasksNativeProcessAlive(String waitingEngine, String endingEngine,
            String mode, boolean consumed, String reason) throws Exception {
        String waiting = str(createTask(waitingEngine, "WORKFLOW_WAIT", "native-root-goal-" + UUID.randomUUID()), "id");
        String ended = str(createTask(endingEngine, mode, "native-root-goal-" + UUID.randomUUID()), "id");
        post("/api/tasks/" + waiting + "/approve", obj());
        Path ready = cliEvidence.resolve("waiting.ready");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        while (!Files.isRegularFile(ready)) {
            if (System.nanoTime() >= deadline) fail("Pending CLI did not start, state " + store.get("task", waiting).get("state"));
            Thread.sleep(40);
        }
        List<String> process = Files.readAllLines(ready);
        long pid = Long.parseLong(process.getFirst());
        String startedAt = process.get(1);
        try {
            Map<String, Object> active = store.list("modelRequest").getFirst();
            assertEquals(waiting, active.get("taskId"));
            assertEquals("DISPATCHING", active.get("state"));
            assertFalse(ManagedProcessLedger.observedProcessStopped(pid, startedAt));

            post("/api/tasks/" + ended + "/approve", obj());
            awaitTask(ended, Set.of("UNKNOWN"));
            Map<String, Object> unknown = store.list("modelRequest").stream()
                .filter(request -> ended.equals(request.get("taskId"))).findFirst().orElseThrow();
            assertEquals(active.get("workerId"), unknown.get("workerId"));
            assertEquals("UNKNOWN", unknown.get("state"));
            Map<String, Object> receipt = map(unknown, "nativeReceipt");
            assertEquals(reason, receipt.get("reason"));
            assertEquals(consumed, receipt.get("stageInputConsumed"));
            assertEquals("UNKNOWN", receipt.get("executionState"));
            assertEquals(true, receipt.get("outputComplete"));
            assertEquals("SUCCEEDED", receipt.get("processState"));
            assertEquals(0, num(receipt, "processExitCode", -1));
            assertFalse(ManagedProcessLedger.observedProcessStopped(pid, startedAt), "The other task still owns its original CLI process");
            assertEquals("DISPATCHING", store.get("modelRequest", str(active, "id")).get("state"));
            assertEquals("ACTIVE", store.get("workerLease", str(active, "workerLeaseId")).get("state"));

            post("/api/tasks/" + waiting + "/cancel", obj());
            awaitTask(waiting, Set.of("CANCELLED"));
            assertTrue(ManagedProcessLedger.observedProcessStopped(pid, startedAt));
            assertEquals("CANCELLED", store.get("modelRequest", str(active, "id")).get("state"));
            assertEquals("UNKNOWN", store.get("task", ended).get("state"));
            assertEquals(2, store.list("modelRequest").size());
            assertRevokedAndNoPublishedToken(waiting);
        } finally {
            if (!ManagedProcessLedger.observedProcessStopped(pid, startedAt)) ManagedProcessLedger.stopObservedProcess(pid, startedAt);
        }
    }

    @Test
    void reviewRejectionAndRepairKeepTheirAdditionalEvidenceInTheFrozenStagePrompt() throws Exception {
        String marker = "native-root-goal-" + UUID.randomUUID();
        String taskId = str(createTask("CODEX", "REPAIR", marker), "id");
        post("/api/tasks/" + taskId + "/approve", obj());
        Map<String, Object> finished = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals(1, num(finished, "repairRounds", -1));
        List<Map<String, Object>> stages = assertSuccessfulStages(finished, marker, "CODEX", true);
        assertEquals(5, stages.size());
        Map<String, Object> repair = stages.stream().filter(value -> "REPAIR".equals(str(map(map(value, "snapshot"), "identity"), "kind"))).findFirst().orElseThrow();
        String repairPrompt = str(map(repair, "snapshot"), "prompt");
        assertTrue(repairPrompt.contains("native-root-review-blocker")); assertTrue(repairPrompt.contains("平台最新证据与审查"));
        for (Map<String, Object> stage : stages) if ("REVIEW".equals(str(map(map(stage, "snapshot"), "identity"), "kind"))) {
            String prompt = str(map(stage, "snapshot"), "prompt");
            assertTrue(prompt.contains("最终差异")); assertTrue(prompt.contains("平台独立验证证据"));
            assertTrue(prompt.contains("native root source verified"));
        }
        assertTrue(serverFailures.isEmpty(), serverFailures.toString());
    }

    private Map<String, Object> createTask(String cliEngine, String mode, String marker) throws Exception {
        Path executable = launcher(cliEngine, mode);
        Map<String, Object> route = post("/api/routes", obj("name", "Native fixture " + cliEngine, "engine", cliEngine, "model", "native-fixture",
            "provider", "fixture", "executable", executable.toString(), "enabled", true));
        return post("/api/tasks", obj("projectId", project.get("id"), "routeId", route.get("id"), "title", "Normal HTTP native task",
            "goal", "Write the authorized goal marker to source.txt and retain each original stage input " + marker, "mode", "LEAD",
            "contract", obj("scope", List.of("**"), "commands", List.of("node verify.mjs"), "acceptance", List.of("Every native stage consumes its original input")),
            "budget", obj("maxCalls", 16, "reserveCalls", 5), "collaboration", obj("enabled", false)));
    }

    private List<Map<String, Object>> assertSuccessfulStages(Map<String, Object> task, String marker, String cliEngine, boolean expectsSource) throws Exception {
        String taskId = str(task, "id");
        assertEquals("LOCAL_PROCESS", engine.workerIdentity().get("deployment"));
        assertNotEquals(ProcessHandle.current().pid(), ((Number) engine.workerIdentity().get("pid")).longValue());
        List<Map<String, Object>> observations = cliObservations();
        assertEquals(store.list("agentRun").size(), observations.size());
        assertEquals(observations.size(), registry.handles.size()); assertEquals(observations.size(), store.list("modelRequest").size());
        Set<String> observedKinds = new LinkedHashSet<>(), stageDigests = new LinkedHashSet<>(), endpoints = new LinkedHashSet<>();
        for (Map<String, Object> observation : observations) {
            Map<String, Object> snapshot = map(observation, "snapshot"), identity = map(snapshot, "identity");
            assertEquals(IDENTITY_FIELDS, identity.keySet());
            String runId = str(identity, "agentRunId"), kind = str(identity, "kind"); observedKinds.add(kind);
            if (!expectsSource || "REVIEW".equals(kind)) {
                assertEquals(Set.of("identity", "prompt"), snapshot.keySet());
            } else {
                assertEquals(Set.of("identity", "prompt", "source"), snapshot.keySet());
                Map<String, Object> facts = map(snapshot, "source");
                assertEquals(Set.of("schemaVersion", "state", "reason", "authorityDigest"), facts.keySet());
                assertEquals(2, facts.get("schemaVersion"));
                assertEquals("UNAVAILABLE", facts.get("state"));
                assertEquals("SOURCE_RUNTIME_NOT_CONFIGURED", facts.get("reason"));
                assertTrue(str(facts, "authorityDigest").matches("[0-9a-f]{64}"));
            }
            Map<String, Object> run = store.get("agentRun", runId), operation = store.get("operation", str(run, "operationId"));
            Map<String, Object> request = store.list("modelRequest").stream().filter(value -> runId.equals(str(value, "agentRunId"))).findFirst().orElseThrow();
            Map<String, Object> evidence = objects(task.get("evidence")).stream().filter(value -> runId.equals(str(value, "agentRunId"))).findFirst().orElseThrow();
            for (String field : List.of("taskId", "projectId", "taskExecutionId", "dispatchActionId", "role", "inputVersion", "routeId", "engine")) {
                assertEquals(run.get(field), identity.get(field), "Identity field " + field);
            }
            assertEquals(run.get("stage"), identity.get("stageId")); assertEquals(run.get("kind"), identity.get("kind"));
            assertEquals(run.get("readOnly"), identity.get("readOnly"));
            assertEquals(num(run, "routeVersion", -1), num(identity, "routeVersion", -2)); assertEquals(run.get("permissions"), identity.get("permissions"));
            assertEquals(taskId, identity.get("taskId")); assertEquals(cliEngine, identity.get("engine"));
            assertEquals("SUCCEEDED", run.get("state")); assertEquals("CLI_SESSION", run.get("callUnit"));
            assertEquals("CLI_SESSION", request.get("requestKind")); assertEquals("SUCCEEDED", request.get("state"));
            assertEquals(true, evidence.get("stageInputRequired")); assertEquals(true, evidence.get("stageInputConsumed"));
            assertEquals(WorkflowDsl.digest(snapshot, mapper), evidence.get("stageInputDigest")); stageDigests.add(str(evidence, "stageInputDigest"));
            Map<String, Object> receipt = map(request, "nativeReceipt");
            assertEquals("SUCCEEDED", receipt.get("executionState")); assertEquals(true, receipt.get("stageInputRequired")); assertEquals(true, receipt.get("stageInputConsumed"));
            assertEquals(evidence.get("stageInputDigest"), receipt.get("stageInputDigest"));
            String stdin = str(observation, "stdin"), prompt = str(snapshot, "prompt");
            assertFalse(stdin.contains(marker)); assertFalse(stdin.contains("native-root-context-evidence"));
            assertTrue(prompt.contains(marker)); assertTrue(prompt.contains("native-root-context-evidence"));
            assertEquals(true, observation.get("tokenPresent")); assertEquals(false, observation.get("tokenInArguments"));
            assertTrue(strings(observation.get("methods")).containsAll(List.of("initialize", "tools/list", "tools/call")));
            String endpoint = str(observation, "endpoint"); assertTrue(endpoints.add(endpoint));
            int handleIndex = handleIndex(endpoint);
            Map<String, Object> claim = registry.identities.get(handleIndex);
            assertEquals(operation.get("id"), claim.get("operationId")); assertEquals(runId, claim.get("agentRunId"));
            assertEquals(request.get("workerLeaseId"), claim.get("id")); assertEquals(evidence.get("workerLeaseId"), claim.get("id"));
            assertEquals(engine.workerIdentity().get("id"), claim.get("workerId"));
            assertEquals(Path.of(str(run, "workspace")).toRealPath(), Path.of(str(observation, "workingDirectory")).toRealPath());
            assertEquals(run.get("workspace"), claim.get("workingDirectory")); assertEquals(evidence.get("stageInputDigest"), claim.get("stageInputDigest"));
            assertEquals("REVIEW".equals(kind) ? "REVIEW" : "MODEL", operation.get("kind"));
            if ("REVIEW".equals(kind)) {
                assertNotEquals(task.get("workspace"), run.get("workspace")); assertEquals(run.get("workspace"), evidence.get("reviewWorkspace"));
            }
            if (Set.of("IMPLEMENT", "REPAIR").contains(kind)) assertEquals(snapshot, observation.get("stageInputAfterWrite"));
        }
        assertTrue(observedKinds.containsAll(Set.of("INVESTIGATE", "IMPLEMENT", "REVIEW")));
        assertEquals(observations.size(), stageDigests.size()); assertRevokedAndNoPublishedToken(taskId);
        return observations;
    }
}
