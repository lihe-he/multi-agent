package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.mcp.McpManager;
import dev.agentworkbench.mcp.McpTaskPolicy;
import dev.agentworkbench.runtime.WorkspaceRuntime.FixedToolInvoker;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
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
 * 真实 Worker 的 v4 父试运行核对根固定动作、原请求来源和累计工具消耗。
 */
class AgentDefinitionMcpTrialsTest {
    @TempDir(cleanup = CleanupMode.ON_SUCCESS) Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> fixtureErrors = new CopyOnWriteArrayList<>();
    private final AtomicInteger modelCalls = new AtomicInteger(), echoCalls = new AtomicInteger();
    private final AtomicReference<String> behavior = new AtomicReference<>("repeat"), sourceTamper = new AtomicReference<>("");
    private final AtomicReference<Map<String, Object>> originalInvocation = new AtomicReference<>();
    private final AtomicReference<Map<String, Object>> originalRequest = new AtomicReference<>();
    private final AtomicBoolean businessError = new AtomicBoolean(), holdDiscovery = new AtomicBoolean(), tamperBeforeSend = new AtomicBoolean(), loseEchoResponse = new AtomicBoolean();
    private final AtomicBoolean failSampleRequest = new AtomicBoolean(true);
    private final AtomicBoolean holdInvocation = new AtomicBoolean();
    private final CountDownLatch invocationEntered = new CountDownLatch(1), releaseInvocation = new CountDownLatch(1);
    private final CountDownLatch discoveryEntered = new CountDownLatch(1), releaseDiscovery = new CountDownLatch(1);
    private ExecutionStore store;
    private ProcessWorkspaceRuntime runtime;
    private WorkbenchCatalog catalog;
    private WorkbenchEngine engine;
    private AgentDefinitionTrials trials;
    private McpManager mcp;
    private AnnotationConfigApplicationContext mcpContext;
    private HttpServer http;
    private ExecutorService httpWorkers;
    private Path source;
    private Map<String, Object> project, route, sample, server, discovery, lastStartBody;

    @BeforeEach
    void open() throws Exception {
        source = Files.createDirectories(directory.resolve("mcp-trial-source"));
        Files.createDirectories(source.resolve("src"));
        Files.writeString(source.resolve("src/source.txt"), "base\n");
        Files.writeString(source.resolve("verify.mjs"), "import {readFileSync} from 'node:fs'; if (readFileSync('src/source.txt','utf8') !== 'base\\n') process.exit(1); console.log('original verified');\n");
        git("init", "--initial-branch=main"); git("config", "user.name", "MCP Trial Fixture");
        git("config", "user.email", "mcp-trial@example.invalid"); git("config", "core.autocrlf", "false");
        git("add", "."); git("commit", "-m", "original MCP trial sample");
        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        runtime = new ProcessWorkspaceRuntime(mapper, directory.resolve("data").toString()) {
            @Override
            public Map<String, Object> runWithMcp(Map<String, Object> selectedRoute, String apiKey, String workspace, String prompt,
                    boolean readOnly, List<String> scope, BooleanSupplier cancelled, Consumer<String> log, BooleanSupplier acquireCall,
                    List<Map<String, Object>> bindings, FixedToolInvoker invoker) {
                FixedToolInvoker checked = new FixedToolInvoker() {
                    @Override
                    public Map<String, Object> invoke(String alias) { return invoker.invoke(alias); }

                    @Override
                    public Map<String, Object> invoke(String alias, String requestId, String toolCallId) {
                        originalInvocation.compareAndSet(null, obj("alias", alias, "requestId", requestId, "toolCallId", toolCallId));
                        if (holdInvocation.get()) {
                            invocationEntered.countDown();
                            try {
                                if (!releaseInvocation.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("Original MCP invocation was not released");
                            } catch (InterruptedException exception) {
                                Thread.currentThread().interrupt();
                                throw new CancellationException("Original MCP invocation was interrupted");
                            }
                        }
                        String tamper = sourceTamper.get();
                        if ("alias".equals(tamper)) return invoker.invoke("mcp_" + "f".repeat(40), requestId, toolCallId);
                        if ("toolCallId".equals(tamper)) return invoker.invoke(alias, requestId, toolCallId + "-forged");
                        if ("argumentsDigest".equals(tamper)) corruptOriginalArguments(requestId);
                        if ("requestKind-cli".equals(tamper)) corruptRequestKind(requestId, "CLI_SESSION");
                        if ("requestKind-unknown".equals(tamper)) corruptRequestKind(requestId, "UNKNOWN");
                        if ("requestKind-compaction".equals(tamper)) corruptRequestKind(requestId, "CONTEXT_COMPACTION");
                        if (Set.of("subjectId", "operationType", "model-kind").contains(tamper)) corruptWorkerClaim(requestId, tamper);
                        return invoker.invoke(alias, requestId, toolCallId);
                    }
                };
                return super.runWithMcp(selectedRoute, apiKey, workspace, prompt, readOnly, scope, cancelled, log, acquireCall, bindings, checked);
            }
        };
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); catalog.defaults();
        ResourceManager resources = new ResourceManager();
        mcpContext = new AnnotationConfigApplicationContext();
        mcpContext.registerBean(McpManager.class, () -> new McpManager(store, mapper, catalog, resources));
        mcpContext.refresh();
        mcp = mcpContext.getBean(McpManager.class);
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper, mcp); trials = engine.agentDefinitionTrials();
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpWorkers = Executors.newVirtualThreadPerTaskExecutor(); http.setExecutor(httpWorkers);
        http.createContext("/mcp", this::mcpResponse); http.createContext("/", this::modelResponse); http.start();
        route = catalog.saveRoute(obj("name", "MCP trial API", "engine", "API", "model", "fixture", "provider", "fixture",
            "baseUrl", "http://127.0.0.1:" + http.getAddress().getPort() + "/v1", "enabled", true));
        project = catalog.importProject(obj("name", "MCP trial project", "path", source.toString()));
        Map<String, Object> created = catalog.createTask(obj("projectId", project.get("id"), "routeId", route.get("id"), "title", "MCP trial sample",
            "goal", "Keep original sample content", "mode", "LEAD", "contract", obj("scope", List.of("**"), "commands", List.of("node verify.mjs"),
                "acceptance", List.of("Original source remains unchanged")), "budget", obj("maxCalls", 32, "reserveCalls", 4)));
        engine.action(str(created, "id"), "approve", obj()); sample = settled(str(created, "id"));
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
        server = mcp.save(obj("name", "Local echo", "transport", "HTTP", "url", "http://127.0.0.1:" + http.getAddress().getPort() + "/mcp",
            "enabled", true, "projectIds", List.of(project.get("id")), "allowedTools", List.of("echo")));
        discovery = mcp.probe(str(server, "id")); assertTrue(bool(discovery, "available", false), discovery.toString());
    }

    @AfterEach
    void close() throws Exception {
        releaseInvocation.countDown();
        releaseDiscovery.countDown();
        if (mcpContext != null) mcpContext.close();
        if (engine != null) engine.shutdown();
        if (http != null) http.stop(0);
        if (httpWorkers != null) httpWorkers.shutdownNow();
        if (store != null) store.close();
        assertTrue(fixtureErrors.isEmpty(), fixtureErrors.toString());
    }

    @Test
    void realPausedSampleReadWriteEchoPublishesAndOriginalStartDoesNotReplay() throws Exception {
        int beforeCalls = modelCalls.get();
        authorize(List.of(binding("Confirmed echo content")));
        assertEquals(beforeCalls, modelCalls.get()); assertEquals(0, echoCalls.get());
        assertEquals("PAUSED", sample.get("state")); assertEquals(2, num(map(sample, "mcpAuthorization"), "version", 0));
        assertEquals("NOT_RUN", map(sample, "verification").get("status")); assertEquals("NOT_RUN", map(sample, "review").get("status"));
        assertEquals(1, objects(sample.get("mcpAuthorizationHistory")).size());
        Map<String, Object> candidate = candidate(List.of("read", "write", "mcp"));
        assertEquals(4, num(candidate, "protocolVersion", 0));
        Map<String, Object> trial = run(candidate);
        assertEquals("SUCCEEDED", trial.get("state"), trial.toString()); assertTrue(bool(trial, "publishable", false), trial.toString());
        assertEquals(List.of("mcp", "read", "write"), trial.get("coveredCapabilities"));
        assertEquals(1, echoCalls.get()); assertEquals(obj("usedCalls", 0, "committedDurationMs", 0), trial.get("mcpBudgetBefore"));
        assertEquals(obj("usedCalls", 1, "committedDurationMs", 5000), trial.get("mcpBudgetAfter"));
        assertEquals("PAUSED", store.get("task", str(sample, "id")).get("state"));
        assertEquals("base\n", Files.readString(Path.of(str(sample, "workspace")).resolve("src/source.txt")));
        assertEquals("trial-only\n", Files.readString(Path.of(str(trial, "workspace")).resolve("src/source.txt")));
        Map<String, Object> operation = objects(trial.get("mcpOperations")).getFirst();
        assertEquals(McpTaskPolicy.hash(obj("taskId", sample.get("id"), "actionKey", operation.get("actionKey"))), operation.get("id"));
        assertEquals(SourceRetrievalDiagnostics.canonicalDigest(obj()), operation.get("toolArgumentsDigest"));
        assertEquals(str(originalInvocation.get(), "requestId"), operation.get("modelRequestId"));
        assertEquals(str(originalInvocation.get(), "toolCallId"), operation.get("toolCallId"));
        assertEquals("CONFIRMED", operation.get("stopState")); assertFalse(str(operation, "localStoppedAt").isBlank());
        assertEquals(trial.get("id"), engine.startAgentDefinitionTrial(str(sample, "id"), lastStartBody).get("id"));
        assertEquals(1, echoCalls.get()); assertEquals(1, objects(trials.trials(str(sample, "id"), str(candidate, "id"), "").get("trials")).size());
        assertFalse(bool(objects(engine.agentDefinitionTrialMcpActions(str(sample, "id"), str(candidate, "id")).get("actions")).getFirst(), "selectable", true));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.previewAgentDefinitionTrial(str(sample, "id"), selection(candidate))).status());
        Map<String, Object> changed = new LinkedHashMap<>(operation); changed.put("toolArgumentsDigest", McpTaskPolicy.hash(obj("text", "forged")));
        store.put("mcpOperation", changed);
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, trial))).status());
        store.put("mcpOperation", operation);
        assertEquals(1, num(map(engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, trial)), "definition"), "version", 0));
        assertEquals(1, echoCalls.get());
    }

    @Test
    void selectionRequiresExactConfirmedActionsCompleteScopeAndAvailableBudget() throws Exception {
        Map<String, Object> candidate = candidate(List.of("read", "write", "mcp"));
        Map<String, Object> withoutMcp = selection(candidate); withoutMcp.put("permissions", List.of("read", "write"));
        Map<String, Object> localOnly = engine.previewAgentDefinitionTrial(str(sample, "id"), withoutMcp);
        assertEquals(List.of(), localOnly.get("unsupportedCapabilities"));
        assertFalse(AgentPermissions.has(map(localOnly, "permissions"), "mcp")); assertEquals(List.of(), localOnly.get("mcpActionKeys"));
        Map<String, Object> localTrial = runWithSelection(candidate, withoutMcp);
        assertEquals("SUCCEEDED", localTrial.get("state"), localTrial.toString());
        assertEquals(List.of("read", "write"), localTrial.get("coveredCapabilities"));
        assertFalse(bool(localTrial, "publishable", true));
        assertEquals(List.of(), localTrial.get("mcpOperations"));
        assertEquals(obj("usedCalls", 0, "committedDurationMs", 0), localTrial.get("mcpBudgetAfter"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, localTrial))).status());
        assertEquals(0, echoCalls.get());
        sample = store.get("task", str(sample, "id"));
        authorize(List.of(binding("Confirmed echo content")));
        Map<String, Object> valid = selection(candidate);
        Map<String, Object> missing = new LinkedHashMap<>(valid); missing.remove("mcpActionKeys");
        assertEquals(400, assertThrows(ApiException.class, () -> engine.previewAgentDefinitionTrial(str(sample, "id"), missing)).status());
        String key = str(objects(map(sample, "mcpAuthorization").get("bindings")).getFirst(), "actionKey");
        for (Object invalid : List.of("not-an-array", List.of(key, key), List.of("mcp_" + key.substring(0, 40)), List.of("f".repeat(64)))) {
            Map<String, Object> changed = new LinkedHashMap<>(valid); changed.put("mcpActionKeys", invalid);
            assertThrows(ApiException.class, () -> engine.previewAgentDefinitionTrial(str(sample, "id"), changed));
        }
        Map<String, Object> narrow = new LinkedHashMap<>(valid); narrow.put("scope", List.of("src/**"));
        assertEquals(403, assertThrows(ApiException.class, () -> engine.previewAgentDefinitionTrial(str(sample, "id"), narrow)).status());
        Map<String, Object> readOnly = new LinkedHashMap<>(valid); readOnly.put("permissions", List.of("read", "mcp"));
        assertEquals(403, assertThrows(ApiException.class, () -> engine.previewAgentDefinitionTrial(str(sample, "id"), readOnly)).status());
        Map<String, Object> extra = new LinkedHashMap<>(valid); extra.put("alias", "client-alias");
        assertEquals(400, assertThrows(ApiException.class, () -> engine.previewAgentDefinitionTrial(str(sample, "id"), extra)).status());
        engine.action(str(sample, "id"), "mcp-authorization", obj("expectedVersion", 2, "mcpBindings", List.of(binding("Confirmed echo content")),
            "mcpBudget", obj("maxCalls", 1, "maxDurationMs", 1000)));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.previewAgentDefinitionTrial(str(sample, "id"), valid)).status());
        assertNoMcpIntent();
    }

    @Test
    void v4ReadWriteCandidateCanPublishWithoutMcpCapabilityOrBinding() throws Exception {
        Map<String, Object> candidate = candidate(List.of("read", "write"));
        Map<String, Object> trial = runWithoutMcp(candidate);
        assertEquals("SUCCEEDED", trial.get("state"), trial.toString());
        assertEquals(List.of("read", "write"), trial.get("coveredCapabilities"));
        assertTrue(bool(trial, "publishable", false), trial.toString());
        assertEquals(List.of(), trial.get("mcpOperations"));
        assertEquals(List.of(), trial.get("mcpActionKeys"));
        assertEquals(obj("usedCalls", 0, "committedDurationMs", 0), trial.get("mcpBudgetBefore"));
        assertEquals(obj("usedCalls", 0, "committedDurationMs", 0), trial.get("mcpBudgetAfter"));
        assertEquals(0, echoCalls.get());
    }

    @Test
    void alteredTrialRequestKindCannotPublish() throws Exception {
        Map<String, Object> candidate = candidate(List.of("read", "write"));
        Map<String, Object> trial = runWithoutMcp(candidate);
        Map<String, Object> originalRequest = objects(trial.get("requests")).getFirst();
        Map<String, Object> publish = publication(candidate, trial);
        for (String requestKind : List.of("CLI_SESSION", "UNKNOWN")) {
            Map<String, Object> altered = new LinkedHashMap<>(originalRequest);
            altered.put("requestKind", requestKind);
            store.put("modelRequest", altered);
            Map<String, Object> detail = trials.detail(str(trial, "id"));
            assertFalse(bool(detail, "publishable", true), requestKind);
            assertEquals(409, assertThrows(ApiException.class,
                () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publish)).status(), requestKind);
            store.put("modelRequest", originalRequest);
        }
    }

    @Test
    void budgetChangedAfterSuccessfulTrialBlocksPublicationUntilRestored() throws Exception {
        authorize(List.of(binding("Confirmed echo content")));
        Map<String, Object> candidate = candidate(List.of("read", "write", "mcp"));
        Map<String, Object> trial = run(candidate);
        assertTrue(bool(trial, "publishable", false), trial.toString());
        Map<String, Object> publication = publication(candidate, trial);

        Map<String, Object> task = store.get("task", str(sample, "id"));
        Map<String, Object> originalBudget = new LinkedHashMap<>(map(task, "budget"));
        Map<String, Object> changedBudget = new LinkedHashMap<>(originalBudget);
        changedBudget.put("usedCalls", num(changedBudget, "usedCalls", 0) + 1);
        changedBudget.put("usedDevelopmentCalls", num(changedBudget, "usedDevelopmentCalls", 0) + 1);
        task.put("budget", changedBudget);
        store.put("task", task);

        Map<String, Object> rootBudgetBlocked = trials.detail(str(trial, "id"));
        assertFalse(bool(rootBudgetBlocked, "publishable", true));
        assertTrue(str(rootBudgetBlocked, "publishBlockedReason").contains("根开发预算"), rootBudgetBlocked.toString());
        assertEquals(409, assertThrows(ApiException.class,
            () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication)).status());

        task = store.get("task", str(sample, "id"));
        task.put("budget", originalBudget);
        store.put("task", task);
        assertTrue(bool(trials.detail(str(trial, "id")), "publishable", false));

        task = store.get("task", str(sample, "id"));
        Map<String, Object> originalMcpBudget = new LinkedHashMap<>(map(task, "mcpBudget"));
        Map<String, Object> changedMcpBudget = new LinkedHashMap<>(originalMcpBudget);
        changedMcpBudget.put("usedCalls", num(changedMcpBudget, "usedCalls", 0) + 1);
        changedMcpBudget.put("committedDurationMs", num(changedMcpBudget, "committedDurationMs", 0) + 5000);
        task.put("mcpBudget", changedMcpBudget);
        store.put("task", task);

        Map<String, Object> mcpBudgetBlocked = trials.detail(str(trial, "id"));
        assertFalse(bool(mcpBudgetBlocked, "publishable", true));
        assertTrue(str(mcpBudgetBlocked, "publishBlockedReason").contains("MCP"), mcpBudgetBlocked.toString());
        assertEquals(409, assertThrows(ApiException.class,
            () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication)).status());

        task = store.get("task", str(sample, "id"));
        task.put("mcpBudget", originalMcpBudget);
        store.put("task", task);
        assertTrue(bool(trials.detail(str(trial, "id")), "publishable", false));
        assertEquals(1, num(map(engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication), "definition"), "version", 0));
        assertEquals(1, echoCalls.get());
    }

    @Test
    void mcpDeclaredButNotSelectedRemainsUncoveredAndBlocksPublication() throws Exception {
        Map<String, Object> candidate = candidate(List.of("read", "write", "mcp"));
        Map<String, Object> trial = runWithoutMcp(candidate);
        assertEquals("SUCCEEDED", trial.get("state"), trial.toString());
        assertEquals(List.of("read", "write"), trial.get("coveredCapabilities"));
        assertEquals(List.of(), trial.get("mcpOperations"));
        assertEquals(List.of(), trial.get("mcpActionKeys"));
        assertFalse(bool(trial, "publishable", true));
        assertTrue(str(trial, "publishBlockedReason").contains("固定 MCP"), trial.toString());
        assertEquals(0, echoCalls.get());
    }

    @Test
    void selectingTwoActionsButCallingOneCannotPublishSubsetCoverage() throws Exception {
        behavior.set("one"); authorize(List.of(binding("Confirmed first echo content"), binding("Confirmed second echo content")));
        Map<String, Object> candidate = candidate(List.of("read", "write", "mcp")), trial = run(candidate);
        assertEquals("SUCCEEDED", trial.get("state"), trial.toString());
        assertEquals(2, objects(trial.get("mcpBindings")).size()); assertEquals(1, objects(trial.get("mcpOperations")).size());
        assertEquals(List.of("read", "write"), trial.get("coveredCapabilities")); assertFalse(bool(trial, "publishable", true));
        assertEquals(obj("usedCalls", 1, "committedDurationMs", 5000), trial.get("mcpBudgetAfter"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, trial))).status());
        assertEquals(1, echoCalls.get());
    }

    @Test
    void allSelectedActionsNeedTheirOwnSuccessfulOriginalReceipts() throws Exception {
        behavior.set("all"); authorize(List.of(binding("Confirmed first echo content"), binding("Confirmed second echo content")));
        Map<String, Object> candidate = candidate(List.of("read", "write", "mcp")), trial = run(candidate);
        assertEquals("SUCCEEDED", trial.get("state"), trial.toString()); assertTrue(bool(trial, "publishable", false), trial.toString());
        assertEquals(2, echoCalls.get()); assertEquals(2, objects(trial.get("mcpOperations")).size());
        assertEquals(List.of("mcp", "read", "write"), trial.get("coveredCapabilities"));
        assertEquals(obj("usedCalls", 2, "committedDurationMs", 10000), trial.get("mcpBudgetAfter"));
    }

    @Test
    void businessErrorRetainsOriginalAcknowledgementAndConsumedBudgetWithoutCoverage() throws Exception {
        businessError.set(true); authorize(List.of(binding("Confirmed echo content")));
        Map<String, Object> candidate = candidate(List.of("read", "write", "mcp")), trial = run(candidate);
        assertNotEquals("SUCCEEDED", trial.get("state")); assertFalse(bool(trial, "publishable", true));
        Map<String, Object> operation = objects(trial.get("mcpOperations")).getFirst();
        assertEquals("ACKNOWLEDGED", operation.get("state")); assertTrue(bool(map(operation, "result"), "isError", false));
        assertEquals("CONFIRMED", operation.get("stopState")); assertEquals(1, echoCalls.get());
        assertEquals(obj("usedCalls", 1, "committedDurationMs", 5000), trial.get("mcpBudgetAfter"));
    }

    @Test
    void lostHttpResponseStaysUnknownAndTheOriginalActionCannotReplayAfterRestart() throws Exception {
        authorize(List.of(binding("Confirmed echo content")));
        Map<String, Object> candidate = candidate(List.of("read", "write", "mcp"));
        loseEchoResponse.set(true);
        Map<String, Object> queued = start(candidate);
        String trialId = str(queued, "id");

        settled(str(sample, "id"));
        Map<String, Object> unknownTrial = trials.detail(trialId);
        Map<String, Object> originalOperation = objects(unknownTrial.get("mcpOperations")).getFirst();
        String operationId = str(originalOperation, "id");
        assertEquals("UNKNOWN", unknownTrial.get("state"), unknownTrial.toString());
        assertEquals("UNKNOWN", originalOperation.get("state"));
        assertEquals("UNKNOWN", originalOperation.get("dispatchState"));
        assertEquals(1, echoCalls.get(), "The remote action must run before its response is lost");
        assertEquals(obj("usedCalls", 1, "committedDurationMs", 5000), unknownTrial.get("mcpBudgetAfter"));
        assertFalse(bool(unknownTrial, "publishable", true));

        mcpContext.close(); mcpContext = null;
        engine.shutdown(); engine = null;
        store.close(); store = null;

        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        runtime = new ProcessWorkspaceRuntime(mapper, directory.resolve("data").toString());
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); catalog.defaults();
        ResourceManager resources = new ResourceManager();
        mcpContext = new AnnotationConfigApplicationContext();
        mcpContext.registerBean(McpManager.class, () -> new McpManager(store, mapper, catalog, resources));
        mcpContext.refresh();
        mcp = mcpContext.getBean(McpManager.class);
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper, mcp);
        engine.recover();
        trials = engine.agentDefinitionTrials();

        Map<String, Object> recoveredOperation = store.get("mcpOperation", operationId);
        assertEquals("UNKNOWN", recoveredOperation.get("state"));
        assertEquals(originalOperation.get("dispatchState"), recoveredOperation.get("dispatchState"));
        assertEquals(str(originalOperation, "modelRequestId"), recoveredOperation.get("modelRequestId"));
        assertEquals(str(originalOperation, "toolCallId"), recoveredOperation.get("toolCallId"));
        Map<String, Object> recoveredBudget = map(store.get("task", str(sample, "id")), "mcpBudget");
        assertEquals(1, num(recoveredBudget, "usedCalls", -1));
        assertEquals(5000, num(recoveredBudget, "committedDurationMs", -1));

        Map<String, Object> retried = engine.startAgentDefinitionTrial(str(sample, "id"), lastStartBody);
        assertEquals(trialId, retried.get("id"));
        assertEquals("UNKNOWN", retried.get("state"));
        assertEquals(1, echoCalls.get(), "Retrying the durable trial request must return its original unknown result");
        assertEquals(1, store.list("mcpOperation").stream().filter(operation -> operationId.equals(str(operation, "id"))).count());
        assertFalse(bool(trials.detail(trialId), "publishable", true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"alias", "toolCallId", "argumentsDigest", "requestKind-cli", "requestKind-unknown", "requestKind-compaction", "subjectId", "operationType", "model-kind"})
    void originalAliasToolIdentityAndEmptyArgumentsAreRequiredBeforeIntent(String tamper) throws Exception {
        sourceTamper.set(tamper); authorize(List.of(binding("Confirmed echo content")));
        Map<String, Object> trial = run(candidate(List.of("read", "write", "mcp")));
        assertNotEquals("SUCCEEDED", trial.get("state")); assertFalse(bool(trial, "publishable", true)); assertNoMcpIntent();
        assertEquals(obj("usedCalls", 0, "committedDurationMs", 0), trial.get("mcpBudgetAfter"));
    }

    @Test
    void sourceChangedWhileWaitingForServiceCannotRegisterIntentOrCallBusinessTool() throws Exception {
        authorize(List.of(binding("Confirmed echo content"))); holdInvocation.set(true);
        Map<String, Object> queued = start(candidate(List.of("read", "write", "mcp")));
        assertTrue(invocationEntered.await(60, TimeUnit.SECONDS));
        holdDiscovery.set(true);
        Future<Map<String, Object>> probing = httpWorkers.submit(() -> mcp.probe(str(server, "id")));
        try {
            assertTrue(discoveryEntered.await(30, TimeUnit.SECONDS));
            releaseInvocation.countDown();
            await().atMost(Duration.ofSeconds(60)).until(() -> !objects(map(mcp.externalWaitSegments(20), "serviceWaiters").get("items")).isEmpty());
            Map<String, Object> invocation = originalInvocation.get(); assertFalse(invocation == null);
            corruptOriginalArguments(str(invocation, "requestId")); releaseDiscovery.countDown();
            assertTrue(bool(probing.get(30, TimeUnit.SECONDS), "available", false)); settled(str(sample, "id"));
            Map<String, Object> trial = trials.detail(str(queued, "id"));
            assertNotEquals("SUCCEEDED", trial.get("state")); assertNoMcpIntent();
            assertEquals(obj("usedCalls", 0, "committedDurationMs", 0), trial.get("mcpBudgetAfter"));
        } finally { releaseInvocation.countDown(); releaseDiscovery.countDown(); }
    }

    @Test
    void cancellingWhileWaitingForServiceCreatesNoIntentOrMcpBudgetCommitment() throws Exception {
        authorize(List.of(binding("Confirmed echo content")));
        holdInvocation.set(true);
        Map<String, Object> queued = start(candidate(List.of("read", "write", "mcp")));
        assertTrue(invocationEntered.await(60, TimeUnit.SECONDS));
        holdDiscovery.set(true);
        Future<Map<String, Object>> probing = httpWorkers.submit(() -> mcp.probe(str(server, "id")));
        try {
            assertTrue(discoveryEntered.await(30, TimeUnit.SECONDS));
            releaseInvocation.countDown();
            await().atMost(Duration.ofSeconds(30)).until(() -> !objects(map(mcp.externalWaitSegments(20), "serviceWaiters").get("items")).isEmpty());

            engine.cancelAgentDefinitionTrial(str(queued, "id"));
            await().atMost(Duration.ofSeconds(30)).until(() -> objects(map(mcp.externalWaitSegments(20), "serviceWaiters").get("items")).isEmpty());
            assertNoMcpIntent();

            releaseDiscovery.countDown();
            assertTrue(bool(probing.get(30, TimeUnit.SECONDS), "available", false));
            settled(str(sample, "id"));
            Map<String, Object> trial = trials.detail(str(queued, "id"));
            assertEquals("CANCELLED", trial.get("state"), trial.toString());
            assertEquals(0, echoCalls.get());
            assertEquals(obj("usedCalls", 0, "committedDurationMs", 0), trial.get("mcpBudgetAfter"));
        } finally { releaseInvocation.countDown(); releaseDiscovery.countDown(); }
    }

    @Test
    void sourceChangedDuringDiscoveryStopsBeforeSendAndKeepsCommittedIntent() throws Exception {
        authorize(List.of(binding("Confirmed echo content"))); tamperBeforeSend.set(true);
        Map<String, Object> queued = start(candidate(List.of("read", "write", "mcp"))); settled(str(sample, "id"));
        assertEquals(0, echoCalls.get()); assertEquals(1, store.list("mcpOperation").size());
        Map<String, Object> operation = store.list("mcpOperation").getFirst();
        assertEquals("RECONCILED", operation.get("state")); assertEquals("NOT_SENT", operation.get("dispatchState"));
        assertEquals("CONFIRMED", operation.get("stopState"));
        assertEquals(1, num(map(store.get("task", str(sample, "id")), "mcpBudget"), "usedCalls", 0));
        assertThrows(ApiException.class, () -> trials.detail(str(queued, "id")));
        store.put("modelRequest", originalRequest.get());
        Map<String, Object> trial = trials.detail(str(queued, "id"));
        assertFalse(bool(trial, "publishable", true)); assertEquals(obj("usedCalls", 1, "committedDurationMs", 5000), trial.get("mcpBudgetAfter"));
    }

    private void modelResponse(HttpExchange exchange) {
        try {
            Map<String, Object> payload = mapper.readValue(exchange.getRequestBody(), new TypeReference<>() { });
            List<Map<String, Object>> messages = objects(payload.get("messages"));
            String prompt = messages.stream().map(message -> str(message, "content")).reduce("", (left, right) -> left + "\n" + right);
            List<Map<String, Object>> results = messages.stream().filter(message -> "tool".equals(str(message, "role"))).toList();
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
                List<String> aliases = objects(payload.get("tools")).stream().map(tool -> str(map(tool, "function"), "name")).filter(name -> name.startsWith("mcp_")).sorted().toList();
                if (results.isEmpty()) message = tool("read_file", obj("path", "src/source.txt"), number);
                else if (results.size() == 1) {
                    Map<String, Object> read = mapper.readValue(str(results.getFirst(), "content"), new TypeReference<>() { });
                    message = tool("write_file", obj("path", "src/source.txt", "content", "trial-only\n", "expectedVersion", read.get("readVersion")), number);
                } else if (!aliases.isEmpty() && (results.size() == 2 || results.size() == 3 && "repeat".equals(behavior.get()) && !businessError.get())) {
                    message = tool(aliases.getFirst(), obj(), number);
                } else if ("all".equals(behavior.get()) && results.size() - 2 < aliases.size()) {
                    message = tool(aliases.get(results.size() - 2), obj(), number);
                } else message = obj("role", "assistant", "content", "Original read, controlled copy write and fixed echo receipts retained");
            }
            send(exchange, obj("id", "mcp-trial-response-" + number, "model", "fixture", "choices", List.of(obj("message", message,
                "finish_reason", message.containsKey("tool_calls") ? "tool_calls" : "stop")), "usage", obj("prompt_tokens", 10, "completion_tokens", 5)));
        } catch (Throwable failure) { recordFailure(exchange, failure); }
        finally { exchange.close(); }
    }

    private void mcpResponse(HttpExchange exchange) {
        try {
            if ("DELETE".equals(exchange.getRequestMethod())) { exchange.sendResponseHeaders(204, -1); return; }
            Map<String, Object> request = mapper.readValue(exchange.getRequestBody(), new TypeReference<>() { });
            String method = str(request, "method");
            if (method.startsWith("notifications/")) { exchange.sendResponseHeaders(202, -1); return; }
            Map<String, Object> result;
            if ("initialize".equals(method)) {
                result = obj("protocolVersion", "2025-06-18", "capabilities", obj("tools", obj()), "serverInfo", obj("name", "trial-echo", "version", "1"));
                exchange.getResponseHeaders().set("Mcp-Session-Id", "trial-echo-session");
            } else if ("tools/list".equals(method)) {
                if (holdDiscovery.get()) { discoveryEntered.countDown(); assertTrue(releaseDiscovery.await(60, TimeUnit.SECONDS)); }
                if (tamperBeforeSend.compareAndSet(true, false)) corruptOriginalArguments(str(originalInvocation.get(), "requestId"));
                result = obj("tools", List.of(obj("name", "echo", "description", "Local echo without business side effects",
                    "inputSchema", obj("type", "object", "properties", obj("text", obj("type", "string")), "required", List.of("text"), "additionalProperties", false))));
            } else if ("tools/call".equals(method)) {
                echoCalls.incrementAndGet();
                if (loseEchoResponse.compareAndSet(true, false)) { exchange.close(); return; }
                result = obj("content", List.of(obj("type", "text", "text", mapper.writeValueAsString(map(map(request, "params"), "arguments")))), "isError", businessError.get());
            } else result = obj();
            send(exchange, obj("jsonrpc", "2.0", "id", request.get("id"), "result", result));
        } catch (Throwable failure) { recordFailure(exchange, failure); }
        finally { exchange.close(); }
    }

    private void corruptOriginalArguments(String requestId) {
        Map<String, Object> request = store.get("modelRequest", requestId); originalRequest.compareAndSet(null, new LinkedHashMap<>(request));
        List<Map<String, Object>> sources = objects(request.get("toolCallSources")).stream().map(value -> {
            Map<String, Object> changed = new LinkedHashMap<>(value);
            changed.put("argumentsDigest", SourceRetrievalDiagnostics.canonicalDigest(obj("text", "model-provided"))); return changed;
        }).toList();
        request.put("toolCallSources", sources); store.put("modelRequest", request);
    }

    private void corruptRequestKind(String requestId, String requestKind) {
        Map<String, Object> request = store.get("modelRequest", requestId);
        originalRequest.compareAndSet(null, new LinkedHashMap<>(request));
        request.put("requestKind", requestKind);
        if ("CONTEXT_COMPACTION".equals(requestKind)) request.put("contextCompaction", obj("status", "APPLIED"));
        store.put("modelRequest", request);
    }

    private void corruptWorkerClaim(String requestId, String tamper) {
        Map<String, Object> request = store.get("modelRequest", requestId);
        if ("model-kind".equals(tamper)) {
            Map<String, Object> run = store.get("agentRun", str(request, "agentRunId"));
            Map<String, Object> operation = store.get("operation", str(run, "operationId"));
            operation.put("kind", "AGENT_DEFINITION_TRIAL_SNAPSHOT"); store.put("operation", operation);
        } else {
            Map<String, Object> lease = store.get("workerLease", str(request, "workerLeaseId"));
            lease.put(tamper, "subjectId".equals(tamper) ? "unrelated-trial" : "AGENT_DEFINITION_TRIAL_SNAPSHOT");
            store.put("workerLease", lease);
        }
    }

    private void authorize(List<Map<String, Object>> bindings) {
        engine.action(str(sample, "id"), "mcp-authorization", obj("expectedVersion", num(map(sample, "mcpAuthorization"), "version", 1),
            "mcpBindings", bindings, "mcpBudget", obj("maxCalls", 4, "maxDurationMs", 20000)));
        sample = store.get("task", str(sample, "id"));
    }

    private Map<String, Object> binding(String text) {
        return obj("serverId", server.get("id"), "name", "echo", "configVersion", server.get("version"), "definitionVersion", discovery.get("definitionVersion"),
            "fixedArguments", obj("text", text), "timeoutMs", 5000);
    }

    private Map<String, Object> candidate(List<String> capabilities) {
        return trials.create(obj("requestId", UUID.randomUUID().toString(), "definitionId", "mcp-trial-auditor", "expectedBaseVersion", 0, "source", "EDIT", "definition",
            obj("name", "MCP trial auditor", "role", "researcher", "instructions", "Read actual input, write only the trial copy and exercise confirmed echo actions",
                "capabilities", capabilities, "scope", List.of("**"), "maxCalls", 8, "projectId", project.get("id"), "routeId", "", "enabled", true)));
    }

    private Map<String, Object> selection(Map<String, Object> candidate) {
        return obj("candidateId", candidate.get("id"), "permissions", List.of("read", "write", "mcp"), "scope", List.of("**"), "maxCalls", 8,
            "mcpActionKeys", objects(map(sample, "mcpAuthorization").get("bindings")).stream().map(binding -> str(binding, "actionKey")).sorted().toList());
    }

    private Map<String, Object> start(Map<String, Object> candidate) {
        Map<String, Object> body = selection(candidate), preview = engine.previewAgentDefinitionTrial(str(sample, "id"), body);
        body.putAll(obj("requestId", UUID.randomUUID().toString(), "expectedPreviewDigest", preview.get("previewDigest"), "confirmed", true));
        lastStartBody = new LinkedHashMap<>(body); return engine.startAgentDefinitionTrial(str(sample, "id"), body);
    }

    private Map<String, Object> run(Map<String, Object> candidate) throws Exception {
        Map<String, Object> queued = start(candidate); settled(str(sample, "id")); return trials.detail(str(queued, "id"));
    }

    private Map<String, Object> runWithoutMcp(Map<String, Object> candidate) throws Exception {
        Map<String, Object> body = obj("candidateId", candidate.get("id"), "permissions", List.of("read", "write"), "scope", List.of("**"),
            "maxCalls", 8, "mcpActionKeys", List.of());
        Map<String, Object> preview = engine.previewAgentDefinitionTrial(str(sample, "id"), body);
        body.putAll(obj("requestId", UUID.randomUUID().toString(), "expectedPreviewDigest", preview.get("previewDigest"), "confirmed", true));
        lastStartBody = new LinkedHashMap<>(body);
        Map<String, Object> queued = engine.startAgentDefinitionTrial(str(sample, "id"), body);
        settled(str(sample, "id")); return trials.detail(str(queued, "id"));
    }

    private Map<String, Object> runWithSelection(Map<String, Object> candidate, Map<String, Object> selection) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(selection);
        Map<String, Object> preview = engine.previewAgentDefinitionTrial(str(sample, "id"), body);
        body.putAll(obj("requestId", UUID.randomUUID().toString(), "expectedPreviewDigest", preview.get("previewDigest"), "confirmed", true));
        lastStartBody = new LinkedHashMap<>(body);
        Map<String, Object> queued = engine.startAgentDefinitionTrial(str(sample, "id"), body);
        settled(str(sample, "id"));
        return trials.detail(str(queued, "id"));
    }

    private Map<String, Object> publication(Map<String, Object> candidate, Map<String, Object> trial) {
        return obj("requestId", UUID.randomUUID().toString(), "trialId", trial.get("id"), "expectedCandidateDigest", candidate.get("digest"),
            "expectedBaseVersion", candidate.get("expectedBaseVersion"), "expectedSourceDigest", trial.getOrDefault("sourceDigest", ""));
    }

    private Map<String, Object> settled(String taskId) {
        await().atMost(Duration.ofSeconds(120)).pollInterval(Duration.ofMillis(40)).until(() -> {
            if (!Set.of("AWAITING_ACCEPTANCE", "PAUSED", "FAILED", "WAITING_INPUT", "UNKNOWN", "CANCELLED").contains(str(store.get("task", taskId), "state"))) return false;
            try { engine.requireExecutionSettled(taskId); return true; }
            catch (ApiException waiting) { if (waiting.status() == 409) return false; throw waiting; }
        });
        return store.get("task", taskId);
    }

    private void assertNoMcpIntent() {
        assertEquals(0, echoCalls.get()); assertTrue(store.list("mcpOperation").isEmpty());
        assertEquals(0, num(map(store.get("task", str(sample, "id")), "mcpBudget"), "usedCalls", -1));
        assertEquals(0, num(map(store.get("task", str(sample, "id")), "mcpBudget"), "committedDurationMs", -1));
    }

    private Map<String, Object> tool(String name, Map<String, Object> arguments, int number) throws Exception {
        return obj("role", "assistant", "content", null, "tool_calls", List.of(obj("id", "mcp-trial-tool-" + number, "type", "function",
            "function", obj("name", name, "arguments", mapper.writeValueAsString(arguments)))));
    }

    private void send(HttpExchange exchange, Map<String, Object> value) throws Exception {
        byte[] response = mapper.writeValueAsBytes(value); exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, response.length); exchange.getResponseBody().write(response);
    }

    private void recordFailure(HttpExchange exchange, Throwable failure) {
        fixtureErrors.add(failure.toString()); try { exchange.sendResponseHeaders(500, -1); } catch (Exception ignored) { }
    }

    private void git(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git")); command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(source.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8); assertEquals(0, process.waitFor(), output);
    }
}
