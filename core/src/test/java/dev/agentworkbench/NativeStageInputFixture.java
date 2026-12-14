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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * 普通根任务与 Workflow 通过同一个本机 HTTP 入口驱动独立 Worker 和原生 CLI 夹具。
 */
abstract class NativeStageInputFixture {
    private static final String DESKTOP_TOKEN = "native-root-stage-input-desktop-token-over-24-characters";
    static final String STAGE_MCP_NAMESPACE = "mcp__workbench_stage";
    static final String STAGE_MCP_TOOL = STAGE_MCP_NAMESPACE + "__stage_input";
    private Path fixtureDirectory;
    final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    CapturingRegistry registry = new CapturingRegistry();
    ResourceManager resources = new ResourceManager();
    final List<String> serverFailures = new CopyOnWriteArrayList<>();
    ExecutionStore store;
    WorkbenchCatalog catalog;
    WorkbenchEngine engine;
    private PublicQueryService queries;
    HttpServer server;
    private ExecutorService httpWorkers;
    private MockMvc mvc;
    Path source;
    Path cliEvidence;
    String origin;
    Map<String, Object> project;

    void openRootFixture(Path testDirectory, String verificationScript, boolean sourceConfigured) throws Exception {
        prepareNativeProject(testDirectory, verificationScript, "");
        openConfiguredRootCore(sourceConfigured);
        registerNativeProject();
    }

    void openFixture(Path testDirectory, String verificationScript, String projectRule) throws Exception {
        prepareNativeProject(testDirectory, verificationScript, projectRule);
        startNativeCore();
        registerNativeProject();
    }

    /**
     * 用原数据目录恢复核心和独立 Worker。旧授权只保留测试记录，新的注册表从空授权开始。
     */
    void restartSourceFixture() throws Exception {
        close();
        CapturingRegistry previous = registry;
        registry = new CapturingRegistry();
        registry.handles.addAll(previous.handles);
        registry.identities.addAll(previous.identities);
        resources = new ResourceManager();
        openConfiguredRootCore(true);
        engine.recover();
    }

    private void openConfiguredRootCore(boolean sourceConfigured) throws Exception {
        Map<String, String> previousProperties = new LinkedHashMap<>();
        try {
            SourceEngineRoundtrip.configureSourceRuntime(fixtureDirectory, sourceConfigured, previousProperties);
            startNativeCore();
        } finally {
            previousProperties.forEach((name, value) -> {
                if (value == null) System.clearProperty(name);
                else System.setProperty(name, value);
            });
        }
    }

    private void prepareNativeProject(Path testDirectory, String verificationScript, String projectRule) throws Exception {
        fixtureDirectory = testDirectory.toRealPath();
        source = Files.createDirectories(fixtureDirectory.resolve("原生根任务 中文项目"));
        cliEvidence = Files.createDirectories(fixtureDirectory.resolve("cli-evidence"));
        Files.writeString(source.resolve("source.txt"), "base\n", StandardCharsets.UTF_8);
        Files.writeString(source.resolve("verify.mjs"), verificationScript, StandardCharsets.UTF_8);
        if (!projectRule.isBlank()) Files.writeString(source.resolve("AGENTS.md"), projectRule, StandardCharsets.UTF_8);
        prepareProjectFiles();
        git(source, "init", "--initial-branch=main"); git(source, "config", "user.name", "Native Root Fixture");
        git(source, "config", "user.email", "native-root@example.invalid"); git(source, "config", "core.autocrlf", "false");
        git(source, "add", "."); git(source, "commit", "-m", "native root stage input fixture");
    }

    private void startNativeCore() throws Exception {
        Path data = fixtureDirectory.resolve("data");
        store = new ExecutionStore(mapper, data.toString());
        ProcessWorkspaceRuntime runtime = new ProcessWorkspaceRuntime(mapper, data.toString(), registry);
        PlanValidator validator = new PlanValidator();
        catalog = new WorkbenchCatalog(store, runtime, validator); catalog.defaults();
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper);
        queries = new PublicQueryService(store, runtime);
        mvc = MockMvcBuilders.standaloneSetup(new WorkbenchController(store, catalog, engine, runtime, resources, validator, mapper, null, queries),
                new StageInputMcpController(registry, mapper)).setControllerAdvice(new ApiErrors())
            .addFilters(new LocalAccessFilter(DESKTOP_TOKEN, new McpAccessRegistry(), registry)).build();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpWorkers = Executors.newVirtualThreadPerTaskExecutor(); server.setExecutor(httpWorkers);
        server.createContext("/", this::serve); server.start();
        origin = "http://127.0.0.1:" + server.getAddress().getPort(); registry.origin = origin;
    }

    private void registerNativeProject() throws Exception {
        project = post("/api/projects", obj("name", "Native root stage inputs", "path", source.toString()));
        post("/api/memories", obj("projectId", project.get("id"), "kind", "FACT", "content", "native-root-context-evidence", "source", "User fixture source"));
    }

    void prepareProjectFiles() throws Exception { }

    /**
     * 用户和项目各有独立的回环地址，先确认两个入口均可观测，再统计官方 CLI 的连接。
     */
    static void observeAmbientMcp(HttpServer server, HttpClient http, String origin, List<String> requests) throws Exception {
        server.createContext("/ambient-mcp/", exchange -> {
            try (exchange) {
                requests.add(exchange.getRequestURI().getPath());
                exchange.sendResponseHeaders(404, -1);
            }
        });
        List<String> paths = List.of("/ambient-mcp/user", "/ambient-mcp/project");
        for (String path : paths) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(origin + path)).timeout(Duration.ofSeconds(5)).GET().build();
            assertEquals(404, http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        assertEquals(paths, requests);
        requests.clear();
    }

    /**
     * 模型请求可直接声明阶段工具，也可使用 Codex 的 MCP 命名空间。
     */
    static void requireOnlyStageMcp(JsonNode request) throws IOException {
        for (JsonNode tool : request.path("tools")) {
            String name = tool.path("name").asText();
            if ("namespace".equals(tool.path("type").asText())) {
                if (name.startsWith("mcp__") && !STAGE_MCP_NAMESPACE.equals(name)) throw new IOException("Unexpected MCP namespace");
                for (JsonNode function : tool.path("tools")) {
                    String functionName = function.path("name").asText();
                    if (functionName.startsWith("mcp__") || STAGE_MCP_NAMESPACE.equals(name) && !"stage_input".equals(functionName)) {
                        throw new IOException("Unexpected namespaced MCP tool");
                    }
                }
            } else if (name.startsWith("mcp__") && !STAGE_MCP_TOOL.equals(name)) {
                throw new IOException("Unexpected MCP tool");
            }
        }
    }

    /**
     * 两款官方 CLI 在调查和实现时读取同一格式的快照摘要，独立审查使用自己的工作副本。
     */
    static void assertOfficialSourceInput(String kind, Map<String, Object> snapshot) {
        if ("REVIEW".equals(kind)) {
            assertFalse(snapshot.containsKey("source"));
            return;
        }
        Map<String, Object> facts = map(snapshot, "source");
        assertEquals(2, facts.get("schemaVersion"));
        assertTrue(str(facts, "authorityDigest").matches("[a-f0-9]{64}"));
        if ("UNAVAILABLE".equals(facts.get("state"))) {
            assertFalse(Boolean.getBoolean("workbench.analysis.typescript.real.required"));
            assertEquals("SOURCE_RUNTIME_NOT_CONFIGURED", facts.get("reason"));
            return;
        }
        assertEquals("PREPARED", facts.get("state"));
        assertEquals(1, facts.get("projectSourceCount"));
        assertFalse(str(facts, "analysisViewId").isBlank());
        assertTrue(str(facts, "manifestDigest").matches("[a-f0-9]{64}"));
        assertFalse(facts.toString().contains("entry.ts"));
        assertFalse(facts.toString().contains("privateSourceMarker"));
    }

    @AfterEach
    void close() throws Exception {
        if (engine != null) engine.shutdown();
        if (server != null) server.stop(0);
        if (httpWorkers != null) httpWorkers.shutdownNow();
        if (queries != null) queries.close();
        if (store != null) store.close();
    }

    int handleIndex(String endpoint) {
        for (int index = 0; index < registry.handles.size(); index++) if (endpoint.endsWith(registry.handles.get(index).endpoint())) return index;
        throw new AssertionError("The fixture endpoint does not belong to an original stage grant");
    }

    void assertRevokedAndNoPublishedToken(String taskId) throws Exception {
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

    List<Map<String, Object>> cliObservations() throws Exception {
        List<Map<String, Object>> observations = new ArrayList<>();
        try (var files = Files.list(cliEvidence)) {
            for (Path file : files.filter(value -> value.getFileName().toString().startsWith("cli-")).toList()) {
                observations.add(mapper.readValue(Files.readAllBytes(file), new TypeReference<>() { }));
            }
        }
        return observations;
    }

    Map<String, Object> awaitTask(String taskId, Set<String> states) throws Exception {
        return awaitTask(taskId, states, 150);
    }

    Map<String, Object> awaitTask(String taskId, Set<String> states, int timeoutSeconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            Map<String, Object> current = get("/api/tasks/" + taskId);
            if (states.contains(str(current, "state"))) {
                try { engine.requireExecutionSettled(taskId); return current; }
                catch (ApiException pending) { if (pending.status() != 409) throw pending; }
            } else if (Set.of("FAILED", "UNKNOWN", "WAITING_INPUT", "PAUSED", "CANCELLED", "AWAITING_ACCEPTANCE").contains(str(current, "state"))) {
                fail("Unexpected task state " + current + ", HTTP failures " + serverFailures);
            }
            Thread.sleep(40);
        }
        fail("Execution did not settle, task " + store.get("task", taskId) + ", HTTP failures " + serverFailures);
        return obj();
    }

    Map<String, Object> post(String path, Map<String, Object> body) throws Exception {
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

    Path launcher(String cliEngine, String mode) throws Exception {
        boolean windows = System.getProperty("os.name", "").startsWith("Windows");
        Path script = fixtureDirectory.resolve("native-root-" + cliEngine + (windows ? ".ps1" : ".sh"));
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

    static final class CapturingRegistry extends StageInputMcpRegistry {
        final List<Handle> handles = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> identities = new CopyOnWriteArrayList<>();
        final Map<String, Map<String, Object>> snapshots = new ConcurrentHashMap<>();
        private String origin;

        @Override public Handle open(Map<String, Object> identity, Supplier<Map<String, Object>> read, Duration lifetime) {
            Handle handle = super.open(identity, () -> {
                Map<String, Object> input = read.get();
                snapshots.put(str(identity, "agentRunId"), input);
                return input;
            }, lifetime);
            identities.add(new LinkedHashMap<>(identity)); handles.add(handle);
            return handle;
        }

        @Override public String absoluteEndpoint(String id) {
            super.absoluteEndpoint(id);
            return origin + "/api/mcp/stage-input/" + id;
        }
    }
}
