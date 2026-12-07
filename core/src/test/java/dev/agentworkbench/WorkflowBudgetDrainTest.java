package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.runtime.AgentToolSession;
import dev.agentworkbench.runtime.ModelCallObserver;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 已承诺的节点请求完成后，根开发额度不足只阻止后续派发，不撤销原请求的输出核查。
 */
@ExtendWith(CheckpointFailureEvidence.class)
class WorkflowBudgetDrainTest {
    @TempDir Path directory;

    @Test
    void budgetFenceDrainsTheOriginalSuccessfulResponseBeforeRootReserveChecks() throws Exception {
        executeDrain(false);
    }

    @Test
    void anActualNodeFailureDuringBudgetDrainKeepsItsFailureAndDoesNotRunReserveChecks() throws Exception {
        executeDrain(true);
    }

    private void executeDrain(boolean blankSecondOutput) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        DrainGates gates = new DrainGates();
        List<String> fixtureErrors = new CopyOnWriteArrayList<>();
        AtomicInteger requests = new AtomicInteger();
        Path source = Files.createDirectories(directory.resolve("budget-drain-source"));
        Files.createDirectories(source.resolve("src"));
        Files.writeString(source.resolve("src/source.txt"), "base\n");
        Files.writeString(source.resolve("verify.mjs"), "import assert from 'node:assert/strict'; import {readFileSync} from 'node:fs'; assert.equal(readFileSync('src/source.txt','utf8'),'base\\n'); console.log('source unchanged');\n");
        git(source, "init", "--initial-branch=main");
        git(source, "config", "user.name", "Budget Drain Fixture");
        git(source, "config", "user.email", "budget-drain@example.invalid");
        git(source, "config", "core.autocrlf", "false");
        git(source, "add", ".");
        git(source, "commit", "-m", "original budget drain fixture");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService httpWorkers = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(httpWorkers);
        server.createContext("/", exchange -> {
            try {
                Map<String, Object> payload = mapper.readValue(exchange.getRequestBody().readAllBytes(), new TypeReference<>() { });
                String prompt = objects(payload.get("messages")).stream().map(message -> str(message, "content"))
                    .reduce("", (left, right) -> left + "\n" + right);
                int number = requests.incrementAndGet();
                String output = prompt.contains("阶段 kind=REVIEW") ? "{\"approved\":true,\"issues\":[]}"
                    : blankSecondOutput && prompt.contains("\n节点：second\n") ? "" : "Actual stage evidence";
                byte[] response = mapper.writeValueAsBytes(obj("id", "drain-response-" + number, "model", "fixture", "choices",
                    List.of(obj("message", obj("role", "assistant", "content", output), "finish_reason", "stop")),
                    "usage", obj("prompt_tokens", 10, "completion_tokens", 5)));
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } catch (Throwable failure) {
                fixtureErrors.add(failure.toString());
                try { exchange.sendResponseHeaders(500, -1); } catch (Exception ignored) { }
            } finally { exchange.close(); }
        });
        server.start();
        WorkbenchEngine engine = null;
        DrainStore store = new DrainStore(mapper, directory.resolve("data").toString(), gates);
        try {
            DrainRuntime runtime = new DrainRuntime(mapper, directory.resolve("data").toString(), gates);
            WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            catalog.defaults();
            engine = new WorkbenchEngine(store, catalog, runtime, new ResourceManager(), mapper);
            Map<String, Object> project = catalog.importProject(obj("name", "Budget drain project", "path", source.toString()));
            Map<String, Object> route = catalog.saveRoute(obj("name", "Budget drain API", "engine", "API", "model", "fixture", "provider", "fixture",
                "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "enabled", true));
            Map<String, Object> published = catalog.workflows().save(obj("name", "Drain original responses", "projectId", project.get("id"), "dsl",
                obj("dslVersion", 1, "inputs", List.of("goal", "contract", "context", "baseline"), "maxParallel", 2,
                    "nodes", List.of(node("first"), node("second"), node("third")))));
            Map<String, Object> version = map(published, "version");
            Map<String, Object> task = catalog.createTask(obj("projectId", project.get("id"), "routeId", route.get("id"),
                "title", "Drain original responses", "goal", "Keep original responses and the root verification reserve", "mode", "LEAD",
                "contract", obj("scope", List.of("src/**"), "commands", List.of("node verify.mjs"), "acceptance", List.of("Retain original node evidence")),
                "budget", obj("maxCalls", 6, "reserveCalls", 4), "collaboration", obj("enabled", false), "workflow",
                obj("definitionId", version.get("definitionId"), "version", version.get("version"), "digest", version.get("digest"),
                    "rootRouteVersion", route.get("version"), "allowedRouteVersions", obj())));
            String taskId = str(task, "id");
            engine.action(taskId, "approve", obj());
            gates.record("APPROVAL_RETURNED");
            gates.beginWait("FIRST_NODE_RUNTIME_SETUP", 90);
            assertTrue(gates.firstRuntimeEntered.await(90, TimeUnit.SECONDS), "Setup must reach the first node's actual runtime entry");
            gates.beginWait("SECOND_RESPONSE_COMPETITION", 30);
            assertTrue(gates.secondResponseStored.await(30, TimeUnit.SECONDS), "The second successful response must be stored before its output check");
            gates.beginWait("THIRD_NODE_BUDGET_FENCE", 30);
            assertTrue(gates.thirdQueueChecked.await(30, TimeUnit.SECONDS), "The third node must reach the exhausted development-budget fence");
            gates.beginWait("ORIGINAL_RESPONSE_DRAIN", 30);
            assertTrue(gates.drainLoopObserved.await(30, TimeUnit.SECONDS), "The coordinator must enter its budget-failure drain loop before the response is released");
            gates.beginWait("ORIGINAL_EXECUTION_SETTLED", 90);
            WorkbenchEngine activeEngine = engine;
            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(30)).until(() -> {
                if (!Set.of("WAITING_INPUT", "UNKNOWN", "FAILED", "CANCELLED").contains(str(store.get("task", taskId), "state"))) return false;
                try { activeEngine.requireExecutionSettled(taskId); return true; }
                catch (ApiException failure) { if (failure.status() == 409) return false; throw failure; }
            });
            Map<String, Object> finished = store.get("task", taskId);
            List<Map<String, Object>> attempts = store.list("workflowNodeAttempt");
            System.out.println("budget-drain-facts=" + mapper.writeValueAsString(obj("taskState", finished.get("state"), "taskError", finished.get("error"),
                "budget", finished.get("budget"), "attempts", attempts, "requests", store.list("modelRequest"), "errors", fixtureErrors,
                "waits", gates.waits, "elapsedMs", gates.elapsedMillis(), "timeline", gates.timeline)));
            assertEquals(2, attempts.size());
            assertEquals(2, store.list("modelRequest").stream().filter(request -> !str(request, "workflowNodeAttemptId").isBlank()).count());
            assertFalse(store.list("modelRequest").stream().anyMatch(request -> "third".equals(str(request, "workflowNodeId"))));
            assertEquals(2, num(map(finished, "budget"), "usedDevelopmentCalls", -1));
            assertEquals("base\n", Files.readString(source.resolve("src/source.txt")));
            assertTrue(fixtureErrors.isEmpty(), fixtureErrors.toString());
            if (blankSecondOutput) {
                assertEquals("FAILED", str(finished, "state"));
                assertEquals("FAILED", str(store.get("workflowRun", str(finished, "workflowRunId")), "state"));
                for (Map<String, Object> attempt : attempts) {
                    assertEquals("second".equals(str(attempt, "nodeId")) ? "FAILED" : "SUCCEEDED", str(attempt, "state"));
                }
                assertEquals(2, num(map(finished, "budget"), "usedCalls", -1));
                assertEquals(0, num(map(finished, "budget"), "usedReservedCalls", -1));
                assertEquals("NOT_RUN", str(map(finished, "review"), "status"));
                assertTrue(store.list("modelRequest").stream().allMatch(request -> "SUCCEEDED".equals(str(request, "state"))));
                assertEquals(2, requests.get());
                return;
            }
            assertEquals("WAITING_INPUT", str(finished, "state"));
            assertEquals("BUDGET_EXHAUSTED", str(store.get("workflowRun", str(finished, "workflowRunId")), "state"));
            for (Map<String, Object> attempt : attempts) {
                assertEquals("SUCCEEDED", str(attempt, "state"), str(attempt, "nodeId"));
                assertEquals("PASSED", str(store.get("evidence", str(attempt, "evidenceId")), "status"));
            }
            assertEquals("PASSED", str(map(finished, "verification"), "status"));
            assertEquals("APPROVED", str(map(finished, "review"), "status"));
            assertEquals(3, num(map(finished, "budget"), "usedCalls", -1));
            assertEquals(1, num(map(finished, "budget"), "usedReservedCalls", -1));
            assertEquals(3, requests.get());
        } catch (Exception | AssertionError failure) {
            Map<String, Object> facts = obj("failure", failure.toString(), "secondResponseStored", gates.secondResponseStored.getCount(),
                "thirdQueueChecked", gates.thirdQueueChecked.getCount(), "drainLoopObserved", gates.drainLoopObserved.getCount(),
                "releaseSecondResponse", gates.releaseSecondResponse.getCount(), "drainLoops", gates.drainLoops.get(),
                "firstRuntimeEntered", gates.firstRuntimeEntered.getCount(), "firstOutputCheckEntered", gates.firstOutputCheckEntered.getCount(),
                "waitStage", gates.waitStage, "waits", gates.waits, "elapsedMs", gates.elapsedMillis(),
                "timeline", gates.timeline, "fixtureErrors", fixtureErrors);
            try {
                List<Map<String, Object>> threads = new ArrayList<>();
                Thread.getAllStackTraces().forEach((thread, stack) -> threads.add(threadFacts(thread, stack)));
                for (Thread thread : gates.observedThreads) threads.add(threadFacts(thread, thread.getStackTrace()));
                facts.put("threads", threads);
                Files.write(directory.resolve("budget-drain-original-failure.json"), mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(facts));
                for (String kind : List.of("task", "workflowRun", "workflowNodeAttempt", "agentRun", "modelRequest", "operation", "workerLease", "worker", "processSession", "processObservation")) {
                    facts.put(kind, store.list(kind));
                }
                Files.write(directory.resolve("budget-drain-original-failure.json"), mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(facts));
                System.err.println("budget-drain-original-failure=" + directory.resolve("budget-drain-original-failure.json"));
            } catch (Exception evidenceFailure) {
                failure.addSuppressed(evidenceFailure);
            }
            throw failure;
        } finally {
            gates.releaseSecondResponse.countDown();
            if (engine != null) engine.shutdown();
            store.close();
            server.stop(0);
            httpWorkers.shutdownNow();
        }
    }

    private static Map<String, Object> threadFacts(Thread thread, StackTraceElement[] stack) {
        return obj("id", thread.threadId(), "name", thread.getName(), "state", thread.getState().name(), "virtual", thread.isVirtual(),
            "stack", List.of(stack).stream().map(StackTraceElement::toString).toList());
    }

    private static Map<String, Object> node(String id) {
        return obj("id", id, "kind", "INVESTIGATE", "title", id, "role", "researcher", "goal", "Retain original evidence for " + id,
            "definitionId", "agent-research", "definitionVersion", 1, "dependencies", List.of(), "inputs", List.of("goal", "contract", "context", "baseline"),
            "outputs", List.of(id + ":result"), "scope", List.of("src/**"), "permissions", List.of("read", "search"), "maxCalls", 4,
            "timeoutSeconds", 60, "acceptance", List.of("Retain successful request and output evidence"), "termination", "Completion, cancellation or deadline");
    }

    private static void awaitGate(CountDownLatch gate) {
        try { assertTrue(gate.await(30, TimeUnit.SECONDS), "Original response gate did not open"); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException("Original response gate was interrupted", failure); }
    }

    private static final class DrainGates {
        private final CountDownLatch firstRuntimeEntered = new CountDownLatch(1);
        private final CountDownLatch firstOutputCheckEntered = new CountDownLatch(1);
        private final CountDownLatch secondResponseStored = new CountDownLatch(1);
        private final CountDownLatch thirdQueueChecked = new CountDownLatch(1);
        private final CountDownLatch drainLoopObserved = new CountDownLatch(1);
        private final CountDownLatch releaseSecondResponse = new CountDownLatch(1);
        private volatile Thread coordinator;
        private final AtomicInteger drainLoops = new AtomicInteger();
        private final long startedNanos = System.nanoTime();
        private volatile String waitStage = "FIXTURE_SETUP";
        private final List<Map<String, Object>> waits = new CopyOnWriteArrayList<>();
        private final List<Map<String, Object>> timeline = new CopyOnWriteArrayList<>();
        private final List<Thread> observedThreads = new CopyOnWriteArrayList<>();

        private void beginWait(String stage, int timeoutSeconds) {
            waitStage = stage;
            Instant started = Instant.now();
            waits.add(obj("stage", stage, "startedAt", started.toString(), "deadlineAt", started.plusSeconds(timeoutSeconds).toString(),
                "timeoutSeconds", timeoutSeconds, "elapsedMs", elapsedMillis()));
            record("WAIT_STARTED:" + stage);
        }

        private long elapsedMillis() {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        }

        private void record(String action) {
            Thread thread = Thread.currentThread();
            if (!observedThreads.contains(thread)) observedThreads.add(thread);
            if (timeline.size() < 64) timeline.add(obj("at", Instant.now().toString(), "elapsedMs", elapsedMillis(),
                "action", action, "thread", thread.getName(), "threadId", thread.threadId()));
        }
    }

    /**
     * 只观测第三次队列的预算预检和原协调线程的直接循环边界，不改变账本数据或返回值。
     */
    private static final class DrainStore extends ExecutionStore {
        private final DrainGates gates;
        private DrainStore(ObjectMapper mapper, String dataDirectory, DrainGates gates) throws Exception { super(mapper, dataDirectory); this.gates = gates; }

        @Override
        public synchronized List<Map<String, Object>> list(String kind) {
            List<Map<String, Object>> records = super.list(kind);
            if (gates != null && "agentRun".equals(kind) && gates.thirdQueueChecked.getCount() > 0 && gates.secondResponseStored.getCount() == 0
                    && records.stream().anyMatch(run -> "first".equals(str(run, "workflowNodeId")) && "SUCCEEDED".equals(str(run, "state")))
                    && StackWalker.getInstance().walk(frames -> frames.anyMatch(frame -> WorkflowLedger.class.getName().equals(frame.getClassName()) && "queue".equals(frame.getMethodName())))) {
                gates.coordinator = Thread.currentThread();
                gates.record("THIRD_QUEUE_CHECKED");
                gates.thirdQueueChecked.countDown();
            }
            return records;
        }

        @Override
        public boolean healthy() {
            if (gates != null && Thread.currentThread() == gates.coordinator && gates.thirdQueueChecked.getCount() == 0
                    && StackWalker.getInstance().walk(frames -> frames.skip(1).findFirst()
                        .filter(frame -> WorkflowCoordinator.class.getName().equals(frame.getClassName()) && "execute".equals(frame.getMethodName())).isPresent())
                    && gates.drainLoops.incrementAndGet() == 2) {
                gates.drainLoopObserved.countDown();
                gates.record("BUDGET_DRAIN_OBSERVED");
                gates.releaseSecondResponse.countDown();
            }
            return super.healthy();
        }
    }

    /**
     * 第二个成功 MODEL_END 暂停返回，第一节点只有在该回执已入账后才完成输出核查。
     */
    private static final class DrainRuntime extends ProcessWorkspaceRuntime {
        private final DrainGates gates;
        private DrainRuntime(ObjectMapper mapper, String dataDirectory, DrainGates gates) { super(mapper, dataDirectory); this.gates = gates; }

        @Override
        public Map<String, Object> runWithMcp(Map<String, Object> route, String apiKey, String workspace, String prompt, boolean readOnly,
                List<String> scope, BooleanSupplier cancelled, Consumer<String> log, BooleanSupplier acquireCall, List<Map<String, Object>> bindings, FixedToolInvoker invoker) {
            if (!(acquireCall instanceof ModelCallObserver original) || !prompt.contains("\n节点：")) {
                return super.runWithMcp(route, apiKey, workspace, prompt, readOnly, scope, cancelled, log, acquireCall, bindings, invoker);
            }
            if (prompt.contains("\n节点：first\n")) {
                gates.record("FIRST_RUNTIME_ENTERED");
                gates.firstRuntimeEntered.countDown();
            }
            if (prompt.contains("\n节点：second\n")) {
                gates.record("SECOND_RUNTIME_ENTERED");
                try { awaitGate(gates.firstOutputCheckEntered); }
                catch (RuntimeException | AssertionError failure) { gates.record("SECOND_START_GATE_FAILED:" + failure); throw failure; }
                gates.record("SECOND_RUNTIME_RELEASED_AFTER_FIRST_OUTPUT_CHECK");
            }
            ModelCallObserver delayed = new ModelCallObserver() {
                @Override public AutoCloseable acquireApiRequest() { return original.acquireApiRequest(); }
                @Override public String activeModelRequestId() { return original.activeModelRequestId(); }
                @Override public String activeModelRequestLeaseId() { return original.activeModelRequestLeaseId(); }
                @Override public boolean begin(Map<String, Object> metadata) { return original.begin(metadata); }
                @Override public void end(Map<String, Object> observation) {
                    gates.record("MODEL_END_ENTER:" + (prompt.contains("\n节点：first\n") ? "first" : "second") + ":" + str(observation, "state"));
                    original.end(observation);
                    gates.record("MODEL_END_STORED:" + (prompt.contains("\n节点：first\n") ? "first" : "second"));
                    if (prompt.contains("\n节点：second\n") && "SUCCEEDED".equals(str(observation, "state"))) {
                        gates.secondResponseStored.countDown();
                        gates.record("SECOND_RESPONSE_STORED");
                        try { awaitGate(gates.releaseSecondResponse); }
                        catch (RuntimeException | AssertionError failure) { gates.record("SECOND_RESPONSE_GATE_FAILED:" + failure); throw failure; }
                    }
                    gates.record("MODEL_END_RETURN:" + (prompt.contains("\n节点：first\n") ? "first" : "second"));
                }
                @Override public String lastRequestId() { return original.lastRequestId(); }
                @Override public AgentToolSession tools() { return original.tools(); }
                @Override public boolean hasCompletionCheck() { return original.hasCompletionCheck(); }
                @Override public Map<String, Object> completionCheck(String output) {
                    gates.record("OUTPUT_CHECK_ENTER:" + (prompt.contains("\n节点：first\n") ? "first" : "second"));
                    if (prompt.contains("\n节点：first\n")) {
                        gates.record("FIRST_OUTPUT_CHECK_ENTERED");
                        gates.firstOutputCheckEntered.countDown();
                        awaitGate(gates.secondResponseStored);
                    }
                    Map<String, Object> decision = original.completionCheck(output);
                    gates.record("OUTPUT_CHECK_RETURN:" + (prompt.contains("\n节点：first\n") ? "first" : "second"));
                    return decision;
                }
                @Override public boolean hasRetrievalSelection() { return original.hasRetrievalSelection(); }
                @Override public Map<String, Object> beginSelectedApiRequest(Map<String, Object> metadata) { return original.beginSelectedApiRequest(metadata); }
                @Override public String redactContextSummary(String summary) { return original.redactContextSummary(summary); }
                @Override public void contextCompactionFinished(String requestId, String state, Map<String, Object> details) { original.contextCompactionFinished(requestId, state, details); }
                @Override public Map<String, Object> stageInput(Map<String, Object> lease) { return original.stageInput(lease); }
                @Override public Map<String, Object> checkpointContext() { return original.checkpointContext(); }
                @Override public void checkpoint(Map<String, Object> descriptor) { original.checkpoint(descriptor); }
            };
            try {
                Map<String, Object> result = super.runWithMcp(route, apiKey, workspace, prompt, readOnly, scope, cancelled, log, delayed, bindings, invoker);
                gates.record("RUN_RETURN:" + (prompt.contains("\n节点：first\n") ? "first" : "second"));
                return result;
            } catch (RuntimeException | AssertionError failure) {
                gates.record("RUN_FAILED:" + (prompt.contains("\n节点：first\n") ? "first" : "second") + ":" + failure);
                throw failure;
            }
        }
    }

    private static void git(Path directory, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }
}
