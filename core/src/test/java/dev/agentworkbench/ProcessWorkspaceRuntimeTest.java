package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.ResourceManager.ResourceOwner;
import dev.agentworkbench.runtime.AgentToolSession;
import dev.agentworkbench.runtime.ModelCallObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.File;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.DriverManager;
import java.lang.reflect.InvocationTargetException;
import java.util.LinkedHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 原 SQLite 预算、实际 HTTP、独立文件工具和丢失回执共用真实领取，故障不会重放。
 */
class ProcessWorkspaceRuntimeTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    private final class Fixture implements AutoCloseable {
        final Path data = directory.resolve("core-data"), source = Files.createDirectories(directory.resolve("源项目 中文"));
        final ExecutionStore store = new ExecutionStore(mapper, data.toString());
        final ProcessWorkspaceRuntime runtime = new ProcessWorkspaceRuntime(mapper, data.toString());
        final WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        final ResourceManager resources = new ResourceManager();
        final AtomicInteger httpCalls = new AtomicInteger();
        final List<String> errors = new CopyOnWriteArrayList<>();
        final AtomicBoolean cancelled = new AtomicBoolean();
        final AtomicBoolean expectDisconnect = new AtomicBoolean();
        final CountDownLatch entered = new CountDownLatch(1), released = new CountDownLatch(1);
        final java.util.concurrent.ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final String key;
        final LocalExecutionWorker worker;
        final Map<String, Object> route;
        final String workspace;
        final Map<String, Object> selection;
        final byte[] sourceIndex, sourceConfig;
        volatile BiFunction<Integer, Map<String, Object>, Map<String, Object>> response = (round, request) -> obj("role", "assistant", "content", "actual HTTP response");
        volatile Consumer<Map<String, Object>> afterObservation = ignored -> {};
        volatile Consumer<Map<String, Object>> beforeCompactionFinished = ignored -> {};
        volatile Consumer<Map<String, Object>> beforeStageInput = ignored -> {};
        volatile Map<String, Object> suppliedStageInput = Map.of();
        volatile Runnable beforeWorkerCheck = () -> {};
        volatile Runnable beforeModelAcquire = () -> {};
        volatile Runnable afterModelAcquire = () -> {};
        volatile Runnable beforeToolAcquire = () -> {};

        Fixture() throws Exception { this(null); }

        Fixture(String strategy) throws Exception { this(strategy, "worker-test-private-api-key"); }

        Fixture(String strategy, String credential) throws Exception {
            key = credential;
            LocalExecutionWorker opened = null;
            try {
            Files.writeString(source.resolve("app.txt"), "base\n"); git(source, "init", "--initial-branch=main"); git(source, "config", "user.name", "Worker Test");
            git(source, "config", "user.email", "worker@example.invalid"); git(source, "config", "core.autocrlf", "false"); git(source, "add", "."); git(source, "commit", "-m", "fixture");
            sourceIndex = Files.readAllBytes(source.resolve(".git/index")); sourceConfig = Files.readAllBytes(source.resolve(".git/config"));
            catalog.defaults(); worker = runtime.startWorker(store, catalog.nodes()); opened = worker;
            server.setExecutor(threads); server.createContext("/", exchange -> {
                try {
                    byte[] input = exchange.getRequestBody().readAllBytes(); Map<String, Object> request = mapper.readValue(input, new com.fasterxml.jackson.core.type.TypeReference<>() {});
                    String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(input));
                    Map<String, Object> original = store.list("modelRequest").stream().filter(value -> digest.equals(str(value, "inputDigest")) && "DISPATCHING".equals(str(value, "state"))).findFirst().orElseThrow();
                    assertEquals("Bearer " + key, exchange.getRequestHeaders().getFirst("Authorization")); assertEquals(worker.identity().get("id"), original.get("workerId"));
                    assertFalse(str(original, "workerLeaseId").isBlank()); assertTrue(num(store.get("agentRun", str(original, "agentRunId")), "calls", 0) > 0);
                    int round = httpCalls.incrementAndGet(); entered.countDown(); Map<String, Object> message = response.apply(round, request);
                    byte[] bytes = mapper.writeValueAsBytes(obj("id", "original-response-" + round, "model", "fixture", "choices", List.of(obj("message", message, "finish_reason", message.containsKey("tool_calls") ? "tool_calls" : "stop")), "usage", obj("prompt_tokens", 10, "completion_tokens", 5)));
                    exchange.getResponseHeaders().set("x-request-id", "original-provider-" + round); exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes);
                } catch (Throwable error) { if (!expectDisconnect.get()) errors.add(error.toString()); }
                finally { exchange.close(); }
            }); server.start();
            route = catalog.saveRoute(obj("name", "actual private route", "engine", "API", "model", "fixture", "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "apiKey", key, "enabled", true));
            Map<String, Object> project = catalog.importProject(obj("name", "worker fixture", "path", source.toString()));
            store.createTask(obj("id", "root", "projectId", project.get("id"), "state", "RUNNING", "title", "worker fixture", "goal", "original execution", "workspace", "", "evidence", new ArrayList<>(),
                "execution", catalog.nodes().snapshot(str(project, "id"), obj(), 1), "routeId", route.get("id"), "routeSnapshot", route,
                "contract", obj("scope", List.of("**"), "commands", List.of(), "acceptance", List.of("actual execution")),
                "budget", obj("maxCalls", 5, "reserveCalls", 1, "usedCalls", 0, "usedDevelopmentCalls", 0, "usedReservedCalls", 0)));
            String confirmedSource = catalog.nodes().sourcePath(store.get("task", "root"));
            selection = strategy == null ? Map.of() : runtime.selectWorkspace(confirmedSource, obj("strategy", strategy), false, 1);
            if (!selection.isEmpty()) store.editTask("root", task -> task.put("workspaceSelection", selection), null, "");
            store.editTask("root", task -> {
                task.put("state", "DRAFT"); map(task, "contract").put("confirmed", true);
            }, null, "");
            TaskDispatchQueue queue = new TaskDispatchQueue(store, new WorkspaceWriteLedger(store), worker::identity);
            String actionId = str(queue.enqueue("root", "USER_APPROVAL", ignored -> { }), "id");
            assertFalse(queue.claim(actionId, 1, ignored -> { }).isEmpty());
            store.editTask("root", task -> task.put("state", "RUNNING"), null, "");
            store.installModelRequestLeases(resources).recover();
            String preparation = str(store.beginOperation("root", "prepare", "WORKSPACE", confirmedSource), "id"); worker.dispatch(preparation, confirmedSource, obj());
            Map<String, Object> prepared = selection.isEmpty() ? runtime.prepare(confirmedSource, "root", false) : runtime.prepareSelected(confirmedSource, "root", false, selection); worker.finish(preparation, "ACKNOWLEDGED", prepared);
            store.editTask("root", task -> task.putAll(prepared), null, ""); workspace = str(prepared, "workspace");
            } catch (Exception | Error failure) {
                if (opened != null) opened.close(); server.stop(0); threads.shutdownNow(); store.close(); throw failure;
            }
        }

        Map<String, Object> run() throws Exception {
            String runId = beginRun();
            String operation = str(operation(runId), "id");
            try {
                Map<String, Object> result = invokeRun(runId, cancelled::get);
                worker.evidence("root", operation, obj("id", id(), "stage", "implement", "kind", "AGENT", "status", "SUCCEEDED".equals(str(result, "status")) ? "PASSED" : str(result, "status"), "output", catalog.redact(str(result, "output"))));
                store.finishAgentRun(runId, "SUCCEEDED".equals(str(result, "status")) ? "SUCCEEDED" : "UNKNOWN", "actual returned result"); return result;
            } finally { worker.settleRun(runId); }
        }

        String beginRun() throws Exception {
            String runId = str(store.queueAgentRun("root", obj("id", "implement", "kind", "IMPLEMENT", "role", "developer"), workspace, runtime.fingerprint(workspace), false), "id");
            String operation = str(store.beginOperation("root", "implement", "MODEL", workspace, runId), "id"); worker.dispatch(operation, workspace, obj());
            return runId;
        }

        Map<String, Object> operation(String runId) {
            return store.list("operation").stream().filter(operation -> runId.equals(str(operation, "agentRunId"))).findFirst().orElseThrow();
        }

        Map<String, Object> invokeRun(String runId, BooleanSupplier callCancelled) {
            AgentToolSession tools = new AgentToolSession() {
                @Override public void checkCurrent() { beforeWorkerCheck.run(); }
                @Override public List<Map<String, Object>> definitions() { return List.of(); }
                @Override public Map<String, Object> permissions() { return obj("capabilities", List.of("read", "write", "search"), "readScopeLayers", List.of(List.of("**")), "writeScopeLayers", List.of(List.of("**"))); }
                @Override public AutoCloseable acquireModel() {
                    beforeModelAcquire.run();
                    ResourceManager.Lease lease = resources.acquire(Map.of("model", 1, "process", 1), cancelled::get); store.agentRunWaiting(runId, "RUNNING"); return lease;
                }
                @Override public AutoCloseable acquireTool() { beforeToolAcquire.run(); return resources.acquire(Map.of("tool", 1, "process", 1), cancelled::get); }
                @Override public Map<String, Object> invoke(String alias, Map<String, Object> arguments) { throw new IllegalArgumentException("fixture has no team tools"); }
            };
            var trace = new RequestObservation(store, catalog, "root", runId, false, cancelled::get, new AtomicBoolean(), () -> {}, tools, 0);
            ModelCallObserver observer = new ModelCallObserver() {
                @Override public AutoCloseable acquireApiRequest() {
                    beforeModelAcquire.run(); AutoCloseable scope = trace.acquireApiRequest();
                    try { afterModelAcquire.run(); return scope; }
                    catch (RuntimeException exception) {
                        try { scope.close(); } catch (Exception suppressed) { exception.addSuppressed(suppressed); }
                        throw exception;
                    }
                }
                @Override public String activeModelRequestId() { return trace.activeModelRequestId(); }
                @Override public String activeModelRequestLeaseId() { return trace.activeModelRequestLeaseId(); }
                @Override public boolean begin(Map<String, Object> metadata) { return trace.begin(metadata); }
                @Override public void end(Map<String, Object> observation) { trace.end(observation); afterObservation.accept(observation); }
                @Override public AgentToolSession tools() { return tools; }
                @Override public String lastRequestId() { return trace.lastRequestId(); }
                @Override public String redactContextSummary(String summary) { return trace.redactContextSummary(summary); }
                @Override public void contextCompactionFinished(String requestId, String state, Map<String, Object> details) {
                    beforeCompactionFinished.accept(obj("requestId", requestId, "state", state, "details", details));
                    trace.contextCompactionFinished(requestId, state, details);
                }
                @Override public Map<String, Object> stageInput(Map<String, Object> lease) { beforeStageInput.accept(lease); return suppliedStageInput; }
            };
            return runtime.run(route, key, workspace, "private prompt " + key, false, List.of("**"), callCancelled, ignored -> {}, observer);
        }
        @Override public void close() throws Exception { released.countDown(); worker.close(); server.stop(0); threads.shutdownNow(); store.close(); }
    }

    @Test
    void baselineWaitsForTheOriginalWorkerLogReceipt() throws Exception {
        try (var fixture = new Fixture()) {
            Files.writeString(Path.of(fixture.workspace, "verify.mjs"), "console.log('original verified');\n");
            String command = "node verify.mjs";
            String version = fixture.runtime.fingerprint(fixture.workspace);
            String operation = str(fixture.store.beginOperation("root", "baseline", "VERIFICATION", command), "id");
            fixture.worker.dispatch(operation, fixture.workspace, obj("version", version));
            List<String> logs = new CopyOnWriteArrayList<>();
            Map<String, Object> result = fixture.runtime.verify(fixture.workspace, command, () -> false, chunk -> {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException();
                }
                fixture.store.event("root", "LOG", "baseline · " + fixture.catalog.redact(chunk));
                logs.add(chunk);
            });
            assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertEquals(true, result.get("outputComplete"));
            assertEquals(0, result.get("exitCode"));
            assertEquals("original verified", str(result, "stdout").strip());
            assertEquals(str(result, "stdout"), String.join("", logs));
            assertEquals(version, fixture.runtime.fingerprint(fixture.workspace));
            fixture.worker.evidence("root", operation, obj("id", id(), "stage", "baseline", "kind", "BASELINE",
                "version", version, "command", command, "status", "PASSED", "output", result.get("output")));
            assertEquals(0, fixture.httpCalls.get());
        }
    }

    @Test
    void actualResourceCycleRejectionKeepsTheOriginalLeaseAcrossTheWorkerPipe() throws Exception {
        try (var fixture = new Fixture()) {
            String runId = fixture.beginRun();
            String operationId = str(fixture.operation(runId), "id");
            ResourceOwner owner = ResourceOwner.agent("root", str(fixture.store.get("agentRun", runId), "taskExecutionId"), runId, operationId);
            try (var held = fixture.resources.acquire(owner, Map.of("write:cycle-fixture", 1), () -> false)) {
                fixture.beforeModelAcquire = () -> fixture.resources.acquire(owner, Map.of("write:cycle-fixture", 1), () -> false);
                Map<String, Object> result = fixture.invokeRun(runId, () -> false);
                assertEquals("WAITING_INPUT", result.get("status"), result.toString());
                assertEquals(0, fixture.httpCalls.get());
                assertTrue(fixture.store.list("modelRequest").isEmpty());
                assertEquals(0, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
                var diagnostics = fixture.resources.diagnostics();
                assertTrue(diagnostics.waiters().isEmpty());
                assertEquals(List.of(held.leaseId()), diagnostics.holders().stream().map(lease -> lease.leaseId()).toList());
                assertEquals(1, diagnostics.rejectedCycles().size());
                var cycle = diagnostics.rejectedCycles().getFirst();
                assertEquals(owner, cycle.owner());
                assertEquals("RESOURCE", cycle.rejectedKind());
                assertEquals(List.of(held.leaseId()), cycle.edges().getFirst().leaseIds());
                fixture.worker.evidence("root", operationId, obj("id", id(), "stage", "implement", "kind", "AGENT", "status", "WAITING_INPUT", "output", str(result, "output")));
                fixture.store.finishAgentRun(runId, "WAITING_INPUT", "resource cycle rejected before dispatch");
                fixture.worker.settleRun(runId);
                assertEquals("RELEASED", fixture.store.get("workerLease", str(fixture.operation(runId), "workerLeaseId")).get("state"));
                assertTrue(fixture.runtime.available());
                assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
            }
            assertTrue(fixture.resources.diagnostics().holders().isEmpty());
        }
    }

    @Test
    void apiWorkflowStageInputDoesNotRequireNativeBridgeConsumption() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.suppliedStageInput = obj("source", obj("state", "READY", "count", 1));

            Map<String, Object> result = fixture.run();

            assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertFalse(result.containsKey("stageInputRequired"));
            assertEquals(1, fixture.httpCalls.get());
            assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CODEX", "CLAUDE"})
    void nativeStageBridgeKeepsTheConfirmedCancellationAcrossActualWorkerCleanup(String engine) throws Exception {
        try (var fixture = new Fixture()) {
            Path ready = directory.resolve("native-cancel-" + engine + ".ready");
            Path executable = nativeCancellationFixture(engine, ready);
            Map<String, Object> route = fixture.catalog.saveRoute(obj("name", "native cancellation", "engine", engine,
                "executable", executable.toString(), "enabled", true));
            fixture.store.editTask("root", task -> task.putAll(obj("routeId", route.get("id"), "routeSnapshot", route)), null, "");
            Map<String, Object> stageInput = obj("source", obj("state", "READY", "goal", "stage-only-marker"));
            String stageInputDigest = WorkflowDsl.digest(stageInput, mapper);
            List<Map<String, Object>> observations = new CopyOnWriteArrayList<>();
            List<String> logs = new CopyOnWriteArrayList<>();
            var result = fixture.threads.submit(() -> {
                String runId = fixture.beginRun(), operationId = str(fixture.operation(runId), "id");
                Map<String, Object> run = fixture.store.get("agentRun", runId);
                ResourceOwner owner = ResourceOwner.agent("root", str(run, "taskExecutionId"), runId, operationId);
                var trace = new RequestObservation(fixture.store, fixture.catalog, "root", runId, false,
                    () -> false, new AtomicBoolean(), () -> {}, null, 0);
                ModelCallObserver observer = new ModelCallObserver() {
                    @Override public boolean begin(Map<String, Object> metadata) { return trace.begin(metadata); }
                    @Override public String activeModelRequestId() { return trace.activeModelRequestId(); }
                    @Override public String activeModelRequestLeaseId() { return trace.activeModelRequestLeaseId(); }
                    @Override public void end(Map<String, Object> observation) { trace.end(observation); observations.add(observation); }
                    @Override public String lastRequestId() { return trace.lastRequestId(); }
                    @Override public Map<String, Object> stageInput(Map<String, Object> lease) { return stageInput; }
                };
                try (var held = fixture.resources.acquire(owner, Map.of("model", 1, "process", 1, "route:" + route.get("id"), 1), () -> false)) {
                    Map<String, Object> outcome = fixture.runtime.run(route, "", fixture.workspace, "[fixture wait for cancellation]",
                        false, List.of("**"), () -> false, logs::add, observer);
                    fixture.worker.finish(operationId, str(outcome, "status"), outcome);
                    fixture.store.finishAgentRun(runId, str(outcome, "status"), "native cancellation returned with original process facts");
                    return outcome;
                } finally { fixture.worker.settleRun(runId); }
            });
            await(() -> Files.isRegularFile(ready), 15);
            List<String> processIdentity = Files.readAllLines(ready);
            long nativePid = Long.parseLong(processIdentity.getFirst());
            String nativeStartedAt = processIdentity.get(1);
            assertFalse(ManagedProcessLedger.observedProcessStopped(nativePid, nativeStartedAt));
            ProcessHandle workerProcess = ProcessHandle.of(((Number) fixture.worker.identity().get("pid")).longValue()).orElseThrow();
            assertTrue(ManagedProcessLedger.originalDescendants(workerProcess, str(fixture.worker.identity(), "processStartedAt"))
                .stream().anyMatch(process -> process.pid() == nativePid));
            Map<String, Object> originalRequest = fixture.store.list("modelRequest").getFirst();
            String requestId = str(originalRequest, "id"), runId = str(originalRequest, "agentRunId");
            String operationId = str(fixture.operation(runId), "id"), workerLeaseId = str(originalRequest, "workerLeaseId");
            assertEquals("DISPATCHING", originalRequest.get("state"));
            assertEquals("ACTIVE", fixture.store.get("workerLease", workerLeaseId).get("state"));
            assertEquals(1, fixture.resources.activeModels());
            long requestsBeforeCancel = workerRequestSequence(fixture.runtime);

            fixture.runtime.stop("root");
            Map<String, Object> outcome = result.get(15, TimeUnit.SECONDS);

            assertEquals("CANCELLED", outcome.get("status"), outcome.toString());
            assertTrue(ManagedProcessLedger.observedProcessStopped(nativePid, nativeStartedAt));
            assertEquals(Boolean.TRUE, outcome.get("outputComplete"));
            assertEquals(1, observations.size());
            Map<String, Object> observation = observations.getFirst(), receipt = map(observation, "nativeReceipt");
            assertEquals("CANCELLED", observation.get("state"));
            assertEquals("CLI_CANCELLED", observation.get("errorType"));
            assertEquals("CANCELLED", receipt.get("processState"));
            assertEquals("CANCELLED", receipt.get("executionState"));
            assertTrue(logs.stream().anyMatch(message -> message.startsWith("原生 CLI 结构化回执：CANCELLED")), logs.toString());
            assertEquals(Boolean.TRUE, receipt.get("stageInputRequired"));
            assertEquals(Boolean.FALSE, receipt.get("stageInputConsumed"));
            assertEquals(stageInputDigest, receipt.get("stageInputDigest"), "the post-CANCEL stage-input status crossed the original Worker pipe");
            Map<String, Object> request = fixture.store.get("modelRequest", requestId);
            assertEquals("CANCELLED", request.get("state"));
            assertEquals(receipt, map(request, "nativeReceipt"));
            assertEquals(engine, request.get("engine"));
            assertEquals("CLI_SESSION", request.get("unit"));
            assertEquals(workerLeaseId, request.get("workerLeaseId"));
            assertEquals(fixture.worker.identity().get("id"), request.get("workerId"));
            assertEquals("CANCELLED", fixture.store.get("operation", operationId).get("state"));
            Map<String, Object> workerLease = fixture.store.get("workerLease", workerLeaseId);
            assertEquals("RELEASED", workerLease.get("state"));
            assertEquals("CONFIRMED", workerLease.get("stopState"));
            assertEquals(requestsBeforeCancel + 2, workerRequestSequence(fixture.runtime), "the actual CANCEL and original claim RELEASE were sent once");
            assertEquals(1, fixture.store.list("modelRequest").size());
            assertEquals(1, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
            assertTrue(fixture.store.list("modelRequestLease").isEmpty());
            assertTrue(fixture.resources.diagnostics().holders().isEmpty());
            assertEquals(0, fixture.httpCalls.get());
            assertTrue(fixture.runtime.available());
            assertFalse(fixture.cancelled.get());
            assertEquals("base\n", Files.readString(Path.of(fixture.workspace).resolve("app.txt")));
            assertEquals("base\n", Files.readString(fixture.source.resolve("app.txt")));
            assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitStageBridgeOverloadCannotExecuteWithoutTheOriginalWorkerClaim(boolean suppliedBridge) {
        ProcessWorkspaceRuntime runtime = new ProcessWorkspaceRuntime(mapper, directory.resolve("unclaimed-data").toString());
        AtomicInteger modelCalls = new AtomicInteger();
        Map<String, Object> bridge = suppliedBridge
            ? obj("endpoint", "http://127.0.0.1:18765/api/mcp/stage-input/unclaimed", "token", "stage_" + "a".repeat(43)) : Map.of();

        ApiException failure = assertThrows(ApiException.class, () -> runtime.runWithMcp(
            obj("engine", "CODEX", "executable", "must-not-launch"), "", directory.toString(), "must not be dispatched",
            false, List.of("**"), () -> false, ignored -> {}, () -> { modelCalls.incrementAndGet(); return true; },
            List.of(), alias -> obj("state", "REJECTED"), bridge));

        assertEquals(403, failure.status());
        assertEquals(0, modelCalls.get());
        assertFalse(runtime.available());
    }

    @ParameterizedTest
    @ValueSource(strings = {"MODEL_409", "TOOL_409", "MODEL_503", "TOOL_503", "MODEL_CANCEL", "TOOL_CANCEL"})
    void resourceAdmissionReplyCrossesTheActualWorkerPipeWithoutDispatchingTheRejectedAction(String failure) throws Exception {
        try (var fixture = new Fixture()) {
            boolean tool = failure.startsWith("TOOL");
            boolean stopped = failure.endsWith("CANCEL");
            int status = failure.endsWith("409") ? 409 : 503;
            Runnable reject = () -> {
                if (stopped) throw new CancellationException("resource wait cancelled");
                throw new ApiException(status, "resource fixture private control");
            };
            if (tool) {
                fixture.beforeToolAcquire = reject;
                fixture.response = (round, request) -> obj("role", "assistant", "tool_calls", List.of(obj("id", "blocked-tool", "type", "function",
                    "function", obj("name", "write_file", "arguments", "{\"path\":\"blocked.txt\",\"content\":\"must not write\"}"))));
            } else {
                fixture.beforeModelAcquire = stopped ? () -> fixture.cancelled.set(true) : reject;
            }
            String runId = fixture.beginRun();
            String operationId = str(fixture.operation(runId), "id");
            Map<String, Object> result = fixture.invokeRun(runId, () -> false);
            assertEquals(stopped ? "CANCELLED" : status == 409 ? "WAITING_INPUT" : "UNKNOWN", result.get("status"), result.toString());
            assertFalse(str(result, "output").contains("resource fixture private control"));
            assertEquals(tool ? 1 : 0, fixture.httpCalls.get());
            assertEquals(tool ? 1 : 0, fixture.store.list("modelRequest").size());
            assertEquals(tool ? 1 : 0, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
            assertFalse(Files.exists(Path.of(fixture.workspace).resolve("blocked.txt")));
            assertTrue(fixture.resources.diagnostics().holders().isEmpty());
            if (tool) {
                Path journal = Path.of(fixture.workspace).getParent().resolve("operations");
                List<Path> entries;
                try (Stream<Path> files = Files.list(journal)) { entries = files.filter(file -> file.getFileName().toString().endsWith(".json")).toList(); }
                assertEquals(1, entries.size());
                Map<String, Object> entry = mapper.readValue(Files.readAllBytes(entries.getFirst()), new TypeReference<>() {});
                assertEquals(stopped ? "CANCELLED" : status == 409 ? "REJECTED" : "UNKNOWN", entry.get("state"));
                assertFalse(Boolean.TRUE.equals(entry.get("toolReturned")));
                assertEquals("SUCCEEDED", fixture.store.list("modelRequest").getFirst().get("state"));
            }
            fixture.worker.evidence("root", operationId, obj("id", id(), "stage", "implement", "kind", "AGENT", "status", result.get("status"), "output", str(result, "output")));
            fixture.store.finishAgentRun(runId, str(result, "status"), "resource admission result");
            fixture.worker.settleRun(runId);
            Map<String, Object> lease = fixture.store.get("workerLease", str(fixture.operation(runId), "workerLeaseId"));
            boolean unknown = !stopped && status >= 500;
            assertEquals(unknown ? "UNKNOWN" : "RELEASED", lease.get("state"));
            assertEquals(unknown ? "UNKNOWN" : "CONFIRMED", lease.get("stopState"));
            assertEquals(unknown ? "UNKNOWN" : "ACKNOWLEDGED", lease.get("receiptState"));
            assertEquals(unknown ? "UNKNOWN" : "ACKNOWLEDGED", fixture.operation(runId).get("state"));
            assertTrue(fixture.runtime.available());
            assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void localPreDispatchFailureDoesNotReleaseAnUnsentClaimOrFenceItsWorker(boolean stageInputFailure) throws Exception {
        try (var fixture = new Fixture()) {
            String runId = fixture.beginRun(), operationId = str(fixture.operation(runId), "id");
            Map<String, Object> originalWorker = fixture.worker.identity();
            long requestsBefore = workerRequestSequence(fixture.runtime);
            AtomicInteger checks = new AtomicInteger();
            if (stageInputFailure) fixture.beforeStageInput = lease -> { throw new IllegalStateException("fixture stage input failed before dispatch"); };
            BooleanSupplier cancellation = () -> checks.incrementAndGet() == 2 && !stageInputFailure;
            if (stageInputFailure) assertThrows(IllegalStateException.class, () -> fixture.invokeRun(runId, cancellation));
            else assertThrows(CancellationException.class, () -> fixture.invokeRun(runId, cancellation));
            assertEquals(2, checks.get()); assertEquals(requestsBefore, workerRequestSequence(fixture.runtime));
            fixture.worker.finish(operationId, "CANCELLED", obj("reason", "local pre-dispatch failure"));
            fixture.store.finishAgentRun(runId, "CANCELLED", "local pre-dispatch failure");
            assertEquals(requestsBefore, workerRequestSequence(fixture.runtime), "No INVOKE was sent, so RELEASE must not be sent either");
            Map<String, Object> operation = fixture.operation(runId), lease = fixture.store.get("workerLease", str(operation, "workerLeaseId"));
            assertEquals("CANCELLED", operation.get("state")); assertEquals("RELEASED", lease.get("state"));
            assertTrue(fixture.store.list("modelRequest").isEmpty()); assertEquals(0, fixture.httpCalls.get());
            assertEquals(0, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
            fixture.beforeStageInput = ignored -> {};
            assertEquals("SUCCEEDED", fixture.run().get("status")); assertTrue(fixture.runtime.available());
            assertEquals(originalWorker, fixture.worker.identity()); assertEquals(1, fixture.store.list("worker").size());
            assertEquals(1, fixture.httpCalls.get()); assertEquals(1, fixture.store.list("modelRequest").size());
            assertEquals(1, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
            assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
        }
    }

    @Test
    void aPreviouslyDispatchedClaimStillReleasesAfterItsNextInvocationCancelsLocally() throws Exception {
        try (var fixture = new Fixture()) {
            String runId = fixture.beginRun(), operationId = str(fixture.operation(runId), "id");
            long requestsBefore = workerRequestSequence(fixture.runtime);
            assertEquals("SUCCEEDED", fixture.invokeRun(runId, () -> false).get("status"));
            assertEquals(requestsBefore + 1, workerRequestSequence(fixture.runtime));
            AtomicInteger checks = new AtomicInteger();
            assertThrows(CancellationException.class, () -> fixture.invokeRun(runId, () -> checks.incrementAndGet() == 2));
            assertEquals(2, checks.get()); assertEquals(requestsBefore + 1, workerRequestSequence(fixture.runtime));
            fixture.worker.finish(operationId, "CANCELLED", obj("reason", "second invocation cancelled before dispatch"));
            fixture.store.finishAgentRun(runId, "CANCELLED", "second invocation cancelled before dispatch");
            assertEquals(requestsBefore + 2, workerRequestSequence(fixture.runtime), "The claim registered by the first INVOKE still needs its RELEASE");
            assertEquals("RELEASED", fixture.store.get("workerLease", str(fixture.operation(runId), "workerLeaseId")).get("state"));
            assertEquals(1, fixture.httpCalls.get()); assertEquals(1, fixture.store.list("modelRequest").size());
            assertEquals("SUCCEEDED", fixture.run().get("status")); assertTrue(fixture.runtime.available());
            assertEquals(2, fixture.httpCalls.get()); assertEquals(2, fixture.store.list("modelRequest").size());
            assertEquals(2, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
            assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void remotelyRejectedInvocationStillReleasesItsClaimWithoutCommittingAModelRequest(boolean cancelled) throws Exception {
        try (var fixture = new Fixture()) {
            String runId = fixture.beginRun(), operationId = str(fixture.operation(runId), "id");
            long requestsBefore = workerRequestSequence(fixture.runtime);
            fixture.beforeWorkerCheck = () -> {
                if (cancelled) throw new CancellationException("fixture cancelled after Worker registered the claim");
                throw new IllegalArgumentException("fixture validation failed after Worker registered the claim");
            };
            if (cancelled) assertThrows(CancellationException.class, () -> fixture.invokeRun(runId, () -> false));
            else assertThrows(IllegalArgumentException.class, () -> fixture.invokeRun(runId, () -> false));
            assertEquals(requestsBefore + 1, workerRequestSequence(fixture.runtime));
            fixture.worker.finish(operationId, "CANCELLED", obj("reason", "remote pre-model rejection"));
            fixture.store.finishAgentRun(runId, "CANCELLED", "remote pre-model rejection");
            assertEquals(requestsBefore + 2, workerRequestSequence(fixture.runtime), "A remote rejection registered the claim even when no model request began");
            assertTrue(fixture.store.list("modelRequest").isEmpty()); assertEquals(0, fixture.httpCalls.get());
            assertEquals(0, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
            assertEquals("RELEASED", fixture.store.get("workerLease", str(fixture.operation(runId), "workerLeaseId")).get("state"));
            fixture.beforeWorkerCheck = () -> {};
            assertEquals("SUCCEEDED", fixture.run().get("status")); assertTrue(fixture.runtime.available());
            assertEquals(1, fixture.httpCalls.get()); assertEquals(1, fixture.store.list("modelRequest").size());
            assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CLONE", "WORKTREE"})
    void actualWorkerPreparesTheFrozenSelectionAndOnlyWritesItsOwnedWorkspace(String strategy) throws Exception {
        try (var fixture = new Fixture(strategy)) {
            Map<String, Object> task = fixture.store.get("task", "root"), ownership = map(task, "workspaceOwnership");
            assertEquals(strategy, ownership.get("strategy")); assertEquals(fixture.selection, map(task, "workspaceSelection"));
            Map<String, Object> prepare = fixture.store.list("operation").getFirst();
            assertEquals(fixture.selection, map(prepare, "workspaceSelection")); assertEquals(fixture.selection, map(fixture.store.get("workerLease", str(prepare, "workerLeaseId")), "workspaceSelection"));
            assertEquals("ACKNOWLEDGED", prepare.get("state")); assertEquals(((Number) fixture.worker.identity().get("pid")).longValue(), ((Number) prepare.get("executorPid")).longValue());
            if ("WORKTREE".equals(strategy)) { assertTrue(Files.isRegularFile(Path.of(fixture.workspace).resolve(".git"))); assertEquals(fixture.source.resolve(".git").toRealPath().toString(), ownership.get("commonDirectory")); }
            else { assertTrue(Files.isDirectory(Path.of(fixture.workspace).resolve(".git"))); assertNotEquals(fixture.source.resolve(".git").toRealPath().toString(), ownership.get("commonDirectory")); }
            fixture.response = (round, request) -> readThenWrite(round, request, "owned-write", "owned task write\n", "owned execution complete");
            assertEquals("SUCCEEDED", fixture.run().get("status")); assertEquals("owned task write\n", Files.readString(Path.of(fixture.workspace).resolve("app.txt")));
            assertEquals("base\n", Files.readString(fixture.source.resolve("app.txt"))); assertArrayEquals(fixture.sourceIndex, Files.readAllBytes(fixture.source.resolve(".git/index"))); assertArrayEquals(fixture.sourceConfig, Files.readAllBytes(fixture.source.resolve(".git/config")));
            Map<String, Object> modelLease = fixture.store.workerLeases("", "root", "").stream().filter(lease -> "MODEL".equals(str(lease, "operationType"))).findFirst().orElseThrow();
            assertEquals(ownership, map(modelLease, "workspaceOwnership")); assertEquals(3, fixture.httpCalls.get()); assertEquals(3, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", 0));
            assertEquals(403, assertThrows(ApiException.class, () -> fixture.runtime.prepareSelected(fixture.source.toString(), "other-task", false, fixture.selection)).status());
            assertFalse(Files.exists(fixture.data.resolve("workspaces/other-task/work"))); assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
        }
    }

    @Test
    void actualWorkerPreservesTransportCauseTypesAndUnknownReceiptWithoutReplay() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.expectDisconnect.set(true);
            fixture.response = (round, request) -> { throw new IllegalStateException("close original exchange without a response"); };
            assertEquals("UNKNOWN", fixture.run().get("status"));
            var request = fixture.store.list("modelRequest").getFirst();
            assertEquals("UNKNOWN", request.get("state"));
            assertEquals("UNKNOWN", request.get("remoteOutcome"));
            assertEquals("ExecutionException", request.get("errorType"));
            assertTrue(str(request, "errorChain").startsWith("java.util.concurrent.ExecutionException -> "), request.toString());
            assertTrue(str(request, "errorChain").contains("java.io.IOException"), request.toString());
            assertFalse(request.toString().contains(fixture.key));
            assertEquals(1, fixture.httpCalls.get());
            assertEquals(1, fixture.store.list("modelRequest").size());
            assertEquals(1, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
            assertEquals(fixture.worker.identity().get("id"), request.get("workerId"));
            assertEquals("UNKNOWN", map(request, "usage").get("cost"));
            assertTrue(fixture.errors.isEmpty());
        }
    }

    @Test
    void actualWorkerCompactsNinetyNineToolTurnsAndUsesTheCoreRedactedCheckpoint() throws Exception {
        String compactionId;
        try (var fixture = new Fixture(null, "worker-\"key\\segment")) {
            fixture.store.editTask("root", task -> map(task, "budget").put("maxCalls", 110), null, "");
            AtomicInteger ordinary = new AtomicInteger(), compactions = new AtomicInteger();
            fixture.response = (round, request) -> {
                if (!request.containsKey("tools")) {
                    compactions.incrementAndGet(); assertEquals(99, ordinary.get());
                    assertEquals(99, objects(request.get("messages")).stream().filter(message -> "tool".equals(str(message, "role"))).count());
                    String sourceId = str(fixture.store.list("modelRequest").stream().filter(value -> "MODEL_RESPONSE".equals(str(value, "requestKind")) && "SUCCEEDED".equals(str(value, "state"))).findFirst().orElseThrow(), "id");
                    String summary = compactionSummary(sourceId, "Keep the original task and redact " + fixture.key, "Observed the file listing using " + fixture.key);
                    return obj("role", "assistant", "content", summary.replace("worker-", "\\u0077orker-"));
                }
                int turn = ordinary.incrementAndGet();
                if (turn <= 99) return listFilesTurn(turn);
                assertEquals(100, turn);
                String checkpoint = objects(request.get("messages")).stream().filter(message -> str(message, "content").startsWith("上下文检查点")).findFirst().orElseThrow().get("content").toString();
                assertRedactedCompactionSummary(checkpoint.substring(checkpoint.indexOf('\n') + 1), fixture.key);
                assertTrue(objects(request.get("messages")).stream().filter(message -> "tool".equals(str(message, "role"))).count() <= 8);
                return obj("role", "assistant", "content", "actual compacted Worker complete");
            };
            Map<String, Object> result = fixture.run(); assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertEquals(100, ordinary.get()); assertEquals(1, compactions.get()); assertEquals(101, fixture.httpCalls.get());
            List<Map<String, Object>> requests = fixture.store.list("modelRequest"); assertEquals(101, requests.size());
            for (Map<String, Object> request : requests) {
                assertDecodedPreviewDoesNotContainCredential(str(request, "inputPreview"), fixture.key);
                assertDecodedPreviewDoesNotContainCredential(str(request, "outputPreview"), fixture.key);
            }
            Map<String, Object> compacted = requests.stream().filter(request -> "CONTEXT_COMPACTION".equals(str(request, "requestKind"))).findFirst().orElseThrow(); compactionId = str(compacted, "id");
            assertEquals("SUCCEEDED", compacted.get("state")); assertEquals("APPLIED", map(compacted, "contextCompaction").get("status"));
            assertEquals(99, ((List<?>) map(compacted, "contextCompaction").get("sourceRequestIds")).size());
            assertRedactedCompactionSummary(str(map(compacted, "contextCompaction"), "summary"), fixture.key);
            assertEquals(101, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1)); assertEquals(101, num(fixture.store.get("agentRun", str(compacted, "agentRunId")), "calls", -1));
            assertEquals(101, num(map(result, "usage"), "modelRequests", -1)); assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
            assertEquals(0, fixture.resources.activeModels());
        }
        try (var reopened = new ExecutionStore(mapper, directory.resolve("core-data").toString())) {
            assertEquals("APPLIED", map(reopened.get("modelRequest", compactionId), "contextCompaction").get("status"));
            for (Map<String, Object> request : reopened.list("modelRequest")) {
                assertDecodedPreviewDoesNotContainCredential(str(request, "inputPreview"), "worker-\"key\\segment");
                assertDecodedPreviewDoesNotContainCredential(str(request, "outputPreview"), "worker-\"key\\segment");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actualWorkerCompactionFailurePersistsWithoutAnotherOrdinaryRequest(boolean applicationFailure) throws Exception {
        try (var fixture = new Fixture()) {
            fixture.store.editTask("root", task -> map(task, "budget").put("maxCalls", 110), null, "");
            AtomicInteger ordinary = new AtomicInteger(), appliedCallbacks = new AtomicInteger(), failedCallbacks = new AtomicInteger();
            fixture.beforeCompactionFinished = callback -> {
                if ("APPLIED".equals(str(callback, "state"))) { appliedCallbacks.incrementAndGet(); if (applicationFailure) throw new IllegalArgumentException("fixture application rejected"); }
                if ("FAILED".equals(str(callback, "state"))) failedCallbacks.incrementAndGet();
            };
            fixture.response = (round, request) -> {
                if (request.containsKey("tools")) { int turn = ordinary.incrementAndGet(); assertTrue(turn <= 99); return listFilesTurn(turn); }
                assertEquals(99, ordinary.get());
                String sourceId = str(fixture.store.list("modelRequest").stream().filter(value -> "MODEL_RESPONSE".equals(str(value, "requestKind")) && "SUCCEEDED".equals(str(value, "state"))).findFirst().orElseThrow(), "id");
                return obj("role", "assistant", "content", applicationFailure ? compactionSummary(sourceId, "Preserve the original work") : "{}");
            };
            Map<String, Object> result = fixture.run(); assertEquals("FAILED", result.get("status"), result.toString());
            assertEquals(99, ordinary.get()); assertEquals(100, fixture.httpCalls.get()); assertEquals(100, fixture.store.list("modelRequest").size());
            assertEquals(applicationFailure ? 1 : 0, appliedCallbacks.get()); assertEquals(1, failedCallbacks.get());
            Map<String, Object> compacted = fixture.store.list("modelRequest").stream().filter(request -> "CONTEXT_COMPACTION".equals(str(request, "requestKind"))).findFirst().orElseThrow();
            assertEquals("SUCCEEDED", compacted.get("state")); assertEquals("FAILED", map(compacted, "contextCompaction").get("status"));
            assertEquals(100, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1)); assertEquals(100, num(map(result, "usage"), "modelRequests", -1));
            assertTrue(fixture.errors.isEmpty(), fixture.errors.toString()); assertEquals(0, fixture.resources.activeModels());
        }
    }

    @Test
    void actualWorkerKeepsOneCanonicalSummaryAcrossCoreApplicationAndRestart() throws Exception {
        String compactionId, persistedSummary, persistedDigest;
        var checkpoint = new java.util.concurrent.atomic.AtomicReference<String>();
        var sourceRequestId = new java.util.concurrent.atomic.AtomicReference<String>();
        String prefix = "原始目标😀 REDACTED ";
        String objective = prefix + "界".repeat(4_000 - prefix.length() - 2);
        try (var fixture = new Fixture(null, "REDACTED")) {
            AtomicInteger ordinary = new AtomicInteger(), compactions = new AtomicInteger();
            fixture.response = (round, request) -> {
                if (!request.containsKey("tools")) {
                    compactions.incrementAndGet(); assertEquals(1, ordinary.get());
                    String sourceId = str(fixture.store.list("modelRequest").stream().filter(value -> "MODEL_RESPONSE".equals(str(value, "requestKind")) && "SUCCEEDED".equals(str(value, "state"))).findFirst().orElseThrow(), "id");
                    sourceRequestId.set(sourceId);
                    return obj("role", "assistant", "content", compactionSummary(sourceId, objective, "已观察😀 REDACTED 与引号\"和反斜线\\"));
                }
                int turn = ordinary.incrementAndGet();
                if (turn == 1) {
                    Map<String, Object> message = listFilesTurn(turn);
                    message.put("content", "界".repeat(350_000));
                    return message;
                }
                assertEquals(2, turn);
                String content = objects(request.get("messages")).stream().map(message -> str(message, "content")).filter(value -> value.startsWith("上下文检查点")).findFirst().orElseThrow();
                checkpoint.set(content.substring(content.indexOf('\n') + 1));
                return obj("role", "assistant", "content", "canonical checkpoint accepted");
            };
            Map<String, Object> result = fixture.run(); assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertEquals(2, ordinary.get()); assertEquals(1, compactions.get()); assertEquals(3, fixture.httpCalls.get());
            Map<String, Object> compacted = fixture.store.list("modelRequest").stream().filter(request -> "CONTEXT_COMPACTION".equals(str(request, "requestKind"))).findFirst().orElseThrow();
            compactionId = str(compacted, "id"); Map<String, Object> details = map(compacted, "contextCompaction");
            assertEquals("SUCCEEDED", compacted.get("state")); assertEquals("APPLIED", details.get("status")); assertEquals("BYTE_LIMIT", details.get("trigger"));
            assertEquals(List.of(sourceRequestId.get()), details.get("sourceRequestIds")); assertEquals(0, num(details, "retainedTurns", -1));
            persistedSummary = str(details, "summary"); persistedDigest = str(details, "summaryDigest");
            assertEquals(checkpoint.get(), persistedSummary);
            Map<String, Object> summary = mapper.readValue(persistedSummary, new com.fasterxml.jackson.core.type.TypeReference<>() {});
            assertEquals(objective.replace("REDACTED", "[REDACTED]"), summary.get("objective"));
            assertEquals(4_000, str(summary, "objective").length()); assertFalse(persistedSummary.contains("[[REDACTED]]"));
            assertTrue(str(objects(summary.get("completed")).getFirst(), "text").contains("😀 [REDACTED]"));
            assertEquals(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(summary))), persistedDigest);
            assertEquals(3, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
            assertEquals(3, num(map(result, "usage"), "modelRequests", -1)); assertEquals(0, fixture.resources.activeModels());
            assertTrue(fixture.resources.snapshot().values().stream().allMatch(value -> value == 0)); assertFalse(fixture.cancelled.get()); assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
        }
        try (var reopened = new ExecutionStore(mapper, directory.resolve("core-data").toString())) {
            Map<String, Object> details = map(reopened.get("modelRequest", compactionId), "contextCompaction");
            assertEquals("APPLIED", details.get("status")); assertEquals(persistedSummary, details.get("summary")); assertEquals(persistedDigest, details.get("summaryDigest"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREDENTIAL_CHANGE", "DIGEST_MISMATCH", "UNPAIRED_SURROGATE"})
    void actualWorkerStopsAfterCoreSummaryIntegrityRejection(String rejection) throws Exception {
        String compactionId;
        try (var fixture = new Fixture()) {
            AtomicInteger ordinary = new AtomicInteger(), appliedCallbacks = new AtomicInteger(), failedCallbacks = new AtomicInteger();
            fixture.beforeCompactionFinished = callback -> {
                if ("APPLIED".equals(str(callback, "state"))) {
                    appliedCallbacks.incrementAndGet();
                    if ("CREDENTIAL_CHANGE".equals(rejection)) {
                        Map<String, Object> route = new java.util.LinkedHashMap<>(fixture.route);
                        route.put("apiKey", "new-credential-after-summary-preparation"); fixture.catalog.saveRoute(route);
                    } else if ("DIGEST_MISMATCH".equals(rejection)) map(callback, "details").put("summaryDigest", "0".repeat(64));
                } else if ("FAILED".equals(str(callback, "state"))) failedCallbacks.incrementAndGet();
            };
            fixture.response = (round, request) -> {
                if (request.containsKey("tools")) {
                    assertEquals(1, ordinary.incrementAndGet(), "A rejected summary must stop further ordinary HTTP requests");
                    Map<String, Object> message = listFilesTurn(1); message.put("content", "界".repeat(350_000)); return message;
                }
                String sourceId = str(fixture.store.list("modelRequest").stream().filter(value -> "MODEL_RESPONSE".equals(str(value, "requestKind")) && "SUCCEEDED".equals(str(value, "state"))).findFirst().orElseThrow(), "id");
                String objective = "UNPAIRED_SURROGATE".equals(rejection) ? "Invalid " + Character.toString((char) 0xD800) : "Preserve the original work";
                return obj("role", "assistant", "content", compactionSummary(sourceId, objective));
            };
            Map<String, Object> result = fixture.run(); assertEquals("FAILED", result.get("status"), result.toString());
            assertEquals(1, ordinary.get()); assertEquals(2, fixture.httpCalls.get()); assertEquals(2, fixture.store.list("modelRequest").size());
            assertEquals("UNPAIRED_SURROGATE".equals(rejection) ? 0 : 1, appliedCallbacks.get()); assertEquals(1, failedCallbacks.get());
            Map<String, Object> compacted = fixture.store.list("modelRequest").stream().filter(request -> "CONTEXT_COMPACTION".equals(str(request, "requestKind"))).findFirst().orElseThrow();
            compactionId = str(compacted, "id"); assertEquals("SUCCEEDED", compacted.get("state"));
            assertEquals("FAILED", map(compacted, "contextCompaction").get("status")); assertFalse(map(compacted, "contextCompaction").containsKey("summary"));
            assertEquals(2, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1)); assertEquals(2, num(map(result, "usage"), "modelRequests", -1));
            assertEquals(0, fixture.resources.activeModels()); assertTrue(fixture.resources.snapshot().values().stream().allMatch(value -> value == 0)); assertFalse(fixture.cancelled.get()); assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
        }
        try (var reopened = new ExecutionStore(mapper, directory.resolve("core-data").toString())) {
            Map<String, Object> details = map(reopened.get("modelRequest", compactionId), "contextCompaction");
            assertEquals("FAILED", details.get("status")); assertFalse(details.containsKey("summary")); assertEquals(2, reopened.list("modelRequest").size());
        }
    }

    @Test
    void coreCommitsEachOriginalRequestBeforeHttpAndChildWritesOnlyTheTaskWorkspace() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.response = (round, request) -> readThenWrite(round, request, "original-write-tool", "written by actual worker\n", "completed " + fixture.key);
            Map<String, Object> result = fixture.run(); assertEquals("SUCCEEDED", result.get("status")); assertEquals(3, fixture.httpCalls.get());
            assertEquals("base\n", Files.readString(fixture.source.resolve("app.txt"))); assertEquals("written by actual worker\n", Files.readString(Path.of(fixture.workspace).resolve("app.txt")));
            List<Map<String, Object>> requests = fixture.store.list("modelRequest"); assertEquals(3, requests.size()); assertTrue(requests.stream().allMatch(request -> "SUCCEEDED".equals(str(request, "state")) && !str(request, "id").isBlank()));
            assertEquals(3, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", 0)); assertEquals(0, fixture.resources.activeModels()); assertTrue(fixture.resources.snapshot().values().stream().allMatch(value -> value == 0));
            Map<String, Object> evidence = fixture.store.list("evidence").getFirst(); assertEquals("LOCAL_PROCESS", evidence.get("deployment"));
            assertEquals(((Number) fixture.worker.identity().get("pid")).longValue(), ((Number) evidence.get("executorPid")).longValue()); assertNotEquals(ProcessHandle.current().pid(), ((Number) evidence.get("executorPid")).longValue());
            assertFalse(requests.toString().contains(fixture.key)); assertFalse(evidence.toString().contains(fixture.key)); assertTrue(str(evidence, "output").contains("[REDACTED]"));
            assertTrue(fixture.store.workerLeases("", "root", "").stream().allMatch(lease -> !WorkerLedger.publicLease(lease).containsKey("claimDigest"))); assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
        }
    }

    @Test
    void persistenceFailurePreventsActualHttpAndRestartDoesNotReplayTheOldClaim() throws Exception {
        try (var fixture = new Fixture()) {
            try (var database = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite")); var sql = database.createStatement()) {
                sql.execute("CREATE TRIGGER reject_worker_request BEFORE INSERT ON entities WHEN new.kind='modelRequest' BEGIN SELECT RAISE(ABORT,'private injected persistence failure'); END");
            }
            assertThrows(RuntimeException.class, fixture::run); assertEquals(0, fixture.httpCalls.get()); assertFalse(fixture.store.healthy()); fixture.close();
            try (var reopened = new ExecutionStore(mapper, fixture.data.toString())) {
                assertEquals(0, num(map(reopened.get("task", "root"), "budget"), "usedCalls", -1)); assertTrue(reopened.list("modelRequest").isEmpty());
                var runtime = new ProcessWorkspaceRuntime(mapper, fixture.data.toString()); var catalog = new WorkbenchCatalog(reopened, runtime, new PlanValidator());
                try (var replacement = runtime.startWorker(reopened, catalog.nodes())) {
                    assertEquals("UNKNOWN", reopened.get("task", "root").get("state")); assertFalse(replacement.current("root"));
                    assertEquals(1, reopened.workerLeases("", "root", "UNKNOWN").size()); assertEquals(0, fixture.httpCalls.get());
                }
            }
        }
    }

    @Test
    void receivedUnknownWorkerErrorPreservesOriginalOutcomeAndReasonAfterReopen() throws Exception {
        String operationId, originalReason;
        try (var fixture = new Fixture()) {
            operationId = str(fixture.store.beginOperation("root", "review-copy", "REVIEW_SNAPSHOT", fixture.workspace), "id");
            fixture.worker.dispatch(operationId, fixture.workspace, obj());
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> fixture.runtime.reviewCopy(fixture.workspace, "root", "deliberately-stale-version"));
            assertEquals("独立 Worker 返回错误回执（UNKNOWN/500）；原调用结果未知且不自动重试", failure.getMessage()); assertNull(failure.getCause());
            Map<String, Object> operation = fixture.store.get("operation", operationId), worker = fixture.store.list("worker").getFirst();
            originalReason = str(worker, "reason");
            // 心跳观察可先保存失效，后到的分类不能覆盖原首因。
            assertTrue(originalReason.contains("WORKER_REMOTE_ERROR_UNKNOWN_500") || originalReason.contains("WORKER_HEARTBEAT_EXPIRED"), originalReason);
            assertFalse(originalReason.contains("WORKER_RESULT_MISSING"));
            assertEquals("UNKNOWN", operation.get("state")); assertEquals("UNKNOWN", fixture.store.get("workerLease", str(operation, "workerLeaseId")).get("state"));
            assertEquals("UNKNOWN", fixture.store.get("task", "root").get("state"));
            assertTrue(fixture.store.list("modelRequest").isEmpty()); assertEquals(0, fixture.httpCalls.get());
            assertEquals(0, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
            assertTrue(Boolean.TRUE.equals(fixture.runtime.stopFacts().get("treeStopped"))); assertFalse(fixture.runtime.available());
            assertEquals(0, fixture.resources.activeModels()); assertTrue(fixture.resources.snapshot().values().stream().allMatch(value -> value == 0));
            assertEquals("base\n", Files.readString(Path.of(fixture.workspace).resolve("app.txt"))); assertEquals("base\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.runtime.startWorker(fixture.store, fixture.catalog.nodes())).status());
            assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
        }
        try (var reopened = new ExecutionStore(mapper, directory.resolve("core-data").toString())) {
            Map<String, Object> operation = reopened.get("operation", operationId);
            assertEquals("UNKNOWN", operation.get("state")); assertEquals("UNKNOWN", reopened.get("workerLease", str(operation, "workerLeaseId")).get("state"));
            assertEquals("UNKNOWN", reopened.get("task", "root").get("state"));
            assertEquals(originalReason, str(reopened.list("worker").getFirst(), "reason"));
            assertTrue(reopened.list("modelRequest").isEmpty()); assertEquals(2, reopened.list("operation").size()); assertEquals(1, reopened.list("worker").size());
            assertEquals(0, num(map(reopened.get("task", "root"), "budget"), "usedCalls", -1));
        }
    }

    @Test
    void receivedWorkerApiErrorKeepsServerCategoryWithoutPersistingPrivateMessage() throws Exception {
        try (var fixture = new Fixture()) {
            String secret = "private-worker-check-fault-message";
            fixture.beforeWorkerCheck = () -> { throw new ApiException(503, secret); };
            IllegalStateException failure = assertThrows(IllegalStateException.class, fixture::run);
            assertEquals("独立 Worker 返回错误回执（API/503）；原调用结果未知且不自动重试", failure.getMessage()); assertNull(failure.getCause());
            Map<String, Object> worker = fixture.store.list("worker").getFirst();
            String originalReason = str(worker, "reason");
            assertTrue(originalReason.contains("WORKER_REMOTE_ERROR_API_503") || originalReason.contains("WORKER_HEARTBEAT_EXPIRED"), originalReason);
            assertFalse(originalReason.contains("WORKER_RESULT_MISSING"));
            Map<String, Object> operation = fixture.store.list("operation").stream().filter(value -> "MODEL".equals(str(value, "kind"))).findFirst().orElseThrow();
            assertEquals("UNKNOWN", operation.get("state")); assertEquals("UNKNOWN", fixture.store.get("workerLease", str(operation, "workerLeaseId")).get("state"));
            assertEquals("UNKNOWN", fixture.store.get("task", "root").get("state")); assertTrue(fixture.store.list("modelRequest").isEmpty());
            assertEquals(0, fixture.httpCalls.get()); assertEquals(0, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
            String recorded = failure + " " + fixture.store.list("worker") + fixture.store.list("workerLease") + fixture.store.list("operation")
                + fixture.store.get("task", "root") + fixture.store.events("root", 0, 1000);
            assertFalse(recorded.contains(secret)); assertFalse(recorded.contains(fixture.key));
            assertTrue(Boolean.TRUE.equals(fixture.runtime.stopFacts().get("treeStopped"))); assertFalse(fixture.runtime.available());
            assertEquals(0, fixture.resources.activeModels()); assertTrue(fixture.resources.snapshot().values().stream().allMatch(value -> value == 0));
            assertEquals("base\n", Files.readString(Path.of(fixture.workspace).resolve("app.txt"))); assertEquals("base\n", Files.readString(fixture.source.resolve("app.txt")));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.runtime.startWorker(fixture.store, fixture.catalog.nodes())).status());
            assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
        }
    }

    @Test
    void processLossKeepsTheOriginalInFlightRequestUnknownAndNeverStartsAnotherWorker() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.expectDisconnect.set(true); fixture.response = (round, request) -> { try { fixture.released.await(15, TimeUnit.SECONDS); } catch (InterruptedException exception) { Thread.currentThread().interrupt(); } return obj("role", "assistant", "content", "late external response"); };
            var result = fixture.threads.submit(fixture::run); assertTrue(fixture.entered.await(10, TimeUnit.SECONDS)); long workerPid = ((Number) fixture.worker.identity().get("pid")).longValue();
            assertEquals(1, fixture.resources.activeModels()); ProcessHandle original = ProcessHandle.of(workerPid).orElseThrow(); original.destroyForcibly();
            assertThrows(ExecutionException.class, () -> result.get(10, TimeUnit.SECONDS)); assertFalse(original.isAlive());
            String lossReason = str(fixture.store.list("worker").getFirst(), "reason");
            assertFalse(lossReason.contains("WORKER_REMOTE_ERROR_"), lossReason);
            assertEquals("UNKNOWN", fixture.store.get("task", "root").get("state")); assertEquals("UNKNOWN", fixture.store.list("modelRequest").getFirst().get("state"));
            assertEquals(1, fixture.httpCalls.get()); assertEquals(1, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", 0)); assertEquals(1, fixture.resources.activeModels());
            assertEquals(0, fixture.resources.snapshot().getOrDefault("process", 0));
            Map<String, Object> reservation = fixture.store.list("modelRequestLease").getFirst();
            assertEquals("UNKNOWN", reservation.get("state"));
            assertEquals(reservation.get("id"), fixture.store.list("modelRequest").getFirst().get("modelRequestLeaseId"));
            assertEquals(1, fixture.store.workerLeases("", "root", "UNKNOWN").size()); assertEquals(1, fixture.store.list("worker").size());
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.runtime.startWorker(fixture.store, fixture.catalog.nodes())).status());
            assertEquals(workerPid, ((Number) fixture.worker.identity().get("pid")).longValue()); assertTrue(Boolean.TRUE.equals(map(fixture.store.list("worker").getFirst(), "processStopFacts").get("treeStopped")));
        }
    }

    @Test
    void receivedModelSuccessSurvivesLossOfItsCallbackReceiptWhileExecutionStaysUnknown() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.afterObservation = observation -> { if ("SUCCEEDED".equals(str(observation, "state"))) fixture.runtime.fence("FIXTURE_DROP_ORIGINAL_MODEL_END_RECEIPT"); };
            assertThrows(RuntimeException.class, fixture::run); assertEquals(1, fixture.httpCalls.get());
            Map<String, Object> request = fixture.store.list("modelRequest").getFirst(); assertEquals("SUCCEEDED", request.get("state")); assertEquals("original-response-1", request.get("responseId"));
            assertEquals("original-provider-1", request.get("providerRequestId")); assertEquals("UNKNOWN", fixture.store.get("task", "root").get("state"));
            assertEquals(1, fixture.store.workerLeases("", "root", "UNKNOWN").size()); assertEquals(0, fixture.resources.activeModels()); assertTrue(fixture.errors.isEmpty(), fixture.errors.toString());
        }
    }

    @Test
    void coreTimerCannotManufactureAChildHeartbeatOrExtendItsOriginalLease() throws Exception {
        try (var fixture = new Fixture()) {
            await(() -> "CHILD_PIPE".equals(str(fixture.store.list("worker").getFirst(), "heartbeatSource")), 8);
            Map<String, Object> before = fixture.store.list("worker").getFirst(); fixture.worker.heartbeat(); fixture.worker.heartbeat();
            Map<String, Object> after = fixture.store.list("worker").getFirst(); assertEquals(before.get("lastHeartbeatSequence"), after.get("lastHeartbeatSequence")); assertEquals(before.get("heartbeatAt"), after.get("heartbeatAt"));
            assertEquals(before.get("expiresAt"), after.get("expiresAt")); assertEquals("CHILD_PIPE", after.get("heartbeatSource"));
        }
    }


    @Test
    void lostAcquireReceiptClosesBothOriginalUnboundGrantsWithoutCreatingOrDebitingARequest() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.afterModelAcquire = () -> {
                assertEquals(1, fixture.resources.activeModels());
                assertEquals(1, fixture.resources.snapshot().get("process"));
                fixture.runtime.fence("FIXTURE_DROP_MODEL_ACQUIRE_RECEIPT");
            };
            assertThrows(RuntimeException.class, fixture::run);
            assertTrue(fixture.resources.diagnostics().holders().isEmpty());
            assertTrue(fixture.store.list("modelRequest").isEmpty()); assertTrue(fixture.store.list("modelRequestLease").isEmpty());
            assertEquals(0, fixture.httpCalls.get()); assertEquals(0, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
        }
    }

    @Test
    void exactWorkerCallbackCannotReplaceOriginalTokenRequestOrLeaseAndDuplicateEndKeepsTheFirstReceipt() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.response = (round, request) -> {
                try { fixture.released.await(15, TimeUnit.SECONDS); }
                catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
                return obj("role", "assistant", "content", "late original response");
            };
            var result = fixture.threads.submit(fixture::run); assertTrue(fixture.entered.await(10, TimeUnit.SECONDS));
            Object call = onlyInvocation(fixture.runtime);
            Map<String, Object> request = fixture.store.list("modelRequest").getFirst();
            String requestId = str(request, "id"), leaseId = str(request, "modelRequestLeaseId");
            String token = (String) privateValue(call, "modelToken");
            List<ResourceManager.LeaseSnapshot> held = fixture.resources.diagnostics().holders();
            for (Map<String, Object> invalid : List.of(
                    obj("token", "forged-token", "modelRequestId", requestId, "modelRequestLeaseId", leaseId),
                    obj("token", token, "modelRequestId", "another-request", "modelRequestLeaseId", leaseId),
                    obj("token", token, "modelRequestId", requestId, "modelRequestLeaseId", "another-lease"))) {
                invalid.put("observation", obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED"));
                assertEquals(409, assertThrows(ApiException.class, () -> invokeOriginalCallback(fixture.runtime, call, "MODEL_END", invalid)).status());
                assertEquals("DISPATCHING", fixture.store.get("modelRequest", requestId).get("state"));
                assertEquals(held, fixture.resources.diagnostics().holders());
            }
            assertEquals(409, assertThrows(ApiException.class, () -> invokeOriginalCallback(fixture.runtime, call, "MODEL_ACQUIRE", Map.of())).status());
            assertEquals(409, assertThrows(ApiException.class, () -> invokeOriginalCallback(fixture.runtime, call, "MODEL_BEGIN", obj("token", token, "metadata", obj()))).status());
            assertEquals(409, assertThrows(ApiException.class, () -> invokeOriginalCallback(fixture.runtime, call, "RESOURCE_CLOSE", obj("token", "forged-token"))).status());
            assertEquals(held, fixture.resources.diagnostics().holders());
            Map<String, Object> original = obj("token", token, "modelRequestId", requestId, "modelRequestLeaseId", leaseId,
                "observation", obj("state", "UNKNOWN", "remoteOutcome", "UNKNOWN", "errorType", "WORKER_RECEIPT_MISSING"));
            invokeOriginalCallback(fixture.runtime, call, "MODEL_END", original);
            assertEquals("UNKNOWN", fixture.store.get("modelRequest", requestId).get("state"));
            assertEquals("UNKNOWN", fixture.store.get("modelRequestLease", leaseId).get("state"));
            assertEquals(held, fixture.resources.diagnostics().holders());
            original.put("observation", obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED"));
            assertEquals(409, assertThrows(ApiException.class, () -> invokeOriginalCallback(fixture.runtime, call, "MODEL_END", original)).status());
            invokeOriginalCallback(fixture.runtime, call, "RESOURCE_CLOSE", obj("token", token));
            assertEquals(1, fixture.resources.activeModels()); assertEquals(0, fixture.resources.snapshot().getOrDefault("process", 0));
            assertEquals(leaseId, fixture.resources.diagnostics().holders().getFirst().leaseId());
            fixture.released.countDown();
            try { result.get(10, TimeUnit.SECONDS); } catch (ExecutionException expectedLateCallbackRejection) { }
            assertEquals("UNKNOWN", fixture.store.get("modelRequest", requestId).get("state"));
            assertEquals(1, fixture.store.list("modelRequest").size()); assertEquals(1, fixture.httpCalls.get());
            assertEquals(1, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
        }
    }


    @Test
    @SuppressWarnings("unchecked")
    void modelBeginNeedsTheSameOriginalAcquireTokenAndCannotReuseItAfterEnd() throws Exception {
        try (var fixture = new Fixture()) {
            String runId = fixture.beginRun();
            Map<String, Object> claims = (Map<String, Object>) privateValue(fixture.runtime, "claims");
            Object claim = claims.get(str(fixture.operation(runId), "id")); assertNotNull(claim);
            Class<?> invocationType = Stream.of(ProcessWorkspaceRuntime.class.getDeclaredClasses()).filter(type -> "Invocation".equals(type.getSimpleName())).findFirst().orElseThrow();
            var constructor = invocationType.getDeclaredConstructors()[0]; constructor.setAccessible(true);
            RequestObservation observer = new RequestObservation(fixture.store, fixture.catalog, "root", runId, false,
                () -> false, new AtomicBoolean(), () -> {}, null, 0);
            String callId = id();
            Object call = constructor.newInstance(fixture.runtime, callId, claim, 1L, "RUN", (BooleanSupplier) () -> false,
                (Consumer<String>) ignored -> {}, observer, null, null);
            Map<String, Object> invocations = (Map<String, Object>) privateValue(fixture.runtime, "invocations"); invocations.put(callId, call);
            try {
                assertEquals(409, assertThrows(ApiException.class, () -> invokeOriginalCallback(fixture.runtime, call, "MODEL_BEGIN", obj("metadata", obj()))).status());
                String token = (String) invokeOriginalCallback(fixture.runtime, call, "MODEL_ACQUIRE", Map.of());
                List<ResourceManager.LeaseSnapshot> originals = fixture.resources.diagnostics().holders();
                assertEquals(409, assertThrows(ApiException.class, () -> invokeOriginalCallback(fixture.runtime, call, "MODEL_BEGIN", obj("token", "forged", "metadata", obj()))).status());
                assertEquals(originals, fixture.resources.diagnostics().holders()); assertTrue(fixture.store.list("modelRequest").isEmpty());
                assertEquals(0, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
                Map<String, Object> ready = (Map<String, Object>) invokeOriginalCallback(fixture.runtime, call, "MODEL_BEGIN", obj("token", token, "metadata", obj()));
                assertEquals("READY", ready.get("state")); assertEquals(observer.activeModelRequestId(), ready.get("modelRequestId"));
                assertEquals(observer.activeModelRequestLeaseId(), ready.get("modelRequestLeaseId"));
                invokeOriginalCallback(fixture.runtime, call, "MODEL_END", obj("token", token, "modelRequestId", ready.get("modelRequestId"),
                    "modelRequestLeaseId", ready.get("modelRequestLeaseId"), "observation", obj("state", "FAILED", "httpStatus", 500, "remoteOutcome", "RESPONSE_RECEIVED")));
                assertEquals(0, fixture.resources.activeModels()); assertEquals(1, fixture.resources.snapshot().get("process"));
                assertEquals(409, assertThrows(ApiException.class, () -> invokeOriginalCallback(fixture.runtime, call, "MODEL_BEGIN", obj("token", token, "metadata", obj()))).status());
                invokeOriginalCallback(fixture.runtime, call, "RESOURCE_CLOSE", obj("token", token));
                assertTrue(fixture.resources.diagnostics().holders().isEmpty()); assertEquals(1, fixture.store.list("modelRequest").size());
                assertEquals(1, num(map(fixture.store.get("task", "root"), "budget"), "usedCalls", -1));
                assertEquals(0, fixture.httpCalls.get());
            } finally { invocations.remove(callId, call); }
        }
    }

    private static Object privateValue(Object target, String fieldName) throws Exception {
        var field = target.getClass().getDeclaredField(fieldName); field.setAccessible(true); return field.get(target);
    }

    private static Object onlyInvocation(ProcessWorkspaceRuntime runtime) throws Exception {
        Map<?, ?> invocations = (Map<?, ?>) privateValue(runtime, "invocations");
        assertEquals(1, invocations.size()); return invocations.values().iterator().next();
    }

    /**
     * 保留真实 Claim、PID、出生时间与调用序号，只改变本次回调待验证的模型身份。
     */
    @SuppressWarnings("unchecked")
    private static Object invokeOriginalCallback(ProcessWorkspaceRuntime runtime, Object call, String action, Map<String, Object> arguments) throws Exception {
        ReentrantLock callbackLock = (ReentrantLock) privateValue(call, "callbackLock");
        callbackLock.lock();
        try {
            Map<String, Object> lease = (Map<String, Object>) privateValue(privateValue(call, "claim"), "lease");
            Map<String, Object> message = new LinkedHashMap<>();
            for (String field : List.of("workerId", "operationId", "operationKind", "taskId", "workspaceWriteLeaseId", "executorPid", "processStartedAt")) message.put(field, lease.get(field));
            message.putAll(obj("callId", privateValue(call, "id"), "workerEpoch", lease.get("epoch"), "workerLeaseId", lease.get("id"),
                "callSequence", privateValue(call, "sequence"), "callbackSequence", ((Number) privateValue(call, "callbacks")).longValue() + 1,
                "action", action, "arguments", arguments));
            var callback = ProcessWorkspaceRuntime.class.getDeclaredMethod("callback", String.class, Map.class); callback.setAccessible(true);
            try { return callback.invoke(runtime, "CALLBACK", message); }
            catch (InvocationTargetException failure) {
                if (failure.getCause() instanceof Exception cause) throw cause;
                if (failure.getCause() instanceof Error cause) throw cause;
                throw new AssertionError(failure.getCause());
            }
        } finally { callbackLock.unlock(); }
    }

    /**
     * 实际独立 Worker 的读取回执授权原覆盖，原 HTTP/SQLite 来源与预算继续核对。
     */
    private Map<String, Object> readThenWrite(int round, Map<String, Object> request, String toolId, String content, String completed) {
        try {
            if (round == 1) return obj("role", "assistant", "content", null, "tool_calls", List.of(obj("id", toolId + "-read", "type", "function", "function", obj("name", "read_file", "arguments", "{\"path\":\"app.txt\"}"))));
            if (round == 2) {
                Map<String, Object> readMessage = objects(request.get("messages")).stream().filter(message -> "tool".equals(str(message, "role"))).toList().getLast();
                assertEquals(toolId + "-read", readMessage.get("tool_call_id"));
                Map<String, Object> read = mapper.readValue(str(readMessage, "content"), new com.fasterxml.jackson.core.type.TypeReference<>() {});
                assertEquals("base\n", read.get("content")); assertTrue(str(read, "readVersion").matches("file-read-[0-9a-f-]{36}"));
                return obj("role", "assistant", "content", null, "tool_calls", List.of(obj("id", toolId, "type", "function", "function", obj("name", "write_file", "arguments", mapper.writeValueAsString(obj("path", "app.txt", "content", content, "expectedVersion", read.get("readVersion")))))));
            }
            assertEquals(3, round); return obj("role", "assistant", "content", completed);
        } catch (java.io.IOException exception) { throw new AssertionError("Actual file read receipt could not be parsed", exception); }
    }

    private static Map<String, Object> listFilesTurn(int turn) {
        return obj("role", "assistant", "content", null, "tool_calls", List.of(obj("id", "compact-list-" + turn, "type", "function", "function", obj("name", "list_files", "arguments", "{}"))));
    }

    private String compactionSummary(String sourceId, String objective) {
        return compactionSummary(sourceId, objective, "Observed the original file listing");
    }

    private String compactionSummary(String sourceId, String objective, String completed) {
        try {
            Map<String, Object> summary = obj("objective", objective);
            for (String field : List.of("requirements", "decisions", "completed", "active", "blocked", "failures", "unknowns", "unresolved", "nextSteps")) summary.put(field, List.of());
            summary.put("completed", List.of(obj("text", completed, "sourceRequestIds", List.of(sourceId))));
            return mapper.writeValueAsString(summary);
        } catch (java.io.IOException exception) { throw new AssertionError(exception); }
    }

    private void assertRedactedCompactionSummary(String encoded, String credential) {
        try {
            var summary = mapper.readTree(encoded);
            for (String text : List.of(summary.path("objective").asText(), summary.path("completed").path(0).path("text").asText())) {
                assertFalse(text.contains(credential)); assertTrue(text.contains("[REDACTED]"));
            }
        } catch (java.io.IOException exception) { throw new AssertionError("The actual checkpoint must remain parseable JSON", exception); }
    }

    private void assertDecodedPreviewDoesNotContainCredential(String encoded, String credential) {
        var pending = new java.util.ArrayDeque<com.fasterxml.jackson.databind.JsonNode>();
        var seen = new java.util.HashSet<String>();
        pending.add(mapper.getNodeFactory().textNode(encoded));
        while (!pending.isEmpty()) {
            var node = pending.removeFirst();
            if (node.isContainerNode()) {
                node.elements().forEachRemaining(pending::addLast);
            } else if (node.isTextual() && seen.add(node.textValue())) {
                String text = node.textValue(), escaped = credential;
                for (int layer = 0; layer < 5; layer++) {
                    assertFalse(text.contains(escaped), "Stored request previews must not retain a credential after JSON decoding");
                    try {
                        String quoted = mapper.writeValueAsString(escaped);
                        escaped = quoted.substring(1, quoted.length() - 1);
                    } catch (java.io.IOException exception) { throw new AssertionError(exception); }
                }
                try {
                    var decoded = mapper.readTree(text);
                    if (decoded != null && (decoded.isContainerNode() || decoded.isTextual())) pending.add(decoded);
                } catch (java.io.IOException ignored) { }
            }
        }
    }

    private Path nativeCancellationFixture(String engine, Path evidence) throws Exception {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        Path script = directory.resolve("native-cancel-" + engine + (windows ? ".ps1" : ".sh"));
        Path javaExecutable = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        Path fixtureClasses = Path.of(StageInputNativeCliFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path mainClasses = Path.of(ProcessWorkspaceRuntime.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String classPath = fixtureClasses + File.pathSeparator + mainClasses;
        if (windows) {
            Files.writeString(script, "\uFEFF$ErrorActionPreference = 'Stop'\n"
                + "& '" + javaExecutable.toString().replace("'", "''") + "' -cp '" + classPath.replace("'", "''")
                + "' dev.agentworkbench.StageInputNativeCliFixture '" + engine + "' '" + evidence.toString().replace("'", "''") + "' @args\n"
                + "exit $LASTEXITCODE\n");
        } else {
            Files.writeString(script, "#!/bin/sh\nexec '" + javaExecutable.toString().replace("'", "'\\''") + "' -cp '"
                + classPath.replace("'", "'\\''") + "' dev.agentworkbench.StageInputNativeCliFixture '" + engine + "' '"
                + evidence.toString().replace("'", "'\\''") + "' \"$@\"\n");
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        }
        return script;
    }

    private static void git(Path workspace, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git")); command.addAll(List.of(arguments)); Process process = new ProcessBuilder(command).directory(workspace.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8); assertEquals(0, process.waitFor(), output);
    }

    /**
     * 读取真实私有管道的发送序号，取消窗口不靠异步失联回调或等待时长判断。
     */
    private static long workerRequestSequence(ProcessWorkspaceRuntime runtime) throws Exception {
        var processField = ProcessWorkspaceRuntime.class.getDeclaredField("process"); processField.setAccessible(true);
        var rpcField = WorkerProcess.class.getDeclaredField("rpc"); rpcField.setAccessible(true);
        WorkerRpc rpc = (WorkerRpc) rpcField.get(processField.get(runtime));
        var writesField = WorkerRpc.class.getDeclaredField("writes"); writesField.setAccessible(true);
        var sequenceField = WorkerRpc.class.getDeclaredField("sentSequence"); sequenceField.setAccessible(true);
        var writes = (java.util.concurrent.locks.ReentrantLock) writesField.get(rpc);
        writes.lock(); try { return sequenceField.getLong(rpc); } finally { writes.unlock(); }
    }
    private static void await(BooleanSupplier condition, int seconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds); while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(50); assertTrue(condition.getAsBoolean());
    }
}
