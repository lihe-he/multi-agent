package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.mcp.McpManager;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.io.IOException;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用实际 Git、独立 Worker 和 HTTP 模型夹具核对动态 DAG、权限与原节点续跑。
 */
@ExtendWith(CheckpointFailureEvidence.class)
class WorkflowExecutionTest {
    private static final int PARALLEL_HTTP_WAIT_SECONDS = 30;
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private ExecutionStore store;
    private WorkspaceRuntime runtime;
    private WorkbenchCatalog catalog;
    private WorkbenchEngine engine;
    private ResourceManager resources;
    private HttpServer server;
    private ExecutorService httpWorkers;
    private Path source;
    private Map<String, Object> project;
    private Map<String, Object> rootRoute;
    private Map<String, Object> otherRoute;
    private final AtomicInteger calls = new AtomicInteger();
    private final List<String> errors = new CopyOnWriteArrayList<>();
    private final List<Map<String, Object>> observed = new CopyOnWriteArrayList<>();
    private final AtomicReference<Fixture> fixture = new AtomicReference<>();
    private final CountDownLatch release = new CountDownLatch(1);

    @FunctionalInterface
    private interface Fixture { Map<String, Object> respond(String prompt, List<Map<String, Object>> results, List<String> names) throws Exception; }

    @BeforeEach
    void open() throws Exception {
        source = Files.createDirectories(directory.resolve("中文 Workflow source")); Files.createDirectories(source.resolve("src"));
        Files.writeString(source.resolve("src/source.txt"), "base\n"); Files.writeString(source.resolve("outside.txt"), "OUTSIDE_PRIVATE_VALUE\n");
        Files.writeString(source.resolve("verify.mjs"), "import assert from 'node:assert/strict'; import {readFileSync} from 'node:fs'; assert.match(readFileSync('src/source.txt','utf8'), /^(base|done)\\n$/); console.log('actual workflow source verified');\n");
        git(source, "init", "--initial-branch=main"); git(source, "config", "user.name", "Workflow Fixture"); git(source, "config", "user.email", "workflow@example.invalid");
        git(source, "config", "core.autocrlf", "false"); git(source, "add", "."); git(source, "commit", "-m", "original workflow fixture");
        store = new ExecutionStore(mapper, directory.resolve("data").toString()); runtime = new ProcessWorkspaceRuntime(mapper, directory.resolve("data").toString());
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); catalog.defaults(); resources = new ResourceManager();
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper); project = catalog.importProject(obj("name", "Workflow fixture", "path", source.toString()));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); httpWorkers = Executors.newVirtualThreadPerTaskExecutor(); server.setExecutor(httpWorkers);
        server.createContext("/", exchange -> {
            try {
                byte[] bytes = exchange.getRequestBody().readAllBytes(); Map<String, Object> payload = mapper.readValue(bytes, new TypeReference<>() {});
                String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                Map<String, Object> request = store.list("modelRequest").stream().filter(value -> digest.equals(str(value, "inputDigest")) && "DISPATCHING".equals(str(value, "state"))).findFirst().orElseThrow();
                assertEquals("LOCAL_PROCESS", engine.workerIdentity().get("deployment"));
                assertNotEquals(ProcessHandle.current().pid(), ((Number) engine.workerIdentity().get("pid")).longValue());
                assertEquals(engine.workerIdentity().get("id"), request.get("workerId")); assertFalse(str(request, "workerLeaseId").isBlank());
                assertTrue(num(store.get("agentRun", str(request, "agentRunId")), "calls", 0) > 0);
                calls.incrementAndGet(); observed.add(obj("requestId", request.get("id"), "nodeId", request.get("workflowNodeId"), "runId", request.get("agentRunId"),
                    "routeId", request.get("routeId"), "httpPath", exchange.getRequestURI().getPath(), "activeModels", resources.activeModels()));
                List<Map<String, Object>> messages = objects(payload.get("messages"));
                String prompt = messages.stream().filter(message -> Set.of("system", "user").contains(str(message, "role"))).map(message -> str(message, "content")).reduce("", (a, b) -> a + "\n" + b);
                List<Map<String, Object>> results = messages.stream().filter(message -> "tool".equals(str(message, "role"))).toList();
                List<String> names = objects(payload.get("tools")).stream().map(tool -> str(map(tool, "function"), "name")).toList();
                Map<String, Object> response = fixture.get().respond(prompt, results, names);
                byte[] responseBytes = mapper.writeValueAsBytes(obj("id", "workflow-response-" + calls.get(), "model", "fixture", "choices",
                    List.of(obj("message", response, "finish_reason", response.containsKey("tool_calls") ? "tool_calls" : "stop")), "usage", obj("prompt_tokens", 10, "completion_tokens", 5)));
                exchange.sendResponseHeaders(200, responseBytes.length); exchange.getResponseBody().write(responseBytes);
            } catch (Throwable error) { errors.add(error.toString()); try { exchange.sendResponseHeaders(500, -1); } catch (Exception ignored) { } }
            finally { exchange.close(); }
        }); server.start();
        rootRoute = route("Root", "/v1"); otherRoute = route("Other confirmed route", "/alternate/v1");
        actor("left-actor", "researcher", "", false); actor("right-actor", "reviewer", str(otherRoute, "id"), false); actor("writer-actor", "developer", "", true);
    }

    @AfterEach
    void close() throws Exception {
        release.countDown(); if (engine != null) engine.shutdown(); if (server != null) server.stop(0);
        if (httpWorkers != null) httpWorkers.shutdownNow(); if (store != null) store.close();
    }

    private Map<String, Object> route(String name, String path) {
        return catalog.saveRoute(obj("name", name, "engine", "API", "model", "fixture", "provider", "fixture",
            "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + path, "enabled", true));
    }

    private void actor(String id, String role, String routeId, boolean write) {
        catalog.saveAgentDefinition(obj("id", id, "name", id, "role", role, "instructions", "Retain original evidence and follow the confirmed goal.",
            "capabilities", write ? List.of("read", "search", "write") : List.of("read", "search"), "scope", List.of("src/**"), "maxCalls", 4, "enabled", true, "routeId", routeId));
    }

    private Map<String, Object> node(String id, String actor, List<String> dependencies, boolean write) {
        Map<String, Object> definition = store.get("agentDefinition", actor);
        return obj("id", id, "kind", write ? "IMPLEMENT" : "INVESTIGATE", "title", "Node " + id, "role", definition.get("role"), "goal", "Complete " + id + " with original evidence",
            "definitionId", actor, "definitionVersion", 1, "dependencies", dependencies,
            "inputs", dependencies.isEmpty() ? List.of("goal", "contract", "context", "baseline") : dependencies.stream().map(dependency -> dependency + ":result").toList(),
            "outputs", List.of(id + ":result"), "scope", List.of("src/**"), "permissions", write ? List.of("read", "search", "write") : List.of("read", "search"),
            "maxCalls", 4, "timeoutSeconds", 60, "acceptance", List.of("Actual versioned output is retained"), "termination", "Completion, root cancellation or deadline");
    }

    private Map<String, Object> mcpNode(String id) {
        Map<String, Object> result = node(id, "agent-developer", List.of(), true);
        result.put("scope", List.of("**"));
        result.put("permissions", List.of("read", "search", "write", "mcp"));
        return result;
    }

    private Map<String, Object> task(String goal, List<Map<String, Object>> nodes) {
        return task(goal, nodes, List.of());
    }

    private Map<String, Object> task(String goal, List<Map<String, Object>> nodes, List<Map<String, Object>> mcpSelections) {
        return task(goal, nodes, mcpSelections, 2);
    }

    private Map<String, Object> task(String goal, List<Map<String, Object>> nodes, List<Map<String, Object>> mcpSelections, int maxParallel) {
        return catalog.createTask(taskInput(goal, nodes, mcpSelections, maxParallel));
    }

    private Map<String, Object> taskInput(String goal, List<Map<String, Object>> nodes, List<Map<String, Object>> mcpSelections, int maxParallel) {
        Map<String, Object> published = catalog.workflows().save(obj("name", goal, "projectId", project.get("id"), "dsl",
            obj("dslVersion", 1, "inputs", List.of("goal", "contract", "context", "baseline"), "maxParallel", maxParallel, "nodes", nodes)));
        Map<String, Object> version = map(published, "version");
        Map<String, Object> allowedRouteVersions = obj();
        for (Map<String, Object> node : nodes) {
            String routeId = str(store.get("agentDefinition", str(node, "definitionId")), "routeId");
            if (!routeId.isBlank() && !routeId.equals(rootRoute.get("id"))) {
                allowedRouteVersions.put(routeId, store.get("route", routeId).get("version"));
            }
        }
        Map<String, Object> input = obj("projectId", project.get("id"), "routeId", rootRoute.get("id"), "title", goal, "goal", goal, "mode", "LEAD",
            "contract", obj("scope", mcpSelections.isEmpty() ? List.of("src/**") : List.of("**"),
                "commands", List.of("node verify.mjs"), "acceptance", List.of("Source is correct and the workflow evidence is complete")),
            "budget", obj("maxCalls", 24, "reserveCalls", 4), "collaboration", obj("enabled", false), "workflow",
            obj("definitionId", version.get("definitionId"), "version", version.get("version"), "digest", version.get("digest"),
                "rootRouteVersion", rootRoute.get("version"), "allowedRouteVersions", allowedRouteVersions));
        if (!mcpSelections.isEmpty()) {
            input.put("mcpBindings", mcpSelections);
            input.put("mcpBudget", obj("maxCalls", 4, "maxDurationMs", 120000));
        }
        return input;
    }

    private Map<String, Object> awaitTask(String taskId, Set<String> states) throws Exception {
        return awaitTask(taskId, states, 180);
    }

    private Map<String, Object> awaitTask(String taskId, Set<String> states, int timeoutSeconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (System.nanoTime() < deadline) {
            Map<String, Object> task = store.get("task", taskId);
            if (states.contains(str(task, "state"))) {
                try { engine.requireExecutionSettled(taskId); return task; }
                catch (ApiException exception) { if (exception.status() != 409) throw exception; }
            }
            if (Set.of("FAILED", "UNKNOWN", "WAITING_INPUT").contains(str(task, "state")) && !states.contains(str(task, "state"))) {
                fail("Unexpected workflow state: " + task.get("state") + " / " + task.get("error") + " / fixture=" + errors + " / nodes=" + store.list("workflowNodeAttempt"));
            }
            Thread.sleep(30);
        }
        fail("Original workflow deadline expired: " + store.get("task", taskId) + " / nodes=" + store.list("workflowNodeAttempt") + " / fixture=" + errors); return obj();
    }

    private Map<String, Object> answer(String text) { return obj("role", "assistant", "content", text); }
    private boolean node(String prompt, String id) { return prompt.contains("\n节点：" + id + "\n"); }
    private Map<String, Object> ordinary(String prompt) { return answer(prompt.contains("阶段 kind=REVIEW") ? "{\"approved\":true,\"issues\":[]}" : "Actual stage evidence"); }
    private Map<String, Object> result(List<Map<String, Object>> results, int index) throws Exception { return mapper.readValue(str(results.get(index), "content"), new TypeReference<>() {}); }
    private Map<String, Object> call(String name, Map<String, Object> args) throws Exception {
        return obj("role", "assistant", "content", null, "tool_calls", List.of(obj("id", "workflow-tool-" + calls.get() + "-" + name,
            "type", "function", "function", obj("name", name, "arguments", mapper.writeValueAsString(args)))));
    }
    private Map<String, Object> write(String prompt, List<Map<String, Object>> results) throws Exception {
        if (results.isEmpty()) return call("read_file", obj("path", "src/source.txt"));
        if (results.size() == 1) return call("write_file", obj("path", "src/source.txt", "content", "done\n", "expectedVersion", str(result(results, 0), "readVersion")));
        assertFalse(result(results, 1).containsKey("error")); return answer("Actual source changed to done; original read and write versions retained.");
    }

    private String stageResource(String name) {
        String resourceId = id();
        catalog.workflows().stageResources().create(obj("id", resourceId, "name", name, "description", "One local logical lane",
            "capacity", 1, "projectIds", List.of(project.get("id"))));
        return resourceId;
    }

    private McpManager enableMcp() {
        engine.shutdown();
        runtime = new ProcessWorkspaceRuntime(mapper, directory.resolve("data").toString());
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        McpManager manager = new McpManager(store, mapper, catalog, resources);
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper, manager);
        return manager;
    }

    private final class McpEndpoint {
        private final String name;
        private final AtomicInteger externalCalls = new AtomicInteger();
        private final AtomicBoolean offline = new AtomicBoolean();
        private final AtomicBoolean disconnect = new AtomicBoolean();
        private final AtomicBoolean businessError = new AtomicBoolean();
        private final CountDownLatch firstCallEntered = new CountDownLatch(1);
        private final CountDownLatch releaseFirstCall;

        McpEndpoint(String name, boolean holdFirstCall) {
            this.name = name;
            this.releaseFirstCall = new CountDownLatch(holdFirstCall ? 1 : 0);
        }

        Map<String, Object> register(McpManager manager) {
            String path = "/mcp-" + name;
            server.createContext(path, this::exchange);
            Map<String, Object> saved = manager.save(obj("name", name, "transport", "HTTP",
                "url", "http://127.0.0.1:" + server.getAddress().getPort() + path,
                "projectIds", List.of(project.get("id")), "allowedTools", List.of("echo")));
            Map<String, Object> discovery = manager.probe(str(saved, "id"));
            assertTrue(bool(discovery, "available", false));
            return obj("serverId", saved.get("id"), "name", "echo", "configVersion", saved.get("version"),
                "definitionVersion", discovery.get("definitionVersion"), "fixedArguments", obj("text", name), "timeoutMs", 30000);
        }

        private void exchange(HttpExchange exchange) throws IOException {
            try {
                if ("DELETE".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(204, -1);
                    return;
                }
                Map<String, Object> request = mapper.readValue(exchange.getRequestBody(), new TypeReference<>() {});
                String method = str(request, "method");
                if (method.startsWith("notifications/")) {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
                Map<String, Object> response;
                if ("initialize".equals(method)) {
                    if (offline.get()) {
                        exchange.sendResponseHeaders(503, -1);
                        return;
                    }
                    exchange.getResponseHeaders().set("Mcp-Session-Id", name);
                    response = obj("protocolVersion", "2025-06-18", "capabilities", obj("tools", obj()),
                        "serverInfo", obj("name", "workflow fixture", "version", "1"));
                } else if ("tools/list".equals(method)) {
                    response = obj("tools", List.of(obj("name", "echo",
                        "inputSchema", obj("type", "object", "properties", obj("text", obj("type", "string")),
                            "required", List.of("text"), "additionalProperties", false))));
                } else {
                    assertEquals("tools/call", method);
                    if (externalCalls.incrementAndGet() == 1) {
                        firstCallEntered.countDown();
                        assertTrue(releaseFirstCall.await(25, TimeUnit.SECONDS), "The first MCP call must be released");
                    }
                    if (disconnect.get()) return;
                    response = obj("content", List.of(obj("type", "text",
                        "text", mapper.writeValueAsString(map(map(request, "params"), "arguments")))), "isError", businessError.get());
                }
                byte[] bytes = mapper.writeValueAsBytes(obj("jsonrpc", "2.0", "id", request.get("id"), "result", response));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (Throwable error) {
                errors.add(error.toString());
                try { exchange.sendResponseHeaders(500, -1); }
                catch (Exception ignored) { }
            } finally {
                exchange.close();
            }
        }
    }

    @Test
    void parallelNodesWaitForDistinctFixedMcpActionsWithoutClosingWorkflow() throws Exception {
        parallelFixedMcpActions(false);
    }

    @Test
    void unknownFirstFixedMcpActionPreventsAnotherNodeFromDispatching() throws Exception {
        parallelFixedMcpActions(true);
    }

    private void parallelFixedMcpActions(boolean disconnect) throws Exception {
        McpManager manager = enableMcp();
        McpEndpoint first = new McpEndpoint("first-server", true);
        McpEndpoint second = new McpEndpoint("second-server", false);
        first.disconnect.set(disconnect);
        Map<String, Object> created = task("PARALLEL_FIXED_MCP", List.of(mcpNode("first"), mcpNode("second")),
            List.of(first.register(manager), second.register(manager)));
        String taskId = str(created, "id");
        List<Map<String, Object>> bindings = objects(map(created, "mcpAuthorization").get("bindings"));
        String firstAlias = str(bindings.getFirst(), "alias");
        String secondAlias = str(bindings.getLast(), "alias");
        AtomicReference<String> firstNode = new AtomicReference<>();
        try {
            fixture.set((prompt, results, names) -> {
                if (!node(prompt, "first") && !node(prompt, "second")) return ordinary(prompt);
                // 两个并行节点共用单容量路由，先收到的模型请求必须先返回，另一节点才能取得路由。
                String nodeId = node(prompt, "first") ? "first" : "second";
                firstNode.compareAndSet(null, nodeId);
                boolean leading = nodeId.equals(firstNode.get());
                String alias = leading ? firstAlias : secondAlias;
                assertTrue(names.contains(alias), names.toString());
                if (results.isEmpty()) {
                    if (!leading) assertTrue(first.firstCallEntered.await(75, TimeUnit.SECONDS));
                    return call(alias, obj());
                }
                assertEquals("ACKNOWLEDGED", str(result(results, 0), "state"));
                return answer("Original fixed MCP receipt for " + alias);
            });
            engine.action(taskId, "approve", obj());
            awaitWorkflowModelDispatch(taskId);
            assertTrue(first.firstCallEntered.await(75, TimeUnit.SECONDS), () -> "First MCP request missing: " + errors
                + " / " + store.list("workflowNodeAttempt"));
            String otherNode = "first".equals(firstNode.get()) ? "second" : "first";
            awaitMcpToolSource(firstNode.get(), firstAlias);
            awaitMcpToolSource(otherNode, secondAlias);
            Map<String, Object> dispatched = store.list("mcpOperation").getFirst();
            assertEquals("DISPATCHED", str(dispatched, "state"));
            assertEquals(firstNode.get(), str(dispatched, "workflowNodeId"));
            assertEquals(1, store.list("mcpOperation").size(), "The second fixed action must wait before registration");
            assertEquals(0, second.externalCalls.get());
            assertEquals("RUNNING", str(store.get("task", taskId), "state"));
            first.releaseFirstCall.countDown();
            if (disconnect) {
                Map<String, Object> unknown = awaitTask(taskId, Set.of("UNKNOWN"));
                assertEquals(1, num(map(unknown, "mcpBudget"), "usedCalls", -1));
                assertEquals(1, store.list("mcpOperation").size());
                assertEquals("UNKNOWN", str(store.get("mcpOperation", str(dispatched, "id")), "dispatchState"));
                assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "resume", obj())).status());
                assertEquals(409, assertThrows(ApiException.class, () -> reauthorizeMcp(taskId)).status());
                assertEquals(409, assertThrows(ApiException.class, () -> restartMcpWorkflow(taskId)).status());
                assertEquals(1, store.list("mcpOperation").size());
                assertEquals(1, first.externalCalls.get());
                assertEquals(0, second.externalCalls.get());
                assertTrue(errors.isEmpty(), errors.toString());
                return;
            }
            Map<String, Object> finished = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
            assertEquals(1, first.externalCalls.get());
            assertEquals(1, second.externalCalls.get());
            assertEquals(2, num(map(finished, "mcpBudget"), "usedCalls", -1));
            List<Map<String, Object>> operations = store.list("mcpOperation");
            assertEquals(2, operations.size());
            assertTrue(operations.stream().anyMatch(operation -> otherNode.equals(operation.get("workflowNodeId"))));
            assertEquals(2, operations.stream().map(operation -> str(operation, "serverId")).distinct().count());
            assertTrue(operations.stream().allMatch(operation ->
                "ACKNOWLEDGED".equals(str(operation, "state")) && "CONFIRMED".equals(str(operation, "stopState"))));
            assertEquals("SUCCEEDED", str(store.get("workflowRun", str(finished, "workflowRunId")), "state"));
            assertTrue(store.list("workflowNodeAttempt").stream().allMatch(attempt -> "SUCCEEDED".equals(str(attempt, "state"))));
            assertTrue(errors.isEmpty(), errors.toString());
        } finally {
            first.releaseFirstCall.countDown();
        }
    }

    private void awaitMcpToolSource(String nodeId, String alias) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            if (store.list("modelRequest").stream().anyMatch(request -> nodeId.equals(str(request, "workflowNodeId"))
                    && "SUCCEEDED".equals(str(request, "state")) && objects(request.get("toolCallSources")).stream()
                    .anyMatch(call -> alias.equals(str(call, "toolName"))))) return;
            Thread.sleep(20);
        }
        fail("Missing original MCP tool call from " + nodeId + " / " + errors);
    }

    private void awaitWorkflowModelDispatch(String taskId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < deadline) {
            if (store.list("operation").stream().anyMatch(operation -> taskId.equals(str(operation, "taskId"))
                    && !str(operation, "workflowNodeAttemptId").isBlank()
                    && "WORKFLOW_MODEL".equals(str(operation, "kind")) && "DISPATCHED".equals(str(operation, "state")))) return;
            Thread.sleep(25);
        }
        fail("Workflow model dispatch did not start for task " + taskId + " / attempts=" + store.list("workflowNodeAttempt"));
    }

    @Test
    void mcpBusinessErrorBlocksNodeAndDependentsEvenWhenModelClaimsSuccess() throws Exception {
        McpManager manager = enableMcp();
        McpEndpoint endpoint = new McpEndpoint("business-error", false);
        endpoint.businessError.set(true);
        Map<String, Object> selected = endpoint.register(manager);
        Map<String, Object> created = task("MCP_BUSINESS_ERROR", List.of(
            mcpNode("source"), node("dependent", "left-actor", List.of("source"), false), node("independent", "left-actor", List.of(), false)),
            List.of(selected), 1);
        String taskId = str(created, "id");
        String alias = str(objects(map(created, "mcpAuthorization").get("bindings")).getFirst(), "alias");
        AtomicBoolean modelSawBusinessError = new AtomicBoolean();
        fixture.set((prompt, results, names) -> {
            if (!node(prompt, "source")) return ordinary(prompt);
            assertTrue(names.contains(alias));
            if (results.isEmpty()) return call(alias, obj());
            Map<String, Object> tool = result(results, 0);
            assertTrue(bool(map(tool, "result"), "isError", false), tool.toString());
            modelSawBusinessError.set(true);
            return answer("The tool failed, but I claim the node succeeded.");
        });

        engine.action(taskId, "approve", obj());
        Map<String, Object> waiting = awaitTask(taskId, Set.of("WAITING_INPUT"));
        Map<String, Object> workflow = store.get("workflowRun", str(waiting, "workflowRunId"));
        Map<String, Object> sourceState = map(map(workflow, "nodes"), "source");
        assertTrue(modelSawBusinessError.get());
        assertEquals("WAITING_INPUT", str(sourceState, "state"));
        assertTrue(bool(sourceState, "mcpBusinessError", false));
        assertEquals("BLOCKED", str(map(map(workflow, "nodes"), "dependent"), "state"));
        assertEquals("SUCCEEDED", str(map(map(workflow, "nodes"), "independent"), "state"));
        assertEquals(0, store.list("workflowNodeAttempt").stream().filter(attempt -> "dependent".equals(str(attempt, "nodeId"))).count());
        Map<String, Object> operation = store.list("mcpOperation").getFirst();
        assertEquals("ACKNOWLEDGED", str(operation, "state"));
        assertTrue(bool(map(operation, "result"), "isError", false));
        String operationId = str(operation, "id");
        AtomicBoolean modelSawOriginalDependency = new AtomicBoolean();
        fixture.set((prompt, results, names) -> {
            if (!node(prompt, "source")) return ordinary(prompt);
            modelSawOriginalDependency.set(prompt.contains(operationId));
            return answer("I claim the node succeeded without calling MCP again.");
        });
        engine.action(taskId, "resume", obj());
        Map<String, Object> resumed = awaitTask(taskId, Set.of("WAITING_INPUT"));
        assertEquals(str(workflow, "id"), str(resumed, "workflowRunId"));
        assertTrue(modelSawOriginalDependency.get());
        Map<String, Object> resumedNodes = map(store.get("workflowRun", str(workflow, "id")), "nodes");
        assertEquals(operationId, str(map(map(resumedNodes, "source"), "mcpDependency"), "operationId"));
        assertEquals("WAITING_INPUT", str(map(resumedNodes, "source"), "state"));
        assertEquals("BLOCKED", str(map(resumedNodes, "dependent"), "state"));
        assertEquals("SUCCEEDED", str(map(resumedNodes, "independent"), "state"));
        assertEquals(1, store.list("mcpOperation").size());
        assertEquals(1, endpoint.externalCalls.get());

        endpoint.businessError.set(false);
        Map<String, Object> corrected = new LinkedHashMap<>(selected);
        corrected.put("fixedArguments", obj("text", "corrected-business-error"));
        engine.action(taskId, "mcp-authorization", obj("expectedVersion", map(store.get("task", taskId), "mcpAuthorization").get("version"),
            "mcpBindings", List.of(corrected), "mcpBudget", obj("maxCalls", 4, "maxDurationMs", 120000)));
        restartMcpWorkflow(taskId);
        String correctedAlias = str(objects(map(store.get("task", taskId), "mcpAuthorization").get("bindings")).getFirst(), "alias");
        fixture.set((prompt, results, names) -> {
            if (!node(prompt, "source")) return ordinary(prompt);
            assertTrue(names.contains(correctedAlias));
            if (results.isEmpty()) return call(correctedAlias, obj());
            Map<String, Object> tool = result(results, 0);
            assertEquals("ACKNOWLEDGED", str(tool, "state"));
            assertFalse(bool(map(tool, "result"), "isError", false));
            return answer("Completed node with corrected MCP binding.");
        });
        engine.action(taskId, "approve", obj());
        Map<String, Object> settled = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals(2, endpoint.externalCalls.get());
        assertEquals(2, store.list("mcpOperation").size());
        assertTrue(McpManager.acknowledgedBusinessError(store.get("mcpOperation", operationId)));
        assertEquals("SUCCEEDED", str(map(map(store.get("workflowRun", str(settled, "workflowRunId")), "nodes"), "source"), "state"));
        assertEquals("SUCCEEDED", str(map(map(store.get("workflowRun", str(settled, "workflowRunId")), "nodes"), "dependent"), "state"));
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void reauthorizedExplicitWorkflowRestartRetriesOnlyConfirmedNotSentMcpAction() throws Exception {
        McpManager manager = enableMcp();
        McpEndpoint endpoint = new McpEndpoint("recoverable", false);
        Map<String, Object> selected = endpoint.register(manager);
        endpoint.offline.set(true);
        Map<String, Object> created = task("MCP_RESTART_RECOVERY", List.of(
            mcpNode("source"), node("dependent", "left-actor", List.of("source"), false), node("independent", "left-actor", List.of(), false)),
            List.of(selected), 1);
        String taskId = str(created, "id");
        String alias = str(objects(map(created, "mcpAuthorization").get("bindings")).getFirst(), "alias");
        AtomicBoolean skipOriginalAction = new AtomicBoolean();
        fixture.set((prompt, results, names) -> {
            if (!node(prompt, "source")) return ordinary(prompt);
            assertTrue(names.contains(alias));
            if (skipOriginalAction.get()) return answer("I claim recovery without calling MCP.");
            if (results.isEmpty()) return call(alias, obj());
            Map<String, Object> tool = result(results, 0);
            assertEquals("ACKNOWLEDGED", str(tool, "state"));
            assertFalse(bool(map(tool, "result"), "isError", false));
            return answer("Recovered fixed MCP action and completed the node.");
        });

        engine.action(taskId, "approve", obj());
        Map<String, Object> waiting = awaitTask(taskId, Set.of("WAITING_INPUT"));
        String previousRunId = str(waiting, "workflowRunId");
        Map<String, Object> previousRun = store.get("workflowRun", previousRunId);
        Map<String, Object> previousOperation = store.list("mcpOperation").getFirst();
        Map<String, Object> previousOperationSnapshot = new LinkedHashMap<>(previousOperation);
        assertTrue(McpManager.confirmedServiceUnavailable(previousOperation));
        assertEquals("BLOCKED", str(map(map(previousRun, "nodes"), "dependent"), "state"));
        assertEquals("SUCCEEDED", str(map(map(previousRun, "nodes"), "independent"), "state"));

        endpoint.offline.set(false);
        skipOriginalAction.set(true);
        reauthorizeMcp(taskId);
        restartMcpWorkflow(taskId);
        engine.action(taskId, "approve", obj());
        Map<String, Object> stillWaiting = awaitTask(taskId, Set.of("WAITING_INPUT"));
        String intermediateRunId = str(stillWaiting, "workflowRunId");
        Map<String, Object> intermediate = store.get("workflowRun", intermediateRunId);
        assertEquals(previousRunId, str(intermediate, "previousRunId"));
        Map<String, Object> intermediateNodes = map(intermediate, "nodes");
        assertEquals(str(previousOperation, "id"), str(map(map(intermediateNodes, "source"), "mcpDependency"), "operationId"));
        assertEquals("BLOCKED", str(map(intermediateNodes, "dependent"), "state"));
        assertEquals("SUCCEEDED", str(map(intermediateNodes, "independent"), "state"));
        assertEquals(1, store.list("mcpOperation").size());
        assertEquals(0, endpoint.externalCalls.get());

        skipOriginalAction.set(false);
        reauthorizeMcp(taskId);
        restartMcpWorkflow(taskId);
        engine.action(taskId, "approve", obj());

        Map<String, Object> completed = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        String currentRunId = str(completed, "workflowRunId");
        Map<String, Object> currentRun = store.get("workflowRun", currentRunId);
        List<Map<String, Object>> operations = store.list("mcpOperation").stream()
            .filter(operation -> taskId.equals(str(operation, "taskId")) && str(previousOperation, "actionKey").equals(str(operation, "actionKey")))
            .toList();
        assertNotEquals(previousRunId, currentRunId);
        assertEquals(intermediateRunId, str(currentRun, "previousRunId"));
        assertTrue(num(currentRun, "generation", 0) > num(previousRun, "generation", 0));
        Map<String, Object> currentExecution = store.get("taskExecution", str(currentRun, "taskExecutionId"));
        assertEquals("USER_APPROVAL", str(currentExecution, "trigger"));
        assertEquals(previousOperationSnapshot, store.get("mcpOperation", str(previousOperation, "id")));
        assertEquals(2, operations.size());
        Map<String, Object> retried = operations.stream().filter(operation -> currentRunId.equals(str(operation, "workflowRunId"))).findFirst().orElseThrow();
        assertEquals(previousOperation.get("id"), retried.get("previousOperationId"));
        assertEquals(num(map(completed, "mcpAuthorization"), "version", -1), num(retried, "authorizationVersion", -2));
        assertEquals("ACKNOWLEDGED", str(retried, "state"));
        assertEquals(1, endpoint.externalCalls.get());
        assertEquals("SUCCEEDED", str(map(map(currentRun, "nodes"), "source"), "state"));
        assertEquals("SUCCEEDED", str(map(map(currentRun, "nodes"), "dependent"), "state"));
        assertEquals("SUCCEEDED", str(map(map(currentRun, "nodes"), "independent"), "state"));
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void workflowRestartResumeAndOptionalBindingRemovalRecoverUnavailableMcp() throws Exception {
        McpManager manager = enableMcp();
        McpEndpoint endpoint = new McpEndpoint("optional-or-resumed", false);
        Map<String, Object> selected = endpoint.register(manager);
        endpoint.offline.set(true);
        Map<String, Object> created = task("MCP_RESTART_RESUME", List.of(
            mcpNode("source"), node("dependent", "left-actor", List.of("source"), false)),
            List.of(selected), 1);
        String taskId = str(created, "id");
        String alias = str(objects(map(created, "mcpAuthorization").get("bindings")).getFirst(), "alias");
        AtomicBoolean skipAction = new AtomicBoolean();
        fixture.set((prompt, results, names) -> {
            if (!node(prompt, "source")) return ordinary(prompt);
            if (skipAction.get() || !names.contains(alias)) return answer("Completed source node under current authorization.");
            if (results.isEmpty()) return call(alias, obj());
            Map<String, Object> tool = result(results, 0);
            assertEquals("ACKNOWLEDGED", str(tool, "state"));
            return answer("Completed source node after cross-generation resume.");
        });

        engine.action(taskId, "approve", obj());
        Map<String, Object> firstWaiting = awaitTask(taskId, Set.of("WAITING_INPUT"));
        String firstRunId = str(firstWaiting, "workflowRunId");
        Map<String, Object> firstOp = store.list("mcpOperation").stream()
            .filter(op -> taskId.equals(str(op, "taskId"))).findFirst().orElseThrow();
        assertTrue(McpManager.confirmedServiceUnavailable(firstOp));

        endpoint.offline.set(false);
        skipAction.set(true);
        reauthorizeMcp(taskId);
        restartMcpWorkflow(taskId);
        engine.action(taskId, "approve", obj());
        Map<String, Object> secondWaiting = awaitTask(taskId, Set.of("WAITING_INPUT"));
        String secondRunId = str(secondWaiting, "workflowRunId");
        assertNotEquals(firstRunId, secondRunId);
        assertEquals(0, endpoint.externalCalls.get());

        skipAction.set(false);
        engine.action(taskId, "resume", obj());
        Map<String, Object> resumedCompleted = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals(secondRunId, str(resumedCompleted, "workflowRunId"));
        assertEquals(1, endpoint.externalCalls.get());

        endpoint.offline.set(true);
        Map<String, Object> optionalTask = task("MCP_OPTIONAL_REMOVAL", List.of(
            mcpNode("source"), node("dependent", "left-actor", List.of("source"), false)),
            List.of(selected), 1);
        String optionalTaskId = str(optionalTask, "id");
        engine.action(optionalTaskId, "approve", obj());
        awaitTask(optionalTaskId, Set.of("WAITING_INPUT"));
        Map<String, Object> auth = map(store.get("task", optionalTaskId), "mcpAuthorization");
        engine.action(optionalTaskId, "mcp-authorization", obj("expectedVersion", auth.get("version"),
            "mcpBindings", List.of(), "mcpBudget", obj("maxCalls", 4, "maxDurationMs", 120000)));
        restartMcpWorkflow(optionalTaskId);
        engine.action(optionalTaskId, "approve", obj());
        Map<String, Object> removedCompleted = awaitTask(optionalTaskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals("SUCCEEDED", str(map(map(store.get("workflowRun", str(removedCompleted, "workflowRunId")), "nodes"), "source"), "state"));
        assertEquals("SUCCEEDED", str(map(map(store.get("workflowRun", str(removedCompleted, "workflowRunId")), "nodes"), "dependent"), "state"));
        assertEquals(1, endpoint.externalCalls.get());
        assertTrue(errors.isEmpty(), errors.toString());
    }

    private void reauthorizeMcp(String taskId) {
        Map<String, Object> authorization = map(store.get("task", taskId), "mcpAuthorization");
        engine.action(taskId, "mcp-authorization", obj("expectedVersion", authorization.get("version"),
            "mcpBindings", authorization.get("bindings"), "mcpBudget", obj("maxCalls", 4, "maxDurationMs", 120000)));
    }

    private void restartMcpWorkflow(String taskId) {
        Map<String, Object> task = store.get("task", taskId), snapshot = map(task, "workflow");
        Map<String, Object> routeVersions = new LinkedHashMap<>();
        for (Map<String, Object> binding : objects(snapshot.get("bindings"))) {
            Map<String, Object> route = map(binding, "routeSnapshot");
            if (!str(route, "id").equals(str(task, "routeId"))) routeVersions.put(str(route, "id"), route.get("version"));
        }
        Map<String, Object> selection = obj("definitionId", snapshot.get("definitionId"), "version", snapshot.get("version"),
            "digest", snapshot.get("digest"), "rootRouteVersion", num(map(task, "routeSnapshot"), "version", 1),
            "allowedRouteVersions", routeVersions);
        engine.action(taskId, "workflow-restart", obj("selection", selection, "expectedSnapshotDigest", snapshot.get("snapshotDigest"),
            "expectedRunId", task.get("workflowRunId"), "expectedVersion", runtime.fingerprint(str(task, "workspace")),
            "note", "核对 MCP 原动作和当前授权后重开"));
    }

    @Test
    void declaredNodeCompetitionCancelsOnlyTheWaitingAttemptBeforeItsFirstWorkerAction() throws Exception {
        String resourceId = stageResource("Original node lane"), key = StageResourceCatalog.resourceKey(resourceId);
        CountDownLatch reached = new CountDownLatch(1);
        fixture.set((prompt, results, names) -> {
            if (node(prompt, "holder")) {
                reached.countDown();
                assertTrue(release.await(90, TimeUnit.SECONDS), "The original response must be released by the same fixture");
                return answer("Original declared resource holder completed");
            }
            if (node(prompt, "waiter")) throw new AssertionError("The cancelled node must never reach an HTTP model request");
            return ordinary(prompt);
        });
        Map<String, Object> holderNode = node("holder", "left-actor", List.of(), false);
        holderNode.put("resources", List.of(resourceId));
        Map<String, Object> waiterNode = node("waiter", "left-actor", List.of(), false);
        waiterNode.put("resources", List.of(resourceId));
        String firstTask = str(task("DECLARED_HOLDER", List.of(holderNode)), "id");
        String secondTask = str(task("DECLARED_WAITER", List.of(waiterNode)), "id");
        engine.action(firstTask, "approve", obj());
        assertTrue(reached.await(90, TimeUnit.SECONDS));
        Map<String, Object> original = store.list("workflowResourceLease").stream().filter(value -> firstTask.equals(str(value, "taskId"))).findFirst().orElseThrow();
        assertEquals("HELD", original.get("state"));
        assertEquals(1, resources.snapshot().get(key));
        engine.action(secondTask, "approve", obj());
        Map<String, Object> waiting = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (System.nanoTime() < deadline) {
            waiting = store.list("workflowResourceLease").stream().filter(value -> secondTask.equals(str(value, "taskId")) && "WAITING".equals(str(value, "state"))).findFirst().orElse(null);
            if (waiting != null && resources.diagnostics().waiters().stream().anyMatch(value -> secondTask.equals(value.owner().taskId()))) break;
            Thread.sleep(20);
        }
        assertNotNull(waiting, "The second original node must wait for the declared capacity");
        String waitingAttempt = str(waiting, "workflowNodeAttemptId"), waitingRun = str(waiting, "agentRunId");
        assertTrue(store.list("operation").stream().noneMatch(operation -> waitingRun.equals(str(operation, "agentRunId"))));
        assertEquals(0, num(map(store.get("task", secondTask), "budget"), "usedCalls", -1));
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.workflows().stageResources().setEnabled(resourceId, obj("expectedVersion", 1, "enabled", false))).status());
        engine.action(secondTask, "cancel", obj());
        awaitTask(secondTask, Set.of("CANCELLED"));
        Map<String, Object> cancelled = store.get("workflowResourceLease", waitingAttempt);
        assertEquals("RELEASED", cancelled.get("state"));
        assertEquals(true, cancelled.get("neverGranted"));
        assertEquals(original, store.get("workflowResourceLease", str(original, "id")));
        assertEquals(1, resources.snapshot().get(key));
        assertTrue(store.list("modelRequest").stream().noneMatch(request -> secondTask.equals(str(request, "taskId"))));
        assertTrue(store.list("operation").stream().noneMatch(operation -> waitingRun.equals(str(operation, "agentRunId"))));
        release.countDown();
        awaitTask(firstTask, Set.of("AWAITING_ACCEPTANCE"));
        Map<String, Object> completed = store.get("workflowResourceLease", str(original, "id"));
        assertEquals("RELEASED", completed.get("state"));
        assertEquals(map(original, "lease"), map(completed, "lease"));
        assertTrue(resources.snapshot().isEmpty());
        assertEquals("base\n", Files.readString(source.resolve("src/source.txt")));
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void forwardDiamondRunsTwoActualModelsAndJoinsOnlyOriginalAncestorEvidence() throws Exception {
        CountDownLatch roots = new CountDownLatch(2); AtomicInteger overlap = new AtomicInteger();
        fixture.set((prompt, results, names) -> {
            if (node(prompt, "left") || node(prompt, "right")) {
                // 两个节点依次复制同一基线，先到的 HTTP 请求须等另一份工作区就绪。
                roots.countDown();
                assertTrue(roots.await(PARALLEL_HTTP_WAIT_SECONDS, TimeUnit.SECONDS),
                    () -> "Both ready nodes must reach actual HTTP while the other is held, observed=" + observed);
                overlap.accumulateAndGet(resources.activeModels(), Math::max);
                assertFalse(prompt.contains("LEFT_ONLY_NODE_EVIDENCE")); assertFalse(prompt.contains("RIGHT_ONLY_NODE_EVIDENCE"));
                return answer(node(prompt, "left") ? "LEFT_ONLY_NODE_EVIDENCE" : "RIGHT_ONLY_NODE_EVIDENCE");
            }
            if (node(prompt, "join")) {
                assertTrue(prompt.contains("LEFT_ONLY_NODE_EVIDENCE")); assertTrue(prompt.contains("RIGHT_ONLY_NODE_EVIDENCE"));
                assertFalse(names.contains("delegate_agent")); assertFalse(names.contains("run_command")); return write(prompt, results);
            }
            return ordinary(prompt);
        });
        Map<String, Object> created = task("FORWARD_DIAMOND", List.of(node("join", "writer-actor", List.of("left", "right"), true), node("left", "left-actor", List.of(), false), node("right", "right-actor", List.of(), false)));
        String taskId = str(created, "id"); engine.action(taskId, "approve", obj()); Map<String, Object> finished = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals(2, overlap.get()); assertEquals("done\n", Files.readString(Path.of(str(finished, "workspace")).resolve("src/source.txt"))); assertEquals("base\n", Files.readString(source.resolve("src/source.txt")));
        List<Map<String, Object>> attempts = store.list("workflowNodeAttempt"); assertEquals(3, attempts.size()); assertTrue(attempts.stream().allMatch(attempt -> "SUCCEEDED".equals(str(attempt, "state"))));
        assertEquals(3, attempts.stream().map(attempt -> str(attempt, "workspace")).distinct().count());
        Map<String, Object> join = attempts.stream().filter(attempt -> "join".equals(str(attempt, "nodeId"))).findFirst().orElseThrow();
        assertEquals(Set.of("left:result", "right:result"), map(join, "inputs").keySet()); assertEquals("INTEGRATED", join.get("integrationState"));
        assertTrue(observed.stream().filter(value -> value.get("nodeId") != null).allMatch(value -> !str(store.get("modelRequest", str(value, "requestId")), "workflowNodeAttemptId").isBlank()));
        assertEquals("PASSED", str(map(finished, "verification"), "status")); assertEquals("APPROVED", str(map(finished, "review"), "status"));
        engine.action(taskId, "accept", obj()); assertEquals("COMPLETED", str(store.get("task", taskId), "state")); assertTrue(errors.isEmpty(), errors.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"proposalFile", "noFile", "independentFile"})
    void proposalChecksActualFileHandoffsAcrossOrderingDependencies(String mode) throws Exception {
        boolean writesFile = !"noFile".equals(mode);
        boolean readsProposal = !"independentFile".equals(mode);
        var first = node("first", "left-actor", List.of(), false);
        first.put("kind", "PROPOSAL");
        var writer = node("writer", "writer-actor", List.of("first"), true);
        if (!readsProposal) writer.put("inputs", List.of("goal"));
        var next = node("next", "right-actor", List.of("writer"), false);
        next.put("kind", "PROPOSAL");
        next.put("inputs", List.of("goal"));
        AtomicReference<String> observedFile = new AtomicReference<>();
        fixture.set((prompt, results, names) -> {
            if (node(prompt, "first")) return answer("proposal-file-marker");
            if (node(prompt, "writer")) {
                assertEquals(readsProposal, prompt.contains("proposal-file-marker"));
                return writesFile ? write(prompt, results) : answer("No file changes");
            }
            if (node(prompt, "next")) {
                assertFalse(prompt.contains("proposal-file-marker"));
                if (results.isEmpty()) return call("read_file", obj("path", "src/source.txt"));
                observedFile.set(str(result(results, 0), "content"));
            }
            return ordinary(prompt);
        });
        String taskId = str(task("PROPOSAL_FILE_" + mode, List.of(first, writer, next)), "id");
        engine.action(taskId, "approve", obj());
        var task = awaitTask(taskId, Set.of("WAITING_INPUT", "AWAITING_ACCEPTANCE"), 360);
        assertTrue(errors.isEmpty(), errors.toString());
        var attempt = store.list("workflowNodeAttempt").stream().filter(value -> "writer".equals(value.get("nodeId"))).findFirst().orElseThrow();
        assertEquals("SUCCEEDED", attempt.get("state"));
        var evidence = store.get("evidence", str(attempt, "evidenceId"));
        assertEquals(writesFile ? List.of("src/source.txt") : List.of(), evidence.get("changedPaths"));
        if (readsProposal && writesFile) {
            assertEquals("done\n", Files.readString(Path.of(str(attempt, "workspace"), "src/source.txt")));
            assertEquals("WAITING_INPUT", task.get("state"));
            assertTrue(str(task, "error").contains("独立提案"));
            assertTrue(observed.stream().noneMatch(request -> "next".equals(request.get("nodeId"))));
            assertNull(observedFile.get());
            assertEquals("base\n", Files.readString(Path.of(str(task, "workspace"), "src/source.txt")));
        } else {
            assertEquals("AWAITING_ACCEPTANCE", task.get("state"));
            assertEquals(writesFile ? "done\n" : "base\n", observedFile.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void proposalTracksFileSourceThroughReadOnlyNamedProduct(boolean consumesRelay) throws Exception {
        var first = node("first", "left-actor", List.of(), false);
        first.put("kind", "PROPOSAL");
        var same = node("same", "writer-actor", List.of(), true);
        var writer = node("writer", "writer-actor", List.of("first"), true);
        var relay = node("relay", "left-actor", List.of("writer"), false);
        relay.put("inputs", List.of("goal"));
        var next = node("next", "right-actor", List.of("same", "relay"), false);
        next.put("kind", "PROPOSAL");
        next.put("inputs", List.of(consumesRelay ? "relay:result" : "goal"));
        fixture.set((prompt, results, names) -> {
            if (node(prompt, "first")) return answer("proposal-file-marker");
            if (node(prompt, "same") || node(prompt, "writer")) return write(prompt, results);
            if (node(prompt, "relay")) {
                assertFalse(prompt.contains("proposal-file-marker"));
                if (results.isEmpty()) return call("read_file", obj("path", "src/source.txt"));
                assertEquals("done\n", result(results, 0).get("content"));
                return answer("relay-from-file");
            }
            if (node(prompt, "next")) assertEquals(consumesRelay, prompt.contains("relay-from-file"));
            return ordinary(prompt);
        });
        String taskId = str(task("PROPOSAL_FILE_RELAY", List.of(first, same, writer, relay, next), List.of(), 1), "id");
        engine.action(taskId, "approve", obj());
        var task = awaitTask(taskId, Set.of("WAITING_INPUT", "AWAITING_ACCEPTANCE"), 360);
        assertTrue(errors.isEmpty(), errors.toString());
        var attempts = store.list("workflowNodeAttempt").stream().collect(Collectors.toMap(value -> str(value, "nodeId"), value -> value));
        var relayEvidence = store.get("evidence", str(attempts.get("relay"), "evidenceId"));
        assertEquals(List.of(), relayEvidence.get("changedPaths"));
        // 独立分支已写入相同内容，writer 只向 relay 的现场实际写入文件。
        for (String target : List.of("relay", "next")) {
            var handoff = objects(attempts.get(target).get("inputReceipts")).stream()
                .filter(item -> attempts.get("writer").get("id").equals(item.get("sourceAttemptId"))).findFirst().orElseThrow();
            assertEquals(List.of("src/source.txt"), map(handoff, "receipt").get("changedPaths"));
            assertEquals("relay".equals(target) ? List.of("src/source.txt") : List.of(), map(handoff, "receipt").get("writtenPaths"));
        }
        assertEquals(consumesRelay ? "WAITING_INPUT" : "AWAITING_ACCEPTANCE", task.get("state"));
        assertEquals(consumesRelay, observed.stream().noneMatch(request -> "next".equals(request.get("nodeId"))));
        if (consumesRelay) {
            assertTrue(str(task, "error").contains("独立提案"));
            assertEquals("base\n", Files.readString(Path.of(str(task, "workspace"), "src/source.txt")));
        }
        assertEquals(1, map(map(relayEvidence, "reflection"), "ancestorAudit").get("proposalNodeCount"));
    }

    @Test
    void alternateRouteReceivesDeclaredHandoffsAndRepositoryRules() throws Exception {
        String rootGoal = "ROOT_GOAL_FOR_EXPLICIT_WORKFLOW_INPUT", memoryText = "OPTIONAL_MEMORY_FOR_EXPLICIT_WORKFLOW_INPUT";
        String ruleText = "REPOSITORY_RULE_FOR_EVERY_WORKFLOW_NODE", contractText = "Source is correct and the workflow evidence is complete";
        String ancestorText = "ORIGINAL_ANCESTOR_OUTPUT_FOR_DECLARED_HANDOFF";
        Files.writeString(source.resolve("AGENTS.md"), ruleText + "\n");
        git(source, "add", "AGENTS.md"); git(source, "commit", "-m", "add workflow fixture rule");
        Map<String, Object> memory = catalog.saveMemory(obj("projectId", project.get("id"), "kind", "RULE", "source", "AGENTS.md", "content", memoryText));
        fixture.set((prompt, results, names) -> {
            if (node(prompt, "ancestor")) return answer(ancestorText);
            if (node(prompt, "limited") || node(prompt, "explicit")) {
                boolean declared = node(prompt, "explicit");
                assertEquals(declared, prompt.contains(rootGoal));
                assertEquals(declared, prompt.contains(contractText));
                assertEquals(declared, prompt.contains(memoryText));
                assertEquals(declared, prompt.contains("node verify.mjs"));
                assertTrue(prompt.contains(ruleText));
                assertEquals(prompt.indexOf(ruleText), prompt.lastIndexOf(ruleText));
                assertEquals(prompt.indexOf(memoryText), prompt.lastIndexOf(memoryText));
                assertFalse(prompt.contains("sourcePath"));
                assertTrue(prompt.contains(ancestorText));
                assertTrue(prompt.contains("Retain original evidence and follow the confirmed goal."));
                assertTrue(prompt.contains("Complete " + (declared ? "explicit" : "limited") + " with original evidence"));
                assertFalse(names.contains("run_command"));
                return answer(declared ? "Explicit inputs observed" : "Limited inputs observed");
            }
            return ordinary(prompt);
        });
        Map<String, Object> ancestor = node("ancestor", "left-actor", List.of(), false);
        Map<String, Object> limited = node("limited", "right-actor", List.of("ancestor"), false);
        Map<String, Object> explicit = node("explicit", "right-actor", List.of("ancestor"), false);
        explicit.put("inputs", List.of("goal", "contract", "context", "ancestor:result"));
        String taskId = str(task(rootGoal, List.of(ancestor, limited, explicit)), "id");
        engine.action(taskId, "approve", obj());
        Map<String, Object> finished = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertTrue(errors.isEmpty(), errors.toString());

        List<Map<String, Object>> alternateRequests = observed.stream().filter(request -> otherRoute.get("id").equals(request.get("routeId"))).toList();
        assertEquals(2, alternateRequests.size());
        assertEquals(Set.of("limited", "explicit"), alternateRequests.stream().map(request -> str(request, "nodeId")).collect(Collectors.toSet()));
        assertTrue(alternateRequests.stream().allMatch(request -> "/alternate/v1/chat/completions".equals(str(request, "httpPath"))));
        List<Map<String, Object>> attempts = store.list("workflowNodeAttempt");
        Map<String, Object> sourceAttempt = attempts.stream().filter(attempt -> "ancestor".equals(str(attempt, "nodeId"))).findFirst().orElseThrow();
        for (Map<String, Object> attempt : attempts.stream().filter(value -> !"ancestor".equals(str(value, "nodeId"))).toList()) {
            boolean declared = "explicit".equals(str(attempt, "nodeId"));
            Map<String, Object> inputs = map(attempt, "inputs"), handoff = map(inputs, "ancestor:result");
            assertEquals(declared ? Set.of("goal", "contract", "context", "ancestor:result") : Set.of("ancestor:result"), inputs.keySet());
            if (declared) assertEquals(List.of(memory.get("id")), objects(inputs.get("context")).stream().map(item -> item.get("id")).toList());
            assertEquals(sourceAttempt.get("id"), handoff.get("sourceAttemptId"));
            assertEquals(sourceAttempt.get("evidenceId"), handoff.get("evidenceId"));
            assertEquals(sourceAttempt.get("resultVersion"), handoff.get("version"));
            assertEquals(1, num(attempt, "promptInputProjectionVersion", 0));
            assertEquals(1, num(store.get("operation", str(attempt, "inputOperationId")), "promptInputProjectionVersion", 0));
            assertEquals(List.of("AGENTS.md"), objects(attempt.get("projectRuleSources")).stream().map(rule -> str(rule, "source")).toList());
        }
        assertEquals("PASSED", str(map(finished, "verification"), "status"));
        assertEquals("APPROVED", str(map(finished, "review"), "status"));
    }

    @Test
    void pauseOfAnInFlightRequestKeepsUnknownAndBlocksResumeWithoutReplayingAnyNode() throws Exception {
        CountDownLatch held = new CountDownLatch(1); AtomicBoolean holding = new AtomicBoolean(true); AtomicInteger firstCalls = new AtomicInteger();
        fixture.set((prompt, results, names) -> {
            if (node(prompt, "first")) { firstCalls.incrementAndGet(); return answer("ORIGINAL_FIRST_NODE_OUTPUT"); }
            if (node(prompt, "writer")) {
                assertTrue(prompt.contains("ORIGINAL_FIRST_NODE_OUTPUT"));
                if (holding.get()) { held.countDown(); release.await(20, TimeUnit.SECONDS); return answer("Late original response after stop"); }
                return write(prompt, results);
            }
            return ordinary(prompt);
        });
        String taskId = str(task("RESUME_ORIGINAL_NODES", List.of(node("first", "left-actor", List.of(), false), node("writer", "writer-actor", List.of("first"), true))), "id");
        engine.action(taskId, "approve", obj()); assertTrue(held.await(90, TimeUnit.SECONDS), "The original writer request must be observed after baseline and node preparation");
        engine.action(taskId, "pause", obj()); Map<String, Object> paused = awaitTask(taskId, Set.of("UNKNOWN"));
        String workflowId = str(paused, "workflowRunId"); int used = num(map(paused, "budget"), "usedCalls", 0); assertEquals(1, firstCalls.get());
        Map<String, Object> original = store.list("workflowNodeAttempt").stream().filter(attempt -> "first".equals(str(attempt, "nodeId"))).findFirst().orElseThrow();
        assertEquals("SUCCEEDED", original.get("state"));
        assertTrue(store.list("modelRequest").stream().anyMatch(request -> "UNKNOWN".equals(str(request, "state")) && "UNKNOWN".equals(str(request, "remoteOutcome"))));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "resume", obj())).status());
        assertEquals(workflowId, store.get("task", taskId).get("workflowRunId")); assertEquals(1, firstCalls.get());
        assertEquals(original, store.get("workflowNodeAttempt", str(original, "id")));
        assertEquals(List.of(1), store.list("workflowNodeAttempt").stream().filter(attempt -> "writer".equals(str(attempt, "nodeId"))).map(attempt -> num(attempt, "attempt", 0)).toList());
        assertEquals(used, num(map(store.get("task", taskId), "budget"), "usedCalls", 0));
        assertEquals("base\n", Files.readString(source.resolve("src/source.txt"))); assertTrue(errors.isEmpty(), errors.toString()); release.countDown();
    }

    @Test
    void workerCrashDuringWorkflowRequestRecoversUnknownWithoutReplayingTheNode() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        AtomicInteger firstCalls = new AtomicInteger();
        fixture.set((prompt, results, names) -> {
            if (node(prompt, "first")) {
                firstCalls.incrementAndGet();
                held.countDown();
                release.await(20, TimeUnit.SECONDS);
                return answer("Late response from the original workflow request");
            }
            return ordinary(prompt);
        });
        String resourceId = stageResource("Unknown original node lane");
        Map<String, Object> declaredNode = node("first", "left-actor", List.of(), false);
        declaredNode.put("resources", List.of(resourceId));
        String taskId = str(task("WORKER_CRASH_DURING_WORKFLOW_REQUEST", List.of(declaredNode)), "id");
        engine.action(taskId, "approve", obj());
        assertTrue(held.await(90, TimeUnit.SECONDS), "The original node request must reach the HTTP fixture before the worker is stopped");
        Map<String, Object> attempt = store.list("workflowNodeAttempt").stream().filter(value -> "first".equals(str(value, "nodeId"))).findFirst().orElseThrow();
        Map<String, Object> request = store.list("modelRequest").stream().filter(value -> str(attempt, "agentRunId").equals(str(value, "agentRunId"))).findFirst().orElseThrow();
        Map<String, Object> originalModelReservation = store.get("modelRequestLease", str(request, "modelRequestLeaseId"));
        Map<String, Object> originalWorkflow = store.get("workflowRun", str(attempt, "workflowRunId"));
        Map<String, Object> originalReservation = store.get("workflowResourceLease", str(attempt, "id"));
        assertEquals("HELD", originalReservation.get("state"));
        int committedCalls = num(map(store.get("task", taskId), "budget"), "usedCalls", -1);
        long workerPid = num(engine.workerIdentity(), "pid", 0);
        ProcessHandle worker = ProcessHandle.of(workerPid).orElseThrow();
        assertEquals(str(engine.workerIdentity(), "processStartedAt"), worker.info().startInstant().orElseThrow().toString());
        assertEquals("DISPATCHING", str(request, "state"));
        assertEquals(1, firstCalls.get());

        store.close();
        store = null;
        worker.destroyForcibly();
        worker.onExit().get(10, TimeUnit.SECONDS);
        engine.shutdown();
        engine = null;
        release.countDown();

        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        runtime = new ProcessWorkspaceRuntime(mapper, directory.resolve("data").toString());
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        resources = new ResourceManager();
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper);
        engine.recover();

        Map<String, Object> recoveredTask = store.get("task", taskId);
        Map<String, Object> recoveredAttempt = store.get("workflowNodeAttempt", str(attempt, "id"));
        Map<String, Object> recoveredRequest = store.get("modelRequest", str(request, "id"));
        Map<String, Object> recoveredWorkflow = store.get("workflowRun", str(originalWorkflow, "id"));
        Map<String, Object> recoveredAgent = store.get("agentRun", str(attempt, "agentRunId"));
        Map<String, Object> recoveredOperation = store.get("operation", str(recoveredAgent, "operationId"));
        assertEquals("UNKNOWN", str(recoveredTask, "state"));
        assertEquals("UNKNOWN", str(recoveredWorkflow, "state"));
        assertEquals("UNKNOWN", str(recoveredAttempt, "state"));
        assertTrue(recoveredAttempt.containsKey("endedAt"));
        assertEquals("UNKNOWN", str(recoveredAgent, "state"));
        assertEquals("UNKNOWN", str(recoveredRequest, "state"));
        assertEquals("UNKNOWN", str(recoveredRequest, "remoteOutcome"));
        assertEquals("UNKNOWN", str(recoveredOperation, "state"));
        assertEquals("UNKNOWN", str(store.get("workerLease", str(recoveredOperation, "workerLeaseId")), "state"));
        assertEquals(committedCalls, num(map(recoveredTask, "budget"), "usedCalls", -1));
        assertEquals(1, store.list("workflowNodeAttempt").size());
        assertEquals(1, store.list("modelRequest").stream().filter(value -> str(attempt, "agentRunId").equals(str(value, "agentRunId"))).count());
        assertEquals(1, firstCalls.get());
        assertEquals(1, resources.activeModels());
        assertEquals(0, resources.snapshot().getOrDefault("process", 0));
        Map<String, Object> recoveredModelReservation = store.get("modelRequestLease", str(recoveredRequest, "modelRequestLeaseId"));
        assertEquals(originalModelReservation.get("id"), recoveredRequest.get("modelRequestLeaseId"));
        assertEquals("UNKNOWN", recoveredModelReservation.get("state"));
        assertEquals(map(originalModelReservation, "remoteLease"), map(recoveredModelReservation, "remoteLease"));
        assertTrue(resources.diagnostics().holders().stream().anyMatch(holder -> str(originalModelReservation, "id").equals(holder.leaseId())));
        Map<String, Object> recoveredReservation = store.get("workflowResourceLease", str(attempt, "id"));
        assertEquals("UNKNOWN", recoveredReservation.get("state"));
        assertEquals(map(originalReservation, "lease"), map(recoveredReservation, "lease"));
        assertEquals(1, resources.snapshot().get(StageResourceCatalog.resourceKey(resourceId)));
        assertTrue(resources.diagnostics().holders().stream().anyMatch(holder -> map(originalReservation, "lease").get("leaseId").equals(holder.leaseId())));
        assertFalse(resources.admission().blocked());
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "resume", obj())).status());
        assertEquals("base\n", Files.readString(source.resolve("src/source.txt")));
    }

    @Test
    void pauseBeforeTheNextModelRequestReusesOnlyTheCompletedNodeAndKeepsTheRootBudget() throws Exception {
        AtomicInteger firstCalls = new AtomicInteger(); actor("waiting-writer", "developer", str(otherRoute, "id"), true);
        fixture.set((prompt, results, names) -> {
            if (node(prompt, "first")) { firstCalls.incrementAndGet(); return answer("ORIGINAL_FIRST_NODE_OUTPUT"); }
            if (node(prompt, "writer")) { assertTrue(prompt.contains("ORIGINAL_FIRST_NODE_OUTPUT")); return write(prompt, results); }
            return ordinary(prompt);
        });
        String taskId = str(task("RESUME_BEFORE_REQUEST", List.of(node("first", "left-actor", List.of(), false), node("writer", "waiting-writer", List.of("first"), true))), "id");
        try (var blockedRoute = resources.acquire(Map.of("route:" + str(otherRoute, "id"), 1), () -> false)) {
            engine.action(taskId, "approve", obj()); long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90); boolean prepared = false;
            while (System.nanoTime() < deadline) {
                Map<String, Object> writer = store.list("workflowNodeAttempt").stream().filter(attempt -> "writer".equals(str(attempt, "nodeId"))).findFirst().orElse(null);
                if (writer != null && !str(writer, "inputOperationId").isBlank()) {
                    Map<String, Object> run = store.get("agentRun", str(writer, "agentRunId"));
                    if (store.list("operation").stream().anyMatch(operation -> str(run, "id").equals(str(operation, "agentRunId")) && "WORKFLOW_MODEL".equals(str(operation, "kind")) && "DISPATCHED".equals(str(operation, "state")))) {
                        assertEquals(0, num(run, "calls", -1)); prepared = true; break;
                    }
                }
                Thread.sleep(30);
            }
            assertTrue(prepared, "The second node must reach resource waiting without an HTTP model request"); engine.action(taskId, "pause", obj());
            Map<String, Object> paused = awaitTask(taskId, Set.of("PAUSED")); assertEquals(1, firstCalls.get());
            assertEquals(1, num(map(paused, "budget"), "usedCalls", 0)); assertEquals(1, store.list("modelRequest").size());
            Map<String, Object> writer = store.list("workflowNodeAttempt").stream().filter(attempt -> "writer".equals(str(attempt, "nodeId"))).findFirst().orElseThrow();
            Map<String, Object> run = store.get("agentRun", str(writer, "agentRunId"));
            Map<String, Object> operation = store.get("operation", str(run, "operationId"));
            assertEquals("CANCELLED", str(operation, "state"));
            assertEquals("RELEASED", str(store.get("workerLease", str(operation, "workerLeaseId")), "state"));
            Map<String, Object> writeLease = store.get("workspaceWriteLease", str(paused, "workspaceWriteLeaseId"));
            assertEquals("RELEASED", str(writeLease, "state")); assertTrue(bool(writeLease, "protectionReleased", false));
            assertEquals("PAUSED", str(store.get("taskExecution", str(paused, "taskExecutionId")), "state"));
        }
        Map<String, Object> original = store.list("workflowNodeAttempt").stream().filter(attempt -> "first".equals(str(attempt, "nodeId"))).findFirst().orElseThrow();
        String workflowId = str(store.get("task", taskId), "workflowRunId"); engine.action(taskId, "resume", obj()); Map<String, Object> finished = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals(workflowId, finished.get("workflowRunId")); assertEquals(1, firstCalls.get()); assertEquals(original, store.get("workflowNodeAttempt", str(original, "id")));
        assertEquals(List.of(1, 2), store.list("workflowNodeAttempt").stream().filter(attempt -> "writer".equals(str(attempt, "nodeId"))).map(attempt -> num(attempt, "attempt", 0)).sorted().toList());
        assertTrue(num(map(finished, "budget"), "usedCalls", 0) > 1); assertEquals("done\n", Files.readString(Path.of(str(finished, "workspace")).resolve("src/source.txt")));
        assertEquals("base\n", Files.readString(source.resolve("src/source.txt"))); assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void developmentBudgetExhaustionPreservesReserveForRootVerificationAndReview() throws Exception {
        fixture.set((prompt, results, names) -> ordinary(prompt));
        String taskId = str(task("WORKFLOW_BUDGET_RESERVE", List.of(
            node("first", "left-actor", List.of(), false),
            node("second", "left-actor", List.of(), false),
            node("third", "left-actor", List.of(), false))), "id");
        store.editTask(taskId, task -> map(task, "budget").putAll(obj("maxCalls", 6, "reserveCalls", 4)), null, "");

        engine.action(taskId, "approve", obj());
        Map<String, Object> waiting = awaitTask(taskId, Set.of("WAITING_INPUT"));
        Map<String, Object> budget = map(waiting, "budget");
        Map<String, Object> workflow = store.get("workflowRun", str(waiting, "workflowRunId"));

        assertEquals("BUDGET_EXHAUSTED", str(workflow, "state"));
        assertEquals("PASSED", str(map(waiting, "verification"), "status"));
        assertEquals("APPROVED", str(map(waiting, "review"), "status"));
        assertEquals(3, num(budget, "usedCalls", -1));
        assertEquals(2, num(budget, "usedDevelopmentCalls", -1));
        assertEquals(1, num(budget, "usedReservedCalls", -1));
        List<Map<String, Object>> attempts = store.list("workflowNodeAttempt");
        assertTrue(attempts.size() >= 2 && attempts.size() <= 3, attempts.toString());
        assertTrue(attempts.stream().allMatch(attempt -> attempt.containsKey("endedAt")), attempts.toString());
        if (attempts.size() == 3) assertEquals("BUDGET_EXHAUSTED", str(attempts.stream().filter(attempt -> "third".equals(str(attempt, "nodeId"))).findFirst().orElseThrow(), "state"));
        assertEquals(2, store.list("modelRequest").stream().filter(request -> !str(request, "workflowNodeAttemptId").isBlank()).count());
        assertFalse(store.list("modelRequest").stream().anyMatch(request -> "third".equals(str(request, "workflowNodeId"))));
        assertTrue(store.list("agentRun").stream().anyMatch(run -> "review".equals(str(run, "stage")) && bool(run, "reserved", false)));
        assertTrue(store.list("evidence").stream().anyMatch(evidence -> "VERIFICATION".equals(str(evidence, "kind")) && "PASSED".equals(str(evidence, "status"))));
        assertEquals(3, calls.get());
        assertEquals("base\n", Files.readString(source.resolve("src/source.txt")));
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void readOnlyNodeCannotReadOutsideItsScopeOrWriteEvenWhenTheModelRequestsIt() throws Exception {
        fixture.set((prompt, results, names) -> {
            if (node(prompt, "inspect")) {
                assertFalse(names.contains("write_file")); assertFalse(names.contains("delegate_agent"));
                if (results.isEmpty()) return call("read_file", obj("path", "outside.txt"));
                if (results.size() == 1) { assertTrue(result(results, 0).containsKey("error")); assertFalse(str(results.getFirst(), "content").contains("OUTSIDE_PRIVATE_VALUE")); return call("write_file", obj("path", "src/source.txt", "content", "bad", "expectedVersion", "absent")); }
                assertTrue(result(results, 1).containsKey("error")); return answer("Actual scope and read-only denials were observed.");
            }
            return ordinary(prompt);
        });
        String taskId = str(task("READ_ONLY_WORKFLOW", List.of(node("inspect", "left-actor", List.of(), false))), "id"); engine.action(taskId, "approve", obj());
        Map<String, Object> finished = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals("base\n", Files.readString(Path.of(str(finished, "workspace")).resolve("src/source.txt"))); assertEquals("OUTSIDE_PRIVATE_VALUE\n", Files.readString(source.resolve("outside.txt")));
        Map<String, Object> attempt = store.list("workflowNodeAttempt").getFirst(); assertEquals(str(attempt, "inputVersion"), str(attempt, "resultVersion"));
        assertEquals("NOT_INTEGRATED", attempt.get("integrationState")); assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void selectingWorkflowOnRoundtableDraftClearsHandoffVersionFromTaskAndDispatchAuthorization() throws Exception {
        fixture.set((prompt, results, names) -> ordinary(prompt));
        Map<String, Object> input = taskInput("ROUNDTABLE_TO_WORKFLOW", List.of(node("inspect", "left-actor", List.of(), false)), List.of(), 1);
        Object selection = input.remove("workflow");
        input.put("mode", "ROUNDTABLE");
        input.put("goal", input.get("goal") + "。每段限 80 字。");
        Map<String, Object> draft = catalog.createTask(input);
        String taskId = str(draft, "id");
        assertEquals(4, draft.get("roundtableHandoffVersion"));
        assertEquals(80, draft.get("roundtableParagraphLimit"));
        assertEquals(2, draft.get("roundtableCorrectionVersion"));
        assertEquals(2, draft.get("stagePromptVersion"));

        engine.action(taskId, "workflow-selection", obj("selection", selection, "expectedSnapshotDigest", "", "expectedRunId", ""));
        Map<String, Object> selected = store.get("task", taskId);
        assertFalse(selected.containsKey("roundtableHandoffVersion"));
        assertFalse(selected.containsKey("roundtableParagraphLimit"));
        assertFalse(selected.containsKey("roundtableCorrectionVersion"));
        assertFalse(selected.containsKey("stagePromptVersion"));
        String snapshotDigest = str(map(selected, "workflow"), "snapshotDigest");
        assertFalse(snapshotDigest.isBlank());

        engine.action(taskId, "approve", obj());
        Map<String, Object> completed = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        Map<String, Object> authorization = map(store.get("dispatchAction", str(completed, "dispatchActionId")), "authorization");
        assertEquals(snapshotDigest, authorization.get("workflowSnapshotDigest"));
        assertFalse(authorization.containsKey("roundtableHandoffVersion"));
        assertFalse(authorization.containsKey("roundtableParagraphLimit"));
        assertFalse(authorization.containsKey("roundtableCorrectionVersion"));
        assertFalse(authorization.containsKey("stagePromptVersion"));
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void draftGenerationUsesOneRootRequestAndPublishesEditedCandidateOnlyOnce() throws Exception {
        Map<String, Object> created = task("GENERATE_DRAFT", List.of(node("inspect", "left-actor", List.of(), false)));
        String taskId = str(created, "id"); Map<String, Object> originalSnapshot = map(created, "workflow");
        Map<String, Object> dsl = map(originalSnapshot, "dsl");
        String originalModelOutput = mapper.writeValueAsString(obj("name", "Proposed workflow", "dsl", dsl));
        fixture.set((prompt, results, names) -> {
            assertTrue(prompt.contains("阶段 kind=WORKFLOW_GENERATION"));
            assertFalse(names.contains("write_file")); assertFalse(names.contains("run_command")); assertFalse(names.contains("delegate_agent"));
            return answer("```json\r\n" + originalModelOutput + "\r\n```");
        });
        Map<String, Object> request = obj("requestId", id(), "maxCalls", 1, "instructions", "Suggest a read-only workflow", "definitionIds", List.of("left-actor"),
            "expectedVersion", "", "expectedSnapshotDigest", originalSnapshot.get("snapshotDigest"), "expectedRunId", "");
        engine.action(taskId, "generate-workflow", request);
        Map<String, Object> returned = awaitTask(taskId, Set.of("DRAFT"));
        assertEquals(originalSnapshot, map(returned, "workflow")); assertEquals(created.get("plan"), returned.get("plan"));
        assertFalse(bool(map(returned, "contract"), "confirmed", true)); assertTrue(str(returned, "pendingWorkflowGenerationId").isBlank());
        assertEquals(1, calls.get()); assertEquals(1, num(map(returned, "budget"), "usedCalls", 0));
        assertEquals("SUCCEEDED", str(map(returned, "taskExecution"), "state")); assertTrue(store.list("workflowNodeAttempt").isEmpty());
        assertEquals("DRAFT", store.get("taskExecution", str(returned, "taskExecutionId")).get("taskStateAtEnd"));
        Map<String, Object> proposal = store.get("workflowProposal", str(returned, "latestWorkflowProposalId"));
        assertEquals("VALIDATED", proposal.get("state"));
        assertEquals("```json\r\n" + originalModelOutput + "\r\n```", str(store.get("evidence", str(proposal, "evidenceId")), "output"));
        engine.action(taskId, "generate-workflow", request); assertEquals(1, store.list("workflowGeneration").size());
        Map<String, Object> conflicting = new LinkedHashMap<>(request); conflicting.put("maxCalls", 2);
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "generate-workflow", conflicting)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishWorkflowProposal(taskId, str(proposal, "id"), obj("name", "Edited", "expectedSourceDigest", "wrong"))).status());
        Map<String, Object> edited = obj("dslVersion", 1, "inputs", dsl.get("inputs"), "maxParallel", 1, "nodes", dsl.get("nodes"));
        Map<String, Object> publication = obj("name", "Edited", "expectedSourceDigest", proposal.get("sourceDigest"), "dsl", edited);
        Map<String, Object> first = engine.publishWorkflowProposal(taskId, str(proposal, "id"), publication);
        assertEquals("GENERATED_EDIT", str(map(first, "version"), "source"));
        assertEquals(first, engine.publishWorkflowProposal(taskId, str(proposal, "id"), publication));
        Map<String, Object> later = catalog.workflows().save(obj("id", map(first, "definition").get("id"), "expectedVersion", 1, "name", "Later version", "projectId", project.get("id"), "dsl", edited));
        assertEquals(2, num(map(later, "version"), "version", 0));
        assertEquals(map(first, "version"), map(engine.publishWorkflowProposal(taskId, str(proposal, "id"), publication), "version"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishWorkflowProposal(taskId, str(proposal, "id"), obj("name", "Different", "expectedSourceDigest", proposal.get("sourceDigest"), "dsl", edited))).status());
        assertEquals(proposal.get("dsl"), store.get("workflowProposal", str(proposal, "id")).get("dsl"));
        assertEquals(originalSnapshot, map(store.get("task", taskId), "workflow"));
        assertEquals(1, calls.get()); assertTrue(errors.isEmpty(), errors.toString());
    }

    private static void git(Path directory, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git")); command.addAll(List.of(arguments));
        Process child = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8); assertEquals(0, child.waitFor(), output);
    }
}
