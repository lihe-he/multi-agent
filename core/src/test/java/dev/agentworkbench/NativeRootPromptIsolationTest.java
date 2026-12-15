package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.ModelCallObserver;
import dev.agentworkbench.runtime.NativeCliReceipt;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NativeRootPromptIsolationTest {
    private static final String GOAL = "roundtable-goal-marker-75";
    private static final String CONTEXT = "roundtable-context-marker-75";
    private static final String ACCEPTANCE = "roundtable-acceptance-marker-75";
    private static final String BASELINE = "roundtable-failing-baseline";
    private static final List<String> ROLES = List.of("architect", "developer", "tester");
    private static final Map<String, String> PROPOSALS = Map.of(
        "architect", "architect-proposal-marker-75",
        "developer", "developer-proposal-marker-75",
        "tester", "tester-proposal-marker-75");
    private static final Map<String, String> CRITIQUES = Map.of(
        "architect", "architect-critique-marker-75",
        "developer", "developer-critique-marker-75",
        "tester", "tester-critique-marker-75");
    private static final String SYNTHESIS = "roundtable-synthesis-marker-75";
    private static final String IMPLEMENTATION = "roundtable-implementation-marker-75";

    @TempDir Path directory;
    private ExecutionStore store;
    private WorkbenchEngine engine;

    private record StageObservation(String stdin, Map<String, Object> input, Map<String, Object> lease,
                                    String operationState, List<String> completedProposals) { }

    @AfterEach
    void close() throws Exception {
        if (engine != null) engine.shutdown();
        if (store != null) store.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nativeRoundtableKeepsProposalsIndependentAndPassesHandoffsThroughOriginalStageInput(boolean legacyPlan) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);
        Path source = Files.createDirectories(directory.resolve("source"));
        Path workspace = Files.createDirectories(directory.resolve("workspace"));
        Path review = Files.createDirectories(directory.resolve("review"));
        AtomicReference<String> version = new AtomicReference<>("version-1");
        when(runtime.inspect(anyString())).thenReturn(obj("path", source.toString(), "head", "baseline-head", "branch", "main",
            "dirty", false, "fileCount", 1, "files", List.of("app.js"), "modules", List.of("app")));
        when(runtime.prepare(anyString(), anyString(), anyBoolean())).thenReturn(
            obj("workspace", workspace.toString(), "baseline", "baseline-head", "version", "version-1"));
        when(runtime.fingerprint(anyString())).thenAnswer(ignored -> version.get());
        when(runtime.diff(anyString())).thenReturn("diff --git a/app.js b/app.js\n+working\n");
        when(runtime.reviewCopy(anyString(), anyString(), anyString())).thenReturn(review.toString());
        when(runtime.verify(anyString(), anyString(), any(), any())).thenAnswer(ignored -> "version-1".equals(version.get())
            ? obj("status", "FAILED", "exitCode", 1, "output", BASELINE) : success("check passed"));

        WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        catalog.defaults();
        engine = new WorkbenchEngine(store, catalog, runtime, new ResourceManager(), mapper, null,
            Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
        Map<String, Object> project = catalog.importProject(obj("name", "roundtable", "path", source.toString()));
        Map<String, Object> route = catalog.saveRoute(obj("name", "native roundtable fixture", "engine", "CODEX",
            "model", "fixture", "provider", "fixture", "executable", "codex-fixture", "enabled", true));
        catalog.saveMemory(obj("projectId", project.get("id"), "kind", "FACT", "content", CONTEXT, "source", "test fixture"));
        Map<String, Object> task = catalog.createTask(obj("projectId", project.get("id"), "title", "Roundtable prompt isolation",
            "goal", GOAL, "mode", "ROUNDTABLE", "routeId", route.get("id"),
            "contract", obj("scope", List.of("**"), "acceptance", List.of(ACCEPTANCE), "commands", List.of("node check.js")),
            "budget", obj("maxCalls", 24, "reserveCalls", 5), "collaboration", obj("enabled", false)));
        String taskId = str(task, "id");
        if (legacyPlan) {
            store.editTask(taskId, value -> value.remove("roundtableHandoffVersion"),
                "LEGACY_PLAN", "保留原任务的历史交接约定");
        }
        List<StageObservation> observations = new CopyOnWriteArrayList<>();
        AtomicReference<Exception> fixtureFailure = new AtomicReference<>();
        when(runtime.run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any()))
            .thenAnswer(invocation -> {
                try {
                    ModelCallObserver observer = invocation.getArgument(8);
                    if (!observer.getAsBoolean()) throw new IllegalStateException("Native fixture budget was denied");
                    Map<String, Object> currentTask = store.get("task", taskId);
                    Map<String, Object> operation = store.get("operation", str(currentTask, "activeOperation"));
                    Map<String, Object> lease = store.workerLeaseForOperation("operation", str(operation, "id"));
                    Map<String, Object> input = observer.stageInput(lease);
                    Map<String, Object> identity = map(input, "identity");
                    List<String> completedProposals = objects(currentTask.get("evidence")).stream()
                        .filter(item -> "AGENT".equals(str(item, "kind")) && "PASSED".equals(str(item, "status")))
                        .filter(item -> str(item, "stage").startsWith("proposal-"))
                        .map(item -> str(item, "output")).toList();
                    observations.add(new StageObservation(invocation.getArgument(3), input, lease,
                        str(operation, "state"), completedProposals));
                    String output = switch (str(identity, "kind")) {
                        case "PROPOSAL" -> PROPOSALS.get(str(identity, "role"));
                        case "CRITIQUE" -> CRITIQUES.get(str(identity, "role"));
                        case "SYNTHESIS" -> SYNTHESIS;
                        case "IMPLEMENT" -> IMPLEMENTATION;
                        case "REVIEW" -> "{\"approved\":true,\"issues\":[]}";
                        default -> throw new IllegalStateException("Unexpected native stage: " + identity);
                    };
                    if ("IMPLEMENT".equals(str(identity, "kind"))) version.set("version-2");
                    Map<String, Object> result = nativeSuccess(mapper, output);
                    observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "UNKNOWN", "outputPreview", output,
                        "nativeReceipt", result.get("nativeReceipt")));
                    return result;
                } catch (Exception exception) {
                    fixtureFailure.compareAndSet(null, exception);
                    throw exception;
                }
            });

        engine.action(taskId, "approve", obj());
        Map<String, Object> completed = awaitSettled(taskId);
        if (fixtureFailure.get() != null) fail("Native roundtable fixture failed", fixtureFailure.get());
        assertEquals("AWAITING_ACCEPTANCE", completed.get("state"), () -> completed.toString());
        assertEquals(9, observations.size());
        assertEquals(9, num(map(completed, "budget"), "usedCalls", -1));
        assertEquals("CORE_PROCESS", engine.workerIdentity().get("deployment"));
        List<Map<String, Object>> requests = store.list("modelRequest").stream()
            .filter(request -> taskId.equals(str(request, "taskId"))).toList();
        assertEquals(9, requests.size());
        for (Map<String, Object> request : requests) assertEquals("SUCCEEDED", request.get("state"));

        List<String> privateMarkers = new ArrayList<>(List.of(GOAL, CONTEXT, ACCEPTANCE, SYNTHESIS, IMPLEMENTATION, BASELINE));
        Map<String, Object> baseline = objects(completed.get("evidence")).getFirst();
        String expectedBaseline = mapper.writeValueAsString(List.of(obj("id", baseline.get("id"), "command", "node check.js",
            "status", "FAILED", "output", BASELINE)));
        privateMarkers.addAll(PROPOSALS.values());
        privateMarkers.addAll(CRITIQUES.values());
        Map<String, StageObservation> byStage = new LinkedHashMap<>();
        for (StageObservation observation : observations) {
            Map<String, Object> identity = map(observation.input(), "identity");
            assertNull(byStage.put(str(identity, "stageId"), observation));
            assertEquals("CODEX", identity.get("engine"));
            assertEquals(taskId, identity.get("taskId"));
            assertEquals(identity.get("agentRunId"), observation.lease().get("agentRunId"));
            assertEquals(engine.workerIdentity().get("id"), observation.lease().get("workerId"));
            assertEquals("ACTIVE", observation.lease().get("state"));
            assertEquals("DISPATCHED", observation.operationState());
            Map<String, Object> run = store.get("agentRun", str(identity, "agentRunId"));
            assertEquals(run.get("workerLeaseId"), observation.lease().get("id"));
            assertEquals("SUCCEEDED", run.get("state"));
            assertEquals(observations.getFirst().stdin(), observation.stdin());
            assertTrue(observation.stdin().contains("stage_input"));
            for (String marker : privateMarkers) assertFalse(observation.stdin().contains(marker), marker);
            String prompt = str(observation.input(), "prompt");
            assertTrue(prompt.contains(GOAL));
            assertTrue(prompt.contains(CONTEXT));
            assertTrue(prompt.contains(ACCEPTANCE));
            if ("REVIEW".equals(identity.get("kind"))) assertFalse(prompt.contains(BASELINE));
            else assertTrue(prompt.contains(expectedBaseline), str(identity, "stageId"));
        }
        assertEquals(Set.of("proposal-architect", "proposal-developer", "proposal-tester", "critique-architect",
            "critique-developer", "critique-tester", "synthesis", "implement", "review"), byStage.keySet());

        List<String> previousProposals = new ArrayList<>();
        List<String> previousCritiques = new ArrayList<>();
        for (String role : ROLES) {
            StageObservation proposal = byStage.get("proposal-" + role);
            assertEquals("PROPOSAL", map(proposal.input(), "identity").get("kind"));
            assertEquals(role, map(proposal.input(), "identity").get("role"));
            assertEquals(previousProposals, proposal.completedProposals());
            for (String marker : PROPOSALS.values()) assertFalse(str(proposal.input(), "prompt").contains(marker), marker);
            previousProposals.add(PROPOSALS.get(role));

            StageObservation critique = byStage.get("critique-" + role);
            assertEquals("CRITIQUE", map(critique.input(), "identity").get("kind"));
            assertEquals(role, map(critique.input(), "identity").get("role"));
            for (String marker : PROPOSALS.values()) assertTrue(str(critique.input(), "prompt").contains(marker), marker);
            for (String marker : previousCritiques) assertEquals(legacyPlan, str(critique.input(), "prompt").contains(marker), marker);
            previousCritiques.add(CRITIQUES.get(role));
        }
        StageObservation synthesis = byStage.get("synthesis");
        assertEquals("SYNTHESIS", map(synthesis.input(), "identity").get("kind"));
        for (String marker : PROPOSALS.values()) assertTrue(str(synthesis.input(), "prompt").contains(marker), marker);
        for (String marker : CRITIQUES.values()) assertTrue(str(synthesis.input(), "prompt").contains(marker), marker);
        assertTrue(str(byStage.get("implement").input(), "prompt").contains(SYNTHESIS));
    }

    private Map<String, Object> awaitSettled(String taskId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        Set<String> terminal = Set.of("AWAITING_ACCEPTANCE", "FAILED", "UNKNOWN", "WAITING_INPUT", "BUDGET_EXHAUSTED", "PAUSED", "CANCELLED");
        while (System.nanoTime() < deadline) {
            Map<String, Object> task = store.get("task", taskId);
            if (terminal.contains(str(task, "state"))) {
                try {
                    engine.requireExecutionSettled(taskId);
                    return task;
                } catch (ApiException exception) {
                    if (exception.status() != 409) throw exception;
                }
            }
            Thread.sleep(20);
        }
        fail("Roundtable did not settle: " + store.get("task", taskId));
        return obj();
    }

    private static Map<String, Object> success(String output) {
        return obj("status", "SUCCEEDED", "exitCode", 0, "output", output, "usage", obj("cost", "UNKNOWN"));
    }

    private static Map<String, Object> nativeSuccess(ObjectMapper mapper, String output) throws Exception {
        String stdout = mapper.writeValueAsString(obj("type", "thread.started", "thread_id", "roundtable-fixture-thread")) + "\n"
            + mapper.writeValueAsString(obj("type", "turn.started")) + "\n"
            + mapper.writeValueAsString(obj("type", "item.completed", "item", obj("id", "message-1", "type", "agent_message", "text", output))) + "\n"
            + mapper.writeValueAsString(obj("type", "turn.completed"));
        NativeCliReceipt.Receipt receipt = new NativeCliReceipt(mapper).parse("CODEX", stdout, false);
        Map<String, Object> metadata = new LinkedHashMap<>(receipt.metadata());
        metadata.put("processState", "SUCCEEDED");
        metadata.put("processExitCode", 0);
        metadata.put("outputComplete", true);
        metadata.put("executionState", "SUCCEEDED");
        Map<String, Object> result = success(receipt.output());
        result.put("nativeReceipt", metadata);
        return result;
    }
}
