package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.strings;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 Git、SQLite、独立 Worker 与本机模型协议贯通候选、固定授权试运行和原子发布。
 */
class AgentDefinitionTrialsTest {
    @TempDir(cleanup = CleanupMode.ON_SUCCESS) Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> fixtureErrors = new CopyOnWriteArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<String> behavior = new AtomicReference<>("read-search");
    private final CountDownLatch trialHttpEntered = new CountDownLatch(1);
    private final CountDownLatch releaseTrialHttp = new CountDownLatch(1);
    private final AtomicBoolean holdFinalRelease = new AtomicBoolean();
    private final CountDownLatch finalReleaseEntered = new CountDownLatch(1);
    private final CountDownLatch releaseFinalWrite = new CountDownLatch(1);
    private ExecutionStore store;
    private ProcessWorkspaceRuntime runtime;
    private WorkbenchCatalog catalog;
    private WorkbenchEngine engine;
    private AgentDefinitionTrials trials;
    private HttpServer server;
    private ExecutorService httpWorkers;
    private Map<String, Object> route;
    private Map<String, Object> project;
    private Map<String, Object> sample;
    private Path source;

    @BeforeEach
    void open() throws Exception {
        source = Files.createDirectories(directory.resolve("trial-source"));
        Files.createDirectories(source.resolve("src"));
        Files.writeString(source.resolve("src/source.txt"), "base\n");
        Files.writeString(source.resolve("outside.txt"), "private outside scope\n");
        Files.writeString(source.resolve("verify.mjs"), "import {existsSync} from 'node:fs'; import {readFileSync} from 'node:fs'; if (existsSync('fail-verify')) process.exit(1); if (readFileSync('src/source.txt', 'utf8').includes('TRUNCATED')) process.stdout.write('x'.repeat(600000)); else console.log('verified original sample');\n");
        git("init", "--initial-branch=main"); git("config", "user.name", "Trial Fixture"); git("config", "user.email", "trial@example.invalid");
        git("config", "core.autocrlf", "false"); git("add", "."); git("commit", "-m", "original trial sample");
        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        runtime = new ProcessWorkspaceRuntime(mapper, directory.resolve("data").toString()) {
            @Override
            public Map<String, Object> releaseWorkspaceWrite(Map<String, Object> identity, String note) {
                if (holdFinalRelease.get()) {
                    finalReleaseEntered.countDown();
                    try { assertTrue(releaseFinalWrite.await(30, TimeUnit.SECONDS)); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
                }
                return super.releaseWorkspaceWrite(identity, note);
            }
        };
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); catalog.defaults();
        engine = new WorkbenchEngine(store, catalog, runtime, new ResourceManager(), mapper); trials = engine.agentDefinitionTrials();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpWorkers = Executors.newVirtualThreadPerTaskExecutor(); server.setExecutor(httpWorkers);
        server.createContext("/", exchange -> {
            try {
                byte[] input = exchange.getRequestBody().readAllBytes();
                Map<String, Object> payload = mapper.readValue(input, new TypeReference<>() { });
                List<Map<String, Object>> messages = objects(payload.get("messages"));
                String prompt = messages.stream().map(message -> str(message, "content")).reduce("", (left, right) -> left + "\n" + right);
                List<Map<String, Object>> results = messages.stream().filter(value -> "tool".equals(str(value, "role"))).toList();
                int number = calls.incrementAndGet();
                Map<String, Object> message = obj("role", "assistant", "content", prompt.contains("阶段 kind=REVIEW") ? "{\"approved\":true,\"issues\":[]}" : "Original sample evidence");
                List<String> names = objects(payload.get("tools")).stream().map(value -> str(map(value, "function"), "name")).toList();
                if (prompt.contains("阶段 kind=AGENT_DEFINITION_TRIAL")) {
                    boolean delegating = behavior.get().startsWith("delegate");
                    assertEquals(delegating, names.contains("delegate_agent"));
                    assertEquals(delegating, names.contains("wait_agent"));
                    assertEquals("delegate-write".equals(behavior.get()), names.contains("adopt_agent_changes"));
                    assertFalse(names.contains("send_team_message"));
                    assertFalse(names.contains("list_team_agents"));
                    assertEquals(behavior.get().startsWith("verify"), names.contains("run_command"));
                    assertTrue(prompt.contains("Candidate original instructions"));
                    assertTrue(prompt.contains("Original sample goal"));
                    if ("hold".equals(behavior.get())) {
                        trialHttpEntered.countDown();
                        assertTrue(releaseTrialHttp.await(30, TimeUnit.SECONDS));
                    }
                    if (delegating) {
                        message = delegationResponse(results, number);
                    } else if (!"no-tools".equals(behavior.get()) && !"hold".equals(behavior.get())) {
                        if (results.isEmpty()) message = tool("read_file", obj("path", "src/source.txt"), number);
                        else if (results.size() == 1 && "read-search".equals(behavior.get())) message = tool("search_files", obj("query", "base"), number);
                        else if (results.size() == 1 && "write".equals(behavior.get())) {
                            Map<String, Object> read = mapper.readValue(str(results.getFirst(), "content"), new TypeReference<>() { });
                            message = tool("write_file", obj("path", "src/source.txt", "content", "trial-only\n", "expectedVersion", read.get("readVersion")), number);
                        } else if (results.size() == 1 && behavior.get().startsWith("verify")) {
                            if ("verify-failed".equals(behavior.get())) message = tool("write_file",
                                obj("path", "fail-verify", "content", "marker\n", "expectedVersion", "ABSENT"), number);
                            else if ("verify-truncated".equals(behavior.get())) {
                                Map<String, Object> read = mapper.readValue(str(results.getFirst(), "content"), new TypeReference<>() { });
                                message = tool("write_file", obj("path", "src/source.txt", "content", "TRUNCATED\n", "expectedVersion", read.get("readVersion")), number);
                            }
                            else {
                                Map<String, Object> read = mapper.readValue(str(results.getFirst(), "content"), new TypeReference<>() { });
                                message = tool("write_file", obj("path", "src/source.txt", "content", "trial-only\n",
                                    "expectedVersion", read.get("readVersion")), number);
                            }
                        } else if (results.size() == 2 && behavior.get().startsWith("verify")) {
                            Map<String, Object> arguments = obj("command",
                                "verify-rejected".equals(behavior.get()) ? "node unapproved.mjs" : "node verify.mjs");
                            if ("verify-extra-arguments".equals(behavior.get())) arguments.put("unexpected", true);
                            message = tool("run_command", arguments, number);
                        } else if (results.size() == 1 && "outside".equals(behavior.get())) message = tool("read_file", obj("path", "outside.txt"), number);
                        else message = obj("role", "assistant", "content", "Actual trial evidence, candidate scope and fixed responsibilities retained");
                    }
                } else if (prompt.contains("阶段 kind=SUBAGENT")) {
                    assertFalse(names.stream().anyMatch(name -> Set.of("delegate_agent", "wait_agent", "adopt_agent_changes", "send_team_message", "list_team_agents").contains(name)));
                    assertFalse(names.stream().anyMatch(name -> name.startsWith("mcp_") || "run_command".equals(name)));
                    if ("delegate-child-failed".equals(behavior.get())) {
                        byte[] response = mapper.writeValueAsBytes(obj("error", obj("message", "Deliberate child request rejection")));
                        exchange.sendResponseHeaders(400, response.length);
                        exchange.getResponseBody().write(response);
                        return;
                    }
                    if (results.isEmpty()) {
                        message = tool("read_file", obj("path", "src/source.txt"), number);
                    } else if (results.size() == 1 && "delegate-write".equals(behavior.get())) {
                        Map<String, Object> read = mapper.readValue(str(results.getFirst(), "content"), new TypeReference<>() { });
                        message = tool("write_file", obj("path", "src/source.txt", "content", "child-only\n", "expectedVersion", read.get("readVersion")), number);
                    } else if (results.size() == 1) {
                        message = tool("search_files", obj("query", "base"), number);
                    } else {
                        message = obj("role", "assistant", "content", "Original bounded child evidence");
                    }
                }
                byte[] response = mapper.writeValueAsBytes(obj("id", "trial-response-" + number, "model", "fixture", "choices", List.of(obj("message", message,
                    "finish_reason", message.containsKey("tool_calls") ? "tool_calls" : "stop")), "usage", obj("prompt_tokens", 10, "completion_tokens", 5)));
                exchange.sendResponseHeaders(200, response.length); exchange.getResponseBody().write(response);
            } catch (Throwable failure) {
                fixtureErrors.add(failure.toString());
                try { exchange.sendResponseHeaders(500, -1); } catch (Exception ignored) { }
            } finally { exchange.close(); }
        }); server.start();
        route = catalog.saveRoute(obj("name", "Trial API", "engine", "API", "model", "fixture", "provider", "fixture",
            "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "enabled", true));
        project = catalog.importProject(obj("name", "Trial project", "path", source.toString()));
        Map<String, Object> created = catalog.createTask(obj("projectId", project.get("id"), "routeId", route.get("id"), "title", "Trial sample", "goal", "Original sample goal", "mode", "LEAD",
            "contract", obj("scope", List.of("**"), "commands", List.of("node verify.mjs"), "acceptance", List.of("Keep original sample evidence")), "budget", obj("maxCalls", 24, "reserveCalls", 4)));
        engine.action(str(created, "id"), "approve", obj());
        sample = settled(str(created, "id"), Set.of("AWAITING_ACCEPTANCE"));
    }

    @AfterEach
    void close() throws Exception {
        releaseTrialHttp.countDown();
        releaseFinalWrite.countDown();
        if (engine != null) engine.shutdown();
        if (server != null) server.stop(0);
        if (httpWorkers != null) httpWorkers.shutdownNow();
        if (store != null) store.close();
        assertTrue(fixtureErrors.isEmpty(), fixtureErrors.toString());
    }

    @Test
    void actualReadSearchTrialPublishesOnceAndKeepsTheSamplePlanAndBudget() throws Exception {
        Map<String, Object> candidate = candidate("new-auditor", 0, List.of("read", "search"));
        assertTrue(store.list("agentDefinition").stream().noneMatch(value -> "new-auditor".equals(str(value, "id"))));
        Map<String, Object> trial = run(candidate, List.of("read", "search"), 4);
        assertEquals("SUCCEEDED", trial.get("state"), trial.toString());
        assertTrue(bool(trial, "publishable", false), trial.toString());
        assertFalse(bool(trial, "cancelable", true));
        assertEquals(List.of("read", "search"), trial.get("coveredCapabilities"));
        Map<String, Object> after = store.get("task", str(sample, "id"));
        for (String key : List.of("plan", "contract", "collaboration", "profileSnapshot", "review", "verification", "state", "outcome")) assertEquals(sample.get(key), after.get(key), key);
        assertEquals(num(map(sample, "budget"), "usedDevelopmentCalls", 0) + 3, num(map(after, "budget"), "usedDevelopmentCalls", 0));
        assertEquals(map(sample, "budget").get("usedReservedCalls"), map(after, "budget").get("usedReservedCalls"));
        Map<String, Object> run = store.get("agentRun", str(trial, "agentRunId"));
        assertFalse(run.containsKey("definitionId")); assertFalse(run.containsKey("definitionVersion"));
        assertNotEquals(str(sample, "workspace"), str(run, "workspace"));
        Map<String, Object> publish = publication(candidate, trial);
        Map<String, Object> receipt = engine.publishAgentDefinitionCandidate(str(candidate, "id"), publish);
        assertEquals(1, num(map(receipt, "definition"), "version", 0));
        assertEquals(receipt, engine.publishAgentDefinitionCandidate(str(candidate, "id"), publish));
        Map<String, Object> later = new LinkedHashMap<>(map(receipt, "definition"));
        later.put("expectedVersion", 1); later.put("instructions", "Later live definition content");
        catalog.saveAgentDefinition(later);
        assertEquals(receipt, engine.publishAgentDefinitionCandidate(str(candidate, "id"), publish));
        assertEquals(1, num(map(receipt, "definition"), "version", 0));
        assertEquals(1, store.list("agentDefinitionRevision").size());
        assertEquals("base\n", Files.readString(Path.of(str(sample, "workspace")).resolve("src/source.txt")));
        assertEquals("base\n", Files.readString(source.resolve("src/source.txt")));
        Map<String, Object> another = new LinkedHashMap<>(publish); another.put("requestId", UUID.randomUUID().toString());
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), another)).status());
    }

    @Test
    void writeTrialUsesOnlyItsCopyAndUnexercisedOrUnsupportedCapabilitiesCannotPublish() throws Exception {
        behavior.set("write");
        Map<String, Object> candidate = candidate("writer-candidate", 0, List.of("read", "write"));
        Map<String, Object> trial = run(candidate, List.of("read", "write"), 4);
        assertTrue(bool(trial, "publishable", false), trial.toString());
        assertEquals(List.of("read", "write"), trial.get("coveredCapabilities"));
        assertEquals(List.of("src/source.txt"), map(trial, "evidence").get("changedPaths"));
        assertEquals("base\n", Files.readString(Path.of(str(sample, "workspace")).resolve("src/source.txt")));
        behavior.set("no-tools");
        Map<String, Object> untested = candidate("untested-writer", 0, List.of("read", "write"));
        Map<String, Object> untestedTrial = run(untested, List.of("read", "write"), 4);
        assertEquals("SUCCEEDED", untestedTrial.get("state")); assertFalse(bool(untestedTrial, "publishable", true));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(untested, "id"), publication(untested, untestedTrial))).status());
        Map<String, Object> unsupported = historicalProtocol(candidate("unsupported-mcp", 0, List.of("read", "mcp")), 3);
        Map<String, Object> unsupportedTrial = run(unsupported, List.of("read"), 4);
        assertEquals(List.of("mcp"), unsupportedTrial.get("unsupportedCapabilities"));
        assertFalse(bool(unsupportedTrial, "publishable", true));
        Map<String, Object> uncovered = candidate("unrequested-delegate", 0, List.of("read", "delegate"));
        Map<String, Object> uncoveredTrial = run(uncovered, List.of("read"), 4);
        assertEquals(List.of(), uncoveredTrial.get("unsupportedCapabilities"));
        assertFalse(bool(uncoveredTrial, "publishable", true));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(uncovered, "id"), publication(uncovered, uncoveredTrial))).status());
    }

    @Test
    void confirmedCommandTrialPublishesOnlyFromItsOriginalSuccessfulToolReceipt() throws Exception {
        behavior.set("verify");
        Map<String, Object> candidate = unrestrictedCandidate("verified-candidate");
        assertEquals(4, num(candidate, "protocolVersion", 0));
        Map<String, Object> trial = run(candidate, List.of("read", "write", "verify"), 4);
        assertEquals("SUCCEEDED", trial.get("state"), trial.toString());
        assertTrue(bool(trial, "publishable", false), trial.toString());
        assertEquals(List.of("read", "verify", "write"), trial.get("coveredCapabilities"));
        assertEquals("base\n", Files.readString(Path.of(str(sample, "workspace")).resolve("src/source.txt")));
        assertEquals("base\n", Files.readString(source.resolve("src/source.txt")));
        Map<String, Object> journal = runtime.fileToolJournal(str(trial, "workspace"));
        Map<String, Object> command = objects(journal.get("operations")).stream()
            .filter(item -> "run_command".equals(str(item, "tool"))).findFirst().orElseThrow();
        assertEquals("CONFIRMED", command.get("state"));
        assertEquals(obj("command", "node verify.mjs", "status", "SUCCEEDED", "exitCode", 0, "outputComplete", true,
            "truncated", false, "stdoutTruncated", false, "stderrTruncated", false),
            command.get("commandReceipt"));
        assertTrue(bool(trials.detail(str(trial, "id")), "publishable", false));
        assertEquals(1, num(map(engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, trial)), "definition"), "version", 0));
    }

    @Test
    void commandTrialRejectsNarrowScopesAndUnapprovedOrFailedCommands() throws Exception {
        Map<String, Object> narrow = candidate("narrow-command", 0, List.of("read", "write", "verify"));
        assertEquals(403, assertThrows(ApiException.class, () ->
            engine.previewAgentDefinitionTrial(str(sample, "id"), selection(narrow, List.of("read", "write", "verify"), 4))).status());
        assertEquals(List.of(), narrow.get("unsupportedCapabilities"));

        for (String behaviorName : List.of("verify-rejected", "verify-failed", "verify-extra-arguments", "verify-truncated")) {
            behavior.set(behaviorName);
            Map<String, Object> candidate = unrestrictedCandidate(behaviorName);
            Map<String, Object> trial = run(candidate, List.of("read", "write", "verify"), 4);
            assertEquals("SUCCEEDED", trial.get("state"), trial.toString());
            assertFalse(bool(trial, "publishable", true), trial.toString());
            assertFalse(((List<?>) trial.get("coveredCapabilities")).contains("verify"));
            assertEquals(409, assertThrows(ApiException.class, () ->
                engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, trial))).status());
            Map<String, Object> command = objects(runtime.fileToolJournal(str(trial, "workspace")).get("operations")).stream()
                .filter(item -> "run_command".equals(str(item, "tool"))).findFirst().orElseThrow();
            if ("verify-rejected".equals(behaviorName)) assertEquals("REJECTED", command.get("state"));
            else if ("verify-failed".equals(behaviorName)) {
                assertEquals("CONFIRMED", command.get("state"));
                assertEquals(1, num(map(command, "commandReceipt"), "exitCode", -1));
            } else if ("verify-truncated".equals(behaviorName)) {
                assertEquals("CONFIRMED", command.get("state"));
                assertEquals(0, num(map(command, "commandReceipt"), "exitCode", -1));
                assertEquals(Boolean.TRUE, map(command, "commandReceipt").get("outputComplete"));
                assertEquals(Boolean.TRUE, map(command, "commandReceipt").get("truncated"));
                assertEquals(Boolean.TRUE, map(command, "commandReceipt").get("stdoutTruncated"));
            } else {
                assertEquals("CONFIRMED", command.get("state"));
                assertEquals("node verify.mjs", map(command, "commandReceipt").get("command"));
            }
        }
    }

    @Test
    void legacyCandidateAndTrialKeepTheirOriginalPreviewAndPublicationSemantics() throws Exception {
        Map<String, Object> created = candidate("legacy-candidate", 0, List.of("read", "search"));
        Map<String, Object> legacy = new LinkedHashMap<>(created);
        legacy.remove("protocolVersion");
        legacy.put("digest", legacyCandidateDigest(legacy));
        store.put("agentDefinitionCandidate", legacy);
        Map<String, Object> preview = engine.previewAgentDefinitionTrial(str(sample, "id"), selection(legacy, List.of("read", "search"), 4));
        assertFalse(preview.containsKey("protocolVersion"));
        assertTrue(str(preview, "coverageNote").contains("命令、委派和 MCP 未覆盖"));
        Map<String, Object> trial = run(legacy, List.of("read", "search"), 4);
        assertEquals(1, num(trial, "protocolVersion", 0));
        assertTrue(bool(trial, "publishable", false), trial.toString());
        assertEquals(1, num(map(engine.publishAgentDefinitionCandidate(str(legacy, "id"), publication(legacy, trial)), "definition"), "version", 0));
    }

    @Test
    void versionTwoCandidateRetainsItsCommandProtocolAndOriginalPublicationSemantics() throws Exception {
        behavior.set("verify");
        Map<String, Object> legacy = new LinkedHashMap<>(unrestrictedCandidate("version-two-candidate"));
        legacy.put("protocolVersion", 2);
        Map<String, Object> digestContent = obj("definitionId", legacy.get("definitionId"), "expectedBaseVersion", legacy.get("expectedBaseVersion"),
            "source", legacy.get("source"), "sourceVersion", legacy.get("sourceVersion"), "definition", legacy.get("definition"), "protocolVersion", 2);
        legacy.put("digest", WorkflowDsl.digest(obj("value", digestContent), mapper));
        store.put("agentDefinitionCandidate", legacy);
        Map<String, Object> preview = engine.previewAgentDefinitionTrial(str(sample, "id"), selection(legacy, List.of("read", "write", "verify"), 4));
        assertEquals(2, num(preview, "protocolVersion", 0));
        assertFalse(preview.containsKey("rootAuthorizedCapabilities"));
        assertTrue(str(preview, "coverageNote").contains("委派和 MCP 未覆盖"));
        Map<String, Object> trial = run(legacy, List.of("read", "write", "verify"), 4);
        assertTrue(bool(trial, "publishable", false), trial.toString());
        assertEquals(2, num(trial, "protocolVersion", 0));
        assertFalse(trial.containsKey("collaborationSpawnedBefore"));
        assertEquals(1, num(map(engine.publishAgentDefinitionCandidate(str(legacy, "id"), publication(legacy, trial)), "definition"), "version", 0));
    }

    @Test
    void singleLevelResearchTrialPublishesBuiltinRevisionWithOriginalSampleAndBudget() throws Exception {
        collaborationSample(8);
        behavior.set("delegate-read");
        Map<String, Object> candidate = historicalProtocol(delegationCandidate("agent-research", 1, List.of("read", "search", "delegate")), 3);
        Map<String, Object> preview = engine.previewAgentDefinitionTrial(str(sample, "id"), selection(candidate, List.of("read", "search", "delegate"), 5));
        assertEquals(3, num(preview, "protocolVersion", 0));
        assertTrue(((List<?>) preview.get("rootAuthorizedCapabilities")).contains("delegate"));
        assertEquals(sample.get("contract"), map(preview, "inputs").get("contract"));
        Map<String, Object> trial = run(candidate, List.of("read", "search", "delegate"), 5);
        assertTrue(bool(trial, "publishable", false), trial.toString());
        assertEquals(List.of("delegate", "read", "search"), trial.get("coveredCapabilities"));
        assertEquals(0, num(trial, "collaborationSpawnedBefore", -1));
        assertEquals(1, num(trial, "collaborationSpawnedAfter", -1));
        Map<String, Object> child = objects(trial.get("subtasks")).getFirst();
        assertEquals("SUCCEEDED", child.get("state"));
        assertEquals(1, num(child, "depth", 0));
        assertEquals(List.of("read", "search"), map(child, "permissions").get("capabilities"));
        assertEquals(1, objects(child.get("waitReceipts")).size());
        assertTrue(objects(child.get("requests")).stream().allMatch(request -> trial.get("id").equals(request.get("agentDefinitionTrialId"))));
        Map<String, Object> delegateRequest = objects(trial.get("requests")).stream()
            .filter(request -> str(child, "requestId").equals(str(request, "id"))).findFirst().orElseThrow();
        Map<String, Object> delegateSource = objects(delegateRequest.get("toolCallSources")).stream()
            .filter(source -> str(child, "toolCallId").equals(str(source, "toolCallId"))).findFirst().orElseThrow();
        assertEquals(str(delegateSource, "argumentsDigest"), str(child, "delegationArgumentsDigest"));
        Map<String, Object> childEvidence = map(child, "evidence");
        assertEquals(str(child, "agentRunId"), str(childEvidence, "agentRunId"));
        assertEquals(str(child, "id"), str(childEvidence, "subtaskId"));
        assertEquals(trial.get("id"), childEvidence.get("agentDefinitionTrialId"));
        assertEquals("SUBAGENT", childEvidence.get("kind"));
        Map<String, Object> after = store.get("task", str(sample, "id"));
        for (String key : List.of("plan", "contract", "profileSnapshot", "review", "verification", "state", "outcome")) {
            assertEquals(sample.get(key), after.get(key), key);
        }
        assertEquals(map(sample, "collaboration").get("definitions"), map(after, "collaboration").get("definitions"));
        assertEquals(num(map(sample, "budget"), "usedDevelopmentCalls", 0) + 8, num(map(after, "budget"), "usedDevelopmentCalls", 0));
        assertEquals(map(sample, "budget").get("usedReservedCalls"), map(after, "budget").get("usedReservedCalls"));
        Map<String, Object> receipt = engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, trial));
        assertEquals(2, num(map(receipt, "definition"), "version", 0));
        assertTrue(objects(map(after, "collaboration").get("definitions")).stream()
            .anyMatch(definition -> "agent-research".equals(str(definition, "id")) && num(definition, "version", 0) == 1));
        assertEquals("base\n", Files.readString(Path.of(str(sample, "workspace")).resolve("src/source.txt")));
        assertEquals("base\n", Files.readString(source.resolve("src/source.txt")));
    }

    @Test
    void alteredChildRequestKindCannotPublish() throws Exception {
        collaborationSample(8);
        behavior.set("delegate-read");
        Map<String, Object> candidate = historicalProtocol(delegationCandidate("request-kind-child", 0, List.of("read", "search", "delegate")), 3);
        Map<String, Object> trial = run(candidate, List.of("read", "search", "delegate"), 5);
        assertTrue(bool(trial, "publishable", false), trial.toString());
        Map<String, Object> child = objects(trial.get("subtasks")).getFirst();
        Map<String, Object> originalRequest = objects(child.get("requests")).getFirst();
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
    void childWriteRequiresParentAdoptionAndStaysInsideTheTrialCopy() throws Exception {
        collaborationSample(8);
        behavior.set("delegate-write");
        Map<String, Object> candidate = delegationCandidate("delegating-writer", 0, List.of("read", "write", "delegate"));
        Map<String, Object> trial = run(candidate, List.of("read", "write", "delegate"), 5);
        assertTrue(bool(trial, "publishable", false), trial.toString());
        assertEquals(List.of("delegate", "read", "write"), trial.get("coveredCapabilities"));
        Map<String, Object> child = objects(trial.get("subtasks")).getFirst();
        assertEquals("ADOPTED", child.get("integrationState"));
        assertFalse(((List<?>) map(child, "permissions").get("capabilities")).contains("delegate"));
        assertFalse(((List<?>) map(child, "permissions").get("capabilities")).contains("mcp"));
        assertEquals(List.of("src/source.txt"), map(trial, "evidence").get("changedPaths"));
        assertEquals("child-only\n", Files.readString(Path.of(str(trial, "workspace")).resolve("src/source.txt")));
        assertEquals("base\n", Files.readString(Path.of(str(sample, "workspace")).resolve("src/source.txt")));
        assertEquals("base\n", Files.readString(source.resolve("src/source.txt")));
        assertFalse(objects(runtime.fileToolJournal(str(trial, "workspace")).get("operations")).stream()
            .anyMatch(operation -> Set.of("write_file", "delete_file").contains(str(operation, "tool"))));
        Map<String, Object> adoption = store.list("teamOperation").stream()
            .filter(operation -> trial.get("id").equals(operation.get("agentDefinitionTrialId"))).findFirst().orElseThrow();
        assertEquals("ACKNOWLEDGED", adoption.get("state"));
        assertEquals(List.of("src/source.txt"), map(adoption, "observation").get("writtenPaths"));
        assertEquals(1, num(map(engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, trial)), "definition"), "version", 0));
    }

    @Test
    void delegationNeedsTeamQuotaAndAnActualSuccessfulParentWait() throws Exception {
        Map<String, Object> candidate = delegationCandidate("delegation-guards", 0, List.of("read", "search", "delegate"));
        assertEquals(403, assertThrows(ApiException.class, () -> engine.previewAgentDefinitionTrial(str(sample, "id"),
            selection(candidate, List.of("read", "search", "delegate"), 5))).status());
        collaborationSample(2);
        for (String mode : List.of("delegate-no-wait", "delegate-child-failed")) {
            behavior.set(mode);
            Map<String, Object> trial = run(candidate, List.of("read", "search", "delegate"), 5);
            assertEquals("SUCCEEDED", trial.get("state"), trial.toString());
            assertFalse(bool(trial, "publishable", true), trial.toString());
            assertFalse(((List<?>) trial.get("coveredCapabilities")).contains("delegate"));
            Map<String, Object> child = objects(trial.get("subtasks")).getFirst();
            if ("delegate-no-wait".equals(mode)) {
                assertEquals("SUCCEEDED", child.get("state"));
                assertTrue(objects(child.get("waitReceipts")).isEmpty());
            } else {
                assertEquals("FAILED", child.get("state"), child.toString());
            }
            assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, trial))).status());
        }
        assertEquals(2, num(map(store.get("task", str(sample, "id")), "collaboration"), "spawned", 0));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.previewAgentDefinitionTrial(str(sample, "id"),
            selection(candidate, List.of("read", "search", "delegate"), 5))).status());
    }

    @Test
    void staleFixedChildDefinitionIsRejectedBeforeSpendingTrialCalls() {
        collaborationSample(8, List.of("agent-reviewer"));
        Map<String, Object> candidate = delegationCandidate("stale-child-definition", 0, List.of("read", "search", "delegate"));
        Map<String, Object> revised = new LinkedHashMap<>(store.get("agentDefinition", "agent-reviewer"));
        revised.put("expectedVersion", revised.get("version"));
        revised.put("instructions", "Updated live reviewer instructions");
        catalog.saveAgentDefinition(revised);
        int callsBefore = calls.get();
        assertEquals(409, assertThrows(ApiException.class, () -> engine.previewAgentDefinitionTrial(str(sample, "id"),
            selection(candidate, List.of("read", "search", "delegate"), 5))).status());
        assertEquals(callsBefore, calls.get());
        assertTrue(store.list("agentDefinitionTrial").isEmpty());
    }

    @Test
    void laterDelegationKeepsEarlierSuccessfulReadAndDelegationReceiptsPublishable() throws Exception {
        collaborationSample(8);
        Map<String, Object> first = candidate("first-reader", 0, List.of("read", "search"));
        Map<String, Object> firstTrial = run(first, List.of("read", "search"), 4);
        behavior.set("delegate-read");
        Map<String, Object> second = delegationCandidate("second-delegator", 0, List.of("read", "search", "delegate"));
        Map<String, Object> secondTrial = run(second, List.of("read", "search", "delegate"), 5);
        Map<String, Object> third = delegationCandidate("third-delegator", 0, List.of("read", "search", "delegate"));
        Map<String, Object> thirdTrial = run(third, List.of("read", "search", "delegate"), 5);
        assertTrue(bool(thirdTrial, "publishable", false), thirdTrial.toString());
        Map<String, Object> firstAfterDelegations = trials.detail(str(firstTrial, "id"));
        Map<String, Object> secondAfterDelegation = trials.detail(str(secondTrial, "id"));
        assertTrue(bool(firstAfterDelegations, "publishable", false), firstAfterDelegations.toString());
        assertTrue(bool(secondAfterDelegation, "publishable", false), secondAfterDelegation.toString());
        assertEquals(1, num(map(engine.publishAgentDefinitionCandidate(str(first, "id"), publication(first, firstTrial)), "definition"), "version", 0));
        assertEquals(1, num(map(engine.publishAgentDefinitionCandidate(str(second, "id"), publication(second, secondTrial)), "definition"), "version", 0));
    }

    @Test
    void changedChildWaitJournalCounterOrLiveDefinitionRevokesDelegationPublication() throws Exception {
        collaborationSample(8);
        behavior.set("delegate-read");
        Map<String, Object> candidate = delegationCandidate("delegation-proof", 0, List.of("read", "search", "delegate"));
        Map<String, Object> trial = run(candidate, List.of("read", "search", "delegate"), 5);
        assertTrue(bool(trial, "publishable", false), trial.toString());
        Map<String, Object> publish = publication(candidate, trial);
        Map<String, Object> child = store.get("subtask", str(objects(trial.get("subtasks")).getFirst(), "id"));
        Map<String, Object> wait = new LinkedHashMap<>(objects(child.get("waitReceipts")).getFirst());
        wait.put("toolCallId", "another-tool-call");
        Map<String, Object> changed = new LinkedHashMap<>(child);
        changed.put("waitReceipts", List.of(wait));
        store.put("subtask", changed);
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publish)).status());
        store.put("subtask", child);
        Map<String, Object> storedTrial = store.get("agentDefinitionTrial", str(trial, "id"));
        changed = new LinkedHashMap<>(storedTrial);
        changed.put("collaborationSpawnedAfter", 2);
        store.put("agentDefinitionTrial", changed);
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publish)).status());
        store.put("agentDefinitionTrial", storedTrial);
        Path journalDirectory = Path.of(str(child, "workspace")).getParent().resolve("operations");
        Path receiptFile;
        try (var files = Files.list(journalDirectory)) {
            receiptFile = files.filter(file -> file.getFileName().toString().endsWith(".json")).findFirst().orElseThrow();
        }
        String original = Files.readString(receiptFile);
        Map<String, Object> receipt = mapper.readValue(original, new TypeReference<>() { });
        receipt.put("unexpectedMutation", true);
        Files.writeString(receiptFile, mapper.writeValueAsString(receipt));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publish)).status());
        Files.writeString(receiptFile, original);
        assertTrue(bool(trials.detail(str(trial, "id")), "publishable", false));
        Map<String, Object> disabled = new LinkedHashMap<>(store.get("agentDefinition", str(child, "definitionId")));
        disabled.put("expectedVersion", disabled.get("version"));
        disabled.put("enabled", false);
        catalog.saveAgentDefinition(disabled);
        assertFalse(bool(trials.detail(str(trial, "id")), "publishable", true));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publish)).status());
    }

    @Test
    void candidateDigestProtectsProtocolVersionAndKeepsLegacyDigestReadable() {
        Map<String, Object> current = candidate("protocol-integrity", 0, List.of("read", "search"));
        Map<String, Object> changedProtocol = new LinkedHashMap<>(current);
        changedProtocol.put("protocolVersion", 1);
        store.put("agentDefinitionCandidate", changedProtocol);
        assertEquals(409, assertThrows(ApiException.class, () -> trials.candidate(str(current, "id"))).status());

        Map<String, Object> legacy = new LinkedHashMap<>(current);
        legacy.remove("protocolVersion");
        legacy.put("digest", legacyCandidateDigest(legacy));
        store.put("agentDefinitionCandidate", legacy);
        assertEquals(1, num(trials.candidate(str(legacy, "id")), "protocolVersion", 1));

        Map<String, Object> legacyProtocolChanged = new LinkedHashMap<>(legacy);
        legacyProtocolChanged.put("protocolVersion", 2);
        store.put("agentDefinitionCandidate", legacyProtocolChanged);
        assertEquals(409, assertThrows(ApiException.class, () -> trials.candidate(str(legacy, "id"))).status());

        for (Object invalidVersion : List.of(2.5, 4294967297L, 4294967298L)) {
            Map<String, Object> invalidProtocol = new LinkedHashMap<>(current);
            invalidProtocol.put("protocolVersion", invalidVersion);
            store.put("agentDefinitionCandidate", invalidProtocol);
            assertEquals(409, assertThrows(ApiException.class, () -> trials.candidate(str(current, "id"))).status());
        }
    }

    @Test
    void stableCandidateAndTrialRequestsRejectChangesAndPublishingRechecksRouteAndInput() throws Exception {
        Map<String, Object> body = candidateBody("stable-auditor", 0, List.of("read", "search"));
        Map<String, Object> candidate = trials.create(body);
        assertEquals(candidate, trials.create(body));
        Map<String, Object> changed = new LinkedHashMap<>(body); changed.put("source", "ROLLBACK");
        assertEquals(409, assertThrows(ApiException.class, () -> trials.create(changed)).status());
        Map<String, Object> preview = engine.previewAgentDefinitionTrial(str(sample, "id"), selection(candidate, List.of("read", "search"), 4));
        assertEquals(sample.get("goal"), map(preview, "inputs").get("goal"));
        assertEquals(sample.get("contract"), map(preview, "inputs").get("contract"));
        assertEquals(sample.get("context"), map(preview, "inputs").get("context"));
        assertEquals(sample.get("version"), map(preview, "inputs").get("version"));
        Map<String, Object> start = startBody(candidate, preview, List.of("read", "search"), 4);
        Map<String, Object> queued = engine.startAgentDefinitionTrial(str(sample, "id"), start);
        assertEquals(queued.get("id"), engine.startAgentDefinitionTrial(str(sample, "id"), start).get("id"));
        settled(str(sample, "id"), Set.of("AWAITING_ACCEPTANCE"));
        Map<String, Object> trial = trials.detail(str(queued, "id"));
        assertTrue(bool(trial, "publishable", false), trial.toString());
        Map<String, Object> changedStart = new LinkedHashMap<>(start); changedStart.put("maxCalls", 3);
        assertEquals(409, assertThrows(ApiException.class, () -> engine.startAgentDefinitionTrial(str(sample, "id"), changedStart)).status());
        Map<String, Object> routeEdit = new LinkedHashMap<>(route); routeEdit.put("enabled", false); catalog.saveRoute(routeEdit);
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, trial))).status());
        assertTrue(store.find("agentDefinition", "stable-auditor") == null);
    }

    @Test
    void cancelledInFlightTrialRetainsUnknownAndNeverReplaysOrRestoresAcceptedSample() throws Exception {
        behavior.set("hold");
        engine.action(str(sample, "id"), "accept", obj()); sample = store.get("task", str(sample, "id"));
        Map<String, Object> candidate = candidate("cancelled-candidate", 0, List.of("read"));
        Map<String, Object> preview = engine.previewAgentDefinitionTrial(str(sample, "id"), selection(candidate, List.of("read"), 2));
        Map<String, Object> start = startBody(candidate, preview, List.of("read"), 2);
        Map<String, Object> trial = engine.startAgentDefinitionTrial(str(sample, "id"), start);
        assertTrue(trialHttpEntered.await(30, TimeUnit.SECONDS));
        engine.cancelAgentDefinitionTrial(str(trial, "id"));
        releaseTrialHttp.countDown();
        Map<String, Object> after = settled(str(sample, "id"), Set.of("UNKNOWN", "CANCELLED"));
        Map<String, Object> finishedTrial = trials.detail(str(trial, "id"));
        assertFalse(bool(finishedTrial, "publishable", true));
        assertTrue(Set.of("UNKNOWN", "CANCELLED").contains(str(finishedTrial, "state")), finishedTrial.toString());
        int consumed = calls.get();
        assertEquals(trial.get("id"), engine.startAgentDefinitionTrial(str(sample, "id"), start).get("id"));
        assertEquals(consumed, calls.get());
        assertNotEquals("COMPLETED", after.get("state"));
        assertEquals(sample.get("plan"), after.get("plan"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, finishedTrial))).status());
    }

    @Test
    void budgetDeniedAfterARealReadKeepsTheReserveAndCannotPublish() throws Exception {
        Map<String, Object> candidate = candidate("budget-candidate", 0, List.of("read", "search"));
        store.editTask(str(sample, "id"), task -> map(task, "budget").put("maxCalls", num(map(task, "budget"), "usedCalls", 0) + num(map(task, "budget"), "reserveCalls", 0) - num(map(task, "budget"), "usedReservedCalls", 0) + 1), null, "");
        sample = store.get("task", str(sample, "id"));
        Map<String, Object> trial = run(candidate, List.of("read", "search"), 4);
        assertEquals("BUDGET_EXHAUSTED", trial.get("state"), trial.toString());
        assertFalse(bool(trial, "publishable", true));
        assertEquals(map(sample, "budget").get("usedReservedCalls"), map(store.get("task", str(sample, "id")), "budget").get("usedReservedCalls"));
        assertEquals(sample.get("plan"), store.get("task", str(sample, "id")).get("plan"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancel", "pause"})
    void stopAfterTrialSucceededStillWinsBeforeRootWriteRelease(String action) throws Exception {
        engine.action(str(sample, "id"), "accept", obj()); sample = store.get("task", str(sample, "id"));
        Map<String, Object> candidate = candidate("finalizing-" + action, 0, List.of("read", "search"));
        Map<String, Object> preview = engine.previewAgentDefinitionTrial(str(sample, "id"), selection(candidate, List.of("read", "search"), 4));
        Map<String, Object> start = startBody(candidate, preview, List.of("read", "search"), 4);
        holdFinalRelease.set(true);
        Map<String, Object> queued = engine.startAgentDefinitionTrial(str(sample, "id"), start);
        assertTrue(finalReleaseEntered.await(40, TimeUnit.SECONDS));
        Map<String, Object> beforeStop = trials.detail(str(queued, "id"));
        assertEquals("SUCCEEDED", beforeStop.get("state"), beforeStop.toString());
        assertFalse(bool(beforeStop, "publishable", true));
        assertTrue(bool(beforeStop, "cancelable", false));
        if ("cancel".equals(action)) engine.cancelAgentDefinitionTrial(str(queued, "id"));
        else engine.action(str(sample, "id"), "pause", obj());
        releaseFinalWrite.countDown();
        Map<String, Object> after = settled(str(sample, "id"), Set.of("CANCELLED", "PAUSED", "UNKNOWN"));
        Map<String, Object> stoppedTrial = trials.detail(str(queued, "id"));
        assertEquals("cancel".equals(action) ? "CANCELLED" : "PAUSED", after.get("state"));
        assertEquals(after.get("state"), stoppedTrial.get("state"));
        assertEquals(sample.get("plan"), after.get("plan")); assertEquals(sample.get("review"), after.get("review"));
        assertFalse(bool(stoppedTrial, "publishable", true));
        assertFalse(bool(stoppedTrial, "cancelable", true));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, stoppedTrial))).status());
    }

    @Test
    void damagedSnapshotLeaseAndToolJournalCannotPublishOriginalSuccessfulTrial() throws Exception {
        Map<String, Object> candidate = candidate("proof-candidate", 0, List.of("read", "search"));
        Map<String, Object> trial = run(candidate, List.of("read", "search"), 4);
        assertTrue(bool(trial, "publishable", false), trial.toString());
        Map<String, Object> publish = publication(candidate, trial);
        Map<String, Object> snapshot = store.get("operation", str(trial, "snapshotOperationId"));
        Map<String, Object> altered = new LinkedHashMap<>(snapshot); altered.put("inputVersion", "changed"); store.put("operation", altered);
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publish)).status());
        store.put("operation", snapshot);
        Map<String, Object> lease = store.get("workerLease", str(snapshot, "workerLeaseId"));
        altered = new LinkedHashMap<>(lease); altered.put("stopState", "UNKNOWN"); store.put("workerLease", altered);
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publish)).status());
        store.put("workerLease", lease);
        Path journal = Path.of(str(trial, "workspace")).getParent().resolve("operations");
        Path file;
        try (var files = Files.list(journal)) { file = files.filter(value -> value.getFileName().toString().endsWith(".json")).findFirst().orElseThrow(); }
        String original = Files.readString(file);
        Map<String, Object> receipt = mapper.readValue(original, new TypeReference<>() { }); receipt.put("unexpectedMutation", true);
        Files.writeString(file, mapper.writeValueAsString(receipt));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publish)).status());
        Files.writeString(file, original);
        assertTrue(bool(trials.detail(str(trial, "id")), "publishable", false));
        Map<String, Object> storedTrial = store.get("agentDefinitionTrial", str(trial, "id"));
        for (Map<String, Object> mutation : List.of(obj("maxCalls", 8), obj("requestedScope", List.of("**")), obj("permissions", obj("capabilities", List.of("read", "search", "write"))),
                obj("routeSnapshot", obj("id", route.get("id"), "version", 99)))) {
            Map<String, Object> damaged = new LinkedHashMap<>(storedTrial); damaged.putAll(mutation); store.put("agentDefinitionTrial", damaged);
            assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publish)).status(), mutation.toString());
            store.put("agentDefinitionTrial", storedTrial);
        }
        Path copiedFile = Path.of(str(trial, "workspace")).resolve("src/source.txt");
        Files.writeString(copiedFile, "changed after trial success\n");
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publish)).status());
        Files.writeString(copiedFile, "base\n");
        assertTrue(bool(trials.detail(str(trial, "id")), "publishable", false));
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancel", "pause"})
    void aLaterUserStopInvalidatesOldSuccessAndAPausedSampleMayConfirmANewTrial(String action) throws Exception {
        Map<String, Object> candidate = candidate("late-" + action, 0, List.of("read", "search"));
        Map<String, Object> successful = run(candidate, List.of("read", "search"), 4);
        assertTrue(bool(successful, "publishable", false));
        engine.action(str(sample, "id"), action, obj());
        assertFalse(bool(trials.detail(str(successful, "id")), "publishable", true));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, successful))).status());
        if ("pause".equals(action)) {
            Map<String, Object> replacement = run(candidate, List.of("read", "search"), 4);
            assertEquals("SUCCEEDED", replacement.get("state")); assertTrue(bool(replacement, "publishable", false), replacement.toString());
            assertEquals("PAUSED", store.get("task", str(sample, "id")).get("state"));
        }
    }

    @Test
    void anOriginallyFailedSampleMayTrialButANewerFailedRootInvalidatesTheOldTrial() throws Exception {
        store.editTask(str(sample, "id"), task -> { task.put("state", "FAILED"); task.put("outcome", "FAILED"); }, null, "");
        Map<String, Object> candidate = candidate("failed-sample", 0, List.of("read", "search"));
        Map<String, Object> successful = run(candidate, List.of("read", "search"), 4);
        assertEquals("SUCCEEDED", successful.get("state")); assertTrue(bool(successful, "publishable", false), successful.toString());
        assertEquals("FAILED", store.get("task", str(sample, "id")).get("state"));
        TaskDispatchQueue queue = new TaskDispatchQueue(store);
        Map<String, Object> next = queue.enqueue(str(sample, "id"), "USER_RESUME", task -> { });
        queue.claim(str(next, "id"), 1, task -> { });
        store.editTask(str(sample, "id"), task -> task.put("state", "FAILED"), null, "");
        queue.finish(str(next, "taskExecutionId"));
        assertFalse(bool(trials.detail(str(successful, "id")), "publishable", true));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, successful))).status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "binding"})
    void changedNodeOrBindingRevokesPublicationOfAnAlreadySuccessfulTrial(String subject) throws Exception {
        Map<String, Object> candidate = candidate("revoked-" + subject, 0, List.of("read", "search"));
        Map<String, Object> successful = run(candidate, List.of("read", "search"), 4);
        assertTrue(bool(successful, "publishable", false), successful.toString());
        if ("node".equals(subject)) {
            Map<String, Object> node = catalog.nodes().localNode();
            catalog.nodes().saveNode(obj("id", node.get("id"), "expectedVersion", node.get("version"), "name", node.get("name"), "enabled", false));
        } else {
            Map<String, Object> binding = store.get("repositoryBinding", str(map(sample, "execution"), "repositoryBindingId"));
            catalog.nodes().saveBinding(obj("id", binding.get("id"), "expectedVersion", binding.get("version"), "projectId", binding.get("projectId"),
                "executionNodeId", binding.get("executionNodeId"), "name", binding.get("name"), "path", binding.get("path"), "enabled", false));
        }
        assertFalse(bool(trials.detail(str(successful, "id")), "publishable", true));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, successful))).status());
        assertTrue(store.find("agentDefinition", str(candidate, "definitionId")) == null);
    }

    @Test
    void concurrentPublicationCommitsOneCandidateAndOneVersion() throws Exception {
        Map<String, Object> first = candidate("concurrent-publish", 0, List.of("read", "search"));
        Map<String, Object> second = candidate("concurrent-publish", 0, List.of("read", "search"));
        Map<String, Object> firstTrial = run(first, List.of("read", "search"), 4);
        Map<String, Object> secondTrial = run(second, List.of("read", "search"), 4);
        assertTrue(bool(firstTrial, "publishable", false)); assertTrue(bool(secondTrial, "publishable", false));
        Map<String, Object> firstBody = publication(first, firstTrial), secondBody = publication(second, secondTrial);
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var one = executor.submit(() -> publishStatus(start, first, firstBody));
            var two = executor.submit(() -> publishStatus(start, second, secondBody));
            start.countDown(); assertEquals(Set.of(200, 409), Set.of(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS)));
        }
        assertEquals(1, num(store.get("agentDefinition", "concurrent-publish"), "version", 0));
        assertEquals(1, store.list("agentDefinitionCandidate").stream().filter(value -> "PUBLISHED".equals(str(value, "state"))).count());
        assertTrue(store.list("agentDefinitionRevision").isEmpty());
    }

    @Test
    void failedPublicationRollsBackLiveHistoryAndCandidateReceiptTogether() throws Exception {
        Map<String, Object> existing = catalog.saveAgentDefinition(obj("id", "atomic-publish", "name", "Original auditor", "role", "researcher", "instructions", "Original instructions",
            "capabilities", List.of("read", "search"), "scope", List.of("src/**"), "maxCalls", 4));
        Map<String, Object> candidate = candidate("atomic-publish", 1, List.of("read", "search"));
        Map<String, Object> trial = run(candidate, List.of("read", "search"), 4);
        assertTrue(bool(trial, "publishable", false), trial.toString());
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("data/workbench.sqlite")); var sql = database.createStatement()) {
            sql.execute("CREATE TRIGGER fail_candidate_publish BEFORE INSERT ON entities WHEN new.kind='agentDefinitionCandidate' AND json_extract(new.body,'$.state')='PUBLISHED' BEGIN SELECT RAISE(ABORT,'candidate publish fault'); END");
        }
        assertEquals(503, assertThrows(ApiException.class, () -> engine.publishAgentDefinitionCandidate(str(candidate, "id"), publication(candidate, trial))).status());
        assertEquals(existing, store.get("agentDefinition", "atomic-publish"));
        assertEquals("DRAFT", trials.candidate(str(candidate, "id")).get("state"));
        assertTrue(store.list("agentDefinitionRevision").isEmpty());
        assertFalse(trials.candidate(str(candidate, "id")).containsKey("publicationReceipt"));
    }

    private int publishStatus(CountDownLatch start, Map<String, Object> candidate, Map<String, Object> body) throws Exception {
        start.await();
        try { engine.publishAgentDefinitionCandidate(str(candidate, "id"), body); return 200; }
        catch (ApiException conflict) { return conflict.status(); }
    }

    private void collaborationSample(int maxTotal) {
        collaborationSample(maxTotal, List.of("agent-research", "agent-developer", "agent-reviewer"));
    }

    private void collaborationSample(int maxTotal, List<String> definitionIds) {
        Map<String, Object> created = catalog.createTask(obj("projectId", project.get("id"), "routeId", route.get("id"),
            "title", "Delegation trial sample", "goal", "Original sample goal with a confirmed collaboration team", "mode", "LEAD",
            "contract", obj("scope", List.of("**"), "commands", List.of("node verify.mjs"), "acceptance", List.of("Keep original sample evidence")),
            "budget", obj("maxCalls", 96, "reserveCalls", 8), "locks", obj("engine", "API", "model", "fixture", "routeId", route.get("id")),
            "collaboration", obj("enabled", true, "maxTotal", maxTotal, "definitionIds", definitionIds)));
        engine.action(str(created, "id"), "approve", obj());
        sample = settled(str(created, "id"), Set.of("AWAITING_ACCEPTANCE"));
    }

    private Map<String, Object> delegationCandidate(String definitionId, int base, List<String> capabilities) {
        Map<String, Object> body = candidateBody(definitionId, base, capabilities);
        map(body, "definition").put("maxCalls", 5);
        return trials.create(body);
    }

    private Map<String, Object> delegationResponse(List<Map<String, Object>> results, int number) throws Exception {
        boolean writing = "delegate-write".equals(behavior.get());
        int delegateIndex = writing ? 1 : 2;
        if (results.isEmpty()) {
            return tool("read_file", obj("path", "src/source.txt"), number);
        }
        if (!writing && results.size() == 1) {
            return tool("search_files", obj("query", "base"), number);
        }
        if (results.size() == delegateIndex) {
            return tool("delegate_agent", obj("definitionId", writing ? "agent-developer" : "agent-reviewer", "title", "Bounded candidate child",
                "goal", "Inspect original source in the delegated copy", "scope", List.of("src/**"), "maxCalls", 3), number);
        }
        if (results.size() == delegateIndex + 1 && !"delegate-no-wait".equals(behavior.get())) {
            Map<String, Object> delegated = mapper.readValue(str(results.get(delegateIndex), "content"), new TypeReference<>() { });
            assertFalse(delegated.containsKey("error"), delegated.toString());
            return tool("wait_agent", obj("subtaskId", map(delegated, "agent").get("subtaskId")), number);
        }
        if (writing && results.size() == delegateIndex + 2) {
            Map<String, Object> delegated = mapper.readValue(str(results.get(delegateIndex), "content"), new TypeReference<>() { });
            return tool("adopt_agent_changes", obj("subtaskId", map(delegated, "agent").get("subtaskId")), number);
        }
        return obj("role", "assistant", "content", "Actual trial evidence with bounded original child result");
    }

    private Map<String, Object> candidate(String definitionId, int base, List<String> capabilities) { return trials.create(candidateBody(definitionId, base, capabilities)); }
    private Map<String, Object> unrestrictedCandidate(String definitionId) {
        Map<String, Object> body = candidateBody(definitionId, 0, List.of("read", "write", "verify"));
        map(body, "definition").put("scope", List.of("**"));
        return trials.create(body);
    }
    private Map<String, Object> candidateBody(String definitionId, int base, List<String> capabilities) {
        return obj("requestId", UUID.randomUUID().toString(), "definitionId", definitionId, "expectedBaseVersion", base, "source", "EDIT", "definition",
            obj("name", "Candidate auditor", "role", "researcher", "instructions", "Candidate original instructions and delivery conditions", "capabilities", capabilities,
                "scope", List.of("src/**"), "maxCalls", 4, "projectId", project.get("id"), "routeId", "", "enabled", true));
    }
    private String legacyCandidateDigest(Map<String, Object> candidate) {
        return WorkflowDsl.digest(obj("value", obj("definitionId", candidate.get("definitionId"), "expectedBaseVersion", candidate.get("expectedBaseVersion"),
            "source", candidate.get("source"), "sourceVersion", candidate.get("sourceVersion"), "definition", candidate.get("definition"))), mapper);
    }
    private Map<String, Object> historicalProtocol(Map<String, Object> candidate, int version) {
        Map<String, Object> historical = new LinkedHashMap<>(candidate);
        historical.put("protocolVersion", version);
        Set<String> supported = switch (version) {
            case 1 -> Set.of("read", "search", "write");
            case 2 -> Set.of("read", "search", "write", "verify");
            case 3 -> Set.of("read", "search", "write", "verify", "delegate");
            default -> Set.of("read", "search", "write", "verify", "delegate", "mcp");
        };
        historical.put("unsupportedCapabilities", strings(historical.get("declaredCapabilities")).stream()
            .filter(capability -> !supported.contains(capability)).toList());
        Map<String, Object> digestContent = obj("definitionId", historical.get("definitionId"), "expectedBaseVersion", historical.get("expectedBaseVersion"),
            "source", historical.get("source"), "sourceVersion", historical.get("sourceVersion"), "definition", historical.get("definition"), "protocolVersion", version);
        historical.put("digest", WorkflowDsl.digest(obj("value", digestContent), mapper));
        store.put("agentDefinitionCandidate", historical);
        return historical;
    }
    private Map<String, Object> selection(Map<String, Object> candidate, List<String> permissions, int maxCalls) {
        Map<String, Object> selection = obj("candidateId", candidate.get("id"), "permissions", permissions, "scope", map(candidate, "definition").get("scope"), "maxCalls", maxCalls);
        if (num(candidate, "protocolVersion", 1) == 4) selection.put("mcpActionKeys", List.of());
        return selection;
    }
    private Map<String, Object> startBody(Map<String, Object> candidate, Map<String, Object> preview, List<String> permissions, int maxCalls) {
        Map<String, Object> body = selection(candidate, permissions, maxCalls);
        body.putAll(obj("requestId", UUID.randomUUID().toString(), "expectedPreviewDigest", preview.get("previewDigest"), "confirmed", true));
        return body;
    }
    private Map<String, Object> run(Map<String, Object> candidate, List<String> permissions, int maxCalls) throws Exception {
        Map<String, Object> preview = engine.previewAgentDefinitionTrial(str(sample, "id"), selection(candidate, permissions, maxCalls));
        Map<String, Object> queued = engine.startAgentDefinitionTrial(str(sample, "id"), startBody(candidate, preview, permissions, maxCalls));
        settled(str(sample, "id"), Set.of("AWAITING_ACCEPTANCE", "WAITING_INPUT", "FAILED", "UNKNOWN", "PAUSED", "COMPLETED"));
        return trials.detail(str(queued, "id"));
    }
    private Map<String, Object> publication(Map<String, Object> candidate, Map<String, Object> trial) {
        return obj("requestId", UUID.randomUUID().toString(), "trialId", trial.get("id"), "expectedCandidateDigest", candidate.get("digest"),
            "expectedBaseVersion", candidate.get("expectedBaseVersion"), "expectedSourceDigest", trial.getOrDefault("sourceDigest", ""));
    }
    private Map<String, Object> settled(String taskId, Set<String> expected) {
        await().atMost(Duration.ofSeconds(120)).pollInterval(Duration.ofMillis(40)).until(() -> {
            if (!expected.contains(str(store.get("task", taskId), "state"))) return false;
            try { engine.requireExecutionSettled(taskId); return true; }
            catch (ApiException waiting) { if (waiting.status() == 409) return false; throw waiting; }
        });
        return store.get("task", taskId);
    }
    private Map<String, Object> tool(String name, Map<String, Object> arguments, int number) throws Exception {
        return obj("role", "assistant", "content", null, "tool_calls", List.of(obj("id", "trial-tool-" + number, "type", "function", "function", obj("name", name, "arguments", mapper.writeValueAsString(arguments)))));
    }
    private void git(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git")); command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).directory(source.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }
}
