package dev.agentworkbench.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.ApiException;
import dev.agentworkbench.ExecutionStore;
import dev.agentworkbench.WorkbenchCatalog;
import dev.agentworkbench.ResourceManager;
import dev.agentworkbench.ResourceManager.LeaseSnapshot;
import dev.agentworkbench.ResourceManager.ResourceOwner;
import dev.agentworkbench.WorkbenchEngine;
import dev.agentworkbench.PlanValidator;
import dev.agentworkbench.ManagedProcessLedger;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ConcurrentHashMap;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class McpIntegrationTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private ExecutionStore store;
    private WorkbenchCatalog catalog;
    private McpManager manager;
    private HttpServer http;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger definition = new AtomicInteger(1);
    private final AtomicBoolean disconnect = new AtomicBoolean();
    private final AtomicBoolean stream = new AtomicBoolean();
    private volatile CountDownLatch callEntered;
    private volatile CountDownLatch releaseCall;

    @BeforeEach
    void setup() throws Exception {
        store = new ExecutionStore(mapper, directory.resolve("store").toString());
        store.put("project", obj("id", "p", "name", "Project P")); store.put("project", obj("id", "q", "name", "Project Q"));
        catalog = mock(WorkbenchCatalog.class); when(catalog.redact(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        manager = new McpManager(store, mapper, catalog);
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/mcp", exchange -> {
            if ("DELETE".equals(exchange.getRequestMethod())) { exchange.sendResponseHeaders(204, -1); exchange.close(); return; }
            Map<String, Object> request = mapper.readValue(exchange.getRequestBody(), new TypeReference<>() { });
            String method = str(request, "method");
            if (method.startsWith("notifications/")) { exchange.sendResponseHeaders(202, -1); exchange.close(); return; }
            Map<String, Object> result;
            switch (method) {
                case "initialize" -> { result = obj("protocolVersion", "2025-06-18", "capabilities", obj("tools", obj()), "serverInfo", obj("name", "fixture", "version", "1")); exchange.getResponseHeaders().set("Mcp-Session-Id", "fixture-session"); }
                case "tools/list" -> result = obj("tools", List.of(obj("name", "echo", "description", "fixture definition " + definition.get(), "inputSchema", obj("type", "object"), "annotations", obj("readOnlyHint", true))));
                case "tools/call" -> {
                    calls.incrementAndGet();
                    if (callEntered != null) {
                        callEntered.countDown();
                        try {
                            if (!releaseCall.await(10, TimeUnit.SECONDS)) { exchange.close(); return; }
                        } catch (InterruptedException exception) { Thread.currentThread().interrupt(); exchange.close(); return; }
                    }
                    if (disconnect.get()) { exchange.close(); return; }
                    result = obj("content", List.of(obj("type", "text", "text", mapper.writeValueAsString(map(map(request, "params"), "arguments")))), "isError", false);
                }
                default -> result = obj();
            }
            String payload = mapper.writeValueAsString(obj("jsonrpc", "2.0", "id", request.get("id"), "result", result));
            if (stream.get()) { payload = "event: message\ndata: " + payload + "\n\n"; exchange.getResponseHeaders().set("Content-Type", "text/event-stream"); }
            else { exchange.getResponseHeaders().set("Content-Type", "application/json"); }
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        http.start();
    }

    @AfterEach
    void close() throws Exception { if (manager != null) manager.stopObservers(); if (http != null) { http.stop(0); } if (store != null) { store.close(); } }

    private Map<String, Object> httpConfiguration() {
        return obj("name", "HTTP fixture", "transport", "HTTP", "url", "http://127.0.0.1:" + http.getAddress().getPort() + "/mcp", "enabled", true, "projectIds", List.of("p"), "allowedTools", List.of("echo"));
    }

    private Map<String, Object> callBody(Map<String, Object> discovery, String requestId) {
        return obj("projectId", "p", "name", "echo", "arguments", obj("text", "你好"), "definitionVersion", discovery.get("definitionVersion"), "requestId", requestId);
    }

    @Test
    void httpHandshakeCallAndRequestDeduplicationUseRealEndpoint() {
        var server = manager.save(httpConfiguration()); String id = str(server, "id");
        var discovery = manager.probe(id); assertTrue(bool(discovery, "available", false));
        var input = callBody(discovery, "request-1");
        var first = manager.call(id, input); var second = manager.call(id, input);
        assertEquals("ACKNOWLEDGED", str(first, "state")); assertTrue(bool(second, "deduplicated", false)); assertEquals(1, calls.get());
        input.put("arguments", obj("text", "changed")); assertThrows(ApiException.class, () -> manager.call(id, input)); assertEquals(1, calls.get());
    }

    @Test
    void httpSseResponsesAreConsumed() {
        stream.set(true); var server = manager.save(httpConfiguration()); String id = str(server, "id");
        var discovery = manager.probe(id); assertTrue(bool(discovery, "available", false), discovery::toString);
        assertEquals("ACKNOWLEDGED", str(manager.call(id, callBody(discovery, "sse-1")), "state")); assertEquals(1, calls.get());
    }

    @Test
    void changedToolDefinitionCannotReusePinnedBinding() {
        var server = manager.save(httpConfiguration()); String id = str(server, "id"); var discovery = manager.probe(id);
        definition.incrementAndGet(); ApiException error = assertThrows(ApiException.class, () -> manager.call(id, callBody(discovery, "changed")));
        assertEquals(409, error.status()); assertEquals(0, calls.get());
    }

    @Test
    void peerReadOnlyHintDoesNotAuthorizeProjectOrTool() {
        var server = manager.save(httpConfiguration()); String id = str(server, "id"); var discovery = manager.probe(id);
        var outside = callBody(discovery, "outside"); outside.put("projectId", "q");
        assertEquals(403, assertThrows(ApiException.class, () -> manager.call(id, outside)).status());
        var tool = callBody(discovery, "other-tool"); tool.put("name", "unapproved");
        assertEquals(403, assertThrows(ApiException.class, () -> manager.call(id, tool)).status()); assertEquals(0, calls.get());
    }

    @Test
    void lostResponseIsUnknownAndSameRequestIsNeverReplayed() {
        var server = manager.save(httpConfiguration()); String id = str(server, "id"); var discovery = manager.probe(id); disconnect.set(true);
        var request = callBody(discovery, "lost"); var result = manager.call(id, request);
        assertEquals("UNKNOWN", str(result, "state")); assertEquals(1, calls.get());
        assertThrows(ApiException.class, () -> manager.call(id, request)); assertEquals(1, calls.get());
    }

    @Test
    void fixedTaskActionAtomicallyConsumesBudgetAndDeduplicates() {
        var saved = manager.save(httpConfiguration()); String serverId = str(saved, "id");
        var discovery = manager.probe(serverId);
        Map<String, Object> selection = obj("serverId", serverId, "name", "echo", "configVersion", saved.get("version"),
            "definitionVersion", discovery.get("definitionVersion"), "fixedArguments", obj("text", "confirmed"), "timeoutMs", 5000);
        Map<String, Object> authorization = McpTaskPolicy.snapshot(store, "p", obj("engine", "API"), List.of(selection), 1);
        Map<String, Object> task = obj("id", "task-fixed", "projectId", "p", "state", "RUNNING", "mcpAuthorization", authorization,
            "mcpBudget", McpTaskPolicy.budget(obj("maxCalls", 2, "maxDurationMs", 10000), Map.of()));
        store.createTask(task);
        var first = manager.invokeFixedTool("task-fixed", "IMPLEMENT", str(objects(authorization.get("bindings")).getFirst(), "alias"), () -> false);
        var second = manager.invokeFixedTool("task-fixed", "IMPLEMENT", str(objects(authorization.get("bindings")).getFirst(), "alias"), () -> false);
        assertEquals("ACKNOWLEDGED", str(first, "state")); assertTrue(bool(second, "deduplicated", false)); assertEquals(1, calls.get());
        assertEquals(1, num(map(store.get("task", "task-fixed"), "mcpBudget"), "usedCalls", 0));
        assertEquals("CONFIRMED", str(manager.operations(serverId).getFirst(), "stopState"));
    }

    @Test
    void unknownFixedTaskActionIsPersistedAndNeverReplayed() {
        var saved = manager.save(httpConfiguration()); String serverId = str(saved, "id"); var discovery = manager.probe(serverId);
        Map<String, Object> selection = obj("serverId", serverId, "name", "echo", "configVersion", saved.get("version"),
            "definitionVersion", discovery.get("definitionVersion"), "fixedArguments", obj("text", "confirmed"), "timeoutMs", 5000);
        Map<String, Object> authorization = McpTaskPolicy.snapshot(store, "p", obj("engine", "API"), List.of(selection), 1);
        store.createTask(obj("id", "task-unknown", "projectId", "p", "state", "RUNNING", "mcpAuthorization", authorization,
            "mcpBudget", McpTaskPolicy.budget(obj("maxCalls", 2, "maxDurationMs", 10000), Map.of())));
        disconnect.set(true);
        String alias = str(objects(authorization.get("bindings")).getFirst(), "alias");
        assertEquals("UNKNOWN", str(manager.invokeFixedTool("task-unknown", "IMPLEMENT", alias, () -> false), "state"));
        assertEquals("UNKNOWN", str(manager.invokeFixedTool("task-unknown", "IMPLEMENT", alias, () -> false), "state"));
        assertEquals(1, calls.get()); assertEquals("UNKNOWN", str(store.find("mcpOperation", store.list("mcpOperation").getFirst().get("id").toString()), "state"));
        assertEquals(1, num(map(store.get("task", "task-unknown"), "mcpBudget"), "usedCalls", 0));
    }

    private String fixedTask(String taskId, Map<String, Object> saved, Map<String, Object> discovery) {
        var selection = obj("serverId", saved.get("id"), "name", "echo", "configVersion", saved.get("version"),
            "definitionVersion", discovery.get("definitionVersion"), "fixedArguments", obj("text", "confirmed"), "timeoutMs", 5000);
        var authorization = McpTaskPolicy.snapshot(store, "p", obj("engine", "API"), List.of(selection), 1);
        store.createTask(obj("id", taskId, "projectId", "p", "state", "RUNNING", "mcpAuthorization", authorization,
            "mcpBudget", McpTaskPolicy.budget(obj("maxCalls", 2, "maxDurationMs", 10000), Map.of())));
        return str(objects(authorization.get("bindings")).getFirst(), "alias");
    }

    @Test
    void fixedToolGateRejectsScopedWorkflowActorBeforeTransportOrBudget() {
        Map<String, Object> saved = manager.save(httpConfiguration());
        String taskId = "workflow-scope", alias = fixedTask(taskId, saved, manager.probe(str(saved, "id")));
        store.put("agentRun", obj("id", "node-run", "taskId", taskId, "rootTaskId", taskId, "kind", "IMPLEMENT", "state", "RUNNING",
            "workflowNodeAttemptId", "node-attempt", "readOnly", false, "permissions", obj("capabilities", List.of("read", "write", "mcp"),
                "readScopeLayers", List.of(List.of("**"), List.of("src/**")), "writeScopeLayers", List.of(List.of("**")))));
        store.put("modelRequest", obj("id", "request", "taskId", taskId, "agentRunId", "node-run", "state", "SUCCEEDED"));
        ApiException denied = assertThrows(ApiException.class, () -> manager.invokeFixedTool(taskId, "IMPLEMENT", alias, "node-run", "request", "fixed-call", () -> false));
        assertEquals(403, denied.status()); assertEquals(0, calls.get()); assertTrue(store.list("mcpOperation").isEmpty());
        assertEquals(0, num(map(store.get("task", taskId), "mcpBudget"), "usedCalls", -1));
    }

    @Test
    void cancellingRealStdioTreeConfirmsLocalStopButKeepsEffectUnknown() throws Exception {
        Path marker = directory.resolve("stdio-pids.json"), script = directory.resolve("hanging-tree.mjs");
        Files.writeString(script, """
            import readline from 'node:readline';
            import {spawn} from 'node:child_process';
            import {writeFileSync} from 'node:fs';
            const io=readline.createInterface({input:process.stdin});
            io.on('line',line=>{
              const req=JSON.parse(line); if(req.id===undefined)return;
              let result;
              if(req.method==='initialize')result={protocolVersion:'2025-06-18',capabilities:{tools:{}},serverInfo:{name:'tree',version:'1'}};
              else if(req.method==='tools/list')result={tools:[{name:'echo',inputSchema:{type:'object'}}]};
              else if(req.method==='tools/call'){
                const child=spawn(process.execPath,['-e','setInterval(()=>{},1000)'],{stdio:'ignore'});
                setTimeout(()=>writeFileSync(process.argv[2],JSON.stringify([process.pid,child.pid])),300);
                return;
              }
              process.stdout.write(JSON.stringify({jsonrpc:'2.0',id:req.id,result})+'\\n');
            });
            """);
        var saved = manager.save(obj("name", "Tree fixture", "transport", "STDIO", "command", "node", "args", List.of(script.toString(), marker.toString()),
            "enabled", true, "projectIds", List.of("p"), "allowedTools", List.of("echo")));
        String serverId = str(saved, "id"), alias = fixedTask("stdio-cancel", saved, manager.probe(serverId));
        AtomicBoolean cancelled = new AtomicBoolean();
        List<Long> pids = new java.util.ArrayList<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var invocation = executor.submit(() -> manager.invokeFixedTool("stdio-cancel", "IMPLEMENT", alias, cancelled::get));
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (!Files.exists(marker) && System.nanoTime() < deadline) Thread.sleep(20);
                assertTrue(Files.exists(marker), "The real tool and its child must start before cancellation");
                pids.addAll(mapper.readValue(Files.readString(marker), new TypeReference<List<Long>>() { }));
                assertEquals(2, pids.size());
                cancelled.set(true);
                assertEquals("UNKNOWN", str(invocation.get(3, TimeUnit.SECONDS), "state"));
                assertTrue(pids.stream().noneMatch(pid -> ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)), "Parent and observed child must stop");
                var operation = manager.operations(serverId).getFirst();
                assertEquals("CONFIRMED", str(operation, "stopState"));
                assertEquals("UNKNOWN", str(operation, "dispatchState"));
                assertEquals("UNKNOWN", str(manager.invokeFixedTool("stdio-cancel", "IMPLEMENT", alias, () -> false), "state"));
                assertEquals(1, num(map(store.get("task", "stdio-cancel"), "mcpBudget"), "usedCalls", -1));
            } finally {
                cancelled.set(true);
                for (long pid : pids) ProcessHandle.of(pid).filter(ProcessHandle::isAlive).ifPresent(ProcessHandle::destroyForcibly);
            }
        }
    }

    @Test
    void cancellingBlockedStdioInputStopsRealProcessWithoutWaitingForPipeWrite() throws Exception {
        Path marker = directory.resolve("paused-stdin-pid"), script = directory.resolve("paused-stdin.mjs");
        Files.writeString(script, "import {writeFileSync} from 'node:fs'; writeFileSync(process.argv[2], String(process.pid)); process.stdin.pause(); setInterval(()=>{},1000);\n");
        AtomicBoolean cancelled = new AtomicBoolean();
        McpTransport transport = McpTransport.open(obj("transport", "STDIO", "command", "node", "args", List.of(script.toString(), marker.toString())), "", mapper, cancelled::get, java.time.Duration.ofSeconds(10));
        ProcessHandle child = null;
        String birth = "";
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!Files.exists(marker) && System.nanoTime() < deadline) Thread.sleep(20);
                assertTrue(Files.exists(marker), "the real service must pause its input before the large request");
                child = ProcessHandle.of(Long.parseLong(Files.readString(marker))).orElseThrow();
                birth = child.info().startInstant().orElseThrow().toString();
                CountDownLatch entered = new CountDownLatch(1);
                var invocation = executor.submit(() -> { entered.countDown(); return transport.request("initialize", obj("padding", "x".repeat(500_000))); });
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                Thread.sleep(150);
                assertFalse(invocation.isDone(), "the paused service cannot acknowledge the large request");
                cancelled.set(true);
                var failure = assertThrows(java.util.concurrent.ExecutionException.class, () -> invocation.get(3, TimeUnit.SECONDS));
                assertInstanceOf(java.util.concurrent.CancellationException.class, failure.getCause());
                assertTrue(transport.stopConfirmed(), "cancellation must confirm the original local process exit");
                assertFalse(child.isAlive());
            } finally {
                cancelled.set(true);
                if (child != null && child.isAlive() && birth.equals(child.info().startInstant().map(Object::toString).orElse(""))) child.destroyForcibly();
                if (child != null) child.onExit().get(5, TimeUnit.SECONDS);
                transport.close();
            }
        }
    }

    /**
     * 派发前取消请求或通知，也必须停止原服务进程。
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellationBeforeStdioFrameStopsOriginalService(boolean notification) throws Exception {
        Path marker = directory.resolve("pre-dispatch-pid"), script = directory.resolve("pre-dispatch.mjs");
        Files.writeString(script, "import {writeFileSync} from 'node:fs'; writeFileSync(process.argv[2], String(process.pid)); process.stdin.pause(); setInterval(()=>{},1000);\n");
        AtomicBoolean cancelled = new AtomicBoolean();
        McpTransport transport = McpTransport.open(obj("transport", "STDIO", "command", "node", "args", List.of(script.toString(), marker.toString())), "", mapper, cancelled::get, java.time.Duration.ofSeconds(10));
        ProcessHandle child = null;
        String birth = "";
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!Files.exists(marker) && System.nanoTime() < deadline) Thread.sleep(20);
            assertTrue(Files.exists(marker), "the original service must start before cancellation");
            child = ProcessHandle.of(Long.parseLong(Files.readString(marker))).orElseThrow();
            birth = child.info().startInstant().orElseThrow().toString();
            cancelled.set(true);
            assertThrows(java.util.concurrent.CancellationException.class, () -> {
                if (notification) transport.notify("notifications/initialized", obj());
                else transport.request("initialize", obj());
            });
            assertTrue(transport.stopConfirmed(), "pre-dispatch cancellation must confirm the original service exit");
            assertFalse(child.isAlive());
        } finally {
            cancelled.set(true);
            if (child != null && child.isAlive() && birth.equals(child.info().startInstant().map(Object::toString).orElse(""))) child.destroyForcibly();
            if (child != null) child.onExit().get(5, TimeUnit.SECONDS);
            transport.close();
        }
    }

    @Test
    void unconfirmedStopRetainsCapacityAndBlocksReconciliationDespiteAcknowledgedResult() throws Exception {
        assertUnconfirmedStop(false);
    }

    @Test
    void unconfirmedStopBeforeDispatchAlsoBlocksReconciliationAndKeepsNotSentReceipt() throws Exception {
        assertUnconfirmedStop(true);
    }

    /**
     * The injected adapter delays a real stop request; it does not represent an operating system refusing termination.
     */
    @Test
    void delayedStopAdapterRetainsRealStdioIdentityAndCapacityUntilProcessReconciliation() throws Exception {
        Path marker = directory.resolve("delayed-stop-process.json");
        Path callLog = directory.resolve("delayed-stop-calls.jsonl");
        Path script = directory.resolve("delayed-stop.mjs");
        Files.writeString(script, """
            import readline from 'node:readline';
            import {appendFileSync, writeFileSync} from 'node:fs';
            const io=readline.createInterface({input:process.stdin});
            io.on('line',line=>{
              const req=JSON.parse(line); if(req.id===undefined)return;
              let result;
              if(req.method==='initialize')result={protocolVersion:'2025-06-18',capabilities:{tools:{}},serverInfo:{name:'delayed-stop',version:'1'}};
              else if(req.method==='tools/list')result={tools:[{name:'echo',inputSchema:{type:'object'}}]};
              else if(req.method==='tools/call'){
                appendFileSync(process.argv[3],JSON.stringify(req.params.arguments)+'\\n');
                writeFileSync(process.argv[2],JSON.stringify({pid:process.pid}));
                result={content:[{type:'text',text:'side effect recorded'}],isError:false};
              }
              process.stdout.write(JSON.stringify({jsonrpc:'2.0',id:req.id,result})+'\\n');
            });
            setInterval(()=>{},1000);
            """);

        ResourceManager resources = new ResourceManager();
        AtomicBoolean delayStops = new AtomicBoolean();
        CountDownLatch stopRequested = new CountDownLatch(1);
        CountDownLatch releaseStop = new CountDownLatch(1);
        Set<String> delayedProcesses = ConcurrentHashMap.newKeySet();
        manager.stopObservers();
        manager = new McpManager(store, mapper, catalog, resources, (pid, startedAt) -> {
            if (!delayStops.get()) {
                ManagedProcessLedger.stopObservedProcess(pid, startedAt);
                return;
            }
            String identity = pid + "@" + startedAt;
            if (!delayedProcesses.add(identity)) return;
            stopRequested.countDown();
            Thread.ofVirtual().start(() -> {
                try { releaseStop.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
                ManagedProcessLedger.stopObservedProcess(pid, startedAt);
            });
        });

        Map<String, Object> saved = manager.save(obj("name", "Delayed stop fixture", "transport", "STDIO", "command", "node",
            "args", List.of(script.toString(), marker.toString(), callLog.toString()), "enabled", true,
            "projectIds", List.of("p"), "allowedTools", List.of("echo")));
        String serverId = str(saved, "id");
        Map<String, Object> discovery = manager.probe(serverId);
        assertTrue(bool(discovery, "available", false));
        String alias = fixedTask("retained", saved, discovery);
        delayStops.set(true);
        ProcessHandle process = null;
        String processStartedAt = "";
        try {
            Map<String, Object> outcome = manager.invokeFixedTool("retained", "IMPLEMENT", alias, () -> false);
            assertEquals("UNKNOWN", str(outcome, "state"));
            assertTrue(stopRequested.await(2, TimeUnit.SECONDS), "The real stdio process must reach the delayed stop adapter");
            assertTrue(Files.exists(marker), "The tool must record its side effect before stop confirmation is delayed");
            Map<String, Object> processMarker = mapper.readValue(Files.readString(marker), new TypeReference<>() { });
            long pid = num(processMarker, "pid", 0);
            process = ProcessHandle.of(pid).orElseThrow();
            processStartedAt = process.info().startInstant().orElseThrow().toString();
            assertTrue(process.isAlive(), "The adapter delays the actual stop request while the child remains alive");
            assertEquals(1, Files.readAllLines(callLog).size());

            Map<String, Object> operation = manager.operations(serverId).stream()
                .filter(item -> "retained".equals(str(item, "taskId"))).findFirst().orElseThrow();
            assertEquals("ACKNOWLEDGED", str(operation, "dispatchState"));
            assertEquals("UNCONFIRMED", str(operation, "stopState"));
            assertTrue(operation.containsKey("result"), "The received result remains available during cleanup uncertainty");
            assertEquals("retained", str(operation, "taskId"));

            Map<String, Object> processSession = manager.processSessions(serverId).stream()
                .filter(item -> str(operation, "processSessionId").equals(str(item, "id"))).findFirst().orElseThrow();
            assertEquals(pid, num(processSession, "pid", 0));
            assertEquals(processStartedAt, str(processSession, "processStartedAt"));
            assertEquals(str(operation, "id"), str(processSession, "operationId"));
            assertEquals("retained", str(processSession, "taskId"));
            assertEquals(str(saved, "identity"), str(processSession, "serverIdentity"));

            Map<String, Object> diagnostics = manager.externalWaitSegments(50);
            assertEquals(0, num(map(diagnostics, "serviceHolders"), "total", -1));
            Map<String, Object> retained = objects(map(diagnostics, "retainedTransports").get("items")).stream()
                .filter(item -> str(operation, "id").equals(str(item, "operationId"))).findFirst().orElseThrow();
            assertEquals("retained", str(map(retained, "source"), "taskId"));
            assertTrue(retained.get("owner").toString().contains("taskId=retained"));
            assertEquals(str(saved, "identity"), str(retained, "serverIdentity"));
            assertFalse(bool(retained, "stopConfirmed", true));
            assertFalse(bool(retained, "capacityReleased", true));
            assertEquals(1, resources.snapshot().get("process"));
            assertEquals(1, resources.snapshot().get("tool"));
            int processSessionCountBeforeBlockedCall = manager.processSessions(serverId).size();

            assertEquals(409, assertThrows(ApiException.class, () -> manager.probe(serverId)).status(),
                "The process-session gate must block a new probe");
            assertEquals(409, assertThrows(ApiException.class, () -> manager.call(serverId,
                obj("projectId", "p", "name", "echo", "requestId", "blocked-call", "definitionVersion", discovery.get("definitionVersion"), "arguments", obj()))).status());
            assertEquals(processSessionCountBeforeBlockedCall, manager.processSessions(serverId).size(),
                "Blocked calls must not launch another stdio process");
            assertEquals(1, Files.readAllLines(callLog).size(), "The blocked call must not reach the service");

            store.editTask("retained", task -> task.put("state", "UNKNOWN"), "TEST", "Unknown stop");
            WorkspaceRuntime engineRuntime = mock(WorkspaceRuntime.class);
            WorkbenchCatalog engineCatalog = new WorkbenchCatalog(store, engineRuntime, new PlanValidator());
            WorkbenchEngine engine = new WorkbenchEngine(store, engineCatalog, engineRuntime, resources, mapper, manager);
            try {
                Map<String, Object> reconciliation = obj("processesStopped", true, "sideEffectsChecked", true,
                    "note", "Check the original stdio process and its recorded side effect", "modelRequestReconciliations", List.of());
                assertEquals(409, assertThrows(ApiException.class, () -> engine.action("retained", "reconcile", reconciliation)).status());
                assertEquals(409, assertThrows(ApiException.class, () -> engine.processRecoveryAction(str(processSession, "id"), "reconcile",
                    obj("processesStopped", true, "coverageChecked", true, "note", "The original process is still alive"))).status());

                releaseStop.countDown();
                assertTrue(process.onExit().get(5, TimeUnit.SECONDS) != null, "The delayed adapter must stop the original PID after release");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (resources.snapshot().getOrDefault("process", 0) != 0 && System.nanoTime() < deadline) Thread.sleep(20);
                assertEquals(0, resources.snapshot().getOrDefault("process", 0));
                assertEquals(0, resources.snapshot().getOrDefault("tool", 0));
                assertTrue(objects(map(manager.externalWaitSegments(50), "retainedTransports").get("items")).stream()
                    .noneMatch(item -> str(operation, "id").equals(str(item, "operationId"))));

                engine.processRecoveryAction(str(processSession, "id"), "reconcile",
                    obj("processesStopped", true, "coverageChecked", true, "note", "Verified the original PID exited after the delayed stop request"));
                assertEquals("PAUSED", str(engine.action("retained", "reconcile", reconciliation), "state"));
                Map<String, Object> reconciled = manager.operations(serverId).stream()
                    .filter(item -> str(operation, "id").equals(str(item, "id"))).findFirst().orElseThrow();
                assertEquals("RECONCILED", str(reconciled, "state"));
                assertEquals("CONFIRMED", str(reconciled, "stopState"));
                assertTrue(reconciled.containsKey("result"));

                delayStops.set(false);
                String nextAlias = fixedTask("after-stop", saved, discovery);
                assertEquals("ACKNOWLEDGED", str(manager.invokeFixedTool("after-stop", "IMPLEMENT", nextAlias, () -> false), "state"));
                assertEquals(2, Files.readAllLines(callLog).size(), "The old action must not be replayed; only the new task adds a side effect");
            } finally {
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(engine, "shutdown");
            }
        } finally {
            releaseStop.countDown();
            if (process != null && process.isAlive() && processStartedAt.equals(process.info().startInstant().map(Object::toString).orElse(""))) {
                process.destroyForcibly();
            }
        }
    }

    @Test
    void recoveryPreservesReceivedResultWhileRequiringMissingStopConfirmation() {
        store.put("mcpOperation", obj("id", "crash-after-receipt", "state", "ACKNOWLEDGED", "dispatchState", "ACKNOWLEDGED",
            "stopState", "UNCONFIRMED", "result", obj("content", List.of(obj("type", "text", "text", "Saved receipt")))));
        manager.recover();
        var recovered = store.get("mcpOperation", "crash-after-receipt");
        assertEquals("UNKNOWN", str(recovered, "state")); assertEquals("UNCONFIRMED", str(recovered, "stopState"));
        assertEquals("ACKNOWLEDGED", str(recovered, "dispatchState"));
        assertTrue(recovered.containsKey("result")); assertTrue(bool(recovered, "canReconcile", false));
    }

    private void assertUnconfirmedStop(boolean definitionChanged) throws Exception {
        ResourceManager resources = new ResourceManager(); AtomicBoolean stopped = new AtomicBoolean(true);
        manager = new McpManager(store, mapper, catalog, resources, (server, token, json, cancelled, timeout) -> {
            McpTransport delegate = McpTransport.open(httpConfiguration(), token, json, cancelled, timeout);
            return new McpTransport() {
                @Override public Map<String, Object> request(String method, Map<String, Object> params) throws Exception { return delegate.request(method, params); }
                @Override public void notify(String method, Map<String, Object> params) throws Exception { delegate.notify(method, params); }
                @Override public boolean stopConfirmed() { return stopped.get(); }
                @Override public void close() { delegate.close(); }
            };
        });
        var saved = manager.save(obj("name", "Controlled stop fixture", "transport", "STDIO", "command", "fixture", "args", List.of(),
            "enabled", true, "projectIds", List.of("p"), "allowedTools", List.of("echo")));
        String serverId = str(saved, "id"), alias = fixedTask("retained", saved, manager.probe(serverId));
        if (definitionChanged) definition.incrementAndGet();
        stopped.set(false);
        try {
            var outcome = manager.invokeFixedTool("retained", "IMPLEMENT", alias, () -> false);
            assertEquals("UNKNOWN", str(outcome, "state"));
            var operation = manager.operations(serverId).getFirst();
            assertEquals("UNCONFIRMED", str(operation, "stopState"));
            assertFalse(bool(operation, "canReconcile", true));
            assertEquals(definitionChanged ? "NOT_SENT" : "ACKNOWLEDGED", str(operation, "dispatchState"));
            assertEquals(definitionChanged ? 0 : 1, calls.get());
            if (!definitionChanged) assertTrue(operation.containsKey("result"), "A received result must remain available during cleanup uncertainty");
            assertEquals(1, resources.snapshot().get("process")); assertEquals(1, resources.snapshot().get("tool"));
            Map<String, Object> external = manager.externalWaitSegments(50);
            assertEquals(0, num(map(external, "serviceHolders"), "total", -1));
            Map<String, Object> retained = objects(map(external, "retainedTransports").get("items")).getFirst();
            assertEquals(str(operation, "id"), str(retained, "operationId"));
            assertEquals("retained", str(map(retained, "source"), "taskId"));
            assertFalse(bool(retained, "stopConfirmed", true));
            assertFalse(bool(retained, "capacityReleased", true));
            assertEquals(409, assertThrows(ApiException.class, () -> manager.probe(serverId)).status());
            store.editTask("retained", task -> task.put("state", "UNKNOWN"), "TEST", "Unknown stop");
            WorkspaceRuntime engineRuntime = mock(WorkspaceRuntime.class);
            WorkbenchCatalog engineCatalog = new WorkbenchCatalog(store, engineRuntime, new PlanValidator());
            WorkbenchEngine engine = new WorkbenchEngine(store, engineCatalog, engineRuntime, resources, mapper, manager);
            try {
                var reconciliation = obj("processesStopped", true, "sideEffectsChecked", true,
                    "note", "User assertion cannot override a live local transport", "modelRequestReconciliations",
                    List.of());
                assertEquals(409, assertThrows(ApiException.class, () -> engine.action("retained", "reconcile", reconciliation)).status());
                assertEquals("UNKNOWN", str(store.get("task", "retained"), "state"));
                assertEquals("UNKNOWN", str(manager.operations(serverId).getFirst(), "state"));
                stopped.set(true);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (resources.snapshot().getOrDefault("process", 0) != 0 && System.nanoTime() < deadline) Thread.sleep(20);
                assertEquals(0, resources.snapshot().getOrDefault("process", 0), "Capacity must be released after observed exit without a new dispatch");
                manager.requireTaskStopped("retained");
                assertEquals(0, resources.snapshot().getOrDefault("process", 0)); assertEquals(0, resources.snapshot().getOrDefault("tool", 0));
                assertEquals("CONFIRMED", str(manager.operations(serverId).getFirst(), "stopState"));
                assertEquals("PAUSED", str(engine.action("retained", "reconcile", reconciliation), "state"));
                assertEquals(definitionChanged ? "REJECTED" : "UNKNOWN", str(manager.invokeFixedTool("retained", "IMPLEMENT", alias, () -> false), "state"));
                assertEquals(definitionChanged ? 0 : 1, calls.get(), "Reconciliation must not replay the old action");
            } finally { org.springframework.test.util.ReflectionTestUtils.invokeMethod(engine, "shutdown"); }
        } finally { stopped.set(true); manager.requireTaskStopped("retained"); }
    }

    @Test
    void fixedActionWaitingForServiceCanCancelWithoutBudgetOrDispatch() throws Exception {
        var saved = manager.save(httpConfiguration()); String serverId = str(saved, "id"); var discovery = manager.probe(serverId);
        String alias = fixedTask("waiting-task", saved, discovery);
        String continuingAlias = fixedTask("continuing-task", saved, discovery);
        callEntered = new CountDownLatch(1); releaseCall = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean(); CountDownLatch waiting = new CountDownLatch(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var holder = executor.submit(() -> manager.call(serverId, callBody(discovery, "holding-service")));
                assertTrue(callEntered.await(3, TimeUnit.SECONDS));
                var waiter = executor.submit(() -> manager.invokeFixedTool("waiting-task", "IMPLEMENT", alias, () -> {
                    waiting.countDown(); return cancelled.get();
                }));
                assertTrue(waiting.await(2, TimeUnit.SECONDS), "Waiting must check cancellation while the service remains busy");
                Map<String, Object> snapshot = awaitServiceWaiters(1);
                Map<String, Object> held = objects(map(snapshot, "serviceHolders").get("items")).getFirst();
                Map<String, Object> queued = objects(map(snapshot, "serviceWaiters").get("items")).getFirst();
                assertEquals(str(held, "invocationId"), str(queued, "holderInvocationId"));
                assertEquals("FIXED_TASK", str(queued, "invocationKind"));
                assertEquals("waiting-task", str(map(queued, "source"), "taskId"));
                assertEquals("", str(queued, "operationId")); assertNull(queued.get("resourceLease"));
                LeaseSnapshot heldLease = (LeaseSnapshot) held.get("resourceLease");
                ResourceOwner heldOwner = (ResourceOwner) held.get("owner");
                assertEquals("", heldLease.owner().operationId(), "Interactive RM grant precedes operation persistence");
                assertEquals(str(held, "operationId"), heldOwner.operationId());
                assertFalse(heldOwner.operationId().isBlank()); assertEquals(heldOwner.ownerId(), heldLease.owner().ownerId());
                var continuing = executor.submit(() -> manager.invokeFixedTool("continuing-task", "IMPLEMENT", continuingAlias, () -> false));
                Map<String, Object> bothWaiting = awaitServiceWaiters(2);
                Map<String, Object> otherWaiter = objects(map(bothWaiting, "serviceWaiters").get("items")).stream()
                    .filter(item -> "continuing-task".equals(str(map(item, "source"), "taskId"))).findFirst().orElseThrow();
                cancelled.set(true);
                assertEquals("CANCELLED", str(waiter.get(2, TimeUnit.SECONDS), "state"));
                Map<String, Object> afterCancel = manager.externalWaitSegments(50);
                assertEquals(1, num(map(afterCancel, "serviceWaiters"), "total", -1));
                assertEquals(str(otherWaiter, "invocationId"), str(objects(map(afterCancel, "serviceWaiters").get("items")).getFirst(), "invocationId"));
                assertEquals(str(held, "invocationId"), str(objects(map(afterCancel, "serviceHolders").get("items")).getFirst(), "invocationId"));
                assertFalse(holder.isDone(), "Cancellation must not wait for the unrelated call");
                assertEquals(1, calls.get());
                assertEquals(0, num(map(store.get("task", "waiting-task"), "mcpBudget"), "usedCalls", -1));
                assertTrue(store.list("mcpOperation").stream().noneMatch(item -> "waiting-task".equals(str(item, "taskId"))));
                releaseCall.countDown(); assertEquals("ACKNOWLEDGED", str(holder.get(3, TimeUnit.SECONDS), "state"));
                assertEquals("ACKNOWLEDGED", str(continuing.get(3, TimeUnit.SECONDS), "state"));
            } finally { releaseCall.countDown(); }
        }
    }

    @Test
    void sameActorConcurrentFixedCallsKeepOriginalSourcesAndIndependentInvocationOwners() throws Exception {
        ResourceManager resources = new ResourceManager();
        manager.stopObservers(); manager = new McpManager(store, mapper, catalog, resources);
        var saved = manager.save(httpConfiguration());
        String serverId = str(saved, "id"), taskId = "actor-fixed", alias = fixedTask(taskId, saved, manager.probe(serverId));
        store.put("agentRun", obj("id", "original-actor", "taskId", taskId, "rootTaskId", taskId, "kind", "IMPLEMENT", "state", "RUNNING",
            "readOnly", false, "permissions", obj("capabilities", List.of("read", "write", "mcp"), "readScopeLayers", List.of(List.of("**")), "writeScopeLayers", List.of(List.of("**"))),
            "taskExecutionId", "original-execution", "dispatchActionId", "original-dispatch", "workspaceWriteLeaseId", "original-writer",
            "workerId", "original-worker", "workerEpoch", 7, "executionNodeId", "original-node", "executorPid", 345L,
            "processStartedAt", "original-birth", "definitionVersion", 3, "bindingVersion", 4));
        store.put("modelRequest", obj("id", "original-request", "taskId", taskId, "agentRunId", "original-actor", "state", "SUCCEEDED"));
        callEntered = new CountDownLatch(1); releaseCall = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var first = executor.submit(() -> manager.invokeFixedTool(taskId, "IMPLEMENT", alias, "original-actor", "original-request", "first-tool-call", () -> false));
                assertTrue(callEntered.await(3, TimeUnit.SECONDS));
                var second = executor.submit(() -> manager.invokeFixedTool(taskId, "IMPLEMENT", alias, "original-actor", "original-request", "second-tool-call", () -> false));
                Map<String, Object> snapshot = awaitServiceWaiters(1);
                Map<String, Object> holder = objects(map(snapshot, "serviceHolders").get("items")).getFirst();
                Map<String, Object> waiter = objects(map(snapshot, "serviceWaiters").get("items")).getFirst();
                ResourceOwner heldOwner = (ResourceOwner) holder.get("owner"), waitingOwner = (ResourceOwner) waiter.get("owner");
                assertNotEquals(heldOwner.ownerId(), waitingOwner.ownerId());
                assertEquals("mcp-invocation:" + str(holder, "invocationId"), heldOwner.ownerId());
                assertEquals("original-actor", heldOwner.agentRunId()); assertEquals("original-actor", waitingOwner.agentRunId());
                assertEquals("original-execution", heldOwner.taskExecutionId());
                assertEquals("original-request", str(map(waiter, "source"), "modelRequestId"));
                assertEquals("second-tool-call", str(map(waiter, "source"), "toolCallId"));
                assertEquals("first-tool-call", str(map(holder, "source"), "toolCallId"));
                assertEquals("original-worker", str(map(waiter, "source"), "workerId"));
                assertEquals(3L, map(waiter, "source").get("definitionVersion")); assertEquals(4L, map(waiter, "source").get("bindingVersion"));
                assertEquals(num(saved, "version", -1), num(waiter, "serverConfigVersion", -2));
                LeaseSnapshot heldLease = (LeaseSnapshot) holder.get("resourceLease");
                assertEquals(heldOwner, heldLease.owner()); assertEquals(heldLease.leaseId(), resources.diagnostics().holders().getFirst().leaseId());
                assertTrue(resources.diagnostics().rejectedCycles().isEmpty());
                assertEquals(1, store.list("mcpOperation").size());
                assertEquals(1, num(map(store.get("task", taskId), "mcpBudget"), "usedCalls", -1));
                releaseCall.countDown();
                assertEquals("ACKNOWLEDGED", str(first.get(3, TimeUnit.SECONDS), "state"));
                assertTrue(bool(second.get(3, TimeUnit.SECONDS), "deduplicated", false));
                assertEquals(1, calls.get()); assertTrue(resources.diagnostics().holders().isEmpty());
                assertEquals(0, num(map(manager.externalWaitSegments(50), "serviceHolders"), "total", -1));
                assertEquals("first-tool-call", str(store.list("mcpOperation").getFirst(), "toolCallId"));
            } finally { releaseCall.countDown(); }
        }
    }

    @Test
    void confirmedStopWithFailedPersistenceRetainsOriginalCapacityAndReadOnlyStopFacts() throws Exception {
        ResourceManager resources = new ResourceManager(); AtomicBoolean rejectStopReceipt = new AtomicBoolean();
        AtomicInteger stopChecks = new AtomicInteger(), failedWrites = new AtomicInteger();
        manager.stopObservers(); store = spy(store);
        doAnswer(invocation -> {
            Map<String, Object> operation = invocation.getArgument(1);
            if (rejectStopReceipt.get() && "mcpOperation".equals(invocation.getArgument(0)) && "CONFIRMED".equals(str(operation, "stopState"))) {
                failedWrites.incrementAndGet(); throw new ApiException(503, "injected original stop receipt persistence failure");
            }
            return invocation.callRealMethod();
        }).when(store).put(anyString(), anyMap());
        manager = new McpManager(store, mapper, catalog, resources, (server, token, json, cancelled, timeout) -> {
            McpTransport delegate = McpTransport.open(httpConfiguration(), token, json, cancelled, timeout);
            return new McpTransport() {
                @Override public Map<String, Object> request(String method, Map<String, Object> params) throws Exception { return delegate.request(method, params); }
                @Override public void notify(String method, Map<String, Object> params) throws Exception { delegate.notify(method, params); }
                @Override public boolean stopConfirmed() { stopChecks.incrementAndGet(); return true; }
                @Override public void close() { delegate.close(); }
            };
        });
        var saved = manager.save(httpConfiguration()); String serverId = str(saved, "id"), taskId = "stop-write-failure";
        String alias = fixedTask(taskId, saved, manager.probe(serverId));
        manager.stopObservers(); rejectStopReceipt.set(true);
        try {
            assertThrows(ApiException.class, () -> manager.invokeFixedTool(taskId, "IMPLEMENT", alias, () -> false));
            int checksBefore = stopChecks.get(), writesBefore = failedWrites.get();
            long eventsBefore = store.latestEvent();
            Map<String, Object> originalOperation = store.list("mcpOperation").getFirst();
            Map<String, Object> snapshot = manager.externalWaitSegments(50);
            Map<String, Object> retained = objects(map(snapshot, "retainedTransports").get("items")).getFirst();
            assertEquals(0, num(map(snapshot, "serviceHolders"), "total", -1));
            assertTrue(bool(retained, "stopConfirmed", false)); assertFalse(bool(retained, "capacityReleased", true));
            LeaseSnapshot lease = (LeaseSnapshot) retained.get("resourceLease");
            assertEquals(lease.leaseId(), resources.diagnostics().holders().getFirst().leaseId());
            manager.externalWaitSegments(1);
            assertEquals(checksBefore, stopChecks.get()); assertEquals(writesBefore, failedWrites.get());
            assertEquals(eventsBefore, store.latestEvent()); assertEquals(originalOperation, store.list("mcpOperation").getFirst());
            assertThrows(UnsupportedOperationException.class, () -> retained.put("capacityReleased", true));
            rejectStopReceipt.set(false); manager.requireTaskStopped(taskId);
            assertTrue(resources.diagnostics().holders().isEmpty());
            assertEquals(0, num(map(manager.externalWaitSegments(50), "retainedTransports"), "total", -1));
            assertFalse(bool(retained, "capacityReleased", true), "A prior snapshot must retain its original facts");
        } finally { rejectStopReceipt.set(false); manager.requireTaskStopped(taskId); }
    }

    private Map<String, Object> awaitServiceWaiters(int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        Map<String, Object> snapshot = manager.externalWaitSegments(50);
        while (num(map(snapshot, "serviceWaiters"), "total", -1) != count && System.nanoTime() < deadline) {
            Thread.sleep(10); snapshot = manager.externalWaitSegments(50);
        }
        assertEquals(count, num(map(snapshot, "serviceWaiters"), "total", -1), "Only a real service-lock miss creates a waiter");
        return snapshot;
    }

    @Test
    void concurrentFixedActionReturnsOneReceiptAndConsumesBudgetOnce() throws Exception {
        var saved = manager.save(httpConfiguration()); String serverId = str(saved, "id"); var discovery = manager.probe(serverId);
        String alias = fixedTask("concurrent-task", saved, discovery);
        callEntered = new CountDownLatch(1); releaseCall = new CountDownLatch(1);
        CountDownLatch waiting = new CountDownLatch(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var first = executor.submit(() -> manager.invokeFixedTool("concurrent-task", "IMPLEMENT", alias, () -> false));
                assertTrue(callEntered.await(3, TimeUnit.SECONDS));
                var second = executor.submit(() -> manager.invokeFixedTool("concurrent-task", "IMPLEMENT", alias, () -> {
                    waiting.countDown(); return false;
                }));
                assertTrue(waiting.await(2, TimeUnit.SECONDS));
                releaseCall.countDown();
                assertEquals("ACKNOWLEDGED", str(first.get(3, TimeUnit.SECONDS), "state"));
                var receipt = second.get(3, TimeUnit.SECONDS);
                assertEquals("ACKNOWLEDGED", str(receipt, "state")); assertTrue(bool(receipt, "deduplicated", false));
                assertEquals(1, calls.get()); assertEquals(1, store.list("mcpOperation").size());
                var budget = map(store.get("task", "concurrent-task"), "mcpBudget");
                assertEquals(1, num(budget, "usedCalls", -1)); assertEquals(5000, num(budget, "committedDurationMs", -1));
            } finally { releaseCall.countDown(); }
        }
    }

    @Test
    void queuedActionCannotDispatchAfterPreviousCallBecomesUnknown() throws Exception {
        var saved = manager.save(httpConfiguration()); String serverId = str(saved, "id"); var discovery = manager.probe(serverId);
        String alias = fixedTask("queued-task", saved, discovery);
        callEntered = new CountDownLatch(1); releaseCall = new CountDownLatch(1); disconnect.set(true);
        CountDownLatch waiting = new CountDownLatch(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var holder = executor.submit(() -> manager.call(serverId, callBody(discovery, "lost-holder")));
                assertTrue(callEntered.await(3, TimeUnit.SECONDS));
                var waiter = executor.submit(() -> manager.invokeFixedTool("queued-task", "IMPLEMENT", alias, () -> {
                    waiting.countDown(); return false;
                }));
                assertTrue(waiting.await(2, TimeUnit.SECONDS)); releaseCall.countDown();
                assertEquals("UNKNOWN", str(holder.get(3, TimeUnit.SECONDS), "state"));
                var error = assertThrows(java.util.concurrent.ExecutionException.class, () -> waiter.get(3, TimeUnit.SECONDS));
                assertInstanceOf(ApiException.class, error.getCause()); assertEquals(409, ((ApiException) error.getCause()).status());
                assertEquals(1, calls.get());
                assertEquals(0, num(map(store.get("task", "queued-task"), "mcpBudget"), "usedCalls", -1));
            } finally { releaseCall.countDown(); }
        }
    }

    @Test
    void stdioStartsRealProcessAndExchangesJsonRpc() throws Exception {
        Path script = directory.resolve("MCP 中文 fixture.mjs");
        Files.writeString(script, """
            import readline from 'node:readline';
            const io = readline.createInterface({input:process.stdin});
            io.on('line', line => {
              const req = JSON.parse(line);
              if (req.id === undefined) return;
              let result = {};
              if (req.method === 'initialize') result = {protocolVersion:'2025-06-18',capabilities:{tools:{}},serverInfo:{name:'stdio-fixture',version:'1'}};
              if (req.method === 'tools/list') result = {tools:[{name:'echo',inputSchema:{type:'object'}}]};
              if (req.method === 'tools/call') result = {content:[{type:'text',text:JSON.stringify(req.params.arguments)}],isError:false};
              process.stdout.write(JSON.stringify({jsonrpc:'2.0',id:req.id,result})+'\\n');
            });
            """);
        var server = manager.save(obj("name", "stdio", "transport", "STDIO", "command", "node", "args", List.of(script.toString()), "projectIds", List.of("p"), "allowedTools", List.of("echo"), "enabled", true));
        String id = str(server, "id"); var discovery = manager.probe(id);
        assertTrue(bool(discovery, "available", false), discovery::toString);
        assertEquals("ACKNOWLEDGED", str(manager.call(id, callBody(discovery, "stdio-1")), "state"));
    }

    @Test
    void failedLaunchRetainsCapacityUntilTheOriginalTransportActuallyStops() throws Exception {
        ResourceManager resources = new ResourceManager(); AtomicBoolean stopped = new AtomicBoolean();
        McpTransport pending = new McpTransport() {
            @Override public Map<String, Object> request(String method, Map<String, Object> params) { fail("Failed launch must not dispatch initialize or a tool"); return obj(); }
            @Override public void notify(String method, Map<String, Object> params) { fail("Failed launch must not dispatch notifications"); }
            @Override public void close() { }
            @Override public boolean stopConfirmed() { return stopped.get(); }
        };
        manager.stopObservers(); manager = new McpManager(store, mapper, catalog, resources, (server, token, json, cancelled, timeout) -> {
            throw new McpTransport.LaunchFailure(pending, new IllegalStateException("injected missing PID receipt"));
        });
        String serverId = str(manager.save(obj("name", "failed launch", "transport", "STDIO", "command", "node", "enabled", true, "projectIds", List.of("p"))), "id");
        try {
            assertFalse(bool(manager.probe(serverId), "available", true));
            assertEquals(1, resources.snapshot().get("process")); assertEquals(1, resources.snapshot().get("tool"));
            assertEquals(409, assertThrows(ApiException.class, () -> manager.probe(serverId)).status()); assertTrue(store.list("mcpOperation").isEmpty());
            stopped.set(true); manager.requireTaskStopped("unrelated");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (resources.snapshot().getOrDefault("process", 0) != 0 && System.nanoTime() < deadline) Thread.sleep(20);
            assertEquals(0, resources.snapshot().getOrDefault("process", 0)); assertEquals(0, resources.snapshot().getOrDefault("tool", 0));
        } finally { stopped.set(true); }
    }

    @Test
    void unresolvedOldLaunchReturnsConflictBeforeProbingAnUnrelatedServer() {
        AtomicInteger opened = new AtomicInteger(); ResourceManager resources = new ResourceManager();
        manager.stopObservers(); manager = new McpManager(store, mapper, catalog, resources, (server, token, json, cancelled, timeout) -> {
            opened.incrementAndGet(); throw new IllegalStateException("Recovery must reject before opening a transport");
        });
        String serverId = str(manager.save(httpConfiguration()), "id");
        store.put("processSession", obj("id", "old-unreceipted-launch", "type", "WORKER", "ownerCoreSessionId", "previous-core",
            "state", "UNKNOWN", "launchPhase", "START_REQUESTED", "launchReceipt", "MISSING", "coverage", "OBSERVED_ONLY"));
        assertEquals(409, assertThrows(ApiException.class, () -> manager.probe(serverId)).status());
        assertEquals(0, opened.get()); assertTrue(resources.snapshot().isEmpty()); assertTrue(store.list("mcpOperation").isEmpty());
        assertFalse(store.get("mcpServer", serverId).containsKey("health"), "A recovery gate must not be rewritten as ordinary server unavailability");
    }

    @ParameterizedTest(name = "storageFault={0}")
    @ValueSource(booleans = {true, false})
    void descendantPersistenceFailureStillStopsTheActualStdioTree(boolean storageFault) throws Exception {
        Path script = directory.resolve("late-child.mjs"), pids = directory.resolve("late-child-pids.json"), spawnSignal = directory.resolve("spawn-late-child");
        Files.writeString(script, """
            import {spawn} from 'node:child_process';
            import {existsSync,writeFileSync} from 'node:fs';
            import {createInterface} from 'node:readline';
            const io=createInterface({input:process.stdin});
            io.on('line', line=>{
              const req=JSON.parse(line); if(req.id===undefined)return;
              process.stdout.write(JSON.stringify({jsonrpc:'2.0',id:req.id,result:{protocolVersion:'2025-06-18'}})+'\\n');
            });
            let child;
            setInterval(()=>{
              if(child||!existsSync(process.argv[3]))return;
              child=spawn(process.execPath,['-e','setInterval(()=>{},1000)'],{stdio:'ignore'});
              writeFileSync(process.argv[2],JSON.stringify({root:process.pid,child:child.pid}));
            },20);
            """);
        var ledger = new ManagedProcessLedger(store); var tracking = spy(ledger.begin("MCP_STDIO", obj("serverId", "late-child")));
        McpTransport transport = McpTransport.open(obj("transport", "STDIO", "command", "node", "args", List.of(script.toString(), pids.toString(), spawnSignal.toString())), "", mapper, () -> false, java.time.Duration.ofSeconds(10), tracking);
        ProcessHandle root = null, child = null; String rootBirth = "", childBirth = "";
        try {
            assertEquals("2025-06-18", transport.request("initialize", obj()).get("protocolVersion"));
            var originalObservations = store.list("processObservation");
            if (storageFault) {
                try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + store.directory().resolve("workbench.sqlite")); var sql = db.createStatement()) {
                    sql.execute("CREATE TRIGGER reject_late_child BEFORE INSERT ON entities WHEN new.kind='processObservation' AND json_extract(new.body,'$.role')='DESCENDANT' BEGIN SELECT RAISE(ABORT,'injected descendant persistence failure'); END");
                }
            } else doThrow(new IllegalStateException("injected observation failure")).when(tracking).observed(anyMap(), eq("MCP_SNAPSHOT"));
            Files.writeString(spawnSignal, "launch only after the persistence fault is installed");
            long launchDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!Files.exists(pids) && System.nanoTime() < launchDeadline) Thread.sleep(20);
            assertTrue(Files.exists(pids)); Map<String, Object> identities = mapper.readValue(Files.readString(pids), new TypeReference<>() { });
            root = ProcessHandle.of(((Number) identities.get("root")).longValue()).orElseThrow(); child = ProcessHandle.of(((Number) identities.get("child")).longValue()).orElseThrow();
            rootBirth = root.info().startInstant().orElseThrow().toString(); childBirth = child.info().startInstant().orElseThrow().toString();
            assertThrows(RuntimeException.class, transport::close); assertEquals(!storageFault, store.healthy());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((!ManagedProcessLedger.observedProcessStopped(root.pid(), rootBirth) || !ManagedProcessLedger.observedProcessStopped(child.pid(), childBirth)) && System.nanoTime() < deadline) Thread.sleep(20);
            assertTrue(ManagedProcessLedger.observedProcessStopped(root.pid(), rootBirth), "Actual root must stop even when observation persistence fails");
            assertTrue(ManagedProcessLedger.observedProcessStopped(child.pid(), childBirth), "Captured actual child must stop even when observation persistence fails");
            assertEquals("RECORDED", store.get("processSession", tracking.id()).get("launchReceipt"));
            assertEquals(originalObservations, store.list("processObservation"), "Failed descendant transaction must not replace the original recorded receipts");
            if (!storageFault) {
                assertEquals("UNKNOWN", store.get("processSession", tracking.id()).get("state"), "Failed coverage observation cannot become a normal closed session");
                assertEquals(409, assertThrows(ApiException.class, ledger::requireDispatch).status());
                ledger.reconcile(tracking.id(), obj("processesStopped", true, "coverageChecked", true, "note", "Original root and unrecorded child checked separately after observation failure"));
                ledger.requireDispatch();
            }
        } finally {
            transport.close();
            if (child != null) ManagedProcessLedger.stopObservedProcess(child.pid(), childBirth);
            if (root != null) ManagedProcessLedger.stopObservedProcess(root.pid(), rootBirth);
        }
    }

    @Test
    void projectServerCannotExposeAnotherProjectsTaskOrMutationTools() {
        store.put("task", obj("id", "foreign", "projectId", "q", "state", "COMPLETED"));
        var controller = new McpController(manager, store, catalog, mapper, new McpAccessRegistry());
        var denied = controller.rpc("p", obj("jsonrpc", "2.0", "id", 1, "method", "tools/call", "params", obj("name", "task_status", "arguments", obj("taskId", "foreign"))), "2025-06-18");
        assertTrue(denied.getBody().containsKey("error"));
        var mutation = controller.rpc("p", obj("jsonrpc", "2.0", "id", 2, "method", "tools/call", "params", obj("name", "write_file", "arguments", obj())), "2025-06-18");
        assertTrue(mutation.getBody().containsKey("error"));
        var initialization = controller.rpc("p", obj("jsonrpc", "2.0", "id", 3, "method", "initialize", "params", obj()), null);
        assertEquals("2025-06-18", str(map(initialization.getBody(), "result"), "protocolVersion"));
    }

    @Test
    void mcpCredentialsDoNotTransferToChangedServiceIdentity() {
        var configuration = httpConfiguration(); configuration.put("token", "mcp-secret");
        var first = manager.save(configuration); assertTrue(bool(first, "hasToken", false));
        configuration.remove("token"); configuration.put("id", first.get("id")); configuration.put("url", "https://other.example/mcp");
        var moved = manager.save(configuration); assertFalse(bool(moved, "hasToken", true)); assertTrue(moved.containsKey("credentialNotice"));
        assertFalse(store.get("mcpServer", str(first, "id")).toString().contains("mcp-secret"));
    }

    @Test
    void stdioCannotInheritWorkbenchControlEnvironment() throws Exception {
        Path script = directory.resolve("environment-fixture.mjs");
        Files.writeString(script, """
            import readline from 'node:readline';
            const io=readline.createInterface({input:process.stdin});
            io.on('line',line=>{
              const req=JSON.parse(line); if(req.id===undefined)return;
              const leaked=Object.keys(process.env).filter(key=>key.toUpperCase().startsWith('WORKBENCH_'));
              process.stdout.write(JSON.stringify({jsonrpc:'2.0',id:req.id,result:{leaked}})+'\\n');
            });
            """);
        String executable = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
        ProcessBuilder builder = new ProcessBuilder(executable, "-Djdk.net.unixdomain.tmpdir=" + directory, "-cp", System.getProperty("java.class.path"), EnvironmentProbe.class.getName(), script.toString());
        builder.environment().put("WORKBENCH_TOKEN", "must-not-leak-platform-token"); builder.environment().put("WORKBENCH_PORT", "18765"); builder.environment().put("WORKBENCH_DATA_DIR", "private-data-location"); builder.environment().put("WorkBench_MixedCase", "also-private");
        builder.redirectErrorStream(true); Process probe = builder.start();
        try {
            assertTrue(probe.waitFor(15, java.util.concurrent.TimeUnit.SECONDS));
            String output = new String(probe.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, probe.exitValue(), output); assertTrue(output.contains("\"leaked\":[]"), output);
            assertFalse(output.contains("must-not-leak-platform-token"));
        } finally { if (probe.isAlive()) { probe.descendants().forEach(ProcessHandle::destroyForcibly); probe.destroyForcibly(); } }
    }

    public static class EnvironmentProbe {
        public static void main(String[] args) throws Exception {
            var server = obj("transport", "STDIO", "command", "node", "args", List.of(args[0]));
            try (McpTransport transport = McpTransport.open(server, "", new ObjectMapper())) { System.out.println(new ObjectMapper().writeValueAsString(transport.request("ping", obj()))); }
        }
    }
}
