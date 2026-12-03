package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static dev.agentworkbench.Json.*;
import static dev.agentworkbench.RetrievalLedger.digest;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 显式固定 TypeScript、原根 Worker 和实际 HTTP 往返；模型响应为确定性本地夹具，仅验证首次调查资料链路。
 */
class PublicSymbolModelRoundtrip {
    private static final String SOURCE = "// 😀 public capture\r\nimport { importedDependency } from \"./dependency\";\r\nexport const selectedPublic = importedDependency;\r\n";
    private static final String DEPENDENCY = "export const importedDependency = 7;\n";
    private static final String METADATA = "{\"name\":\"public-symbol-selection\",\"private\":true,\"type\":\"commonjs\"}";
    private static final List<String> CONFIGURATION = List.of("node", "nodeSha256", "worker", "workerSha256", "compiler", "compilerSha256", "libraryDirectory", "libraryManifestSha256");
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, String> previousProperties = new LinkedHashMap<>();
    private final List<Map<String, Object>> actualHttp = new CopyOnWriteArrayList<>();
    private final List<String> errors = new CopyOnWriteArrayList<>();
    private ExecutionStore store;
    private ProcessWorkspaceRuntime runtime;
    private WorkbenchEngine engine;
    private WorkbenchCatalog catalog;
    private PublicQueryService queries;
    private ResourceManager resources;
    private HttpServer server;
    private ExecutorService httpWorkers;
    private Path source;
    private String taskId = "";
    private Map<String, Object> publicQuery = obj(), candidate = obj();
    private List<Map<String, Object>> frozen = List.of();
    private boolean dependencyChanged;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actualPublicSymbolSelectionBindsTheFirstModelRequestAndChangedDependencyPreventsAllCalls(boolean changed) throws Exception {
        dependencyChanged = changed;
        prepare();
        Map<String, Object> analysis = map(publicQuery, "result"), process = map(analysis, "supervisor");
        assertEquals("PARTIAL", publicQuery.get("status")); assertEquals("CONFIRMED_BINDING", analysis.get("semanticLevel"));
        assertEquals("5.7.2", map(analysis, "engine").get("version")); assertEquals("RESPONSE_RECEIVED", process.get("outcome"));
        assertEquals("STOP_CONFIRMED_OBSERVED", process.get("cleanup"));
        assertEquals("PROJECT_USER", map(publicQuery, "subject").get("kind")); assertTrue(str(publicQuery, "taskId").isEmpty());
        assertEquals("CAPTURED_OBSERVATION", candidate.get("freshness")); assertTrue(frozen.getFirst().containsKey("generationId"));
        assertEquals(0, actualHttp.size()); assertTrue(store.list("modelRequest").isEmpty()); assertTrue(store.list("agentRun").isEmpty());
        assertPublicProcess(analysis);
        if (changed) {
            Files.writeString(source.resolve("src/dependency.ts"), "export const importedDependency = 99;\n", StandardCharsets.UTF_8);
            git("add", "src/dependency.ts"); git("-c", "commit.gpgsign=false", "commit", "-m", "Dependency changed after the public observation");
        }
        engine.action(taskId, "approve", obj());
        Map<String, Object> finished = awaitSettled();
        assertEquals("WAITING_INPUT", finished.get("state")); assertTrue(errors.isEmpty(), errors.toString());
        assertEquals("LOCAL_PROCESS", engine.workerIdentity().get("deployment"));
        assertNotEquals(ProcessHandle.current().pid(), ((Number) engine.workerIdentity().get("pid")).longValue());
        assertEquals(frozen, finished.get("retrievalSelection"));
        if (changed) {
            assertTrue(actualHttp.isEmpty()); assertTrue(store.list("modelRequest").isEmpty());
            assertEquals(0, num(map(finished, "budget"), "usedCalls", -1));
            assertTrue(str(finished, "error").contains("重新检索"), str(finished, "error"));
        } else {
            requireWireBindings(finished);
            assertEquals(2, num(map(finished, "budget"), "usedCalls", -1));
            assertEquals(1, num(map(finished, "budget"), "usedDevelopmentCalls", -1));
            assertEquals(1, num(map(finished, "budget"), "usedReservedCalls", -1));
        }
        assertEquals(SOURCE, Files.readString(source.resolve("src/main.ts"), StandardCharsets.UTF_8));
        assertEquals(SOURCE, Files.readString(Path.of(str(finished, "workspace")).resolve("src/main.ts"), StandardCharsets.UTF_8));
        assertEquals(1, publicSessions().size(), "Task materialization must consume the original result without another TypeScript query");
        assertEquals(0, resources.activeModels()); assertEquals(0, resources.snapshot().getOrDefault("process", 0));
        assertTrue(Files.isRegularFile(Path.of(writeEvidence("PASS", finished)).resolve("facts.json")));
    }

    private void prepare() throws Exception {
        directory = directory.toRealPath(); configure();
        source = Files.createDirectories(directory.resolve("project")).toRealPath(); Files.createDirectories(source.resolve("src"));
        Files.writeString(source.resolve("src/main.ts"), SOURCE, StandardCharsets.UTF_8);
        Files.writeString(source.resolve("src/dependency.ts"), DEPENDENCY, StandardCharsets.UTF_8);
        Files.writeString(source.resolve("package.json"), METADATA, StandardCharsets.UTF_8);
        Path emptyTemplate = Files.createDirectories(directory.resolve("empty-git-template"));
        git("init", "--template=" + emptyTemplate, "--initial-branch=main"); git("config", "user.name", "Public symbol HTTP fixture");
        git("config", "user.email", "public-symbol-model@example.invalid"); git("config", "core.autocrlf", "false");
        git("add", "."); git("-c", "commit.gpgsign=false", "commit", "-m", "Original public symbol observation");
        Path data = directory.resolve("data"); store = new ExecutionStore(mapper, data.toString());
        runtime = new ProcessWorkspaceRuntime(mapper, data.toString()); catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); catalog.defaults();
        resources = new ResourceManager(); engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper);
        var project = catalog.importProject(obj("name", "Actual public TypeScript project", "path", source.toString()));
        queries = new PublicQueryService(store, QueryAuthorities.host(store, runtime), new TextSnapshotCapture(), null,
            engine.languageAnalysis(), TypeScriptAnalysisLauncher.Configuration.fromSystem());
        var response = queries.create(QuerySubject.localOwner(), str(project, "id"), obj("requestId", "public-model-fixture", "condition",
            obj("kind", QueryCondition.TYPESCRIPT_SYMBOL_V1, "query", "selectedPublic", "sourceKinds", List.of("PROJECT_FILES"), "limit", 20)));
        publicQuery = map(response, "query"); List<Map<String, Object>> candidates = objects(map(response, "page").get("candidates"));
        assertEquals(1, candidates.size(), response.toString()); candidate = candidates.getFirst();
        assertEquals("selectedPublic", map(candidate, "attribution").get("symbolName"));
        assertEquals("src/main.ts", map(candidate, "location").get("relativePath"));
        startModelServer();
        var route = catalog.saveRoute(obj("name", "Local deterministic model fixture", "engine", "API", "model", "public-symbol-fixture",
            "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "enabled", true));
        var task = catalog.createTask(obj("projectId", project.get("id"), "routeId", route.get("id"), "title", "Public symbol model observation",
            "goal", "Verify explicitly selected project evidence in the first investigation.", "mode", "LEAD", "locks", obj("routeId", route.get("id")),
            "contract", obj("scope", List.of("**"), "commands", List.of("git diff --exit-code"), "acceptance", List.of("Observe exact selected evidence in the investigation HTTP request")),
            "budget", obj("maxCalls", 2, "reserveCalls", 1), "retrievalSelection", List.of(obj("queryId", publicQuery.get("id"), "candidateId", candidate.get("id")))));
        taskId = str(task, "id"); frozen = objects(task.get("retrievalSelection"));
        assertEquals("DRAFT", task.get("state")); assertEquals(1, frozen.size()); assertFalse(frozen.getFirst().containsKey("excerpt"));
        assertEquals(map(candidate, "attribution").get("analysisViewId"), frozen.getFirst().get("analysisViewId"));
        assertEquals(map(candidate, "location").get("symbolId"), map(frozen.getFirst(), "location").get("symbolId"));
    }

    private void startModelServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpWorkers = Executors.newVirtualThreadPerTaskExecutor(); server.setExecutor(httpWorkers);
        server.createContext("/", exchange -> {
            try {
                byte[] input = exchange.getRequestBody().readAllBytes(); String raw = new String(input, StandardCharsets.UTF_8);
                Map<String, Object> request = mapper.readValue(input, new TypeReference<>() { });
                var persisted = store.list("modelRequest").stream().filter(value -> digest(raw).equals(value.get("inputDigest"))
                    && "DISPATCHING".equals(value.get("state"))).findFirst().orElseThrow();
                assertEquals(taskId, persisted.get("taskId")); assertEquals(engine.workerIdentity().get("id"), persisted.get("workerId"));
                assertEquals("ACTIVE", store.get("workerLease", str(persisted, "workerLeaseId")).get("state"));
                assertEquals("RUNNING", store.get("taskExecution", str(persisted, "taskExecutionId")).get("state"));
                List<Map<String, Object>> messages = objects(request.get("messages"));
                String prompt = messages.stream().filter(message -> Set.of("user", "system").contains(str(message, "role")))
                    .map(message -> str(message, "content")).reduce("", (left, right) -> left + "\n" + right);
                String stage = prompt.contains("阶段 kind=REVIEW") ? "REVIEW" : "INVESTIGATE";
                assertTrue(prompt.contains("阶段 kind=" + stage), prompt);
                actualHttp.add(obj("stage", stage, "requestId", persisted.get("id"), "inputDigest", digest(raw), "inputBytes", input.length, "body", request));
                var message = obj("role", "assistant", "content", "REVIEW".equals(stage) ? "{\"approved\":true,\"issues\":[]}" : "Deterministic local investigation response.");
                byte[] output = mapper.writeValueAsBytes(obj("id", "public-symbol-model-response-" + actualHttp.size(), "model", "public-symbol-fixture",
                    "choices", List.of(obj("message", message, "finish_reason", "stop")), "usage", obj("prompt_tokens", 10, "completion_tokens", 5)));
                exchange.sendResponseHeaders(200, output.length); exchange.getResponseBody().write(output);
            } catch (Throwable failure) { errors.add(failure.toString()); exchange.sendResponseHeaders(500, -1); }
            finally { exchange.close(); }
        }); server.start();
    }

    private void requireWireBindings(Map<String, Object> finished) throws Exception {
        assertEquals(List.of("INVESTIGATE", "REVIEW"), actualHttp.stream().map(item -> item.get("stage")).toList());
        assertEquals(2, store.list("modelRequest").size());
        for (var actual : actualHttp) {
            var receipt = store.get("modelRequest", str(actual, "requestId"));
            assertEquals("SUCCEEDED", receipt.get("state")); assertEquals(actual.get("inputDigest"), receipt.get("inputDigest"));
            assertEquals(actual.get("inputBytes"), receipt.get("inputBytes"));
            var messages = objects(map(actual, "body").get("messages"));
            if ("INVESTIGATE".equals(actual.get("stage"))) {
                var binding = map(receipt, "retrievalContext"); assertEquals(frozen, binding.get("items")); assertEquals(1, num(binding, "messageIndex", -1));
                Map<String, Object> message = messages.get(1); String content = str(message, "content");
                assertEquals("user", message.get("role")); assertEquals(digest(content), binding.get("messageDigest")); assertTrue(content.startsWith(SelectedRequestInput.PREFIX));
                List<Map<String, Object>> transmitted = mapper.readValue(content.substring(SelectedRequestInput.PREFIX.length()), new TypeReference<>() { });
                assertEquals(1, transmitted.size()); var selected = transmitted.getFirst();
                assertEquals(candidate.get("excerpt"), selected.get("excerpt")); assertEquals(digest(str(selected, "excerpt")), selected.get("excerptDigest"));
                var metadata = new LinkedHashMap<>(selected); metadata.remove("excerpt"); assertEquals(frozen.getFirst(), metadata);
                assertEquals("CAPTURED_SYMBOL_VIEW_WITH_UNPROVEN_DEPENDENCY_CLOSURE", selected.get("observationScope"));
                assertEquals("", receipt.get("inputPreview")); assertEquals(true, receipt.get("inputTruncated"));
                assertEquals(messages.size(), num(receipt, "messageCount", -1)); assertEquals(1, num(receipt, "round", -1));
            } else {
                assertFalse(receipt.containsKey("retrievalContext"));
                assertTrue(messages.stream().noneMatch(message -> str(message, "content").startsWith(SelectedRequestInput.PREFIX)));
                assertFalse(mapper.writeValueAsString(messages).contains("selectedPublic"));
            }
        }
        assertEquals("SETTLED", store.get("dispatchAction", str(finished, "dispatchActionId")).get("state"));
    }

    private void assertPublicProcess(Map<String, Object> analysis) {
        assertEquals(1, publicSessions().size()); var session = publicSessions().getFirst();
        assertEquals("CLOSED", session.get("state")); assertFalse(session.containsKey("taskId"));
        var identity = map(session, "analysisIdentity"); assertEquals("PUBLIC_SYMBOL_QUERY", identity.get("ownerKind"));
        assertEquals(publicQuery.get("id"), identity.get("queryId")); assertEquals(analysis.get("analysisViewId"), identity.get("analysisViewId"));
        for (String field : List.of("modelRequestId", "operationId", "agentRunId", "workerLeaseId")) assertFalse(session.containsKey(field));
        var receipt = map(map(analysis, "supervisor"), "receipt"); long pid = ((Number) receipt.get("pid")).longValue();
        String birth = str(receipt, "processStartedAt");
        assertTrue(ProcessHandle.of(pid).map(process -> !process.isAlive() || !process.info().startInstant().map(Instant::toString).orElse("").equals(birth)).orElse(true));
    }

    private List<Map<String, Object>> publicSessions() {
        return store.list("processSession").stream().filter(session -> "LANGUAGE_ANALYSIS".equals(session.get("type"))
            && "PUBLIC_SYMBOL_QUERY".equals(map(session, "analysisIdentity").get("ownerKind"))).toList();
    }

    private Map<String, Object> awaitSettled() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            var task = store.get("task", taskId); String executionId = str(task, "taskExecutionId");
            if (!errors.isEmpty() || Set.of("UNKNOWN", "FAILED", "CANCELLED").contains(str(task, "state"))) fail(writeEvidence("FAILED", task));
            if ("WAITING_INPUT".equals(task.get("state")) && !executionId.isBlank() && store.get("taskExecution", executionId).containsKey("endedAt")) return task;
            Thread.sleep(50);
        }
        fail(writeEvidence("TIMEOUT_60_SECONDS", store.get("task", taskId))); return obj();
    }

    private String writeEvidence(String state, Map<String, Object> task) {
        try {
            Path root = explicitPath("workbench.publicsymbol.test.evidence"), output = Files.createDirectories(root.resolve(dependencyChanged ? "dependency-changed" : "stable"));
            mapper.writerWithDefaultPrettyPrinter().writeValue(output.resolve("facts.json").toFile(), obj("schemaVersion", 1, "state", state, "recordedAt", now(),
                "scope", "ACTUAL_PUBLIC_FIXED_TYPESCRIPT_TO_ORIGINAL_ENGINE_WORKER_AND_HTTP_MODEL_FIXTURE_FIRST_INVESTIGATE_NOT_TASK_ACCEPTANCE",
                "model", "DETERMINISTIC_LOCAL_HTTP_FIXTURE", "dependencyChanged", dependencyChanged, "query", publicQuery, "candidate", candidate,
                "task", task, "actualHttp", actualHttp, "modelRequests", store.list("modelRequest"), "worker", engine.workerIdentity(), "resources", resources.snapshot(),
                "publicAnalysisSessions", publicSessions(), "agentRuns", store.list("agentRun"), "errors", errors));
            return output.toString();
        } catch (Exception failure) { return "Public symbol model evidence unavailable: " + failure + "; errors=" + errors; }
    }

    private void configure() throws Exception {
        Path node = explicitPath("workbench.source.test.node"), compiler = explicitPath("workbench.source.test.compiler");
        Path worker = directory.resolve("trusted-worker.cjs");
        try (var input = getClass().getResourceAsStream("/symbols/typescript-worker.cjs")) { assertNotNull(input); Files.write(worker, input.readAllBytes()); }
        assertEquals(TypeScriptAnalysisLauncher.COMPILER_SHA256, sha(Files.readAllBytes(compiler)));
        assertEquals(TypeScriptAnalysisLauncher.WORKER_SHA256, sha(Files.readAllBytes(worker)));
        Map<String, String> values = Map.of("node", node.toString(), "nodeSha256", sha(Files.readAllBytes(node)), "worker", worker.toRealPath().toString(),
            "workerSha256", TypeScriptAnalysisLauncher.WORKER_SHA256, "compiler", compiler.toString(), "compilerSha256", TypeScriptAnalysisLauncher.COMPILER_SHA256,
            "libraryDirectory", compiler.getParent().toString(), "libraryManifestSha256", TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
        for (String key : CONFIGURATION) {
            String name = "workbench.analysis.typescript." + key; previousProperties.put(name, System.getProperty(name)); System.setProperty(name, values.get(key));
        }
    }

    private static Path explicitPath(String property) throws Exception {
        String value = System.getProperty(property); assertNotNull(value, "Required explicit path: " + property);
        Path path = Path.of(value); assertTrue(path.isAbsolute(), property); return path.toRealPath();
    }

    private static String sha(byte[] bytes) throws Exception { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }

    private void git(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git")); command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(source.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8); assertEquals(0, process.waitFor(), output);
    }

    @AfterEach
    void close() throws Exception {
        try { if (queries != null) queries.close(); if (engine != null) engine.shutdown(); }
        finally {
            if (server != null) server.stop(0); if (httpWorkers != null) httpWorkers.shutdownNow(); if (store != null) store.close();
            previousProperties.forEach((name, value) -> { if (value == null) System.clearProperty(name); else System.setProperty(name, value); });
        }
    }
}
