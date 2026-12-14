package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 显式选择的真实根调度、Worker、HTTP 模型和固定 TypeScript 往返；只证明首个调查阶段。
 */
class SourceEngineRoundtrip {
    private static final String SOURCE = "export function original() { return 1; }\nexport const result = original();\n";
    private static final String TOOL_ID = "source-original-tool";
    private static final List<String> CONFIGURATION = List.of("node", "nodeSha256", "worker", "workerSha256", "compiler", "compilerSha256", "libraryDirectory", "libraryManifestSha256");
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, String> previousProperties = new LinkedHashMap<>();
    private final List<String> errors = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> modelRequests = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> receivedTools = new CopyOnWriteArrayList<>();
    private final AtomicInteger investigationCalls = new AtomicInteger();
    private final AtomicInteger reviewCalls = new AtomicInteger();
    private final AtomicReference<String> originalModelRequestId = new AtomicReference<>();
    private final AtomicReference<Map<String, Object>> originalSourceResult = new AtomicReference<>();
    private ExecutionStore store;
    private ProcessWorkspaceRuntime runtime;
    private WorkbenchCatalog catalog;
    private WorkbenchEngine engine;
    private ResourceManager resources;
    private ResourceManager.Lease reservedProcesses;
    private HttpServer server;
    private ExecutorService httpWorkers;
    private Path source;
    private String taskId = "";
    private boolean configured;
    private boolean collaborative;
    private String queryOperation = "symbols";

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void registeredSourceRoundtripUsesOriginalWorkerAndReleasesTheOnlyProcessSlot(boolean team) throws Exception {
        prepare(true, team);
        exercise();
        assertEquals(1, analysisSessions().size(), "Repeated tool identity must not start another native analysis");
        Map<String, Object> result = originalSourceResult.get();
        assertNotNull(result);
        assertEquals("ACKNOWLEDGED", result.get("state"));
        Map<String, Object> analysis = map(result, "analysis"), supervisor = map(result, "supervisor"), receipt = map(supervisor, "receipt");
        assertEquals("PARTIAL", analysis.get("status"));
        assertEquals("RESPONSE_RECEIVED", supervisor.get("outcome"));
        assertEquals("STOP_CONFIRMED_OBSERVED", supervisor.get("cleanup"));
        assertEquals("CLOSED", analysisSessions().getFirst().get("state"));
        assertOriginalProcessStopped(((Number) receipt.get("pid")).longValue(), str(receipt, "processStartedAt"));
        assertEquals("REJECTED", receivedTools.get(1).get("state"), "Cross-request reuse of the original tool identity is rejected");
        assertEquals(3, resources.snapshot().getOrDefault("process", 0), "Only the three deliberate reservations remain after the root settles");
    }

    @Test
    void absentExplicitRuntimeKeepsTheActualModelFlowAndReportsUnavailable() throws Exception {
        prepare(false, false);
        exercise();
        assertTrue(analysisSessions().isEmpty());
        assertEquals("UNAVAILABLE", originalSourceResult.get().get("state"));
        assertEquals("SOURCE_RUNTIME_NOT_CONFIGURED", originalSourceResult.get().get("reason"));
        assertTrue(receivedTools.stream().allMatch(result -> "UNAVAILABLE".equals(result.get("state"))));
        assertEquals(4, modelRequests.size(), "Three ordinary tool-loop requests and the preserved review reservation really reach HTTP");
    }

    @ParameterizedTest
    @ValueSource(strings = {"definition", "references"})
    void registeredLocationQueriesBindTheirActualWorkerResultToTheNextHttpRequest(String operation) throws Exception {
        queryOperation = operation;
        prepare(true, false);
        exercise();
        assertEquals(1, analysisSessions().size());
        Map<String, Object> analysis = map(originalSourceResult.get(), "analysis");
        assertEquals(operation, analysis.get("operation"));
        if ("references".equals(operation)) assertTrue(objects(analysis.get("groups")).stream().anyMatch(group -> !objects(group.get("references")).isEmpty()));
    }

    private void prepare(boolean available, boolean team) throws Exception {
        configured = available; collaborative = team;
        directory = directory.toRealPath();
        configureSourceRuntime(directory, available, previousProperties);
        source = Files.createDirectories(directory.resolve("actual-source"));
        Files.createDirectories(source.resolve("src"));
        Files.writeString(source.resolve("src/main.ts"), SOURCE, StandardCharsets.UTF_8);
        Files.writeString(source.resolve("package.json"), "{\"name\":\"source-roundtrip\",\"private\":true,\"type\":\"commonjs\"}", StandardCharsets.UTF_8);
        git(source, "init", "--initial-branch=main");
        git(source, "config", "user.name", "SOURCE fixture");
        git(source, "config", "user.email", "source-fixture@example.invalid");
        git(source, "config", "core.autocrlf", "false");
        git(source, "add", "."); git(source, "commit", "-m", "original SOURCE fixture");
        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        runtime = new ProcessWorkspaceRuntime(mapper, directory.resolve("data").toString());
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); catalog.defaults();
        resources = new ResourceManager();
        reservedProcesses = resources.acquire(Map.of("process", 3), () -> false);
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper);
        Map<String, Object> project = catalog.importProject(obj("name", "actual SOURCE project", "path", source.toString()));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpWorkers = Executors.newVirtualThreadPerTaskExecutor(); server.setExecutor(httpWorkers);
        server.createContext("/", exchange -> {
            try {
                byte[] input = exchange.getRequestBody().readAllBytes();
                Map<String, Object> request = mapper.readValue(input, new TypeReference<>() { });
                Map<String, Object> persisted = store.list("modelRequest").stream()
                    .filter(value -> sha(input).equals(str(value, "inputDigest")) && "DISPATCHING".equals(str(value, "state"))).findFirst().orElseThrow();
                requireActualWorker(persisted); modelRequests.add(persisted);
                Map<String, Object> message = respond(request, persisted);
                byte[] response = mapper.writeValueAsBytes(obj("id", "actual-source-response-" + modelRequests.size(), "model", "fixture",
                    "choices", List.of(obj("message", message, "finish_reason", message.containsKey("tool_calls") ? "tool_calls" : "stop")),
                    "usage", obj("prompt_tokens", 10, "completion_tokens", 5)));
                exchange.sendResponseHeaders(200, response.length); exchange.getResponseBody().write(response);
            } catch (Throwable failure) {
                errors.add(failure.toString()); exchange.sendResponseHeaders(500, -1);
            } finally { exchange.close(); }
        }); server.start();
        String marker = "SOURCE_ENGINE_" + (available ? team ? "TEAM" : "NORMAL" : "UNAVAILABLE");
        Map<String, Object> route = catalog.saveRoute(obj("name", marker, "engine", "API", "model", "fixture", "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "enabled", true));
        Map<String, Object> task = catalog.createTask(obj("projectId", project.get("id"), "routeId", route.get("id"), "title", marker, "goal", marker,
            "mode", "LEAD", "locks", obj("routeId", route.get("id")), "collaboration", obj("enabled", team),
            "contract", obj("scope", List.of("src/"), "commands", List.of("git diff --exit-code"), "acceptance", List.of("Original SOURCE tool result reaches the same actual model flow")),
            "budget", obj("maxCalls", 4, "reserveCalls", 1)));
        taskId = str(task, "id");
    }

    /**
     * 固定三次调查请求耗尽开发额度，保留真实验证和独审预留，避免将后续全部阶段冒称已验收。
     */
    private void exercise() throws Exception {
        engine.action(taskId, "approve", obj());
        Map<String, Object> finished = awaitRoot();
        assertEquals("WAITING_INPUT", finished.get("state"));
        assertTrue(errors.isEmpty(), errors.toString());
        assertEquals(3, investigationCalls.get()); assertEquals(1, reviewCalls.get());
        assertEquals(4, num(map(finished, "budget"), "usedCalls", -1));
        assertTrue(store.list("agentRun").stream().anyMatch(run -> taskId.equals(run.get("taskId")) && "analysis".equals(run.get("stage")) && "BUDGET_EXHAUSTED".equals(run.get("state"))));
        Map<String, Object> root = store.get("taskExecution", str(finished, "taskExecutionId"));
        Map<String, Object> action = store.get("dispatchAction", str(finished, "dispatchActionId"));
        assertTrue(root.containsKey("endedAt")); assertEquals("SETTLED", action.get("state")); assertEquals(1, num(action, "dispatchCount", 0));
        assertEquals("LOCAL_PROCESS", engine.workerIdentity().get("deployment"));
        assertNotEquals(ProcessHandle.current().pid(), ((Number) engine.workerIdentity().get("pid")).longValue());
        assertTrue(store.list("operation").stream().allMatch(operation -> num(operation, "dispatchCount", 0) == 1));
        assertEquals(0, resources.activeModels()); assertEquals(3, resources.snapshot().getOrDefault("process", 0));
        assertEquals(SOURCE, Files.readString(source.resolve("src/main.ts"), StandardCharsets.UTF_8));
        assertEquals(SOURCE, Files.readString(Path.of(str(finished, "workspace")).resolve("src/main.ts"), StandardCharsets.UTF_8));
        requireRetrievalDiagnostics();
        writeEvidence("completed", finished);
    }

    private void requireRetrievalDiagnostics() throws Exception {
        String runId = str(modelRequests.getFirst(), "agentRunId");
        List<Map<String, Object>> diagnostics = store.retrievalDiagnosticCalls(runId);
        assertEquals(3, diagnostics.size());
        assertEquals(3, diagnostics.stream().map(row -> row.get("modelRequestId")).distinct().count());
        Map<String, Object> first = diagnostics.stream().filter(row -> originalModelRequestId.get().equals(row.get("modelRequestId"))).findFirst().orElseThrow();
        assertEquals("COMPLETED", first.get("status")); assertEquals(configured ? "PARTIAL" : "NOT_EVALUATED", first.get("queryStatus"));
        assertEquals(configured ? "FULL_RESULT" : "STATUS_ONLY", first.get("presentation"));
        assertEquals(queryOperation, map(first, "query").get("operation"));
        assertFalse(first.containsKey("analysis")); assertFalse(first.containsKey("content"));
        assertFalse(mapper.writeValueAsString(first.get("candidates")).contains("\"name\""));
        var capabilities = objects(map(first, "capabilities").get("items"));
        assertEquals(List.of("SYMBOL", "DEFINITION", "REFERENCE", "SEMANTIC"), capabilities.stream().map(row -> row.get("name")).toList());
        assertTrue(capabilities.stream().filter(row -> !"SEMANTIC".equals(row.get("name"))).allMatch(row -> (configured ? "AVAILABLE" : "UNAVAILABLE").equals(row.get("state"))));
        assertEquals("UNAVAILABLE", capabilities.getLast().get("state"));
        if (configured) {
            assertTrue(str(first, "manifestDigest").matches("[0-9a-f]{64}"));
            assertFalse(objects(first.get("candidates")).isEmpty());
            assertEquals(map(originalSourceResult.get(), "analysis").get("coverage"), first.get("coverage"));
        }
        List<Map<String, Object>> requests = store.list("modelRequest").stream().filter(row -> runId.equals(row.get("agentRunId")))
            .sorted(java.util.Comparator.comparingInt(row -> num(row, "sequence", -1))).toList();
        assertEquals(List.of(0, 1, 2), requests.stream().map(row -> objects(row.get("toolRetrievalContext")).size()).toList());
        for (int index = 1; index < requests.size(); index++) {
            var bindings = objects(requests.get(index).get("toolRetrievalContext"));
            assertEquals(first.get("id"), bindings.getFirst().get("diagnosticId"));
            assertEquals(first.get("messageDigest"), bindings.getFirst().get("messageDigest"));
            assertEquals(false, bindings.getFirst().get("omitted"));
            assertEquals("RESPONSE_RECEIVED", requests.get(index).get("remoteOutcome"));
        }
        Map<String, Object> last = diagnostics.getLast();
        assertTrue(requests.stream().flatMap(row -> objects(row.get("toolRetrievalContext")).stream()).noneMatch(binding -> last.get("id").equals(binding.get("diagnosticId"))));
    }

    private Map<String, Object> respond(Map<String, Object> request, Map<String, Object> persisted) throws Exception {
        List<Map<String, Object>> messages = objects(request.get("messages"));
        String prompt = messages.stream().filter(message -> Set.of("user", "system").contains(str(message, "role")))
            .map(message -> str(message, "content")).reduce("", (left, right) -> left + "\n" + right);
        if (prompt.contains("阶段 kind=REVIEW")) {
            reviewCalls.incrementAndGet(); return obj("role", "assistant", "content", "{\"approved\":true,\"issues\":[]}");
        }
        assertTrue(prompt.contains("阶段 kind=INVESTIGATE"), prompt);
        int round = investigationCalls.incrementAndGet(); assertTrue(round <= 3);
        List<String> aliases = objects(request.get("tools")).stream().map(tool -> str(map(tool, "function"), "name")).toList();
        assertTrue(aliases.contains("source_symbols"));
        assertEquals(collaborative && round < 3, aliases.contains("delegate_agent"));
        assertFalse(aliases.contains("wait_agent"), "SOURCE queries do not create child tasks");
        assertFalse(aliases.contains("adopt_agent_changes"));
        assertEquals(4, resources.snapshot().getOrDefault("process", 0));
        assertEquals(1, resources.activeModels());
        List<Map<String, Object>> tools = messages.stream().filter(message -> "tool".equals(str(message, "role"))).toList();
        assertEquals(round - 1, tools.size());
        if (round == 1) originalModelRequestId.set(str(persisted, "id"));
        else {
            Map<String, Object> received = mapper.readValue(str(tools.getLast(), "content"), new TypeReference<>() { });
            receivedTools.add(received);
            if (round == 2) { originalSourceResult.set(received); requireSourceResult(received); }
            else assertEquals(configured ? "REJECTED" : "UNAVAILABLE", received.get("state"));
            List<Map<String, Object>> bindings = objects(persisted.get("toolRetrievalContext"));
            assertEquals(tools.size(), bindings.size());
            for (Map<String, Object> binding : bindings) {
                Map<String, Object> actual = messages.get(num(binding, "messageIndex", -1));
                assertEquals("tool", actual.get("role")); assertEquals(binding.get("toolCallId"), actual.get("tool_call_id"));
                assertEquals(sha(str(actual, "content").getBytes(StandardCharsets.UTF_8)), binding.get("messageDigest"));
            }
        }
        Map<String, Object> query = "symbols".equals(queryOperation) ? obj("operation", "symbols", "name", "original", "limit", 20)
            : obj("operation", queryOperation, "path", "src/main.ts", "position", obj("line", 1, "character", 22), "limit", 20);
        return obj("role", "assistant", "content", null, "tool_calls", List.of(obj("id", TOOL_ID, "type", "function", "function",
            obj("name", "source_symbols", "arguments", mapper.writeValueAsString(obj("query", query))))));
    }

    private void requireActualWorker(Map<String, Object> request) {
        assertEquals(taskId, request.get("taskId"));
        assertFalse(str(request, "workerLeaseId").isBlank());
        assertEquals(engine.workerIdentity().get("id"), request.get("workerId"));
        assertNotEquals(ProcessHandle.current().pid(), ((Number) engine.workerIdentity().get("pid")).longValue());
        assertEquals("LOCAL_PROCESS", engine.workerIdentity().get("deployment"));
        assertEquals("RUNNING", store.get("taskExecution", str(request, "taskExecutionId")).get("state"));
        assertEquals("CLAIMED", store.get("dispatchAction", str(request, "dispatchActionId")).get("state"));
        assertEquals("ACTIVE", store.get("workerLease", str(request, "workerLeaseId")).get("state"));
    }

    private void requireSourceResult(Map<String, Object> result) throws Exception {
        if (!configured) { assertEquals("UNAVAILABLE", result.get("state")); return; }
        assertEquals("ACKNOWLEDGED", result.get("state"));
        Map<String, Object> analysis = map(result, "analysis"), supervisor = map(result, "supervisor"), receipt = map(supervisor, "receipt");
        assertEquals(2, num(analysis, "schemaVersion", 0)); assertEquals("PARTIAL", analysis.get("status"));
        assertEquals("CONFIRMED_BINDING", analysis.get("semanticLevel")); assertTrue(num(analysis, "resultCount", 0) > 0);
        assertEquals("PARTIAL", map(analysis, "captureCoverage").get("status"));
        assertFalse(map(analysis, "analyzerCoverage").isEmpty()); assertEquals("PARTIAL", map(analysis, "coverage").get("status"));
        assertEquals(false, map(analysis, "coverage").get("dependencyClosureComplete"));
        assertTrue(strings(analysis.get("reasons")).contains("CAPTURE_COVERAGE_PARTIAL"));
        assertEquals("RESPONSE_RECEIVED", supervisor.get("outcome")); assertEquals("STOP_CONFIRMED_OBSERVED", supervisor.get("cleanup"));
        assertEquals("OBSERVED_ONLY", receipt.get("coverage")); assertEquals(false, receipt.get("persistenceFailed"));
        assertEquals(1, analysisSessions().size());
        Map<String, Object> session = analysisSessions().getFirst();
        Map<String, Object> sourceIdentity = map(map(session, "analysisIdentity"), "hostSource");
        Map<String, Object> request = store.get("modelRequest", originalModelRequestId.get());
        assertEquals("SUCCEEDED", request.get("state")); assertEquals("MODEL_RESPONSE", request.get("requestKind"));
        assertEquals(originalModelRequestId.get(), sourceIdentity.get("modelRequestId")); assertEquals(TOOL_ID, sourceIdentity.get("toolCallId"));
        assertEquals(request.get("agentRunId"), sourceIdentity.get("agentRunId")); assertEquals(request.get("workerLeaseId"), sourceIdentity.get("workerLeaseId"));
        assertEquals(analysis.get("snapshotId"), sourceIdentity.get("snapshotId")); assertEquals(analysis.get("analysisViewId"), sourceIdentity.get("analysisViewId"));
        assertEquals(receipt.get("processSessionId"), session.get("id")); assertEquals("CLOSED", session.get("state"));
        String snapshotId = str(analysis, "snapshotId");
        Map<String, Object> snapshot = store.sourceSnapshot(snapshotId), binding = store.sourceSnapshotAuthority(snapshotId);
        assertEquals("PREPARED", snapshot.get("state")); assertEquals(taskId, snapshot.get("taskId"));
        assertEquals(binding.get("authorityDigest"), sourceIdentity.get("authorityDigest")); assertEquals(binding.get("operationId"), sourceIdentity.get("operationId"));
        assertEquals(snapshotId, store.sourceAnalysisView(str(analysis, "analysisViewId")).get("snapshotId"));
        Map<String, Object> manifest = mapper.readValue(str(snapshot, "manifestJson"), new TypeReference<>() { });
        assertEquals(map(manifest, "coverage"), map(analysis, "captureCoverage"));
        assertEquals(95, objects(manifest.get("files")).stream().filter(file -> "LIB".equals(file.get("namespace"))).count());
        assertTrue(objects(manifest.get("files")).stream().anyMatch(file -> "PROJECT".equals(file.get("namespace")) && "src/main.ts".equals(file.get("path"))));
        assertTrue(objects(analysis.get("groups")).stream().anyMatch(group -> "src/main.ts".equals(map(map(group, "definition"), "location").get("path"))));
    }

    private List<Map<String, Object>> analysisSessions() {
        return store.list("processSession").stream().filter(session -> "LANGUAGE_ANALYSIS".equals(session.get("type")) && taskId.equals(session.get("taskId"))).toList();
    }

    private Map<String, Object> awaitRoot() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            Map<String, Object> task = store.get("task", taskId);
            if ("WAITING_INPUT".equals(task.get("state")) && !str(task, "taskExecutionId").isBlank()
                && store.get("taskExecution", str(task, "taskExecutionId")).containsKey("endedAt")) return task;
            if (!errors.isEmpty() || Set.of("FAILED", "UNKNOWN", "CANCELLED").contains(str(task, "state"))) fail(writeEvidence("failed", task));
            Thread.sleep(50);
        }
        fail(writeEvidence("timeout-60-seconds", store.get("task", taskId))); return obj();
    }

    private String writeEvidence(String state, Map<String, Object> task) {
        Path target = Path.of("target", "source-engine-" + state + "-" + System.nanoTime()).toAbsolutePath();
        try {
            Files.createDirectories(target);
            mapper.writeValue(target.resolve("facts.json").toFile(), obj("scope", "FIRST_INVESTIGATE_SOURCE_CHAIN_NOT_WHOLE_TASK_ACCEPTANCE", "state", state,
                "recordedAt", Instant.now().toString(), "configured", configured, "collaborative", collaborative, "task", task,
                "worker", engine.workerIdentity(), "resources", resources.snapshot(), "errors", errors, "agentRuns", store.list("agentRun"),
                "modelRequests", store.list("modelRequest"), "retrievalDiagnostics", store.list("retrievalDiagnostic"),
                "operations", store.list("operation"), "analysisSessions", analysisSessions(), "receivedTools", receivedTools));
            return "Unchanged 60-second SOURCE Engine fixture; evidence=" + target;
        } catch (Exception failure) { return "SOURCE Engine evidence failed: " + failure.getClass().getSimpleName() + "; errors=" + errors; }
    }

    static void configureSourceRuntime(Path directory, boolean available, Map<String, String> previousProperties) throws Exception {
        for (String key : CONFIGURATION) {
            String name = "workbench.analysis.typescript." + key;
            previousProperties.put(name, System.getProperty(name)); System.setProperty(name, "");
        }
        if (!available) return;
        Path node = explicitPath("workbench.source.test.node"), compiler = explicitPath("workbench.source.test.compiler");
        assertEquals(TypeScriptAnalysisLauncher.COMPILER_SHA256, sha(Files.readAllBytes(compiler)));
        Path worker = directory.resolve("trusted-worker.cjs");
        try (var resource = SourceEngineRoundtrip.class.getResourceAsStream("/symbols/typescript-worker.cjs")) {
            assertNotNull(resource); Files.write(worker, resource.readAllBytes());
        }
        assertEquals(TypeScriptAnalysisLauncher.WORKER_SHA256, sha(Files.readAllBytes(worker)));
        Map<String, String> values = Map.of("node", node.toString(), "nodeSha256", sha(Files.readAllBytes(node)), "worker", worker.toRealPath().toString(),
            "workerSha256", TypeScriptAnalysisLauncher.WORKER_SHA256, "compiler", compiler.toString(), "compilerSha256", TypeScriptAnalysisLauncher.COMPILER_SHA256,
            "libraryDirectory", compiler.getParent().toString(), "libraryManifestSha256", TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
        values.forEach((name, value) -> System.setProperty("workbench.analysis.typescript." + name, value));
    }

    static Path explicitPath(String property) throws Exception {
        String value = System.getProperty(property); assertNotNull(value, "Required explicit trusted path: " + property); assertFalse(value.isBlank(), property);
        Path path = Path.of(value); assertTrue(path.isAbsolute(), property); return path.toRealPath();
    }

    private static void assertOriginalProcessStopped(long pid, String birth) {
        assertTrue(ProcessHandle.of(pid).map(process -> !process.isAlive() || !process.info().startInstant().map(Instant::toString).orElse("").equals(birth)).orElse(true));
    }

    private static String sha(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    private static void git(Path work, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git")); command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(work.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }

    @AfterEach
    void close() throws Exception {
        try {
            if (reservedProcesses != null) reservedProcesses.close();
            if (engine != null) engine.shutdown();
        } finally {
            if (server != null) server.stop(0);
            if (httpWorkers != null) httpWorkers.shutdownNow();
            if (store != null) store.close();
            previousProperties.forEach((name, value) -> { if (value == null) System.clearProperty(name); else System.setProperty(name, value); });
        }
    }
}
