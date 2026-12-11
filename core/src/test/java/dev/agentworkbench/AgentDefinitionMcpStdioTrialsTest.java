package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.mcp.McpManager;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 STDIO MCP 进程贯通 v4 试运行来源、停止观察和发布复查。
 */
class AgentDefinitionMcpStdioTrialsTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> fixtureErrors = new CopyOnWriteArrayList<>();
    private final AtomicInteger modelCalls = new AtomicInteger();
    private final AtomicBoolean failSampleRequest = new AtomicBoolean(true);
    private final CountDownLatch mcpCallEntered = new CountDownLatch(1);
    private ExecutionStore store;
    private ProcessWorkspaceRuntime runtime;
    private WorkbenchCatalog catalog;
    private WorkbenchEngine engine;
    private AgentDefinitionTrials trials;
    private McpManager mcp;
    private HttpServer model;
    private ExecutorService modelWorkers;
    private Path source;
    private Path mcpMarker;
    private Map<String, Object> project;
    private Map<String, Object> route;
    private Map<String, Object> sample;
    private Map<String, Object> server;
    private Map<String, Object> discovery;

    @BeforeEach
    void open() throws Exception {
        source = Files.createDirectories(directory.resolve("stdio-trial-source"));
        Files.createDirectories(source.resolve("src"));
        Files.writeString(source.resolve("src/source.txt"), "base\n");
        Files.writeString(source.resolve("verify.mjs"), "console.log('verified');\n");
        git("init", "--initial-branch=main");
        git("config", "user.name", "STDIO trial fixture");
        git("config", "user.email", "stdio-trial@example.invalid");
        git("config", "core.autocrlf", "false");
        git("add", ".");
        git("commit", "-m", "stdio trial sample");

        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        runtime = new ProcessWorkspaceRuntime(mapper, directory.resolve("data").toString());
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        catalog.defaults();
        ResourceManager resources = new ResourceManager();
        mcp = new McpManager(store, mapper, catalog, resources);
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper, mcp);
        trials = engine.agentDefinitionTrials();

        model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        modelWorkers = Executors.newVirtualThreadPerTaskExecutor();
        model.setExecutor(modelWorkers);
        model.createContext("/", this::modelResponse);
        model.start();
        route = catalog.saveRoute(obj("name", "STDIO trial model", "engine", "API", "model", "fixture", "provider", "fixture",
            "baseUrl", "http://127.0.0.1:" + model.getAddress().getPort() + "/v1", "enabled", true));
        project = catalog.importProject(obj("name", "STDIO trial project", "path", source.toString()));
        Map<String, Object> created = catalog.createTask(obj("projectId", project.get("id"), "routeId", route.get("id"),
            "title", "STDIO MCP sample", "goal", "Keep the sample source valid", "mode", "LEAD",
            "contract", obj("scope", List.of("**"), "commands", List.of("node verify.mjs"), "acceptance", List.of("Original source remains unchanged")),
            "budget", obj("maxCalls", 32, "reserveCalls", 4)));
        engine.action(str(created, "id"), "approve", obj());
        sample = settled(str(created, "id"));
        assertEquals("FAILED", sample.get("state"), sample.toString());
        assertFalse(failSampleRequest.get());
        assertEquals(1, modelCalls.get());
        assertTrue(bool(map(sample, "contract"), "confirmed", false));
        assertFalse(str(sample, "workspace").isBlank());
        assertTrue(Files.isDirectory(Path.of(str(sample, "workspace"))));
        assertFalse(str(sample, "baseline").isBlank());
        assertFalse(str(sample, "version").isBlank());
        assertEquals(sample.get("version"), runtime.fingerprint(str(sample, "workspace")));
        assertTrue(objects(sample.get("evidence")).stream().anyMatch(evidence -> "BASELINE".equals(str(evidence, "kind"))
            && "PASSED".equals(str(evidence, "status")) && str(sample, "version").equals(str(evidence, "version"))));
        assertEquals("SETTLED", store.get("dispatchAction", str(sample, "dispatchActionId")).get("state"));
        assertFalse(store.hasUnknownEffects(str(sample, "id")));
        assertFalse(store.hasUnknownTaskExecution(str(sample, "id")));
        catalog.nodes().requireCurrent(sample);
        runtime.requireWorkspaceOwnership(str(sample, "id"), str(sample, "workspace"), sample);
        failSampleRequest.set(false);

        mcpMarker = directory.resolve("stdio-mcp-call.json");
        Path script = directory.resolve("stdio-echo.mjs");
        Files.writeString(script, """
            import {appendFileSync, existsSync} from 'node:fs';
            import readline from 'node:readline';
            const marker=process.argv[2];
            const io=readline.createInterface({input:process.stdin});
            const send=(req,result)=>process.stdout.write(JSON.stringify({jsonrpc:'2.0',id:req.id,result})+'\\n');
            io.on('line',line=>{
              const req=JSON.parse(line); if(req.id===undefined)return;
              if(req.method==='initialize') send(req,{protocolVersion:'2025-06-18',capabilities:{tools:{}},serverInfo:{name:'stdio-trial',version:'1'}});
              else if(req.method==='tools/list') send(req,{tools:[{name:'echo',description:'stdio echo',inputSchema:{type:'object',properties:{text:{type:'string'}},required:['text'],additionalProperties:false}}]});
              else if(req.method==='tools/call') {
                appendFileSync(marker,JSON.stringify({pid:process.pid,arguments:req.params.arguments})+'\\n');
                const timer=setInterval(()=>{if(existsSync(marker+'.release')){clearInterval(timer);send(req,{content:[{type:'text',text:JSON.stringify(req.params.arguments)}],isError:false});}},20);
              }
            });
            setInterval(()=>{},1000);
            """);
        server = mcp.save(obj("name", "STDIO trial echo", "transport", "STDIO", "command", "node",
            "args", List.of(script.toString(), mcpMarker.toString()), "enabled", true,
            "projectIds", List.of(project.get("id")), "allowedTools", List.of("echo")));
        discovery = mcp.probe(str(server, "id"));
        assertTrue(bool(discovery, "available", false), discovery.toString());
    }

    @AfterEach
    void close() throws Exception {
        if (mcpMarker != null) Files.writeString(releaseFile(), "release on cleanup\n");
        try {
            if (engine != null) engine.shutdown();
        } finally {
            if (store != null) {
                for (Map<String, Object> session : store.list("processSession")) {
                    if ("MCP_STDIO".equals(str(session, "type"))) {
                        ManagedProcessLedger.stopObservedProcess(ExternalWaitDiagnostics.number(session, "pid"), str(session, "processStartedAt"));
                    }
                }
            }
            if (model != null) model.stop(0);
            if (modelWorkers != null) modelWorkers.shutdownNow();
            if (store != null) store.close();
        }
        assertTrue(fixtureErrors.isEmpty(), fixtureErrors.toString());
    }

    @Test
    void stdioTrialKeepsPhysicalProcessProofAndPublishes() throws Exception {
        authorize();
        Map<String, Object> candidate = candidate();
        Map<String, Object> queued = start(candidate);
        assertTrue(mcpCallEntered.await(60, TimeUnit.SECONDS), "model did not reach the real stdio call");
        await().atMost(10, TimeUnit.SECONDS).until(() -> Files.exists(mcpMarker));

        Map<String, Object> operation = store.list("mcpOperation").stream().filter(value -> str(value, "agentDefinitionTrialId").equals(str(queued, "id"))).findFirst().orElseThrow();
        String sessionId = str(operation, "processSessionId");
        assertFalse(sessionId.isBlank());
        Map<String, Object> session = store.get("processSession", sessionId);
        long pid = ExternalWaitDiagnostics.number(session, "pid");
        String birth = str(session, "processStartedAt");
        ProcessHandle process = ProcessHandle.of(pid).orElseThrow();
        List<String> calls = Files.readAllLines(mcpMarker);
        assertEquals(1, calls.size());
        Map<String, Object> receipt = mapper.readValue(calls.getFirst(), new TypeReference<>() { });
        assertTrue(pid > 0); assertFalse(birth.isBlank()); assertTrue(process.isAlive());
        assertEquals(pid, ExternalWaitDiagnostics.number(receipt, "pid"));
        assertEquals(birth, process.info().startInstant().orElseThrow().toString());
        assertEquals(obj("text", "stdio-confirmed"), receipt.get("arguments"));
        assertEquals("RUNNING", session.get("state"));
        assertEquals("MCP_STDIO", session.get("type"));
        assertEquals("DISPATCHED", operation.get("state"));
        assertNotEquals("CONFIRMED", operation.get("stopState"));
        Map<String, Object> run = store.get("agentRun", str(operation, "agentRunId"));
        assertNotEquals(pid, ExternalWaitDiagnostics.number(run, "executorPid"));
        assertEquals(str(operation, "id"), session.get("operationId"));
        assertEquals(str(operation, "identity"), session.get("serverIdentity"));
        for (String field : List.of("taskId", "projectId", "taskExecutionId", "dispatchActionId", "workspaceWriteLeaseId", "agentDefinitionTrialId", "candidateId", "candidateDigest", "agentRunId", "modelRequestId", "toolCallId", "workerLeaseId", "workerId", "workerEpoch", "alias", "toolArgumentsDigest")) {
            assertEquals(operation.get(field), session.get(field), field);
        }
        List<Map<String, Object>> observations = store.processObservations(sessionId);
        assertTrue(observations.stream().anyMatch(value -> "ROOT".equals(str(value, "role"))
            && "ACTUAL_START".equals(str(value, "origin")) && pid == ExternalWaitDiagnostics.number(value, "pid")
            && birth.equals(str(value, "processStartedAt"))));

        Files.writeString(releaseFile(), "release\n");
        Map<String, Object> trial = awaitTrial(str(queued, "id"));
        assertEquals("SUCCEEDED", trial.get("state"), trial.toString());
        operation = store.get("mcpOperation", str(operation, "id"));
        session = store.get("processSession", sessionId);
        assertEquals("ACKNOWLEDGED", operation.get("state"));
        assertEquals("CONFIRMED", operation.get("stopState"));
        assertEquals("CLOSED", session.get("state"));
        assertEquals("RECORDED", session.get("launchReceipt"));
        assertTrue(bool(session, "observedProcessesStopped", false));
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
        assertTrue(ManagedProcessLedger.observedProcessStopped(pid, birth));
        assertTrue(bool(new ManagedProcessLedger(store).detail(sessionId), "observedProcessesStopped", false));
        assertEquals(List.of("mcp", "read", "write"), trial.get("coveredCapabilities"));
        assertEquals(obj("usedCalls", 1, "committedDurationMs", 20000), trial.get("mcpBudgetAfter"));
        assertEquals(1, Files.readAllLines(mcpMarker).size());
        assertEquals("PAUSED", store.get("task", str(sample, "id")).get("state"));
        assertEquals("SUCCEEDED", store.get("taskExecution", str(trial, "taskExecutionId")).get("state"));
        assertEquals("SETTLED", store.get("dispatchAction", str(trial, "dispatchActionId")).get("state"));
        assertEquals("base\n", Files.readString(Path.of(str(sample, "workspace")).resolve("src/source.txt")));
        assertTrue(bool(trial, "publishable", false), trial.toString());
        Map<String, Object> publication = trials.publish(str(candidate, "id"), publicationBody(candidate, trial));
        assertEquals(1, num(map(publication, "definition"), "version", 0));
    }

    @Test
    void stdioProcessProofIsRecheckedAtPublish() throws Exception {
        authorize();
        Map<String, Object> candidate = candidate();
        Map<String, Object> queued = start(candidate);
        assertTrue(mcpCallEntered.await(60, TimeUnit.SECONDS));
        await().atMost(10, TimeUnit.SECONDS).until(() -> Files.exists(mcpMarker));
        Files.writeString(releaseFile(), "release\n");
        Map<String, Object> trial = awaitTrial(str(queued, "id"));
        assertEquals("SUCCEEDED", trial.get("state"), trial.toString());
        assertTrue(bool(trial, "publishable", false), trial.toString());
        Map<String, Object> operation = objects(trial.get("mcpOperations")).getFirst();
        Map<String, Object> original = store.get("processSession", str(operation, "processSessionId"));
        Map<String, Object> publication = publicationBody(candidate, trial);
        for (Map<String, Object> tamper : List.of(obj("processStartedAt", "forged-birth"), obj("workerLeaseId", "foreign-lease"),
                obj("observedProcessesStopped", false), obj("launchReceipt", "MISSING"))) {
            Map<String, Object> changed = new LinkedHashMap<>(original); changed.putAll(tamper); store.put("processSession", changed);
            try {
                assertEquals(409, assertThrows(ApiException.class, () -> trials.publish(str(candidate, "id"), publication)).status(), tamper.toString());
            } finally { store.put("processSession", original); }
        }
        Map<String, Object> observation = store.processObservations(str(original, "id")).stream()
            .filter(value -> "ROOT".equals(str(value, "role"))).findFirst().orElseThrow();
        Map<String, Object> changedObservation = new LinkedHashMap<>(observation);
        changedObservation.put("processStartedAt", "foreign-observation");
        store.put("processObservation", changedObservation);
        try {
            assertEquals(409, assertThrows(ApiException.class, () -> trials.publish(str(candidate, "id"), publication)).status());
        } finally { store.put("processObservation", observation); }
        assertTrue(bool(trials.detail(str(queued, "id")), "publishable", false));
        assertEquals(1, num(map(trials.publish(str(candidate, "id"), publication), "definition"), "version", 0));
        assertEquals(1, Files.readAllLines(mcpMarker).size());
    }

    private void authorize() {
        Map<String, Object> binding = obj("serverId", server.get("id"), "name", "echo", "configVersion", server.get("version"),
            "definitionVersion", discovery.get("definitionVersion"), "fixedArguments", obj("text", "stdio-confirmed"), "timeoutMs", 20000);
        engine.action(str(sample, "id"), "mcp-authorization", obj("expectedVersion", num(map(sample, "mcpAuthorization"), "version", 1),
            "mcpBindings", List.of(binding), "mcpBudget", obj("maxCalls", 4, "maxDurationMs", 80000)));
        sample = store.get("task", str(sample, "id"));
    }

    private Map<String, Object> candidate() {
        return trials.create(obj("requestId", UUID.randomUUID().toString(), "definitionId", "stdio-mcp-trial", "expectedBaseVersion", 0,
            "source", "EDIT", "definition", obj("name", "STDIO MCP trial", "role", "researcher",
                "instructions", "Read the sample and exercise the explicitly confirmed stdio action.", "capabilities", List.of("read", "write", "mcp"),
                "scope", List.of("**"), "maxCalls", 8, "projectId", project.get("id"), "routeId", "", "enabled", true)));
    }

    private Map<String, Object> start(Map<String, Object> candidate) {
        List<String> keys = objects(map(sample, "mcpAuthorization").get("bindings")).stream().map(value -> str(value, "actionKey")).sorted().toList();
        Map<String, Object> body = obj("candidateId", candidate.get("id"), "permissions", List.of("read", "write", "mcp"), "scope", List.of("**"), "maxCalls", 8, "mcpActionKeys", keys);
        Map<String, Object> preview = engine.previewAgentDefinitionTrial(str(sample, "id"), body);
        body.putAll(obj("requestId", UUID.randomUUID().toString(), "expectedPreviewDigest", preview.get("previewDigest"), "confirmed", true));
        return engine.startAgentDefinitionTrial(str(sample, "id"), body);
    }

    private Map<String, Object> awaitTrial(String trialId) {
        settled(str(sample, "id"));
        return trials.detail(trialId);
    }

    private Map<String, Object> publicationBody(Map<String, Object> candidate, Map<String, Object> trial) {
        return obj("requestId", UUID.randomUUID().toString(), "trialId", trial.get("id"), "expectedCandidateDigest", candidate.get("digest"),
            "expectedBaseVersion", candidate.get("expectedBaseVersion"), "expectedSourceDigest", trial.getOrDefault("sourceDigest", ""));
    }

    private Map<String, Object> settled(String taskId) {
        await().atMost(120, TimeUnit.SECONDS).pollInterval(40, TimeUnit.MILLISECONDS).until(() -> {
            if (!Set.of("AWAITING_ACCEPTANCE", "PAUSED", "FAILED", "WAITING_INPUT", "UNKNOWN", "CANCELLED").contains(str(store.get("task", taskId), "state"))) return false;
            try { engine.requireExecutionSettled(taskId); return true; }
            catch (ApiException waiting) { if (waiting.status() == 409) return false; throw waiting; }
        });
        return store.get("task", taskId);
    }

    private Path releaseFile() { return Path.of(mcpMarker + ".release"); }

    private void modelResponse(HttpExchange exchange) {
        try {
            Map<String, Object> payload = mapper.readValue(exchange.getRequestBody(), new TypeReference<>() { });
            List<Map<String, Object>> messages = objects(payload.get("messages"));
            String prompt = messages.stream().map(message -> str(message, "content")).reduce("", (left, right) -> left + "\n" + right);
            List<Map<String, Object>> results = messages.stream().filter(value -> "tool".equals(str(value, "role"))).toList();
            int number = modelCalls.incrementAndGet();
            if (!prompt.contains("阶段 kind=AGENT_DEFINITION_TRIAL") && failSampleRequest.compareAndSet(true, false)) {
                byte[] response = mapper.writeValueAsBytes(obj("error", obj("message", "Sample fixture stops after prepared baseline", "type", "invalid_request_error")));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, response.length);
                exchange.getResponseBody().write(response);
                return;
            }
            Map<String, Object> message = obj("role", "assistant", "content", prompt.contains("阶段 kind=REVIEW") ? "{\"approved\":true,\"issues\":[]}" : "Original sample evidence");
            if (prompt.contains("阶段 kind=AGENT_DEFINITION_TRIAL")) {
                List<String> aliases = objects(payload.get("tools")).stream().map(value -> str(map(value, "function"), "name")).filter(value -> value.startsWith("mcp_")).toList();
                assertFalse(aliases.isEmpty());
                if (results.isEmpty()) message = tool("read_file", obj("path", "src/source.txt"), number);
                else if (results.size() == 1) {
                    Map<String, Object> read = mapper.readValue(str(results.getFirst(), "content"), new TypeReference<>() { });
                    message = tool("write_file", obj("path", "src/source.txt", "content", "stdio-trial\n", "expectedVersion", read.get("readVersion")), number);
                } else if (results.size() == 2) {
                    mcpCallEntered.countDown(); message = tool(aliases.getFirst(), obj(), number);
                } else message = obj("role", "assistant", "content", "STDIO process evidence retained");
            }
            send(exchange, obj("id", "stdio-model-" + number, "model", "fixture", "choices", List.of(obj("message", message,
                "finish_reason", message.containsKey("tool_calls") ? "tool_calls" : "stop")), "usage", obj("prompt_tokens", 10, "completion_tokens", 5)));
        } catch (Throwable failure) {
            fixtureErrors.add(failure.toString());
            try { exchange.sendResponseHeaders(500, -1); } catch (Exception ignored) { }
        } finally { exchange.close(); }
    }

    private Map<String, Object> tool(String name, Map<String, Object> arguments, int number) throws Exception {
        return obj("role", "assistant", "content", null, "tool_calls", List.of(obj("id", "stdio-trial-tool-" + number, "type", "function",
            "function", obj("name", name, "arguments", mapper.writeValueAsString(arguments)))));
    }

    private void send(HttpExchange exchange, Map<String, Object> value) throws Exception {
        byte[] response = mapper.writeValueAsBytes(value);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, response.length); exchange.getResponseBody().write(response);
    }

    private void git(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git")); command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(source.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }
}
