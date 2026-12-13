package dev.agentworkbench;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.mcp.StageInputMcpController;
import dev.agentworkbench.mcp.StageInputMcpRegistry;
import java.io.File;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * 普通根任务从本机 HTTP 创建和批准，原 Worker 的每个 CLI 会话必须消费自己的阶段输入。
 */
@ExtendWith(CheckpointFailureEvidence.class)
class NativeRootStageInputTest {
    private static final String DESKTOP_TOKEN = "native-root-stage-input-desktop-token-over-24-characters";
    private static final Set<String> IDENTITY_FIELDS = Set.of("taskId", "projectId", "agentRunId", "taskExecutionId", "dispatchActionId",
        "stageId", "kind", "role", "readOnly", "inputVersion", "routeId", "routeVersion", "engine", "permissions");
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private final CapturingRegistry registry = new CapturingRegistry();
    private final List<String> serverFailures = new CopyOnWriteArrayList<>();
    private ExecutionStore store;
    private ProcessWorkspaceRuntime runtime;
    private WorkbenchCatalog catalog;
    private WorkbenchEngine engine;
    private ResourceManager resources;
    private PublicQueryService queries;
    private HttpServer server;
    private ExecutorService httpWorkers;
    private MockMvc mvc;
    private Path source, cliEvidence;
    private String origin;
    private Map<String, Object> project;

    @BeforeEach
    void open() throws Exception {
        directory = directory.toRealPath();
        source = Files.createDirectories(directory.resolve("原生根任务 中文项目"));
        cliEvidence = Files.createDirectories(directory.resolve("cli-evidence"));
        Files.writeString(source.resolve("source.txt"), "base\n", StandardCharsets.UTF_8);
        Files.writeString(source.resolve("verify.mjs"), "import assert from 'node:assert/strict'; import {readFileSync} from 'node:fs'; const text=readFileSync('source.txt','utf8'); assert.ok(text==='base\\n'||/^native-root-goal-[a-f0-9-]{36}\\n$/.test(text)); console.log('native root source verified');\n", StandardCharsets.UTF_8);
        git(source, "init", "--initial-branch=main"); git(source, "config", "user.name", "Native Root Fixture");
        git(source, "config", "user.email", "native-root@example.invalid"); git(source, "config", "core.autocrlf", "false");
        git(source, "add", "."); git(source, "commit", "-m", "native root stage input fixture");
        Path data = directory.resolve("data");
        store = new ExecutionStore(mapper, data.toString());
        runtime = new ProcessWorkspaceRuntime(mapper, data.toString(), registry);
        PlanValidator validator = new PlanValidator();
        catalog = new WorkbenchCatalog(store, runtime, validator); catalog.defaults();
        resources = new ResourceManager();
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper);
        queries = new PublicQueryService(store, runtime);
        mvc = MockMvcBuilders.standaloneSetup(new WorkbenchController(store, catalog, engine, runtime, resources, validator, mapper, null, queries),
                new StageInputMcpController(registry, mapper)).setControllerAdvice(new ApiErrors())
            .addFilters(new LocalAccessFilter(DESKTOP_TOKEN, new McpAccessRegistry(), registry)).build();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpWorkers = Executors.newVirtualThreadPerTaskExecutor(); server.setExecutor(httpWorkers);
        server.createContext("/", this::serve); server.start();
        origin = "http://127.0.0.1:" + server.getAddress().getPort(); registry.origin = origin;
        project = post("/api/projects", obj("name", "Native root stage inputs", "path", source.toString()));
        post("/api/memories", obj("projectId", project.get("id"), "kind", "FACT", "content", "native-root-context-evidence", "source", "User fixture source"));
    }

    @AfterEach
    void close() throws Exception {
        if (engine != null) engine.shutdown();
        if (server != null) server.stop(0);
        if (httpWorkers != null) httpWorkers.shutdownNow();
        if (queries != null) queries.close();
        if (store != null) store.close();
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
        assertEquals(3, assertSuccessfulStages(finished, marker, cliEngine).size());
        assertEquals("PASSED", map(finished, "verification").get("status"));
        assertEquals("APPROVED", map(finished, "review").get("status"));
        assertEquals(marker + "\n", Files.readString(Path.of(str(finished, "workspace")).resolve("source.txt"), StandardCharsets.UTF_8));
        assertEquals("base\n", Files.readString(source.resolve("source.txt"), StandardCharsets.UTF_8));
        assertTrue(serverFailures.isEmpty(), serverFailures.toString());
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

    @Test
    void reviewRejectionAndRepairKeepTheirAdditionalEvidenceInTheFrozenStagePrompt() throws Exception {
        String marker = "native-root-goal-" + UUID.randomUUID();
        String taskId = str(createTask("CODEX", "REPAIR", marker), "id");
        post("/api/tasks/" + taskId + "/approve", obj());
        Map<String, Object> finished = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals(1, num(finished, "repairRounds", -1));
        List<Map<String, Object>> stages = assertSuccessfulStages(finished, marker, "CODEX");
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

    private List<Map<String, Object>> assertSuccessfulStages(Map<String, Object> task, String marker, String cliEngine) throws Exception {
        String taskId = str(task, "id");
        assertEquals("LOCAL_PROCESS", engine.workerIdentity().get("deployment"));
        assertNotEquals(ProcessHandle.current().pid(), ((Number) engine.workerIdentity().get("pid")).longValue());
        List<Map<String, Object>> observations = cliObservations();
        assertEquals(store.list("agentRun").size(), observations.size());
        assertEquals(observations.size(), registry.handles.size()); assertEquals(observations.size(), store.list("modelRequest").size());
        Set<String> observedKinds = new LinkedHashSet<>(), stageDigests = new LinkedHashSet<>(), endpoints = new LinkedHashSet<>();
        for (Map<String, Object> observation : observations) {
            Map<String, Object> snapshot = map(observation, "snapshot"), identity = map(snapshot, "identity");
            assertEquals(Set.of("identity", "prompt"), snapshot.keySet()); assertEquals(IDENTITY_FIELDS, identity.keySet());
            String runId = str(identity, "agentRunId"), kind = str(identity, "kind"); observedKinds.add(kind);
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

    private int handleIndex(String endpoint) {
        for (int index = 0; index < registry.handles.size(); index++) if (endpoint.endsWith(registry.handles.get(index).endpoint())) return index;
        throw new AssertionError("The fixture endpoint does not belong to an original stage grant");
    }

    private void assertRevokedAndNoPublishedToken(String taskId) throws Exception {
        String published = mapper.writeValueAsString(obj("task", get("/api/tasks/" + taskId), "requests", store.list("modelRequest"),
            "operations", store.list("operation"), "events", store.events(taskId, 0, 200)));
        for (StageInputMcpRegistry.Handle handle : registry.handles) {
            assertFalse(published.contains(handle.token()));
            HttpRequest request = HttpRequest.newBuilder(URI.create(origin + handle.endpoint())).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + handle.token()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}")).build();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            assertTrue(status == 401 || status == 403, "The completed original claim must revoke its stage grant");
        }
    }

    private List<Map<String, Object>> cliObservations() throws Exception {
        List<Map<String, Object>> observations = new ArrayList<>();
        try (var files = Files.list(cliEvidence)) {
            for (Path file : files.filter(value -> value.getFileName().toString().startsWith("cli-")).toList()) {
                observations.add(mapper.readValue(Files.readAllBytes(file), new TypeReference<>() { }));
            }
        }
        return observations;
    }

    private Map<String, Object> awaitTask(String taskId, Set<String> states) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(150);
        while (System.nanoTime() < deadline) {
            Map<String, Object> current = get("/api/tasks/" + taskId);
            if (states.contains(str(current, "state"))) {
                try { engine.requireExecutionSettled(taskId); return current; }
                catch (ApiException pending) { if (pending.status() != 409) throw pending; }
            } else if (Set.of("FAILED", "UNKNOWN", "WAITING_INPUT", "PAUSED").contains(str(current, "state"))) {
                fail("Unexpected native root state " + current + ", HTTP failures " + serverFailures);
            }
            Thread.sleep(40);
        }
        fail("Native root did not settle, task " + store.get("task", taskId) + ", HTTP failures " + serverFailures);
        return obj();
    }

    private Map<String, Object> post(String path, Map<String, Object> body) throws Exception {
        return exchange(HttpRequest.newBuilder(URI.create(origin + path)).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))));
    }

    private Map<String, Object> get(String path) throws Exception { return exchange(HttpRequest.newBuilder(URI.create(origin + path)).GET()); }

    private Map<String, Object> exchange(HttpRequest.Builder request) throws Exception {
        HttpResponse<byte[]> response = http.send(request.timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + DESKTOP_TOKEN).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, response.statusCode(), new String(response.body(), StandardCharsets.UTF_8));
        return mapper.readValue(response.body(), new TypeReference<>() { });
    }

    private void serve(HttpExchange exchange) {
        try {
            MockHttpServletRequestBuilder request = request(HttpMethod.valueOf(exchange.getRequestMethod()), exchange.getRequestURI())
                .with(value -> { value.setRemoteAddr("127.0.0.1"); return value; }).content(exchange.getRequestBody().readAllBytes());
            exchange.getRequestHeaders().forEach((name, values) -> request.header(name, values.toArray()));
            MvcResult result = mvc.perform(request).andReturn();
            exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
            byte[] body = result.getResponse().getContentAsByteArray();
            exchange.sendResponseHeaders(result.getResponse().getStatus(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) exchange.getResponseBody().write(body);
        } catch (Exception failure) {
            serverFailures.add(failure.toString());
            try { exchange.sendResponseHeaders(500, -1); } catch (Exception ignored) { }
        } finally { exchange.close(); }
    }

    private Path launcher(String cliEngine, String mode) throws Exception {
        boolean windows = System.getProperty("os.name", "").startsWith("Windows");
        Path script = directory.resolve("native-root-" + cliEngine + (windows ? ".ps1" : ".sh"));
        Path java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        List<String> locations = new ArrayList<>();
        for (Class<?> type : List.of(NativeRootStageInputCliFixture.class, ProcessWorkspaceRuntime.class, ObjectMapper.class, JsonFactory.class, JsonProperty.class)) {
            locations.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        }
        String classPath = String.join(File.pathSeparator, locations);
        if (windows) {
            Files.writeString(script, "\uFEFF$ErrorActionPreference = 'Stop'\n& '" + java.toString().replace("'", "''")
                + "' '-Dfile.encoding=UTF-8' -cp '" + classPath.replace("'", "''") + "' dev.agentworkbench.NativeRootStageInputCliFixture '"
                + cliEngine + "' '" + cliEvidence.toString().replace("'", "''") + "' '" + mode + "' @args\nexit $LASTEXITCODE\n", StandardCharsets.UTF_8);
        } else {
            Files.writeString(script, "#!/bin/sh\nexec '" + java.toString().replace("'", "'\\''") + "' '-Dfile.encoding=UTF-8' -cp '"
                + classPath.replace("'", "'\\''") + "' dev.agentworkbench.NativeRootStageInputCliFixture '" + cliEngine + "' '"
                + cliEvidence.toString().replace("'", "'\\''") + "' '" + mode + "' \"$@\"\n", StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        }
        return script;
    }

    private static void git(Path workspace, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git")); command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(workspace.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }

    private static final class CapturingRegistry extends StageInputMcpRegistry {
        private final List<Handle> handles = new CopyOnWriteArrayList<>();
        private final List<Map<String, Object>> identities = new CopyOnWriteArrayList<>();
        private String origin;

        @Override public Handle open(Map<String, Object> identity, Supplier<Map<String, Object>> read, Duration lifetime) {
            Handle handle = super.open(identity, read, lifetime);
            identities.add(new LinkedHashMap<>(identity)); handles.add(handle);
            return handle;
        }

        @Override public String absoluteEndpoint(String id) {
            super.absoluteEndpoint(id);
            return origin + "/api/mcp/stage-input/" + id;
        }
    }
}
