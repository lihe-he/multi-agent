package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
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
 * 真实 Engine、HTTP 与独立 Worker 验证 SOURCE 附加会话保留根命令白名单和原文件边界。
 */
class SourceRootToolsTest {
    private static final List<String> CONFIGURATION = List.of("node", "nodeSha256", "worker", "workerSha256", "compiler", "compilerSha256", "libraryDirectory", "libraryManifestSha256");
    private static final String APPROVED_COMMAND = "node verify.mjs";
    private static final String FORBIDDEN_COMMAND = "node forbidden.mjs";
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, String> previousProperties = new LinkedHashMap<>();
    private final List<String> errors = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger readOnlyRequests = new AtomicInteger();
    private final AtomicInteger implementRequests = new AtomicInteger();
    private final AtomicInteger reviewRequests = new AtomicInteger();
    private final AtomicReference<Map<String, Object>> commandReceipt = new AtomicReference<>();
    private final AtomicReference<Map<String, Object>> outsideWriteRejection = new AtomicReference<>();
    private final AtomicReference<Map<String, Object>> commandRejection = new AtomicReference<>();
    private ExecutionStore store;
    private WorkbenchEngine engine;
    private HttpServer server;
    private ExecutorService httpWorkers;
    private Path source;
    private String taskId = "";

    @Test
    void sourceOnlySessionPreservesRootBuiltinsAcrossActualWorkerWithoutExpandingScopeOrCommands() throws Exception {
        prepare();
        engine.action(taskId, "approve", obj());
        Map<String, Object> finished = awaitTask();
        assertEquals("AWAITING_ACCEPTANCE", finished.get("state"));
        assertTrue(errors.isEmpty(), errors.toString());
        assertEquals(2, readOnlyRequests.get());
        assertEquals(6, implementRequests.get(), "A model request after every actual tool result must reach the same HTTP flow");
        assertTrue(reviewRequests.get() > 0, "Independent review really reaches HTTP");
        assertNotNull(commandReceipt.get());
        assertEquals(0, num(commandReceipt.get(), "exitCode", -1));
        assertEquals("SUCCEEDED", commandReceipt.get().get("status"));
        assertTrue(str(commandReceipt.get(), "output").contains("root builtin verification passed"));
        assertTrue(str(outsideWriteRejection.get(), "error").contains("允许修改范围"));
        assertTrue(str(commandRejection.get(), "error").contains("白名单"));
        Path workspace = Path.of(str(finished, "workspace"));
        assertEquals("hello agent\n", Files.readString(workspace.resolve("src/greeting.txt")));
        assertEquals("outside intact\n", Files.readString(workspace.resolve("outside.txt")));
        assertFalse(Files.exists(workspace.resolve("forbidden-executed.txt")));
        assertEquals("base\n", Files.readString(source.resolve("src/greeting.txt")), "The imported original remains unchanged");
        assertEquals("outside intact\n", Files.readString(source.resolve("outside.txt")));
        List<Map<String, Object>> evidence = objects(finished.get("evidence"));
        assertTrue(evidence.stream().anyMatch(item -> "BASELINE".equals(item.get("kind")) && "PASSED".equals(item.get("status"))));
        assertTrue(evidence.stream().anyMatch(item -> "VERIFICATION".equals(item.get("kind")) && "PASSED".equals(item.get("status"))));
        assertTrue(evidence.stream().filter(item -> "VERIFICATION".equals(item.get("kind"))).allMatch(item -> "PASSED".equals(item.get("status"))));
        assertEquals("LOCAL_PROCESS", engine.workerIdentity().get("deployment"));
        assertNotEquals(ProcessHandle.current().pid(), ((Number) engine.workerIdentity().get("pid")).longValue());
        assertTrue(requests.stream().allMatch(request -> engine.workerIdentity().get("id").equals(request.get("workerId"))));
        assertTrue(store.list("processSession").stream().noneMatch(session -> "LANGUAGE_ANALYSIS".equals(session.get("type"))), "This regression exercises the SOURCE-only wrapper with explicit runtime absence, not a substitute analyzer");
        List<Map<String, Object>> implementations = store.list("agentRun").stream().filter(run -> taskId.equals(run.get("taskId")) && "implement".equals(run.get("stage"))).toList();
        assertEquals(1, implementations.size());
        assertFalse(AgentPermissions.has(map(implementations.getFirst(), "permissions"), "verify"), "The original root whitelist does not require granting delegated verify capability");
    }

    private void prepare() throws Exception {
        directory = directory.toRealPath();
        for (String suffix : CONFIGURATION) {
            String property = "workbench.analysis.typescript." + suffix;
            previousProperties.put(property, System.getProperty(property)); System.setProperty(property, "");
        }
        source = Files.createDirectories(directory.resolve("actual-source"));
        Files.createDirectories(source.resolve("src"));
        Files.writeString(source.resolve("src/greeting.txt"), "base\n");
        Files.writeString(source.resolve("outside.txt"), "outside intact\n");
        Files.writeString(source.resolve("verify.mjs"), "import assert from 'node:assert/strict'; import {readFileSync} from 'node:fs'; assert.match(readFileSync('src/greeting.txt','utf8'), /^(base|hello agent)\\n$/); assert.equal(readFileSync('outside.txt','utf8'),'outside intact\\n'); console.log('root builtin verification passed');\n");
        Files.writeString(source.resolve("forbidden.mjs"), "import {writeFileSync} from 'node:fs'; writeFileSync('forbidden-executed.txt','MUST_NOT_EXECUTE');\n");
        git("init", "--initial-branch=main"); git("config", "user.name", "SOURCE root tools fixture");
        git("config", "user.email", "source-root@example.invalid"); git("config", "core.autocrlf", "false");
        git("add", "."); git("commit", "-m", "root builtin fixture");
        Path data = directory.resolve("data");
        store = new ExecutionStore(mapper, data.toString());
        ProcessWorkspaceRuntime runtime = new ProcessWorkspaceRuntime(mapper, data.toString());
        WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); catalog.defaults();
        engine = new WorkbenchEngine(store, catalog, runtime, new ResourceManager(), mapper);
        Map<String, Object> project = catalog.importProject(obj("name", "actual root builtin project", "path", source.toString()));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpWorkers = Executors.newVirtualThreadPerTaskExecutor(); server.setExecutor(httpWorkers);
        server.createContext("/", exchange -> {
            try {
                byte[] input = exchange.getRequestBody().readAllBytes();
                Map<String, Object> request = mapper.readValue(input, new TypeReference<>() { });
                String inputDigest = sha(input);
                Map<String, Object> persisted = store.list("modelRequest").stream().filter(item -> inputDigest.equals(item.get("inputDigest")) && "DISPATCHING".equals(item.get("state"))).findFirst().orElseThrow();
                assertEquals(taskId, persisted.get("taskId"));
                assertFalse(str(persisted, "workerLeaseId").isBlank());
                assertEquals(engine.workerIdentity().get("id"), persisted.get("workerId"));
                assertEquals("ACTIVE", store.get("workerLease", str(persisted, "workerLeaseId")).get("state"));
                assertNotEquals(ProcessHandle.current().pid(), ((Number) engine.workerIdentity().get("pid")).longValue());
                requests.add(persisted);
                Map<String, Object> message = respond(request);
                byte[] response = mapper.writeValueAsBytes(obj("id", "root-tool-response-" + requests.size(), "model", "fixture",
                    "choices", List.of(obj("message", message, "finish_reason", message.containsKey("tool_calls") ? "tool_calls" : "stop")),
                    "usage", obj("prompt_tokens", 10, "completion_tokens", 5)));
                exchange.sendResponseHeaders(200, response.length); exchange.getResponseBody().write(response);
            } catch (Throwable failure) {
                errors.add(failure.toString()); exchange.sendResponseHeaders(500, -1);
            } finally { exchange.close(); }
        }); server.start();
        Map<String, Object> route = catalog.saveRoute(obj("name", "SOURCE_ROOT_BUILTINS", "engine", "API", "model", "fixture",
            "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "enabled", true));
        Map<String, Object> task = catalog.createTask(obj("projectId", project.get("id"), "routeId", route.get("id"), "title", "SOURCE_ROOT_BUILTINS", "goal", "SOURCE_ROOT_BUILTINS",
            "mode", "LEAD", "locks", obj("routeId", route.get("id")), "collaboration", obj("enabled", false),
            "contract", obj("scope", List.of("src/greeting.txt"), "commands", List.of(APPROVED_COMMAND), "acceptance", List.of("Only the scoped greeting changes, original verification and review complete")),
            "budget", obj("maxCalls", 24, "reserveCalls", 5)));
        taskId = str(task, "id");
    }

    private Map<String, Object> respond(Map<String, Object> request) throws Exception {
        List<Map<String, Object>> messages = objects(request.get("messages"));
        String prompt = messages.stream().filter(message -> Set.of("system", "user").contains(str(message, "role")))
            .map(message -> str(message, "content")).reduce("", (left, right) -> left + "\n" + right);
        List<Map<String, Object>> tools = messages.stream().filter(message -> "tool".equals(message.get("role"))).toList();
        List<String> aliases = objects(request.get("tools")).stream().map(tool -> str(map(tool, "function"), "name")).toList();
        assertFalse(aliases.contains("delegate_agent"));
        if (prompt.contains("阶段 kind=REVIEW")) {
            reviewRequests.incrementAndGet(); assertFalse(aliases.contains("run_command")); assertFalse(aliases.contains("write_file"));
            return answer("{\"approved\":true,\"issues\":[]}");
        }
        assertTrue(aliases.contains("source_symbols"), "The actual Engine must supply the SOURCE-only session being repaired");
        if (prompt.contains("阶段 kind=INVESTIGATE")) {
            readOnlyRequests.incrementAndGet(); assertFalse(aliases.contains("run_command")); assertFalse(aliases.contains("write_file"));
            if (tools.isEmpty()) return calls(tool("readonly-write", "write_file", obj("path", "src/greeting.txt", "content", "NOT_ALLOWED\n", "expectedVersion", "ABSENT")), tool("readonly-command", "run_command", obj("command", APPROVED_COMMAND)));
            assertEquals(2, tools.size());
            assertTrue(result(tools, 0).containsKey("error"));
            assertTrue(result(tools, 1).containsKey("error"));
            return answer("Read-only restrictions retained. Implement the single allowed file and run the approved verification.");
        }
        assertTrue(prompt.contains("阶段 kind=IMPLEMENT"), prompt);
        implementRequests.incrementAndGet();
        assertTrue(aliases.contains("run_command"), "The original whitelist command must remain advertised despite narrow root write scope");
        assertTrue(aliases.contains("write_file"));
        if (tools.isEmpty()) return calls(tool("read-greeting", "read_file", obj("path", "src/greeting.txt")));
        if (tools.size() == 1) {
            assertEquals("base\n", result(tools, 0).get("content"));
            return calls(tool("write-greeting", "write_file", obj("path", "src/greeting.txt", "content", "hello agent\n", "expectedVersion", str(result(tools, 0), "readVersion"))));
        }
        if (tools.size() == 2) {
            assertEquals("src/greeting.txt", result(tools, 1).get("written"));
            return calls(tool("approved-command", "run_command", obj("command", APPROVED_COMMAND)));
        }
        if (tools.size() == 3) {
            Map<String, Object> receipt = result(tools, 2); commandReceipt.set(receipt);
            assertEquals(0, num(receipt, "exitCode", -1)); assertEquals("SUCCEEDED", receipt.get("status"));
            return calls(tool("outside-write", "write_file", obj("path", "outside.txt", "content", "MUST_NOT_WRITE\n", "expectedVersion", "ABSENT")));
        }
        if (tools.size() == 4) {
            outsideWriteRejection.set(result(tools, 3)); assertTrue(outsideWriteRejection.get().containsKey("error"));
            return calls(tool("forbidden-command", "run_command", obj("command", FORBIDDEN_COMMAND)));
        }
        assertEquals(5, tools.size());
        commandRejection.set(result(tools, 4)); assertTrue(str(commandRejection.get(), "error").contains("白名单"));
        return answer("Scoped greeting changed and the real approved command exited zero; rejected writes and commands were not retried.");
    }

    @SafeVarargs
    private final Map<String, Object> calls(Map<String, Object>... tools) { return obj("role", "assistant", "content", null, "tool_calls", List.of(tools)); }
    private Map<String, Object> tool(String id, String name, Map<String, Object> arguments) throws Exception { return obj("id", id, "type", "function", "function", obj("name", name, "arguments", mapper.writeValueAsString(arguments))); }
    private Map<String, Object> answer(String content) { return obj("role", "assistant", "content", content); }
    private Map<String, Object> result(List<Map<String, Object>> tools, int index) throws Exception { return mapper.readValue(str(tools.get(index), "content"), new TypeReference<>() { }); }

    private Map<String, Object> awaitTask() throws Exception {
        long timeoutSeconds = System.getProperty("os.name", "").startsWith("Windows") ? 180 : 60;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            Map<String, Object> task = store.get("task", taskId);
            if (!errors.isEmpty() || Set.of("FAILED", "UNKNOWN", "WAITING_INPUT", "CANCELLED").contains(task.get("state"))) fail(evidence("failed", task));
            if ("AWAITING_ACCEPTANCE".equals(task.get("state")) && store.get("taskExecution", str(task, "taskExecutionId")).containsKey("endedAt")) return task;
            Thread.sleep(50);
        }
        fail(evidence("timeout-" + timeoutSeconds + "-seconds", store.get("task", taskId))); return obj();
    }

    private String evidence(String state, Map<String, Object> task) {
        try {
            Path output = Files.createDirectories(Path.of("target", "source-root-tools-" + state + "-" + System.nanoTime()).toAbsolutePath());
            mapper.writeValue(output.resolve("facts.json").toFile(), obj("task", task, "errors", errors, "worker", engine.workerIdentity(),
                "requests", requests, "agentRuns", store.list("agentRun"), "operations", store.list("operation"), "commandReceipt", commandReceipt.get(),
                "outsideWriteRejection", outsideWriteRejection.get(), "commandRejection", commandRejection.get()));
            return "Real Worker root builtin regression failed; evidence=" + output;
        } catch (Exception failure) { return "Root builtin failure evidence unavailable: " + failure + "; errors=" + errors; }
    }

    private void git(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git")); command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(source.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }

    private static String sha(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }

    @AfterEach
    void close() throws Exception {
        try { if (engine != null) engine.shutdown(); }
        finally {
            if (server != null) server.stop(0);
            if (httpWorkers != null) httpWorkers.shutdownNow();
            if (store != null) store.close();
            previousProperties.forEach((name, value) -> { if (value == null) System.clearProperty(name); else System.setProperty(name, value); });
        }
    }
}
