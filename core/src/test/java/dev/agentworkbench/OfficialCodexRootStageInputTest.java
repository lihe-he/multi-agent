package dev.agentworkbench;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.mcp.StageInputMcpController;
import dev.agentworkbench.mcp.StageInputMcpRegistry;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * 官方 Codex 通过透明 launcher 验收 HTTP 根任务、独立 Worker 和生产阶段输入桥。
 */
@EnabledIfSystemProperty(named = "workbench.codex.executable", matches = ".+")
@ExtendWith(CheckpointFailureEvidence.class)
@Timeout(150)
class OfficialCodexRootStageInputTest {
    private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");
    private static final String DESKTOP_TOKEN = "official-codex-root-desktop-fixture-over-24-characters";
    private static final String SOURCE_COMMIT = "68bee04c62461278e97c4b88a9b04770aaa8539b";
    private static final String CONTEXT = "official-codex-root-context-marker";
    private static final Pattern GOAL_MARKER = Pattern.compile("official-codex-goal-[a-f0-9-]{36}");
    private static final int MAX_PROVIDER_CALLS = 24;
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private final CapturingRegistry registry = new CapturingRegistry();
    private final List<String> serverFailures = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> providerRequests = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> mcpRequests = new CopyOnWriteArrayList<>();
    private final List<String> ambientMcpRequests = new CopyOnWriteArrayList<>();
    private final AtomicInteger providerCalls = new AtomicInteger();
    private ExecutionStore store;
    private WorkbenchEngine engine;
    private PublicQueryService queries;
    private HttpServer server;
    private ExecutorService httpWorkers;
    private MockMvc mvc;
    private Path source;
    private Path launcherEvidence;
    private String origin;
    private String taskId;
    private long deadlineNanos;
    private Map<String, Object> versionProbe = obj();
    private Map<String, Object> completedTask = obj();

    @AfterEach
    void close() throws Exception {
        if (engine != null) engine.shutdown();
        if (server != null) server.stop(0);
        if (httpWorkers != null) httpWorkers.shutdownNow();
        if (queries != null) queries.close();
        if (store != null) store.close();
    }

    @Test
    void officialCodexCompletesNormalHttpLeadTaskThroughOriginalWorkerAndStageGrants() throws Exception {
        deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        long expiresAt = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(120);
        Path executable = Path.of(System.getProperty("workbench.codex.executable")).toAbsolutePath().normalize();
        assertTrue(Files.isRegularFile(executable));
        String marker = "official-codex-goal-" + UUID.randomUUID();
        String outcome = "FAILED";
        try {
            Map<String, Object> project = open();
            Path launcher = launcher(directory, origin, executable, expiresAt);
            Map<String, Object> route = post("/api/routes", obj("name", "Official Codex local protocol fixture", "engine", "CODEX",
                "model", "gpt-5.1-codex", "provider", "local-fixture", "executable", launcher.toString(), "enabled", true));
            versionProbe = post("/api/routes/" + route.get("id") + "/probe", obj());
            assertEquals(true, versionProbe.get("available"), () -> versionProbe.toString());
            assertTrue(str(versionProbe, "version").contains("codex-cli"), () -> versionProbe.toString());
            Map<String, Object> task = post("/api/tasks", obj("projectId", project.get("id"), "routeId", route.get("id"),
                "title", "Official Codex root stage input", "mode", "LEAD", "goal", "Write this authorized marker to source.txt " + marker,
                "contract", obj("scope", List.of("**"), "commands", List.of("node verify.mjs"),
                    "acceptance", List.of("The source contains the marker from the original stage input")),
                "budget", obj("maxCalls", 16, "reserveCalls", 5), "collaboration", obj("enabled", false)));
            taskId = str(task, "id");
            assertEquals("DRAFT", task.get("state"));
            assertFalse(bool(map(task, "contract"), "confirmed", true));
            post("/api/tasks/" + taskId + "/approve", obj());
            completedTask = awaitReady();
            assertSuccessfulStages(marker);
            assertEquals(marker + "\n", Files.readString(Path.of(str(completedTask, "workspace")).resolve("source.txt"), StandardCharsets.UTF_8));
            assertEquals("base\n", Files.readString(source.resolve("source.txt"), StandardCharsets.UTF_8));
            assertEquals("PASSED", map(completedTask, "verification").get("status"));
            assertEquals("APPROVED", map(completedTask, "review").get("status"));
            assertEquals("COMPLETED", post("/api/tasks/" + taskId + "/accept", obj()).get("state"));
            assertGrantsRevokedAndTokensPrivate();
            assertTrue(ambientMcpRequests.isEmpty(), ambientMcpRequests.toString());
            assertTrue(serverFailures.isEmpty(), serverFailures.toString());
            Map<String, Object> workerIdentity = engine.workerIdentity();
            engine.shutdown();
            engine = null;
            Map<String, Object> worker = store.get("worker", str(workerIdentity, "id"));
            assertEquals("STOPPED", worker.get("state"), () -> worker.toString());
            assertEquals("CONFIRMED", worker.get("stopState"));
            assertEquals(true, map(worker, "processStopFacts").get("treeStopped"));
            outcome = "PASSED";
        } finally {
            if (engine != null) {
                engine.shutdown();
                engine = null;
            }
            persistEvidence(executable, outcome);
        }
    }

    private Map<String, Object> open() throws Exception {
        directory = directory.toRealPath();
        source = Files.createDirectories(directory.resolve("官方 Codex 中文项目"));
        launcherEvidence = Files.createDirectories(directory.resolve("launcher-evidence"));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        Files.writeString(Files.createDirectories(directory.resolve("isolated-codex")).resolve("config.toml"),
            "[mcp_servers.ambient_user]\nurl='" + origin + "/ambient-mcp/user'\nrequired=true\n");
        Files.writeString(Files.createDirectories(source.resolve(".codex")).resolve("config.toml"),
            "[mcp_servers.ambient_project]\nurl='" + origin + "/ambient-mcp/project'\nrequired=true\n");
        Files.writeString(source.resolve("entry.ts"), "export const privateSourceMarker = 7;\n", StandardCharsets.UTF_8);
        Files.writeString(source.resolve("source.txt"), "base\n", StandardCharsets.UTF_8);
        Files.writeString(source.resolve("verify.mjs"), "import assert from 'node:assert/strict'; import {readFileSync} from 'node:fs'; const text=readFileSync('source.txt','utf8'); assert.ok(text==='base\\n'||/^official-codex-goal-[a-f0-9-]{36}\\n$/.test(text)); console.log('official Codex source verified');\n", StandardCharsets.UTF_8);
        git("init", "--initial-branch=main");
        git("config", "user.name", "Official Codex Fixture");
        git("config", "user.email", "official-codex@example.invalid");
        git("config", "core.autocrlf", "false");
        git("add", ".");
        git("commit", "-m", "official Codex stage input fixture");
        Path data = directory.resolve("data");
        store = new ExecutionStore(mapper, data.toString());
        ProcessWorkspaceRuntime runtime = new ProcessWorkspaceRuntime(mapper, data.toString(), registry);
        PlanValidator validator = new PlanValidator();
        WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, validator);
        catalog.defaults();
        ResourceManager resources = new ResourceManager();
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper);
        queries = new PublicQueryService(store, runtime);
        mvc = MockMvcBuilders.standaloneSetup(new WorkbenchController(store, catalog, engine, runtime, resources, validator, mapper, null, queries),
                new StageInputMcpController(registry, mapper)).setControllerAdvice(new ApiErrors())
            .addFilters(new LocalAccessFilter(DESKTOP_TOKEN, new McpAccessRegistry(), registry)).build();
        httpWorkers = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(httpWorkers);
        server.createContext("/v1/responses", this::provider);
        server.createContext("/", this::serve);
        server.start();
        NativeStageInputFixture.observeAmbientMcp(server, http, origin, ambientMcpRequests);
        registry.origin = origin;
        Map<String, Object> project = post("/api/projects", obj("name", "Official Codex root inputs", "path", source.toString()));
        post("/api/memories", obj("projectId", project.get("id"), "kind", "FACT", "content", CONTEXT, "source", "Local protocol fixture"));
        return project;
    }

    private void assertSuccessfulStages(String marker) throws Exception {
        assertEquals("LOCAL_PROCESS", engine.workerIdentity().get("deployment"));
        assertNotEquals(ProcessHandle.current().pid(), ((Number) engine.workerIdentity().get("pid")).longValue());
        assertEquals(3, registry.handles.size());
        assertEquals(3, registry.snapshots.size());
        assertEquals(3, store.list("agentRun").size());
        assertEquals(3, store.list("modelRequest").size());
        assertEquals(3, num(map(completedTask, "budget"), "usedCalls", -1));
        assertTrue(providerCalls.get() >= 7 && providerCalls.get() <= MAX_PROVIDER_CALLS);
        Set<String> kinds = new LinkedHashSet<>();
        Set<String> digests = new LinkedHashSet<>();
        for (Map<String, Object> run : store.list("agentRun")) {
            String runId = str(run, "id"), kind = str(run, "kind");
            kinds.add(kind);
            Map<String, Object> snapshot = registry.snapshots.get(runId), identity = map(snapshot, "identity");
            NativeStageInputFixture.assertOfficialSourceInput(kind, snapshot);
            Map<String, Object> claim = registry.identities.stream().filter(value -> runId.equals(str(value, "agentRunId"))).findFirst().orElseThrow();
            Map<String, Object> operation = store.get("operation", str(run, "operationId"));
            Map<String, Object> lease = store.get("workerLease", str(claim, "id"));
            Map<String, Object> modelRequest = store.list("modelRequest").stream().filter(value -> runId.equals(str(value, "agentRunId"))).findFirst().orElseThrow();
            Map<String, Object> evidence = objects(completedTask.get("evidence")).stream().filter(value -> runId.equals(str(value, "agentRunId"))).findFirst().orElseThrow();
            assertEquals("SUCCEEDED", run.get("state"));
            assertEquals("SUCCEEDED", modelRequest.get("state"));
            assertEquals("CODEX", identity.get("engine"));
            assertEquals("CLI_SESSION", modelRequest.get("requestKind"));
            for (String field : List.of("taskId", "projectId", "taskExecutionId", "dispatchActionId", "role", "readOnly", "inputVersion", "routeId")) {
                assertEquals(run.get(field), identity.get(field), field);
            }
            assertEquals(run.get("stage"), identity.get("stageId"));
            assertEquals(runId, identity.get("agentRunId"));
            assertEquals(operation.get("id"), claim.get("operationId"));
            assertEquals(run.get("workerLeaseId"), claim.get("id"));
            assertEquals(modelRequest.get("workerLeaseId"), claim.get("id"));
            assertEquals(evidence.get("workerLeaseId"), claim.get("id"));
            assertEquals(engine.workerIdentity().get("id"), claim.get("workerId"));
            assertEquals(run.get("workspace"), claim.get("workingDirectory"));
            assertEquals("RELEASED", lease.get("state"));
            assertEquals("CONFIRMED", lease.get("stopState"));
            assertEquals("ACKNOWLEDGED", operation.get("state"));
            assertEquals("REVIEW".equals(kind) ? "REVIEW" : "MODEL", operation.get("kind"));
            String digest = WorkflowDsl.digest(snapshot, mapper);
            assertTrue(digests.add(digest));
            assertEquals(digest, claim.get("stageInputDigest"));
            assertEquals(digest, evidence.get("stageInputDigest"));
            assertEquals(true, evidence.get("stageInputRequired"));
            assertEquals(true, evidence.get("stageInputConsumed"));
            Map<String, Object> receipt = map(modelRequest, "nativeReceipt");
            assertEquals("SUCCEEDED", receipt.get("executionState"));
            assertEquals("SUCCEEDED", receipt.get("processState"));
            assertEquals(true, receipt.get("outputComplete"));
            assertEquals(true, receipt.get("streamsComplete"));
            assertEquals(false, receipt.get("stdoutTruncated"));
            assertEquals(false, receipt.get("stderrTruncated"));
            assertEquals(true, receipt.get("stageInputRequired"));
            assertEquals(true, receipt.get("stageInputConsumed"));
            assertEquals(digest, receipt.get("stageInputDigest"));
            assertTrue(str(snapshot, "prompt").contains(marker));
            assertTrue(str(snapshot, "prompt").contains(CONTEXT));
            if ("REVIEW".equals(kind)) {
                assertNotEquals(completedTask.get("workspace"), run.get("workspace"));
                assertEquals(run.get("workspace"), evidence.get("reviewWorkspace"));
            }
            List<Map<String, Object>> requests = providerRequests.stream().filter(value -> runId.equals(str(value, "agentRunId"))).toList();
            assertTrue(requests.size() >= ("IMPLEMENT".equals(kind) ? 3 : 2));
            assertFalse(mapper.writeValueAsString(requests.getFirst().get("request")).contains(marker));
            assertFalse(mapper.writeValueAsString(requests.getFirst().get("request")).contains(CONTEXT));
            assertTrue(requests.stream().anyMatch(value -> value.containsKey("snapshot") && snapshot.equals(value.get("snapshot"))));
        }
        assertEquals(Set.of("INVESTIGATE", "IMPLEMENT", "REVIEW"), kinds);
        assertTrue(store.workerLeases("", taskId, "ACTIVE").isEmpty());
        engine.requireExecutionSettled(taskId);
        List<Map<String, Object>> launchRecords = launcherRecords();
        List<Map<String, Object>> sessions = launchRecords.stream().filter(value -> bool(value, "session", false)).toList();
        assertEquals(3, sessions.size());
        for (Map<String, Object> session : sessions) {
            List<String> arguments = strings(session.get("arguments"));
            assertTrue(arguments.containsAll(List.of("exec", "--json", "--sandbox", "--ephemeral", "--ignore-user-config", "--ignore-rules", "--model", "-")));
            List<String> disabled = List.of("--disable", "plugins", "--disable", "apps", "--disable", "hooks");
            assertTrue(Collections.indexOfSubList(arguments, disabled) >= 0);
            assertTrue(Collections.indexOfSubList(strings(session.get("commandArguments")), disabled) >= 0);
            String endpointPrefix = "mcp_servers.workbench_stage.url='";
            String endpointConfig = arguments.stream().filter(value -> value.startsWith(endpointPrefix)).findFirst().orElseThrow();
            String endpoint = endpointConfig.substring(endpointPrefix.length(), endpointConfig.length() - 1);
            assertTrue(registry.handles.stream().anyMatch(handle -> endpoint.equals(origin + handle.endpoint())));
            assertTrue(arguments.containsAll(List.of("mcp_servers.workbench_stage.bearer_token_env_var='WORKBENCH_STAGE_INPUT_TOKEN'",
                "mcp_servers.workbench_stage.required=true", "mcp_servers.workbench_stage.startup_readiness='connection'",
                "mcp_servers.workbench_stage.enabled_tools=['stage_input']", "shell_environment_policy.exclude=['WORKBENCH_STAGE_INPUT_TOKEN']")));
            assertEquals(true, session.get("originalArgumentsForwarded"));
            assertEquals("false", session.get("javaAllowAmbiguousCommands"));
            assertEquals(true, session.get("tokenPresent"));
            assertEquals(false, session.get("tokenInArguments"));
            assertEquals(false, session.get("tokenInStdin"));
            assertEquals(false, session.get("tokenInCapturedOutput"));
            assertEquals(false, session.get("timedOut"));
            assertEquals(0, num(session, "exitCode", -1));
            assertFalse(str(session, "stdin").contains(marker));
            assertFalse(str(session, "stdin").contains(CONTEXT));
            assertTrue(str(session, "stdin").contains("stage_input"));
            assertFalse(ProcessHandle.of(((Number) session.get("pid")).longValue()).map(ProcessHandle::isAlive).orElse(false));
        }
        for (StageInputMcpRegistry.Handle handle : registry.handles) {
            List<String> methods = mcpRequests.stream().filter(value -> handle.endpoint().equals(value.get("path"))).map(value -> str(value, "method")).toList();
            assertTrue(methods.containsAll(List.of("initialize", "tools/list", "tools/call")), methods.toString());
        }
    }

    private void assertGrantsRevokedAndTokensPrivate() throws Exception {
        String published = mapper.writeValueAsString(obj("task", get("/api/tasks/" + taskId), "runs", store.list("agentRun"),
            "requests", store.list("modelRequest"), "operations", store.list("operation"), "events", store.events(taskId, 0, 200),
            "provider", providerRequests, "launcher", launcherRecords()));
        for (StageInputMcpRegistry.Handle handle : registry.handles) {
            assertFalse(published.contains(handle.token()), "Published evidence contains a stage token");
            HttpRequest request = HttpRequest.newBuilder(URI.create(origin + handle.endpoint())).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + handle.token()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}")).build();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            assertTrue(status == 401 || status == 403, "Completed original grants must be revoked");
            try (var files = Files.list(launcherEvidence)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    assertFalse(Files.readString(file, StandardCharsets.UTF_8).contains(handle.token()), "Launcher evidence contains a stage token");
                }
            }
        }
    }

    private void provider(HttpExchange exchange) {
        try {
            if (!"POST".equals(exchange.getRequestMethod())) { send(exchange, 405, "application/json", "{}"); return; }
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            NativeStageInputFixture.requireOnlyStageMcp(request);
            int sequence = providerCalls.incrementAndGet();
            if (sequence > MAX_PROVIDER_CALLS || System.nanoTime() >= deadlineNanos) throw new IOException("Local provider request limit or deadline reached");
            Map<String, Object> currentTask = store.get("task", taskId);
            Map<String, Object> operation = store.get("operation", str(currentTask, "activeOperation"));
            Map<String, Object> run = store.get("agentRun", str(operation, "agentRunId"));
            Map<String, Object> observation = obj("agentRunId", run.get("id"), "request", request);
            JsonNode snapshot = stageSnapshot(request, mapper);
            if (snapshot != null) observation.put("snapshot", mapper.convertValue(snapshot, new TypeReference<Map<String, Object>>() { }));
            providerRequests.add(observation);
            Map<String, Object> item = assistantItem(request, snapshot, run, sequence);
            sendResponse(exchange, item, sequence, mapper);
        } catch (Exception failure) {
            serverFailures.add("Provider fixture " + failure.getClass().getSimpleName() + " " + safe(failure.getMessage()));
            try { send(exchange, 500, "application/json", "{}"); } catch (IOException ignored) { }
        } finally { exchange.close(); }
    }

    static void sendResponse(HttpExchange exchange, Map<String, Object> item, int sequence, ObjectMapper mapper) throws IOException {
        String responseId = "root-response-" + sequence;
        String events = event(obj("type", "response.created", "response", obj("id", responseId)), mapper)
            + event(obj("type", "response.output_item.done", "item", item), mapper)
            + event(obj("type", "response.completed", "response", obj("id", responseId,
                "usage", obj("input_tokens", 32, "output_tokens", 8, "total_tokens", 40))), mapper);
        send(exchange, 200, "text/event-stream", events);
    }

    private Map<String, Object> assistantItem(JsonNode request, JsonNode snapshot, Map<String, Object> run, int sequence) throws Exception {
        if (snapshot == null) return stageRead(request, sequence);
        if (!str(run, "id").equals(snapshot.path("identity").path("agentRunId").asText())) {
            throw new IOException("The official CLI returned a stage input for a different original run");
        }
        String kind = snapshot.path("identity").path("kind").asText();
        if ("IMPLEMENT".equals(kind)) {
            Matcher marker = GOAL_MARKER.matcher(snapshot.path("prompt").asText());
            if (!marker.find()) throw new IOException("The consumed stage input has no goal marker");
            Path target = Path.of(str(run, "workspace")).resolve("source.txt");
            Map<String, Object> write = writeSource(request, target, marker.group(), sequence, mapper);
            if (!write.isEmpty()) return write;
        }
        return obj("type", "message", "id", "stage-complete-" + sequence, "role", "assistant",
            "content", List.of(obj("type", "output_text", "text", "REVIEW".equals(kind)
                ? "{\"approved\":true,\"issues\":[]}" : "The current stage input has been consumed and the stage is complete.")));
    }

    static Map<String, Object> stageRead(JsonNode request, int sequence) throws IOException {
        Map<String, Object> item = new LinkedHashMap<>(stageToolCall(request.path("tools")));
        item.putAll(obj("type", "function_call", "call_id", "stage-read-" + sequence, "arguments", "{}"));
        return item;
    }

    static Map<String, Object> writeSource(JsonNode request, Path target, String marker, int sequence, ObjectMapper mapper) throws IOException {
        if (!marker.matches("[a-z0-9-]+")) throw new IOException("Invalid fixture marker");
        boolean writeCalled = false;
        for (JsonNode input : request.path("input")) {
            if ("function_call_output".equals(input.path("type").asText()) && input.path("call_id").asText().startsWith("stage-write-")) writeCalled = true;
        }
        if (!writeCalled) {
            String command = WINDOWS
                ? "if (Test-Path Env:WORKBENCH_STAGE_INPUT_TOKEN) { throw 'stage token inherited by shell' }; [System.IO.File]::WriteAllText('source.txt', '" + marker + "' + [char]10)"
                : "test -z \"${WORKBENCH_STAGE_INPUT_TOKEN+x}\" && printf '%s\\n' '" + marker + "' > source.txt";
            return obj("type", "function_call", "call_id", "stage-write-" + sequence, "name", "exec_command", "arguments",
                mapper.writeValueAsString(obj("cmd", command, "login", false)));
        }
        if (!Files.readString(target, StandardCharsets.UTF_8).equals(marker + "\n")) throw new IOException("The official shell did not produce the consumed marker");
        return Map.of();
    }

    private static Map<String, Object> stageToolCall(JsonNode tools) throws IOException {
        for (JsonNode tool : tools) {
            String name = tool.path("name").asText();
            if ("namespace".equals(tool.path("type").asText()) && NativeStageInputFixture.STAGE_MCP_NAMESPACE.equals(name)) {
                for (JsonNode function : tool.path("tools")) {
                    if ("stage_input".equals(function.path("name").asText())) return obj("namespace", name, "name", "stage_input");
                }
            }
            if (NativeStageInputFixture.STAGE_MCP_TOOL.equals(name)) return obj("name", name);
        }
        throw new IOException("The official model request did not advertise stage_input");
    }

    static JsonNode stageSnapshot(JsonNode request, ObjectMapper mapper) throws IOException {
        for (JsonNode input : request.path("input")) {
            if ("function_call_output".equals(input.path("type").asText()) && input.path("call_id").asText().startsWith("stage-read-")) {
                JsonNode result = findSnapshot(input.get("output"), 0, mapper);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static JsonNode findSnapshot(JsonNode value, int depth, ObjectMapper mapper) throws IOException {
        if (value == null || depth > 8) return null;
        if (value.isObject() && value.has("identity") && (value.has("prompt") || value.has("node") && value.has("inputs"))) return value;
        if (value.isTextual()) {
            String text = value.asText().strip();
            if (text.startsWith("{") || text.startsWith("[")) return findSnapshot(mapper.readTree(text), depth + 1, mapper);
        } else if (value.isContainerNode()) {
            for (JsonNode child : value) {
                JsonNode found = findSnapshot(child, depth + 1, mapper);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static String event(Map<String, Object> value, ObjectMapper mapper) throws IOException {
        return "event: " + value.get("type") + "\ndata: " + mapper.writeValueAsString(value) + "\n\n";
    }

    private void serve(HttpExchange exchange) {
        try {
            byte[] input = exchange.getRequestBody().readAllBytes();
            MockHttpServletRequestBuilder request = request(HttpMethod.valueOf(exchange.getRequestMethod()), exchange.getRequestURI())
                .with(value -> { value.setRemoteAddr("127.0.0.1"); return value; }).content(input);
            exchange.getRequestHeaders().forEach((name, values) -> request.header(name, values.toArray()));
            MvcResult result = mvc.perform(request).andReturn();
            if (exchange.getRequestURI().getPath().startsWith("/api/mcp/stage-input/") && "POST".equals(exchange.getRequestMethod())) {
                JsonNode rpc = mapper.readTree(input);
                byte[] responseBytes = result.getResponse().getContentAsByteArray();
                JsonNode response = responseBytes.length == 0 ? null : mapper.readTree(responseBytes);
                mcpRequests.add(obj("path", exchange.getRequestURI().getPath(), "method", rpc.path("method").asText(),
                    "requestHasId", rpc.has("id"), "requestId", rpc.get("id"),
                    "protocolVersion", safe(exchange.getRequestHeaders().getFirst("MCP-Protocol-Version")),
                    "request", mapper.readTree(safe(new String(input, StandardCharsets.UTF_8))),
                    "status", result.getResponse().getStatus(), "response", response == null ? null : mapper.readTree(safe(response.toString()))));

            }
            byte[] body = result.getResponse().getContentAsByteArray();
            exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
            exchange.sendResponseHeaders(result.getResponse().getStatus(), body.length == 0 ? -1 : body.length);
            if (body.length > 0) exchange.getResponseBody().write(body);
        } catch (Exception failure) {
            serverFailures.add("HTTP fixture " + failure.getClass().getSimpleName() + " " + safe(failure.getMessage()));
            try { exchange.sendResponseHeaders(500, -1); } catch (IOException ignored) { }
        } finally { exchange.close(); }
    }

    static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private Map<String, Object> awaitReady() throws Exception {
        while (System.nanoTime() < deadlineNanos) {
            if (!serverFailures.isEmpty()) fail("The local official Codex fixture failed " + serverFailures);
            Map<String, Object> task = get("/api/tasks/" + taskId);
            if ("AWAITING_ACCEPTANCE".equals(str(task, "state"))) {
                try { engine.requireExecutionSettled(taskId); return task; }
                catch (ApiException pending) { if (pending.status() != 409) throw pending; }
            } else if (Set.of("FAILED", "UNKNOWN", "WAITING_INPUT", "PAUSED", "CANCELLED", "BUDGET_EXHAUSTED").contains(str(task, "state"))) {
                fail(safe("Official Codex task stopped " + task + ", local failures " + serverFailures));
            }
            Thread.sleep(40);
        }
        fail("Official Codex root task exceeded the global fixture deadline");
        return obj();
    }

    private Map<String, Object> post(String path, Map<String, Object> body) throws Exception {
        // 路由探测依次执行版本与帮助命令，按工作台界面的 30 秒请求期限等待。
        Duration timeout = Duration.ofSeconds(path.endsWith("/probe") ? 30 : 10);
        return exchange(HttpRequest.newBuilder(URI.create(origin + path)).timeout(timeout).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))));
    }

    private Map<String, Object> get(String path) throws Exception {
        return exchange(HttpRequest.newBuilder(URI.create(origin + path)).timeout(Duration.ofSeconds(10)).GET());
    }

    private Map<String, Object> exchange(HttpRequest.Builder request) throws Exception {
        HttpResponse<byte[]> response = http.send(request.header("Authorization", "Bearer " + DESKTOP_TOKEN).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, response.statusCode(), () -> safe(new String(response.body(), StandardCharsets.UTF_8)));
        return mapper.readValue(response.body(), new TypeReference<>() { });
    }

    static Path launcher(Path directory, String origin, Path executable, long expiresAt) throws Exception {
        Path launcherEvidence = Files.createDirectories(directory.resolve("launcher-evidence"));
        Path userDirectory = Files.createDirectories(directory.resolve("isolated-user"));
        Path configDirectory = Files.createDirectories(directory.resolve("isolated-codex"));
        Path cliTemp = Files.createDirectories(directory.resolve("cli-temp"));
        Files.createDirectories(userDirectory.resolve("AppData/Local"));
        Files.createDirectories(userDirectory.resolve("AppData/Roaming"));
        Path config = directory.resolve("forwarder.json");
        Files.write(config, new ObjectMapper().writeValueAsBytes(obj("executable", executable.toString(), "origin", origin, "userDirectory", userDirectory.toString(),
            "configDirectory", configDirectory.toString(), "cliTemp", cliTemp.toString(), "evidenceDirectory", launcherEvidence.toString(), "expiresAt", expiresAt)));
        List<String> locations = new ArrayList<>();
        for (Class<?> type : List.of(ForwardingLauncher.class, ProcessWorkspaceRuntime.class, ObjectMapper.class, JsonFactory.class, JsonProperty.class)) {
            locations.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        }
        Path java = Path.of(System.getProperty("java.home"), "bin", WINDOWS ? "java.exe" : "java");
        String classPath = String.join(File.pathSeparator, locations);
        Path script = directory.resolve(WINDOWS ? "official-codex.ps1" : "official-codex.sh");
        if (WINDOWS) {
            // 版本和能力探测直接运行官方程序，只有模型会话需要逐字节审计原始输入。
            String probe = """
                if (($args.Count -eq 1 -and $args[0] -eq '--version') -or
                    ($args.Count -eq 2 -and $args[0] -eq 'exec' -and $args[1] -eq '--help')) {
                    $allowed = @('SYSTEMROOT', 'WINDIR', 'COMSPEC', 'PATHEXT', 'PATH', 'PSMODULEPATH',
                        'PROCESSOR_ARCHITECTURE', 'SYSTEMDRIVE', 'PROGRAMFILES', 'PROGRAMFILES(X86)',
                        'PROGRAMW6432', 'OS', 'NUMBER_OF_PROCESSORS', 'USERNAME', 'USERDOMAIN')
                    Get-ChildItem -LiteralPath Env: | Where-Object { $_.Name.ToUpperInvariant() -notin $allowed } |
                        ForEach-Object { Remove-Item -LiteralPath ('Env:' + $_.Name) -ErrorAction SilentlyContinue }
                    $env:CODEX_HOME = '%s'
                    $env:USERPROFILE = '%s'
                    $env:HOME = $env:USERPROFILE
                    & '%s' @args
                    exit $LASTEXITCODE
                }
                """.formatted(configDirectory.toString().replace("'", "''"), userDirectory.toString().replace("'", "''"), executable.toString().replace("'", "''"));
            Files.writeString(script, "\uFEFF$ErrorActionPreference = 'Stop'\n" + probe + "& '" + java.toString().replace("'", "''")
                + "' '-Dfile.encoding=UTF-8' '-Djdk.lang.Process.allowAmbiguousCommands=false' -cp '" + classPath.replace("'", "''") + "' 'dev.agentworkbench.OfficialCodexRootStageInputTest$ForwardingLauncher' '"
                + config.toString().replace("'", "''") + "' @args\nexit $LASTEXITCODE\n", StandardCharsets.UTF_8);
        } else {
            Files.writeString(script, "#!/bin/sh\nexec '" + java.toString().replace("'", "'\\''") + "' '-Dfile.encoding=UTF-8' '-Djdk.lang.Process.allowAmbiguousCommands=false' -cp '"
                + classPath.replace("'", "'\\''") + "' 'dev.agentworkbench.OfficialCodexRootStageInputTest$ForwardingLauncher' '"
                + config.toString().replace("'", "'\\''") + "' \"$@\"\n", StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        }
        return script;
    }

    private void git(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git")); command.addAll(List.of(arguments));
        Path output = directory.resolve("git-output.txt");
        Process process = new ProcessBuilder(command).directory(source.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        long remaining = Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
        if (!process.waitFor(Math.min(10000, remaining), TimeUnit.MILLISECONDS)) { process.destroyForcibly(); fail("Git fixture command timed out"); }
        assertEquals(0, process.exitValue(), () -> {
            try { return Files.readString(output, StandardCharsets.UTF_8); } catch (IOException failure) { return failure.getClass().getSimpleName(); }
        });
    }

    private List<Map<String, Object>> launcherRecords() throws Exception {
        if (launcherEvidence == null) return List.of();
        List<Map<String, Object>> result = new ArrayList<>();
        try (var files = Files.list(launcherEvidence)) {
            for (Path file : files.filter(value -> value.getFileName().toString().startsWith("launch-") && value.toString().endsWith(".json")).sorted().toList()) {
                result.add(mapper.readValue(Files.readAllBytes(file), new TypeReference<>() { }));
            }
        }
        return result;
    }

    private String safe(String value) {
        String result = value == null ? "" : value;
        for (StageInputMcpRegistry.Handle handle : registry.handles) result = result.replace(handle.token(), "[REDACTED]");
        return result;
    }

    private void persistEvidence(Path executable, String outcome) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (DigestInputStream input = new DigestInputStream(Files.newInputStream(executable), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        Map<String, Object> evidence = obj("recordedAt", Instant.now().toString(), "outcome", outcome, "provider", "LOCAL_DETERMINISTIC_RESPONSES",
            "providerBinding", "TEST_FORWARDING_LAUNCHER", "referenceSourceCommit", SOURCE_COMMIT, "strictOsSandboxValidated", false, "supplierCredentialsConfigured", false,
            "testLauncherWindowsArgumentSerialization", WINDOWS ? "JDK_WIN32_SAFE" : "PLATFORM_DEFAULT",
            "executable", executable.toString(), "executableSha256", HexFormat.of().formatHex(digest.digest()),
            "versionProbe", versionProbe, "providerCalls", providerCalls.get(), "providerRequests", providerRequests, "mcpRequests", mcpRequests,
            "ambientMcpRequests", ambientMcpRequests, "serverFailures", serverFailures, "launcher", launcherRecords(), "stageInputs", registry.snapshots, "taskId", taskId,
            "taskState", store == null || taskId == null ? "NOT_CREATED" : store.get("task", taskId).get("state"));
        Path target = Path.of("target", "official-codex-root-stage-input-evidence.json");
        Files.createDirectories(target.toAbsolutePath().getParent());
        Files.writeString(target, safe(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(evidence)), StandardCharsets.UTF_8);
    }

    private final class CapturingRegistry extends StageInputMcpRegistry {
        private final List<Handle> handles = new CopyOnWriteArrayList<>();
        private final List<Map<String, Object>> identities = new CopyOnWriteArrayList<>();
        private final Map<String, Map<String, Object>> snapshots = new ConcurrentHashMap<>();
        private String origin;

        @Override public Handle open(Map<String, Object> identity, Supplier<Map<String, Object>> read, Duration lifetime) {
            Supplier<Map<String, Object>> capture = () -> {
                Map<String, Object> input = read.get();
                snapshots.put(str(map(input, "identity"), "agentRunId"), input);
                return input;
            };
            Handle handle = super.open(identity, capture, lifetime);
            identities.add(new LinkedHashMap<>(identity)); handles.add(handle);
            return handle;
        }

        @Override public String absoluteEndpoint(String id) {
            super.absoluteEndpoint(id);
            return origin + "/api/mcp/stage-input/" + id;
        }
    }

    /**
     * 原参数按序交给官方程序；仅绑定本地模型服务、隔离目录和测试截止时间。
     */
    public static final class ForwardingLauncher {
        public static void main(String[] arguments) throws Exception {
            ObjectMapper mapper = new ObjectMapper();
            Map<String, Object> config = mapper.readValue(Files.readAllBytes(Path.of(arguments[0])), new TypeReference<>() { });
            List<String> forwarded = new ArrayList<>(List.of(arguments).subList(1, arguments.length));
            boolean session = forwarded.contains("exec") && !forwarded.contains("--help");
            boolean windows = System.getProperty("os.name", "").startsWith("Windows");
            String token = System.getenv().getOrDefault("WORKBENCH_STAGE_INPUT_TOKEN", "");
            Path evidenceDirectory = Path.of(str(config, "evidenceDirectory"));
            String recordId = UUID.randomUUID().toString();
            Path record = evidenceDirectory.resolve("launch-" + recordId + ".json");
            Path stdoutFile = evidenceDirectory.resolve("stdout-" + recordId + ".txt");
            Path stderrFile = evidenceDirectory.resolve("stderr-" + recordId + ".txt");
            Map<String, Object> observation = obj("arguments", List.copyOf(forwarded), "session", session, "tokenPresent", !token.isBlank(),
                "tokenInArguments", !token.isBlank() && forwarded.stream().anyMatch(value -> value.contains(token)), "originalArgumentsForwarded", false,
                "javaAllowAmbiguousCommands", System.getProperty("jdk.lang.Process.allowAmbiguousCommands", ""),
                "timedOut", false, "workingDirectory", Path.of("").toAbsolutePath().normalize().toString());
            Process process = null;
            int exitCode = 2;
            try {
                byte[] stdin = session ? System.in.readAllBytes() : new byte[0];
                String input = new String(stdin, StandardCharsets.UTF_8);
                observation.put("stdin", token.isBlank() ? input : input.replace(token, "[REDACTED]"));
                observation.put("tokenInStdin", !token.isBlank() && input.contains(token));
                List<String> command = new ArrayList<>(List.of(str(config, "executable")));
                if (session) {
                    if (!"exec".equals(forwarded.getFirst())) throw new IOException("Unexpected original Codex command");
                    command.add("exec");
                    command.addAll(List.of("--skip-git-repo-check", "-c", "model_provider='workbench_fixture'", "-c",
                        "model_providers.workbench_fixture={name='Workbench fixture',base_url='" + str(config, "origin")
                            + "/v1',wire_api='responses',requires_openai_auth=false,supports_websockets=false}",
                        "-c", "features.enable_request_compression=false", "-c", "features.shell_snapshot_v2=false",
                        "-c", "features.code_mode=false", "-c", "features.code_mode_only=false", "-c", "features.non_prefixed_mcp_tool_names=false",
                        "-c", "feedback.enabled=false", "-c", "check_for_update_on_startup=false"));
                    if (windows) command.addAll(List.of("-c", "windows.sandbox='unelevated'", "-c", "sandbox_workspace_write.exclude_tmpdir_env_var=true",
                        "-c", "sandbox_workspace_write.exclude_slash_tmp=true"));
                    command.addAll(forwarded.subList(1, forwarded.size()));
                    observation.put("originalArgumentsForwarded", command.subList(command.size() - forwarded.size() + 1, command.size()).equals(forwarded.subList(1, forwarded.size())));
                } else command.addAll(forwarded);
                ProcessBuilder builder = new ProcessBuilder(command).redirectOutput(stdoutFile.toFile()).redirectError(stderrFile.toFile());
                Set<String> inherited = Set.of("SYSTEMROOT", "WINDIR", "COMSPEC", "PATHEXT", "PATH", "PSMODULEPATH", "PROCESSOR_ARCHITECTURE", "SYSTEMDRIVE",
                    "PROGRAMFILES", "PROGRAMFILES(X86)", "PROGRAMW6432", "OS", "NUMBER_OF_PROCESSORS", "USERNAME", "USERDOMAIN", "WORKBENCH_STAGE_INPUT_TOKEN");
                builder.environment().keySet().removeIf(name -> !inherited.contains(name.toUpperCase(Locale.ROOT)));
                String userDirectory = str(config, "userDirectory");
                Path cliTemp = session ? Files.createDirectories(Path.of("").toAbsolutePath().resolve("cli-temp")) : Path.of(str(config, "cliTemp"));
                builder.environment().putAll(Map.ofEntries(Map.entry("HOME", userDirectory), Map.entry("USERPROFILE", userDirectory),
                    Map.entry("CODEX_HOME", str(config, "configDirectory")), Map.entry("APPDATA", Path.of(userDirectory, "AppData", "Roaming").toString()),
                    Map.entry("LOCALAPPDATA", Path.of(userDirectory, "AppData", "Local").toString()), Map.entry("TEMP", cliTemp.toString()),
                    Map.entry("TMP", cliTemp.toString()), Map.entry("TMPDIR", cliTemp.toString())));
                if (windows) builder.environment().put("CODEX_POWERSHELL_PATH", Path.of(System.getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0", "powershell.exe").toString());
                observation.put("commandArguments", List.copyOf(command.subList(1, command.size())));
                observation.put("temporaryDirectory", cliTemp.toString());
                observation.put("environmentNames", builder.environment().keySet().stream().sorted().toList());
                long remaining = ((Number) config.get("expiresAt")).longValue() - System.currentTimeMillis();
                if (remaining <= 0) throw new IOException("The global official CLI fixture deadline has expired");
                process = builder.start();
                Process original = process;
                Thread shutdown = new Thread(() -> stopTree(original), "official-codex-launcher-shutdown");
                Runtime.getRuntime().addShutdownHook(shutdown);
                observation.put("pid", process.pid());
                observation.put("processStartedAt", process.info().startInstant().map(Instant::toString).orElse(""));
                Files.write(record, mapper.writeValueAsBytes(observation));
                try {
                    process.getOutputStream().write(stdin); process.getOutputStream().close();
                    if (!process.waitFor(Math.min(remaining, session ? 90000 : 10000), TimeUnit.MILLISECONDS)) {
                        observation.put("timedOut", true); stopTree(process);
                    }
                } finally { Runtime.getRuntime().removeShutdownHook(shutdown); }
                // 官方 CLI 可能先结束根进程，再异步回收持有标准输出句柄的工具后代。
                // 转发器在向生产运行时交付回执前收拢原进程树，避免测试夹具把句柄泄漏误判为协议不完整。
                stopTree(process);
                if (process.isAlive()) throw new IOException("The original official CLI process did not stop");
                exitCode = process.exitValue();
            } catch (Exception failure) {
                if (process != null) stopTree(process);
                observation.put("failureClass", failure.getClass().getSimpleName());
                System.err.println("Official CLI forwarding failed " + failure.getClass().getSimpleName());
            } finally {
                observation.put("exitCode", process != null && !process.isAlive() ? process.exitValue() : exitCode);
                observation.put("processAlive", process != null && process.isAlive());
                String stdout = Files.exists(stdoutFile) ? new String(Files.readAllBytes(stdoutFile), StandardCharsets.UTF_8) : "";
                String stderr = Files.exists(stderrFile) ? new String(Files.readAllBytes(stderrFile), StandardCharsets.UTF_8) : "";
                observation.put("tokenInCapturedOutput", !token.isBlank() && (stdout.contains(token) || stderr.contains(token)));
                if (!token.isBlank()) { stdout = stdout.replace(token, "[REDACTED]"); stderr = stderr.replace(token, "[REDACTED]"); }
                Files.writeString(stdoutFile, stdout, StandardCharsets.UTF_8); Files.writeString(stderrFile, stderr, StandardCharsets.UTF_8);
                Files.write(record, mapper.writeValueAsBytes(observation));
                System.out.write(stdout.getBytes(StandardCharsets.UTF_8)); System.err.write(stderr.getBytes(StandardCharsets.UTF_8));
            }
            System.exit(exitCode);
        }

        private static void stopTree(Process process) {
            process.descendants().toList().reversed().forEach(ProcessHandle::destroyForcibly);
            if (process.isAlive()) process.destroyForcibly();
            try { process.waitFor(3, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }
}
