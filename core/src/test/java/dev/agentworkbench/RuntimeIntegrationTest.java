package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.runtime.NativeSandboxPolicy;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import dev.agentworkbench.runtime.ModelCallObserver;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 使用真实 Git 和本地协议测试端点验证隔离与工具权限，不代表外部模型兼容验收。
 */
@ExtendWith(CheckpointFailureEvidence.class)
class RuntimeIntegrationTest {
    private static final String NATIVE_TEST_IDENTITY = "019ac0d5-486f-7aa2-9434-3c9f7b9ae0b2";

    @TempDir
    Path temporary;

    private final ObjectMapper json = new ObjectMapper();

    private static class ObservedCalls implements ModelCallObserver {
        final List<Map<String, Object>> inputs = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> outputs = new CopyOnWriteArrayList<>();
        @Override public boolean begin(Map<String, Object> metadata) { inputs.add(metadata); return true; }
        @Override public void end(Map<String, Object> observation) { outputs.add(observation); }
    }

    @Test
    void apiRequestObservationsSeparateRoundsAndPreserveUnknownUsage() throws Exception {
        Path root = Files.createDirectories(temporary.resolve("observed-project"));
        Files.writeString(root.resolve("read.txt"), "read result");
        AtomicInteger requests = new AtomicInteger();
        var readTool = tool("read_file", Map.of("path", "read.txt"));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                int index = requests.incrementAndGet();
                Map<String, Object> message = index == 1 ? Map.of("role", "assistant", "tool_calls", List.of(readTool)) : Map.of("role", "assistant", "content", "done");
                Map<String, Object> body = new java.util.LinkedHashMap<>(Map.of("id", "response-" + index, "model", "observed-model", "choices", List.of(Map.of("message", message, "finish_reason", index == 1 ? "tool_calls" : "stop"))));
                if (index == 1) body.put("usage", Map.of("prompt_tokens", 7, "completion_tokens", 0, "prompt_tokens_details", Map.of("cached_tokens", 3), "completion_tokens_details", Map.of("reasoning_tokens", -1)));
                byte[] bytes = json.writeValueAsBytes(body);
                exchange.getResponseHeaders().add("x-request-id", "provider-" + index);
                exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes);
            } finally { exchange.close(); }
        });
        server.start();
        try {
            ObservedCalls observed = new ObservedCalls();
            Map<String, Object> result = runtime().run(route(server), "fixture-secret", root.toString(), "private input", true, List.of("**"), () -> false, ignored -> {}, observed);
            assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertEquals(2, observed.inputs.size()); assertEquals(2, observed.outputs.size()); assertEquals(2, requests.get());
            assertEquals(1, observed.inputs.getFirst().get("round"));
            String readOnlyInstructions = json.readTree(observed.inputs.getFirst().get("inputPreview").toString())
                .path("messages").get(0).path("content").asText();
            assertTrue(readOnlyInstructions.contains("只读"));
            assertFalse(readOnlyInstructions.contains("approved"), "调查与提案按各自职责交接，审批格式只属于独立审查");
            assertNotEquals(observed.inputs.getFirst().get("inputDigest"), observed.inputs.getLast().get("inputDigest"));
            assertTrue(observed.inputs.toString().contains("private input")); assertFalse(observed.inputs.toString().contains("fixture-secret"));
            assertTrue(observed.outputs.stream().allMatch(value -> value.get("state").equals("SUCCEEDED")));
            assertEquals("provider-2", observed.outputs.getLast().get("providerRequestId"));
            assertEquals("response-1", observed.outputs.getFirst().get("responseId"));
            var firstUsage = (Map<?, ?>) observed.outputs.getFirst().get("usage");
            assertEquals(0L, firstUsage.get("outputTokens")); assertEquals(3L, firstUsage.get("cachedInputTokens")); assertEquals("UNKNOWN", firstUsage.get("reasoningTokens"));
            var aggregate = (Map<?, ?>) result.get("usage");
            assertEquals("UNKNOWN", aggregate.get("inputTokens")); assertEquals(7L, aggregate.get("observedInputTokens")); assertEquals(2, aggregate.get("modelRequests"));
        } finally { server.stop(0); }
    }

    @ParameterizedTest
    @CsvSource({"500,FAILED,HTTP_500", "invalid,FAILED,INVALID_RESPONSE", "disconnect,UNKNOWN,ExecutionException"})
    void requestFailureFactsDistinguishResponseFromUnknownTransport(String mode, String expectedState, String expectedError) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes(); requests.incrementAndGet();
                if (mode.equals("disconnect")) return;
                byte[] bytes = "malformed fixture-secret body".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(mode.equals("500") ? 500 : 200, bytes.length); exchange.getResponseBody().write(bytes);
            } finally { exchange.close(); }
        });
        server.start();
        try {
            ObservedCalls observed = new ObservedCalls();
            var result = runtime().run(route(server), "fixture-secret", temporary.toString(), "input", true, List.of("**"), () -> false, ignored -> {}, observed);
            assertEquals(expectedState, result.get("status"));
            assertEquals(1, observed.outputs.size()); assertEquals(1, requests.get(), "failed requests are not replayed");
            assertEquals(expectedState, observed.outputs.getFirst().get("state"));
            assertEquals(expectedError, observed.outputs.getFirst().get("errorType"));
            String types = observed.outputs.getFirst().get("errorChain").toString();
            assertFalse(types.isBlank());
            if (mode.equals("disconnect")) {
                assertTrue(types.startsWith("java.util.concurrent.ExecutionException -> "), types);
                assertTrue(types.contains("java.io.IOException"), types);
                assertEquals("UNKNOWN", observed.outputs.getFirst().get("remoteOutcome"));
            }
            assertFalse(observed.outputs.toString().contains("fixture-secret"), "raw invalid response bodies are excluded");
        } finally { server.stop(0); }
    }

    @Test
    void cancellingModelWaitRecordsUnknownRemoteOutcomeOnce() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1); var release = new java.util.concurrent.CountDownLatch(1);
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try { exchange.getRequestBody().readAllBytes(); entered.countDown(); release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        });
        server.start();
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            ObservedCalls observed = new ObservedCalls();
            var work = executor.submit(() -> runtime().run(route(server), "fixture", temporary.toString(), "input", true, List.of("**"), cancelled::get, ignored -> {}, observed));
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)); cancelled.set(true);
            assertEquals("UNKNOWN", work.get(5, java.util.concurrent.TimeUnit.SECONDS).get("status"));
            assertEquals(1, observed.outputs.size()); assertEquals("LOCAL_CANCEL_WAIT", observed.outputs.getFirst().get("errorType"));
            assertEquals("UNKNOWN", observed.outputs.getFirst().get("remoteOutcome"));
        } finally { release.countDown(); server.stop(0); }
    }

    @ParameterizedTest
    @CsvSource({"CLONE", "WORKTREE"})
    void toolCheckpointUsesOriginalCoreOwnershipAfterTheSelectionRecordChanges(String strategy) throws Exception {
        Path source = repository(), data = temporary.resolve("state"); WorkspaceRuntime runtime = runtime(); String taskId = java.util.UUID.randomUUID().toString();
        byte[] sourceIndex = Files.readAllBytes(source.resolve(".git/index")); String sourceHead = git(source, "rev-parse", "HEAD").strip();
        Map<String, Object> selection = runtime.selectWorkspace(source.toString(), Json.obj("strategy", strategy, "ref", "HEAD"), false, 1);
        Map<String, Object> prepared = runtime.prepareSelected(source.toString(), taskId, false, selection), ownership = Json.map(prepared, "workspaceOwnership");
        Path work = Path.of(Json.str(prepared, "workspace")), selectionFile = work.getParent().resolve("selection.json"), manifests = data.resolve("checkpoints/tasks").resolve(taskId);
        runtime.captureCheckpoint(work.toString(), taskId, Json.obj("kind", "ORIGINAL_BOUNDARY"), ownership);
        AtomicInteger requests = new AtomicInteger(), published = new AtomicInteger(); AtomicReference<byte[]> rewrittenBytes = new AtomicReference<>(); List<Throwable> errors = new CopyOnWriteArrayList<>();
        try (ExecutionStore store = new ExecutionStore(json, data.toString())) {
            WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); String runId = java.util.UUID.randomUUID().toString();
            store.put("task", Json.obj("id", taskId, "projectId", "owner-fixture", "workspace", work.toString(), "workspaceOwnership", ownership,
                "state", "RUNNING", "plan", List.of(), "context", List.of(), "budget", Map.of()));
            store.put("agentRun", Json.obj("id", runId, "taskId", taskId, "workspace", work.toString(), "stage", "implement"));
            CheckpointLedger ledger = new CheckpointLedger(store, catalog, runtime);
            ObservedCalls observed = new ObservedCalls() {
                @Override public String lastRequestId() { return outputs.isEmpty() || !"SUCCEEDED".equals(outputs.getLast().get("state")) ? "" : "original-owner-request-" + outputs.size(); }
                @Override public Map<String, Object> checkpointContext() { return ledger.context(taskId, runId); }
                @Override public void checkpoint(Map<String, Object> descriptor) { published.incrementAndGet(); }
            };
            var readTool = tool("read_file", Map.of("path", "src/greeting.txt")); HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try {
                    exchange.getRequestBody().readAllBytes(); Map<String, Object> message;
                    if (requests.incrementAndGet() == 1) {
                        Map<String, Object> rewritten = json.readValue(Files.readAllBytes(selectionFile), new TypeReference<>() {});
                        Json.map(Json.map(rewritten, "facts"), "workspaceOwnership").put("owner", java.util.UUID.randomUUID().toString());
                        byte[] bytes = json.writeValueAsBytes(rewritten); Files.write(selectionFile, bytes); rewrittenBytes.set(bytes);
                        message = Map.of("role", "assistant", "tool_calls", List.of(readTool));
                    } else message = Map.of("role", "assistant", "content", "later model response");
                    byte[] bytes = json.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", message))));
                    exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes);
                } catch (Throwable failure) { errors.add(failure); }
                finally { exchange.close(); }
            }); server.start();
            try {
                Map<String, Object> result = runtime.run(route(server), "fixture", work.toString(), "Read the original scoped file", true, List.of("**"), () -> false, ignored -> {}, observed);
                assertEquals("WAITING_INPUT", result.get("status"), result.toString()); assertEquals(1, requests.get(), "a failed checkpoint must stop later model dispatch");
                assertEquals(0, published.get()); assertEquals(1, observed.outputs.size()); assertEquals("SUCCEEDED", observed.outputs.getFirst().get("state")); assertTrue(errors.isEmpty(), errors.toString());
                assertEquals(ownership, Json.map(ledger.context(taskId, runId), "workspaceOwnership"), "the core context retains the original stored owner");
                List<Map<String, Object>> operations = Json.objects(runtime.fileToolJournal(work.toString()).get("operations")); assertEquals(1, operations.size());
                assertEquals("CONFIRMED", operations.getFirst().get("state")); assertEquals("read_file", operations.getFirst().get("tool"));
                assertEquals("original-owner-request-1", operations.getFirst().get("modelRequestId"));
                try (var files = Files.list(manifests)) { assertEquals(1, files.count(), "a changed owner cannot publish another manifest"); }
                assertNotNull(rewrittenBytes.get()); assertArrayEquals(rewrittenBytes.get(), Files.readAllBytes(selectionFile));
                assertArrayEquals(sourceIndex, Files.readAllBytes(source.resolve(".git/index"))); assertEquals(sourceHead, git(source, "rev-parse", "HEAD").strip());
                assertEquals("hello\n", Files.readString(work.resolve("src/greeting.txt"))); assertEquals("hello\n", Files.readString(source.resolve("src/greeting.txt"))); assertTrue(store.healthy());
            } finally { server.stop(0); }
        }
    }

    @Test
    void nativeRunnersUseIsolationFlagsAndKeepReadOnlyToolPolicy() throws Exception {
        Path project = Files.createDirectories(temporary.resolve("native project"));
        for (String engine : List.of("CODEX", "CLAUDE")) {
            Path captured = temporary.resolve(engine + "-args.json");
            Path cli = nativeFixture(engine, captured, true);
            ObservedCalls calls = new ObservedCalls();
            Map<String, Object> outcome = runtime().run(Map.of("engine", engine, "executable", cli.toString()), "", project.toString(), "fixture prompt", true,
                    List.of("**"), () -> false, ignored -> {}, calls);
            assertEquals("SUCCEEDED", outcome.get("status"), outcome.toString());
            assertFalse(outcome.containsKey("osSandbox"), "ordinary native routes retain existing behavior unless OS isolation is explicitly requested");
            String args = Files.readString(captured);
            if (engine.equals("CODEX")) {
                assertTrue(args.contains("--ignore-user-config")); assertTrue(args.contains("--ignore-rules")); assertTrue(args.contains("read-only"));
                assertFalse(args.contains("--disable"));
            } else {
                assertTrue(args.contains("--safe-mode")); assertTrue(args.contains("Read,Glob,Grep")); assertFalse(args.contains("Edit,Write"));
            }
            assertEquals(1, calls.inputs.size(), "配置能力探测不能消耗模型预算");
            assertEquals(1, calls.outputs.size());
            assertEquals("SUCCEEDED", calls.outputs.getFirst().get("state"));
            assertEquals("UNKNOWN", ((Map<?, ?>) calls.outputs.getFirst().get("usage")).get("modelRequests"));
        }
    }

    @Test
    void unavailableNativeSandboxFailsBeforeCliPromptOrBudgetAndCarriesTheRequestedBoundary() throws Exception {
        Path project = Files.createDirectories(temporary.resolve("sandbox-unavailable project"));
        Path marker = temporary.resolve("sandbox-cli-started.txt");
        Path cli = nativeMarkerFixture(marker);
        AtomicInteger calls = new AtomicInteger(), policyCalls = new AtomicInteger();
        AtomicReference<NativeSandboxPolicy.Request> request = new AtomicReference<>();
        NativeSandboxPolicy unavailable = (sandboxRequest, command) -> {
            policyCalls.incrementAndGet(); request.set(sandboxRequest);
            return NativeSandboxPolicy.Decision.unavailable("fixture platform has no verified sandbox");
        };
        WorkspaceRuntime runtime = new WorkspaceRuntime(json, temporary.resolve("sandbox-unavailable-state").toString(), unavailable);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> runtime.run(
            Map.of("engine", "CODEX", "executable", cli.toString(), "requireOsSandbox", true), "", project.toString(), "must not reach native CLI",
            true, List.of("**"), () -> false, ignored -> {}, () -> { calls.incrementAndGet(); return true; }));

        assertTrue(failure.getMessage().contains("fixture platform has no verified sandbox"), failure.getMessage());
        assertEquals(1, policyCalls.get(), "unavailable full-command policy fails before the help probe");
        assertEquals(project.toRealPath(), request.get().workspace());
        assertEquals(NativeSandboxPolicy.FileAccess.READ_ONLY, request.get().fileAccess());
        assertEquals(NativeSandboxPolicy.NetworkAccess.DENY, request.get().networkAccess(), "network is denied by default for a strict sandbox request");
        assertEquals(0, calls.get(), "the root model budget is not charged");
        assertFalse(Files.exists(marker), "no CLI process receives the prompt or executes before an unavailable policy is rejected");
    }

    @Test
    void strictNativeSandboxRouteProbeDoesNotLaunchCliOutsideAWorkspace() throws Exception {
        Path marker = temporary.resolve("strict-probe-cli-started.txt");
        Path cli = nativeMarkerFixture(marker);

        Map<String, Object> result = runtime().probe(Map.of("engine", "CODEX", "executable", cli.toString(), "requireOsSandbox", true));

        assertEquals(Boolean.FALSE, result.get("available"));
        assertTrue(result.get("message").toString().contains("实际任务"));
        assertFalse(Files.exists(marker), "strict settings probes have no task workspace and must not start the CLI");
    }

    @Test
    void invalidNativeSandboxRequirementIsRejectedBeforeProbeLaunch() throws Exception {
        Path marker = temporary.resolve("invalid-sandbox-probe-cli-started.txt");
        Path cli = nativeMarkerFixture(marker);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> runtime().probe(
            Map.of("engine", "CODEX", "executable", cli.toString(), "requireOsSandbox", "true")));

        assertTrue(failure.getMessage().contains("requireOsSandbox 必须是布尔值"), failure.getMessage());
        assertFalse(Files.exists(marker), "an invalid sandbox requirement must not launch a native CLI probe");
    }

    @Test
    void apiProbeRejectsAnOsSandboxRequirementBeforeReportingApiAvailability() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> runtime().probe(
            Map.of("engine", "API", "requireOsSandbox", true)));

        assertTrue(failure.getMessage().contains("仅适用于原生 CLI"), failure.getMessage());
    }

    @ParameterizedTest
    @CsvSource({ "true,READ_ONLY,danger-full-access", "false,WORKSPACE_WRITE,danger-full-access" })
    void nativeSandboxPolicyWrapsHelpAndModelLaunchAndPublishesItsEnforcementReceipt(boolean readOnly, String fileAccess, String sandboxMode) throws Exception {
        Path project = Files.createDirectories(temporary.resolve("sandbox-enforced project"));
        Path realProject = project.toRealPath();
        Path captured = temporary.resolve("sandbox-enforced-args.json");
        Path cli = nativeFixture("sandbox-enforced", captured, true);
        Path policyHelp = temporary.resolve("sandbox-policy-help.ran"), policyModel = temporary.resolve("sandbox-policy-model.ran");
        Path wrapper = nativeSandboxWrapper(policyHelp, policyModel);
        List<NativeSandboxPolicy.Request> requests = new CopyOnWriteArrayList<>();
        List<List<String>> commands = new CopyOnWriteArrayList<>();
        NativeSandboxPolicy fixturePolicy = (request, command) -> {
            requests.add(request); commands.add(List.copyOf(command));
            boolean help = commandContainsCliArgument(command, "--help");
            return NativeSandboxPolicy.Decision.enforced(sandboxWrappedLaunch(wrapper, help ? "help" : "run"), "fixture-policy");
        };
        WorkspaceRuntime runtime = new WorkspaceRuntime(json, temporary.resolve("sandbox-enforced-state").toString(), fixturePolicy);
        Map<String, Object> route = Map.of("engine", "CODEX", "executable", cli.toString(), "requireOsSandbox", true, "osSandboxNetwork", "ALLOW");

        Map<String, Object> outcome = runtime.run(route, "", project.toString(), "fixture prompt", readOnly, List.of("**"), () -> false, ignored -> {}, () -> true);

        assertEquals("SUCCEEDED", outcome.get("status"), outcome.toString());
        assertEquals(2, requests.size(), "policy is evaluated for both CLI capability probing and the actual model command");
        assertEquals(2, commands.size());
        assertFalse(commandContainsCliArgument(commands.get(0), "--help"), "the model invocation is prepared separately");
        assertTrue(commandContainsCliArgument(commands.get(1), "--help"), "the help probe is also passed through the sandbox policy");
        assertTrue(requests.stream().allMatch(request -> realProject.equals(request.workspace())));
        assertEquals(NativeSandboxPolicy.FileAccess.valueOf(fileAccess), requests.getFirst().fileAccess(), "the model command uses the requested file access");
        assertEquals(NativeSandboxPolicy.FileAccess.READ_ONLY, requests.getLast().fileAccess(), "the help command stays read-only even for workspace-write model runs");
        assertTrue(requests.stream().allMatch(request -> request.networkAccess() == NativeSandboxPolicy.NetworkAccess.ALLOW));
        assertEquals(Map.of("state", "ENFORCED", "policyId", "fixture-policy", "workspace", realProject.toString(),
            "fileAccess", fileAccess, "networkAccess", "ALLOW"), outcome.get("osSandbox"));
        assertTrue(Files.exists(policyHelp), "the executed capability probe must use the policy-produced launch command");
        assertTrue(Files.exists(policyModel), "the actual model invocation must use the policy-produced launch command");
        assertFalse(Files.exists(captured), "the unwrapped CLI executable must not be launched when the policy supplies a wrapper");
        assertTrue(commandContainsCliArgument(commands.getFirst(), "--sandbox") && commandContainsCliArgument(commands.getFirst(), sandboxMode), commands.getFirst().toString());
        assertEquals(sandboxMode, Json.map(outcome, "nativeReceipt").get("cliSandboxMode"));
    }

    @Test
    void unavailableNativeSandboxHelpPolicyFailsBeforeAnyCommandOrBudget() throws Exception {
        Path project = Files.createDirectories(temporary.resolve("sandbox-help-unavailable project"));
        Path cliMarker = temporary.resolve("sandbox-help-unavailable-cli.ran");
        Path cli = nativeMarkerFixture(cliMarker);
        Path helpMarker = temporary.resolve("sandbox-help-unavailable-wrapper-help.ran"), modelMarker = temporary.resolve("sandbox-help-unavailable-wrapper-model.ran");
        Path wrapper = nativeSandboxWrapper(helpMarker, modelMarker);
        AtomicInteger calls = new AtomicInteger();
        List<NativeSandboxPolicy.Request> requests = new CopyOnWriteArrayList<>();
        NativeSandboxPolicy policy = (request, command) -> {
            requests.add(request);
            if (commandContainsCliArgument(command, "--help")) return NativeSandboxPolicy.Decision.unavailable("fixture help policy unavailable");
            return NativeSandboxPolicy.Decision.enforced(sandboxWrappedLaunch(wrapper, "run"), "fixture-model-policy");
        };
        WorkspaceRuntime runtime = new WorkspaceRuntime(json, temporary.resolve("sandbox-help-unavailable-state").toString(), policy);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> runtime.run(
            Map.of("engine", "CODEX", "executable", cli.toString(), "requireOsSandbox", true), "", project.toString(), "must not reach a command",
            false, List.of("**"), () -> false, ignored -> {}, () -> { calls.incrementAndGet(); return true; }));

        assertTrue(failure.getMessage().contains("fixture help policy unavailable"), failure.getMessage());
        assertEquals(2, requests.size(), "the full command policy succeeds before the help policy is rejected");
        assertEquals(NativeSandboxPolicy.FileAccess.WORKSPACE_WRITE, requests.getFirst().fileAccess());
        assertEquals(NativeSandboxPolicy.FileAccess.READ_ONLY, requests.getLast().fileAccess());
        assertEquals(0, calls.get(), "an unavailable help policy must fail before charging model budget");
        assertFalse(Files.exists(cliMarker), "neither CLI help nor the model executable may start");
        assertFalse(Files.exists(helpMarker), "the rejected help wrapper must not start");
        assertFalse(Files.exists(modelMarker), "preparing a model wrapper must not execute it before the help policy passes");
    }

    @Test
    void deniedLoopbackNetworkRejectsNativeStageBridgeBeforeSandboxPolicyHelpOrBudget() throws Exception {
        Path project = Files.createDirectories(temporary.resolve("stage-bridge-deny project"));
        Path marker = temporary.resolve("stage-bridge-deny-cli.ran");
        Path cli = nativeMarkerFixture(marker);
        AtomicInteger calls = new AtomicInteger(), policyCalls = new AtomicInteger();
        NativeSandboxPolicy policy = (request, command) -> {
            policyCalls.incrementAndGet();
            return NativeSandboxPolicy.Decision.unavailable("policy must not run");
        };
        WorkspaceRuntime runtime = new WorkspaceRuntime(json, temporary.resolve("stage-bridge-deny-state").toString(), policy);
        String token = "stage_" + "a".repeat(43);
        Map<String, Object> bridge = Map.of("endpoint", "http://127.0.0.1:18765/api/mcp/stage-input/fixture-id", "token", token);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> runtime.runWithMcp(
            Map.of("engine", "CLAUDE", "executable", cli.toString(), "requireOsSandbox", true, "osSandboxNetwork", "DENY"),
            "", project.toString(), "must not reach CLI or budget", false, List.of("**"), () -> false, ignored -> {},
            () -> { calls.incrementAndGet(); return true; }, List.of(), alias -> Map.of("state", "REJECTED"), bridge));

        assertTrue(failure.getMessage().contains("需要允许回环网络"), failure.getMessage());
        assertEquals(0, policyCalls.get(), "network incompatibility is rejected before sandbox preparation");
        assertEquals(0, calls.get(), "network incompatibility is rejected before model budget admission");
        assertFalse(Files.exists(marker), "neither CLI help nor its model process may start");
    }

    @Test
    void claudeStageBridgeRetainsInlineConfigThroughTheAllowedSandboxWrapper() throws Exception {
        Path project = Files.createDirectories(temporary.resolve("claude-stage-bridge-sandbox project"));
        Path captured = temporary.resolve("claude-stage-bridge-args.json");
        Path cli = nativeFixture("claude-stage-bridge-sandbox", captured, true);
        Path wrapperDirectory = Files.createDirectories(temporary.resolve("claude-stage-bridge-wrappers"));
        Path wrappedCommands = temporary.resolve("claude-stage-bridge-wrapped-commands.jsonl");
        List<NativeSandboxPolicy.Request> requests = new CopyOnWriteArrayList<>();
        List<List<String>> commands = new CopyOnWriteArrayList<>();
        NativeSandboxPolicy policy = (request, command) -> {
            requests.add(request);
            commands.add(List.copyOf(command));
            try {
                List<String> wrapped = nativeCommandWrapper(wrapperDirectory.resolve("command-" + requests.size()), wrappedCommands, command);
                return NativeSandboxPolicy.Decision.enforced(wrapped, "fixture-real-command-wrapper");
            } catch (IOException exception) {
                throw new AssertionError("Cannot create the native command wrapper fixture", exception);
            }
        };
        WorkspaceRuntime runtime = new WorkspaceRuntime(json, temporary.resolve("claude-stage-bridge-state").toString(), policy);
        String token = "stage_" + "b".repeat(43);
        String endpoint = "http://127.0.0.1:18765/api/mcp/stage-input/fixture-id";
        ObservedCalls observed = new ObservedCalls() {
            @Override public Map<String, Object> stageInputReceipt() {
                return Json.obj("consumed", true, "stageInputDigest", "c".repeat(64));
            }
        };

        Map<String, Object> outcome = runtime.runWithMcp(
            Map.of("engine", "CLAUDE", "executable", cli.toString(), "requireOsSandbox", true, "osSandboxNetwork", "ALLOW"),
            "", project.toString(), "fixture prompt", false, List.of("**"), () -> false, ignored -> {}, observed,
            List.of(), alias -> Map.of("state", "REJECTED"), Map.of("endpoint", endpoint, "token", token));

        assertEquals("SUCCEEDED", outcome.get("status"), outcome.toString());
        assertEquals(2, requests.size(), "the help probe and model launch both pass through the sandbox policy");
        assertEquals(List.of(NativeSandboxPolicy.FileAccess.WORKSPACE_WRITE, NativeSandboxPolicy.FileAccess.READ_ONLY),
            requests.stream().map(NativeSandboxPolicy.Request::fileAccess).toList());
        assertTrue(requests.stream().allMatch(request -> request.networkAccess() == NativeSandboxPolicy.NetworkAccess.ALLOW));
        assertTrue(commands.stream().anyMatch(command -> commandContainsCliArgument(command, "--mcp-config")));
        assertTrue(commands.stream().noneMatch(command -> commandContainsCliArgument(command, "--safe-mode")),
            "the restricted inline MCP path replaces safe-mode for this invocation");
        assertEquals(2, Files.readAllLines(wrappedCommands).size(), "the fixture wrapper executes both actual CLI commands");
        String arguments = Files.readString(captured);
        assertTrue(arguments.contains("--mcp-config"), arguments);
        assertTrue(arguments.contains("mcpServers"), arguments);
        assertTrue(arguments.contains(endpoint), arguments);
        assertTrue(arguments.contains("--strict-mcp-config"), arguments);
        assertTrue(arguments.contains("--restricted"), arguments);
        assertTrue(arguments.contains("mcp__workbench_stage__stage_input"), arguments);
        assertFalse(arguments.contains(token), "the bearer value remains in the child environment");
        assertFalse(arguments.contains(".native-stage-input-"), "the CLI receives inline JSON without a data-directory config file");
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        List<String> capturedArguments = windows ? json.readValue(arguments, new TypeReference<>() {}) : Files.readAllLines(captured);
        int configIndex = capturedArguments.indexOf("--mcp-config");
        assertTrue(configIndex >= 0 && configIndex + 1 < capturedArguments.size(), arguments);
        String expectedConfig = json.writeValueAsString(Json.obj("mcpServers", Json.obj("workbench_stage", Json.obj("type", "http", "url", endpoint,
            "headers", Json.obj("Authorization", "Bearer ${WORKBENCH_STAGE_INPUT_TOKEN}")))));
        // PowerShell 脚本参数保留双写引号；转交原生可执行程序后的 JSON 由独立 CLI 夹具验证。
        if (windows) expectedConfig = expectedConfig.replace("\"", "\"\"");
        assertEquals(expectedConfig, capturedArguments.get(configIndex + 1), "the wrapper must preserve the exact script argument");
        assertEquals("ALLOW", Json.map(outcome, "osSandbox").get("networkAccess"));
    }

    @ParameterizedTest
    @CsvSource({ "NULL_DECISION", "EMPTY_COMMAND", "EMPTY_POLICY_ID" })
    void incompleteNativeSandboxDecisionsFailBeforeAnyCommandOrBudget(String invalidReceipt) throws Exception {
        Path project = Files.createDirectories(temporary.resolve("sandbox-incomplete project"));
        Path cliMarker = temporary.resolve("sandbox-incomplete-cli.ran");
        Path cli = nativeMarkerFixture(cliMarker);
        Path helpMarker = temporary.resolve("sandbox-incomplete-wrapper-help.ran"), modelMarker = temporary.resolve("sandbox-incomplete-wrapper-model.ran");
        Path wrapper = nativeSandboxWrapper(helpMarker, modelMarker);
        AtomicInteger calls = new AtomicInteger(), policyCalls = new AtomicInteger();
        NativeSandboxPolicy policy = (request, command) -> {
            policyCalls.incrementAndGet();
            return switch (invalidReceipt) {
                case "NULL_DECISION" -> null;
                case "EMPTY_COMMAND" -> NativeSandboxPolicy.Decision.enforced(List.of(), "fixture-policy");
                case "EMPTY_POLICY_ID" -> NativeSandboxPolicy.Decision.enforced(sandboxWrappedLaunch(wrapper, "run"), "");
                default -> throw new AssertionError("Unknown invalid receipt fixture: " + invalidReceipt);
            };
        };
        WorkspaceRuntime runtime = new WorkspaceRuntime(json, temporary.resolve("sandbox-incomplete-state").toString(), policy);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> runtime.run(
            Map.of("engine", "CODEX", "executable", cli.toString(), "requireOsSandbox", true), "", project.toString(), "must not reach a command",
            true, List.of("**"), () -> false, ignored -> {}, () -> { calls.incrementAndGet(); return true; }));

        assertTrue(failure.getMessage().contains("NULL_DECISION".equals(invalidReceipt) ? "策略不可用" : "必须包含命令和策略编号"), failure.getMessage());
        assertEquals(1, policyCalls.get(), "an incomplete model decision must fail before preparing a help command");
        assertEquals(0, calls.get(), "an incomplete sandbox decision must fail before charging model budget");
        assertFalse(Files.exists(cliMarker), "an incomplete sandbox decision must not launch the native CLI");
        assertFalse(Files.exists(helpMarker), "an incomplete sandbox decision must not launch a help wrapper");
        assertFalse(Files.exists(modelMarker), "an incomplete sandbox decision must not launch a model wrapper");
    }

    @Test
    void nativeSandboxPolicyMustReturnAWrappedCommand() throws Exception {
        Path project = Files.createDirectories(temporary.resolve("sandbox-unwrapped project"));
        Path marker = temporary.resolve("sandbox-unwrapped-cli-started.txt");
        Path cli = nativeMarkerFixture(marker);
        AtomicInteger calls = new AtomicInteger();
        NativeSandboxPolicy unwrappedPolicy = (request, command) -> NativeSandboxPolicy.Decision.enforced(command, "lying-fixture-policy");

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> new WorkspaceRuntime(
            json, temporary.resolve("sandbox-unwrapped-state").toString(), unwrappedPolicy).run(
                Map.of("engine", "CODEX", "executable", cli.toString(), "requireOsSandbox", true), "", project.toString(),
                "must not be sent", true, List.of("**"), () -> false, ignored -> {}, () -> {
                    calls.incrementAndGet();
                    return true;
                }));

        assertTrue(failure.getMessage().contains("没有返回包装后的启动命令"), failure.getMessage());
        assertEquals(0, calls.get(), "an unwrapped policy result must fail before charging model budget");
        assertFalse(Files.exists(marker), "an unwrapped policy result must not launch the native CLI");
    }

    private Path nativeSandboxWrapper(Path helpMarker, Path modelMarker) throws Exception {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        Path script = temporary.resolve("sandbox-policy-wrapper" + (windows ? ".ps1" : ".sh"));
        if (windows) {
            Files.writeString(script, "if ($args -contains 'help') { [System.IO.File]::WriteAllText('" + helpMarker.toString().replace("'", "''") + "', 'ran'); Write-Output '--ignore-user-config --ignore-rules'; exit 0 }\n"
                + "[System.IO.File]::WriteAllText('" + modelMarker.toString().replace("'", "''") + "', [Console]::In.ReadToEnd())\n"
                + "Write-Output '" + nativeProtocolOutput("CODEX", "SUCCEEDED", "fixture done").replace("'", "''") + "'\n");
        } else {
            Files.writeString(script, "#!/bin/sh\nif [ \"$1\" = 'help' ]; then printf ran > '" + helpMarker.toString().replace("'", "'\\''") + "'; printf '%s\\n' '--ignore-user-config --ignore-rules'; exit 0; fi\n"
                + "cat > '" + modelMarker.toString().replace("'", "'\\''") + "'\nprintf '%s\\n' '" + nativeProtocolOutput("CODEX", "SUCCEEDED", "fixture done").replace("'", "'\\''") + "'\n");
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        }
        return script;
    }

    private List<String> sandboxWrappedLaunch(Path wrapper, String mode) {
        if (System.getProperty("os.name").toLowerCase().contains("win")) {
            return List.of("powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-File", wrapper.toString(), mode);
        }
        return List.of(wrapper.toString(), mode);
    }

    private List<String> nativeCommandWrapper(Path wrapperBase, Path capturedCommands, List<String> command) throws IOException {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        String encodedCommand = Base64.getEncoder().encodeToString(json.writeValueAsBytes(command));
        if (windows) {
            Path javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java.exe");
            String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
            return List.of(javaExecutable.toString(), "-Dfile.encoding=UTF-8", "-Djdk.lang.Process.allowAmbiguousCommands=false",
                "-cp", classPath, NativeCommandForwarder.class.getName(), encodedCommand, capturedCommands.toString());
        }
        Path wrapper = wrapperBase.resolveSibling(wrapperBase.getFileName() + ".sh");
        StringBuilder script = new StringBuilder("#!/bin/sh\n")
            .append("printf '%s\\n' '").append(encodedCommand).append("' >> '")
            .append(capturedCommands.toString().replace("'", "'\\''")).append("'\nexec");
        for (String argument : command) {
            script.append(" '").append(argument.replace("'", "'\\''")).append("'");
        }
        script.append('\n');
        Files.writeString(wrapper, script);
        Files.setPosixFilePermissions(wrapper, PosixFilePermissions.fromString("rwx------"));
        return sandboxWrappedLaunch(wrapper, "wrapped");
    }

    /**
     * 包装器按序执行原始命令并继承会话管道，避免 PowerShell 嵌套启动编码命令时阻塞。
     */
    public static final class NativeCommandForwarder {
        public static void main(String[] arguments) throws Exception {
            ObjectMapper mapper = new ObjectMapper();
            List<String> command = mapper.readValue(Base64.getDecoder().decode(arguments[0]), new TypeReference<>() {});
            Files.writeString(Path.of(arguments[1]), mapper.writeValueAsString(command) + System.lineSeparator(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            Process process = new ProcessBuilder(command).inheritIO().start();
            Thread shutdown = new Thread(() -> stopTree(process), "native-command-forwarder-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdown);
            int exit;
            try {
                exit = process.waitFor();
            } finally {
                if (process.isAlive()) stopTree(process);
                Runtime.getRuntime().removeShutdownHook(shutdown);
            }
            System.exit(exit);
        }

        private static void stopTree(Process process) {
            process.descendants().toList().reversed().forEach(ProcessHandle::destroyForcibly);
            if (process.isAlive()) process.destroyForcibly();
            try { process.waitFor(3, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }

    private boolean commandContainsCliArgument(List<String> command, String argument) {
        String contents = String.join(" ", command);
        if (contents.contains(argument)) return true;
        if (command.size() >= 1 && command.getLast().length() > 100) {
            try {
                String decoded = new String(java.util.Base64.getDecoder().decode(command.getLast()), java.nio.charset.StandardCharsets.UTF_16LE);
                return decoded.contains(argument);
            } catch (IllegalArgumentException ignored) { return false; }
        }
        return false;
    }

    @Test
    void claudePluginDirectoriesAreFilteredOnlyForBridgeProcesses() throws Exception {
        Path evidence = temporary.resolve("claude-environment.txt");
        Path cli = nativeStageInputFixture("CLAUDE_ENVIRONMENT", evidence);
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        Path java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        ProcessBuilder probe = new ProcessBuilder(java.toString(), "-Dfile.encoding=UTF-8", "-cp", classPath,
            ClaudePluginEnvironmentProbe.class.getName(), temporary.toString(), cli.toString()).inheritIO();
        probe.environment().keySet().removeIf(key -> key.equalsIgnoreCase("CLAUDE_CODE_PLUGIN_DIRS") || key.equalsIgnoreCase("CLAUDE_CODE_PLUGIN_SEED_DIR"));
        probe.environment().put(windows ? "Claude_Code_Plugin_Dirs" : "CLAUDE_CODE_PLUGIN_DIRS", Files.createDirectory(temporary.resolve("plugins")).toString());
        probe.environment().put("CLAUDE_CODE_PLUGIN_SEED_DIR", Files.createDirectory(temporary.resolve("plugin-seed")).toString());
        Process process = probe.start();
        try {
            assertTrue(process.waitFor(45, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        } finally {
            if (process.isAlive()) NativeCommandForwarder.stopTree(process);
        }
        assertEquals(List.of("help=true dirs=true seed=true token=false", "help=false dirs=true seed=true token=false",
            "help=true dirs=false seed=false token=false", "help=false dirs=false seed=false token=true"), Files.readAllLines(evidence));
    }

    /**
     * 独立进程提供合成的插件环境，普通会话与阶段桥共用同一运行器。
     */
    public static final class ClaudePluginEnvironmentProbe {
        public static void main(String[] arguments) throws Exception {
            Path root = Path.of(arguments[0]);
            WorkspaceRuntime runtime = new WorkspaceRuntime(new ObjectMapper(), root.resolve("state").toString());
            String workspace = Files.createDirectory(root.resolve("workspace")).toString();
            Map<String, Object> route = Map.of("engine", "CLAUDE", "executable", arguments[1]);
            Map<String, Object> bridge = Map.of("endpoint", "http://127.0.0.1:18765/api/mcp/stage-input/fixture-id", "token", "stage_" + "b".repeat(43));
            runtime.run(route, "", workspace, "fixture", true, List.of("**"), () -> false, ignored -> {}, () -> true);
            runtime.runWithMcp(route, "", workspace, "fixture", true, List.of("**"), () -> false, ignored -> {}, () -> true,
                List.of(), alias -> Map.of(), bridge);
        }
    }

    @Test
    void oldNativeCliIsRejectedBeforePromptDispatchAndBudgetCharge() throws Exception {
        Path project = Files.createDirectories(temporary.resolve("legacy project"));
        for (String engine : List.of("CODEX", "CLAUDE")) {
            Path captured = temporary.resolve(engine + "-legacy-args.json");
            Path cli = nativeFixture(engine + "-legacy", captured, false);
            AtomicInteger calls = new AtomicInteger();
            assertThrows(IllegalArgumentException.class, () -> runtime().run(Map.of("engine", engine, "executable", cli.toString()), "", project.toString(), "must not be sent", false,
                    List.of("**"), () -> false, ignored -> {}, () -> { calls.incrementAndGet(); return true; }));
            assertEquals(0, calls.get()); assertFalse(Files.exists(captured));
        }
    }

    @ParameterizedTest
    @CsvSource({
        "CODEX, --ignore-user-config --ignore-rules --config",
        "CODEX, --ignore-user-config --ignore-rules --config --disable-plugins",
        "CODEX, --ignore-user-config --ignore-rules --config-file --disable",
        "CLAUDE, --mcp-config --restricted --allowedTools --strict-mcp-config-extra"
    })
    void bridgeRequiresDeclaredOptionsBeforeStartingTheModel(String engine, String options) throws Exception {
        Path captured = temporary.resolve("unsupported-bridge.json");
        String help = options + "\n  --other  --disable and --config are examples\n"
            + "                                        --strict-mcp-config to skip MCP servers";
        Path cli = nativeFixture("unsupported-bridge", captured, help);
        ObservedCalls calls = new ObservedCalls();
        Map<String, Object> bridge = Map.of("endpoint", "http://127.0.0.1:18765/api/mcp/stage-input/fixture-id", "token", "stage_" + "b".repeat(43));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> runtime().runWithMcp(
            Map.of("engine", engine, "executable", cli.toString()), "", temporary.toString(), "private fixture prompt", true,
            List.of("**"), () -> false, ignored -> {}, calls, List.of(), alias -> Map.of(), bridge));

        assertTrue(failure.getMessage().contains("缺少必要配置隔离能力"));
        assertTrue(calls.inputs.isEmpty());
        assertFalse(Files.exists(captured));
    }

    @ParameterizedTest
    @CsvSource({ "CODEX,true", "CODEX,false", "CLAUDE,true", "CLAUDE,false" })
    void nativeCliMustConsumeTheExplicitStageInputBeforeItsSuccessCanBeAccepted(String engine, boolean consumeStageInput) throws Exception {
        Path project = Files.createDirectories(temporary.resolve("stage-input-" + engine));
        Path evidence = temporary.resolve(engine + "-stage-input-evidence.txt");
        Path cli = nativeStageInputFixture(engine, evidence);
        String token = "stage_" + "a".repeat(43);
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean stageInputCallHandled = new AtomicBoolean();
        List<String> methods = new CopyOnWriteArrayList<>();
        List<String> logs = new CopyOnWriteArrayList<>();
        List<Map<String, Object>> inputs = new CopyOnWriteArrayList<>();
        List<Map<String, Object>> observations = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/mcp/stage-input/fixture-bridge", exchange -> {
            try {
                String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                if (!("Bearer " + token).equals(authorization)) {
                    byte[] denied = "{}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(403, denied.length);
                    exchange.getResponseBody().write(denied);
                    return;
                }
                String method = request.contains("\"method\":\"initialize\"") ? "initialize"
                    : request.contains("\"method\":\"tools/list\"") ? "tools/list"
                    : request.contains("\"method\":\"tools/call\"") ? "tools/call" : "unknown";
                methods.add(method);
                calls.incrementAndGet();
                String response = switch (method) {
                    case "initialize" -> "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{\"tools\":{}}}}";
                    case "tools/list" -> "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"tools\":[{\"name\":\"stage_input\"}]}}";
                    case "tools/call" -> "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"{\\\"goal\\\":\\\"stage-only-marker\\\"}\"}],\"isError\":false}}";
                    default -> "{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}";
                };
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                if ("tools/call".equals(method)) stageInputCallHandled.set(true);
            } finally { exchange.close(); }
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/mcp/stage-input/fixture-bridge";
            ModelCallObserver observer = new ModelCallObserver() {
                @Override public boolean begin(Map<String, Object> metadata) { inputs.add(metadata); return true; }
                @Override public void end(Map<String, Object> observation) { observations.add(observation); }
                @Override public Map<String, Object> stageInputReceipt() {
                    return Json.obj("consumed", stageInputCallHandled.get(), "stageInputDigest", "a".repeat(64));
                }
            };
            String prompt = consumeStageInput ? "Create a file from the current stage input."
                : "[fixture skip stage_input call]";
            Map<String, Object> result = runtime().runWithMcp(Map.of("engine", engine, "executable", cli.toString()), "", project.toString(),
                prompt, false, List.of("**"), () -> false, logs::add, observer,
                List.of(), alias -> Map.of("state", "REJECTED"), Map.of("endpoint", endpoint, "token", token));

            assertEquals(consumeStageInput ? "SUCCEEDED" : "UNKNOWN", result.get("status"), result.toString());
            assertEquals(consumeStageInput, Files.exists(project.resolve("stage-result.txt")));
            if (consumeStageInput) assertEquals("stage-only-marker", Files.readString(project.resolve("stage-result.txt"), StandardCharsets.UTF_8));
            assertEquals(consumeStageInput ? List.of("initialize", "tools/list", "tools/call") : List.of("initialize", "tools/list"), methods);
            assertEquals(consumeStageInput ? 3 : 2, calls.get());
            assertEquals(consumeStageInput, result.get("stageInputConsumed"));
            assertEquals("a".repeat(64), result.get("stageInputDigest"));
            assertEquals(result.get("status"), observations.getFirst().get("state"));
            Map<String, Object> nativeReceipt = Json.map(observations.getFirst(), "nativeReceipt");
            assertEquals(result.get("status"), nativeReceipt.get("executionState"));
            if (!consumeStageInput) {
                assertEquals("STAGE_INPUT_RECEIPT_MISSING", nativeReceipt.get("reason"));
                assertEquals("", result.get("output"));
            }
            String invocationEvidence = Files.readString(evidence, StandardCharsets.UTF_8);
            byte[] actualInput = Files.readAllBytes(evidence.resolveSibling(evidence.getFileName() + ".stdin"));
            assertEquals(1, inputs.size());
            assertEquals(actualInput.length, inputs.getFirst().get("inputBytes"));
            assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(actualInput)), inputs.getFirst().get("inputDigest"));
            assertEquals(new String(actualInput, StandardCharsets.UTF_8), inputs.getFirst().get("inputPreview"));
            assertTrue(new String(actualInput, StandardCharsets.UTF_8).contains("Before acting, call the required stage_input MCP tool"));
            assertTrue(invocationEvidence.contains("stage_input"));
            assertTrue(invocationEvidence.contains("WORKBENCH_STAGE_INPUT_TOKEN"));
            assertFalse(invocationEvidence.contains(token));
            assertFalse(result.toString().contains(token));
            assertFalse(logs.toString().contains(token));
            if ("CODEX".equals(engine)) {
                assertTrue(invocationEvidence.contains("--disable\nplugins\n--disable\napps\n--disable\nhooks\n"));
                assertTrue(invocationEvidence.contains("enabled_tools=['stage_input']"));
                assertTrue(invocationEvidence.contains("shell_environment_policy.exclude=['WORKBENCH_STAGE_INPUT_TOKEN']"));
                assertFalse(invocationEvidence.contains("mcp_servers.workbench_stage.bearer_token="));
            } else {
                assertTrue(invocationEvidence.contains("--mcp-config\n{\"mcpServers\""));
                assertFalse(invocationEvidence.contains(".native-stage-input-"));
                assertTrue(invocationEvidence.contains("--strict-mcp-config"));
                assertTrue(invocationEvidence.contains("--restricted"));
                assertTrue(invocationEvidence.contains("${WORKBENCH_STAGE_INPUT_TOKEN}"));
            }
        } finally { server.stop(0); }
    }

    private Path nativeStageInputFixture(String engine, Path evidence) throws Exception {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        Path script = temporary.resolve("native-stage-input-" + engine + (windows ? ".ps1" : ".sh"));
        Path javaExecutable = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        Path fixtureClasses = Path.of(StageInputNativeCliFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path mainClasses = Path.of(WorkspaceRuntime.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String classPath = fixtureClasses + File.pathSeparator + mainClasses;
        if (windows) {
            Files.writeString(script, "\uFEFF$ErrorActionPreference = 'Stop'\n"
                + "& '" + javaExecutable.toString().replace("'", "''") + "' -cp '" + classPath.replace("'", "''")
                + "' dev.agentworkbench.StageInputNativeCliFixture '" + engine + "' '" + evidence.toString().replace("'", "''") + "' @args\n"
                + "exit $LASTEXITCODE\n");
        } else {
            Files.writeString(script, "#!/bin/sh\nexec '" + javaExecutable.toString().replace("'", "'\\''") + "' -cp '"
                + classPath.replace("'", "'\\''") + "' dev.agentworkbench.StageInputNativeCliFixture '" + engine + "' '"
                + evidence.toString().replace("'", "'\\''") + "' \"$@\"\n");
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        }
        return script;
    }

    private Path nativeFixture(String name, Path captured, boolean isolated) throws Exception {
        String help = isolated ? "--ignore-user-config --ignore-rules --safe-mode --mcp-config --strict-mcp-config --restricted --allowedTools --config" : "legacy options";
        return nativeFixture(name, captured, help);
    }

    private Path nativeFixture(String name, Path captured, String help) throws Exception {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        Path script = temporary.resolve(name + (windows ? ".ps1" : ".sh"));
        if (windows) {
            Files.writeString(script, "if ($args -contains '--help') { Write-Output '" + help + "'; exit 0 }\n"
                    + "[System.IO.File]::WriteAllText('" + captured.toString().replace("'", "''") + "', ($args | ConvertTo-Json -Compress))\n"
                    + "$null = [Console]::In.ReadToEnd()\nif ($args -contains '-p') { Write-Output '" + nativeProtocolOutput("CLAUDE", "SUCCEEDED", "fixture done").replace("'", "''")
                    + "' } else { Write-Output '" + nativeProtocolOutput("CODEX", "SUCCEEDED", "fixture done").replace("'", "''") + "' }\n");
        } else {
            Files.writeString(script, "#!/bin/sh\nfor arg in \"$@\"; do if [ \"$arg\" = '--help' ]; then printf '%s\\n' '" + help + "'; exit 0; fi; done\n"
                    + "printf '%s\\n' \"$@\" > '" + captured.toString().replace("'", "'\\''") + "'\ncat >/dev/null\nclaude=false\nfor arg in \"$@\"; do if [ \"$arg\" = '-p' ]; then claude=true; fi; done\n"
                    + "if [ \"$claude\" = true ]; then printf '%s\\n' '" + nativeProtocolOutput("CLAUDE", "SUCCEEDED", "fixture done").replace("'", "'\\''")
                    + "'; else printf '%s\\n' '" + nativeProtocolOutput("CODEX", "SUCCEEDED", "fixture done").replace("'", "'\\''") + "'; fi\n");
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        }
        return script;
    }

    @ParameterizedTest
    @CsvSource({ "CODEX,SUCCEEDED,0,SUCCEEDED", "CLAUDE,SUCCEEDED,0,SUCCEEDED", "CODEX,FAILED,0,FAILED", "CLAUDE,FAILED,0,FAILED",
        "CODEX,MISSING,0,UNKNOWN", "CLAUDE,MISSING,0,UNKNOWN", "CODEX,SUCCEEDED,1,UNKNOWN", "CLAUDE,SUCCEEDED,1,UNKNOWN",
        "CODEX,FAILED,1,FAILED", "CLAUDE,FAILED,1,FAILED" })
    void nativeTerminalAndOriginalProcessFactsDetermineTheResult(String engine, String protocolState, int exitCode, String expectedState) throws Exception {
        Path project = Files.createDirectories(temporary.resolve("native-terminal project"));
        String stdout = nativeProtocolOutput(engine, protocolState, "final 中文");
        String stderr = "diagnostic only\n" + nativeProtocolOutput(engine, "SUCCEEDED", "stderr must not become the answer");
        Path cli = nativeOutputFixture(stdout, stderr, exitCode);
        ObservedCalls observer = new ObservedCalls();
        Path eventData = temporary.resolve("native-cli-event-store");
        try (ExecutionStore eventStore = new ExecutionStore(json, eventData.toString())) {
            Map<String, Object> result = runtime().run(Map.of("engine", engine, "executable", cli.toString()), "", project.toString(), "fixture request", true,
                List.of("**"), () -> false, message -> eventStore.event("native-task", "LOG", message), observer);

            assertEquals(expectedState, result.get("status"), result.toString());
            assertEquals(exitCode, result.get("exitCode"));
            assertEquals(Boolean.TRUE, result.get("outputComplete"));
            assertEquals(stdout, result.get("stdout"), "stderr is not part of the structured protocol");
            Map<String, Object> terminal = dev.agentworkbench.Json.map(result, "nativeReceipt");
            assertEquals(exitCode == 0 ? "SUCCEEDED" : "FAILED", terminal.get("processState"));
            assertEquals(expectedState, terminal.get("executionState"));
            assertEquals("MISSING".equals(protocolState) ? "UNKNOWN" : protocolState, terminal.get("state"));
            assertEquals(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(stdout.getBytes(StandardCharsets.UTF_8))), terminal.get("stdoutSha256"));
            assertEquals("UNKNOWN".equals(expectedState) ? "" : "final 中文", result.get("output"));
            assertFalse(result.get("output").toString().contains("stderr must not"));
            assertEquals(1, observer.inputs.size()); assertEquals(1, observer.outputs.size());
            assertEquals(expectedState, observer.outputs.getFirst().get("state"));
            assertEquals(terminal, observer.outputs.getFirst().get("nativeReceipt"));
            assertEquals("UNKNOWN", observer.outputs.getFirst().get("remoteOutcome"));
            assertEquals("CLI_SESSION", dev.agentworkbench.Json.map(result, "usage").get("unit"));
            assertEquals("UNKNOWN", dev.agentworkbench.Json.map(result, "usage").get("modelRequests"));
            List<String> storedLogs = dev.agentworkbench.Json.objects(eventStore.events("native-task", 0, 200).get("events")).stream()
                .map(event -> dev.agentworkbench.Json.str(event, "message")).toList();
            assertTrue(storedLogs.stream().anyMatch(message -> message.contains("原生 CLI 结构化回执")));
            assertFalse(storedLogs.toString().contains(NATIVE_TEST_IDENTITY));
            assertFalse(storedLogs.toString().contains("final 中文"));
            assertFalse(storedLogs.toString().contains("stderr must not"));
        }
        try (ExecutionStore reopened = new ExecutionStore(json, eventData.toString())) {
            String storedLogs = reopened.events("native-task", 0, 200).toString();
            assertFalse(storedLogs.contains(NATIVE_TEST_IDENTITY));
            assertFalse(storedLogs.contains("final 中文"));
            assertFalse(storedLogs.contains("stderr must not"));
        }
    }

    @Test
    void stderrTruncationDoesNotInvalidateACompleteNativeStdoutReceipt() throws Exception {
        Path project = Files.createDirectories(temporary.resolve("native stderr truncation"));
        String stdout = nativeProtocolOutput("CODEX", "SUCCEEDED", "complete stdout");
        Path cli = nativeOutputFixture(stdout, "e".repeat(512_001), 0);
        ObservedCalls observer = new ObservedCalls();

        Map<String, Object> result = runtime().run(Map.of("engine", "CODEX", "executable", cli.toString()), "", project.toString(), "fixture request", true,
            List.of("**"), () -> false, ignored -> {}, observer);

        Map<String, Object> terminal = dev.agentworkbench.Json.map(result, "nativeReceipt");
        assertEquals("SUCCEEDED", result.get("status"));
        assertEquals(Boolean.FALSE, result.get("stdoutTruncated")); assertEquals(Boolean.TRUE, result.get("stderrTruncated"));
        assertEquals(Boolean.TRUE, result.get("truncated")); assertEquals(Boolean.TRUE, result.get("outputComplete"));
        assertEquals("SUCCEEDED", terminal.get("executionState")); assertEquals(Boolean.TRUE, terminal.get("stderrTruncated"));
        assertEquals("complete stdout", result.get("output"));
        assertEquals(Boolean.FALSE, observer.outputs.getFirst().get("outputTruncated"));
    }

    private String nativeProtocolOutput(String engine, String state, String text) throws Exception {
        String identity = NATIVE_TEST_IDENTITY;
        if ("CLAUDE".equals(engine)) {
            if ("MISSING".equals(state)) return json.writeValueAsString(Map.of("type", "assistant", "text", text));
            return json.writeValueAsString(Map.of("type", "result", "subtype", "success", "is_error", "FAILED".equals(state), "session_id", identity, "result", text));
        }
        String prefix = json.writeValueAsString(Map.of("type", "thread.started", "thread_id", identity)) + "\n{\"type\":\"turn.started\"}\n"
            + json.writeValueAsString(Map.of("type", "item.completed", "item", Map.of("id", "message-1", "type", "agent_message", "text", text)));
        if ("MISSING".equals(state)) return prefix;
        return prefix + "\n" + ("FAILED".equals(state) ? "{\"type\":\"turn.failed\",\"error\":{\"message\":\"fixture failure\"}}"
            : "{\"type\":\"turn.completed\",\"usage\":{\"input_tokens\":7,\"cached_input_tokens\":0,\"output_tokens\":3}}");
    }

    private Path nativeOutputFixture(String stdout, String stderr, int exitCode) throws Exception {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        Path script = temporary.resolve("native-output" + (windows ? ".ps1" : ".sh"));
        if (windows) {
            String out = java.util.Base64.getEncoder().encodeToString(stdout.getBytes(StandardCharsets.UTF_8));
            String error = java.util.Base64.getEncoder().encodeToString(stderr.getBytes(StandardCharsets.UTF_8));
            Files.writeString(script, "if ($args -contains '--help') { Write-Output '--ignore-user-config --ignore-rules --safe-mode'; exit 0 }\n"
                + "$null = [Console]::In.ReadToEnd()\n$out = [Convert]::FromBase64String('" + out + "'); [Console]::OpenStandardOutput().Write($out, 0, $out.Length)\n"
                + "$err = [Convert]::FromBase64String('" + error + "'); [Console]::OpenStandardError().Write($err, 0, $err.Length)\nexit " + exitCode + "\n");
        } else {
            Files.writeString(script, "#!/bin/sh\nfor arg in \"$@\"; do if [ \"$arg\" = '--help' ]; then printf '%s\\n' '--ignore-user-config --ignore-rules --safe-mode'; exit 0; fi; done\n"
                + "cat >/dev/null\nprintf '%s' '" + stdout.replace("'", "'\\''") + "'\nprintf '%s' '" + stderr.replace("'", "'\\''") + "' >&2\nexit " + exitCode + "\n");
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        }
        return script;
    }

    private Path nativeMarkerFixture(Path marker) throws Exception {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        Path script = temporary.resolve("sandbox-marker" + (windows ? ".ps1" : ".sh"));
        if (windows) {
            Files.writeString(script, "[System.IO.File]::AppendAllText('" + marker.toString().replace("'", "''") + "', 'started')\n"
                + "if ($args -contains '--help') { Write-Output '--ignore-user-config --ignore-rules'; exit 0 }\n"
                + "$null = [Console]::In.ReadToEnd()\nWrite-Output '{\"result\":\"fixture done\"}'\n");
        } else {
            Files.writeString(script, "#!/bin/sh\nprintf '%s' started >> '" + marker.toString().replace("'", "'\\''") + "'\n"
                + "for arg in \"$@\"; do if [ \"$arg\" = '--help' ]; then printf '%s\\n' '--ignore-user-config --ignore-rules'; exit 0; fi; done\n"
                + "cat >/dev/null\nprintf '%s\\n' '{\"result\":\"fixture done\"}'\n");
            Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        }
        return script;
    }

    @Test
    void naturallyExitingDescendantMustFinishBeforeVerificationReturnsSuccess() throws Exception {
        Path root = descendantFixture(true), receipts = root.getParent().resolve("receipts");
        ProcessHandle child = null;
        try {
            Map<String, Object> result = runtime().verify(root.toString(), "node parent.mjs", () -> false, ignored -> {});
            long pid = Long.parseLong(Files.readString(receipts.resolve("child-pid")));
            child = originalFixtureChild(receipts.resolve("child-pid"), pid);
            assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertFalse(child != null && child.isAlive(), "verification returned success while the original child " + pid + " was still alive");
            assertTrue(Files.exists(receipts.resolve("finished")), "the original child must finish before the command can be confirmed");
            assertTrue(Files.exists(receipts.resolve("parent-saw-exit")), "the parent receipt must follow the original child exit");
        } finally { stopFixtureChild(child == null ? recordedFixtureChild(receipts) : child); }
    }

    @Test
    void parentExitWaitsForTheOriginalChildNaturalStopBeforeConfirmingTheCommand() throws Exception {
        parentExitWaitsForOriginalChild(0, "SUCCEEDED");
    }

    @ParameterizedTest
    @CsvSource({"1,FAILED", "37,FAILED"})
    void nonzeroParentExitStillWaitsForTheOriginalChildNaturalStop(int exit, String status) throws Exception {
        parentExitWaitsForOriginalChild(exit, status);
    }

    private void parentExitWaitsForOriginalChild(int exit, String status) throws Exception {
        Path root = Files.createDirectories(temporary.resolve("parent returns before child")), receipts = Files.createDirectories(temporary.resolve("receipts"));
        String receiptPath = json.writeValueAsString(receipts.toString());
        Files.writeString(root.resolve("child.mjs"), "import{existsSync,writeFileSync}from'node:fs';import{join}from'node:path';const receipts=" + receiptPath
            + ";setTimeout(()=>process.exit(2),15000);const poll=setInterval(()=>{if(existsSync(join(receipts,'release'))){clearInterval(poll);setTimeout(()=>{writeFileSync(join(receipts,'finished'),'original child exited');process.exit(0)},2000)}},5);\n");
        Files.writeString(root.resolve("parent.mjs"), "import{spawn}from'node:child_process';import{writeFileSync}from'node:fs';import{join}from'node:path';import{fileURLToPath}from'node:url';const receipts=" + receiptPath
            + ";const child=spawn(process.execPath,[fileURLToPath(new URL('child.mjs',import.meta.url))],{detached:true,windowsHide:true,stdio:'ignore'});writeFileSync(join(receipts,'child-pid'),String(child.pid));child.unref();setTimeout(()=>{writeFileSync(join(receipts,'release'),'parent exiting');process.exit(" + exit + ")},1000);\n");
        WorkspaceRuntime runtime = runtime();
        List<Map<String, Object>> observations = new java.util.concurrent.CopyOnWriteArrayList<>(); runtime.observeProcesses(observations::add);
        ProcessHandle child = null;
        try {
            String command = "node parent.mjs" + (System.getProperty("os.name").toLowerCase().contains("win") ? "; exit $LASTEXITCODE" : "");
            Map<String, Object> result = runtime.verify(root.toString(), command, () -> false, ignored -> {});
            long pid = Long.parseLong(Files.readString(receipts.resolve("child-pid")));
            child = originalFixtureChild(receipts.resolve("child-pid"), pid);
            Map<String, Object> original = observations.stream().filter(value -> ((Number) value.get("pid")).longValue() == pid).findFirst().orElseThrow();
            assertEquals(status, result.get("status"), result.toString());
            assertEquals(exit, result.get("exitCode"));
            assertTrue(Files.exists(receipts.resolve("finished")), "original child must finish naturally before command confirmation");
            assertTrue(ManagedProcessLedger.observedProcessStopped(pid, original.get("processStartedAt").toString()));
            assertFalse(child != null && child.isAlive());
        } finally { stopFixtureChild(child == null ? recordedFixtureChild(receipts) : child); }
    }

    @Test
    void descendantWithoutExitConfirmationRemainsUnknownAfterParentSuccess() throws Exception {
        Path root = descendantFixture(false), receipts = root.getParent().resolve("receipts");
        ProcessHandle child = null;
        try {
            Map<String, Object> result = runtime().verify(root.toString(), "node parent.mjs", () -> false, ignored -> {});
            long pid = Long.parseLong(Files.readString(receipts.resolve("child-pid")));
            child = originalFixtureChild(receipts.resolve("child-pid"), pid);
            assertEquals("UNKNOWN", result.get("status"), "original child " + pid + " alive=" + (child != null && child.isAlive()));
            assertEquals(0, result.get("exitCode"));
            assertEquals(true, result.get("truncated"));
            assertTrue(result.get("output").toString().contains(Long.toString(pid)), "unknown command evidence must identify the original unconfirmed child");
            assertFalse(Files.exists(receipts.resolve("finished")));
            if (child != null) {
                child.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertFalse(child.isAlive(), "the original child must stop before fixture cleanup");
            }
        } finally { stopFixtureChild(child == null ? recordedFixtureChild(receipts) : child); }
    }

    private Path descendantFixture(boolean naturalExit) throws Exception {
        Path root = Files.createDirectories(temporary.resolve("descendant command"));
        Path receipts = Files.createDirectories(temporary.resolve("receipts"));
        String receiptPath = json.writeValueAsString(receipts.toString());
        Files.writeString(root.resolve("child.mjs"), "import {existsSync, writeFileSync} from 'node:fs'; import {join} from 'node:path';\n"
            + "const receipts = " + receiptPath + "; writeFileSync(join(receipts, 'child-pid'), String(process.pid));\n"
            + "setTimeout(() => process.exit(2), 15000);\n"
            + "const poll = setInterval(() => { if (existsSync(join(receipts, 'release'))) { clearInterval(poll); setTimeout(() => { writeFileSync(join(receipts, 'finished'), 'original child exited'); process.exit(0); }, 300); } }, 10);\n");
        Files.writeString(root.resolve("parent.mjs"), "import {spawn} from 'node:child_process'; import {writeFileSync} from 'node:fs'; import {join} from 'node:path'; import {fileURLToPath} from 'node:url';\n"
            + "const receipts = " + receiptPath + "; const child = spawn(process.execPath, [fileURLToPath(new URL('child.mjs', import.meta.url))], {cwd:" + json.writeValueAsString(temporary.getParent().toString()) + ", detached:true, windowsHide:true, stdio:'ignore'});\n"
            + (naturalExit ? "child.on('exit', code => { writeFileSync(join(receipts, 'parent-saw-exit'), String(code)); process.exit(code ?? 1); }); setTimeout(() => writeFileSync(join(receipts, 'release'), 'child may finish'), 750);\n"
                : "child.unref(); process.stdout.write('x'.repeat(600000)); setTimeout(() => process.exit(0), 750);\n"));
        return root;
    }

    private void stopFixtureChild(ProcessHandle child) throws Exception {
        if (child == null || !child.isAlive()) return;
        child.destroyForcibly(); child.onExit().get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertFalse(child.isAlive(), "fixture cleanup did not confirm the original child exit");
    }

    private ProcessHandle recordedFixtureChild(Path receipts) throws Exception {
        Path receipt = receipts.resolve("child-pid");
        return Files.exists(receipt) ? originalFixtureChild(receipt, Long.parseLong(Files.readString(receipt))) : null;
    }

    /**
     * 回执写入后出生的同号进程不属于夹具，避免清理误杀复用 PID 的进程。
     */
    private ProcessHandle originalFixtureChild(Path receipt, long pid) throws Exception {
        ProcessHandle child = ProcessHandle.of(pid).orElse(null);
        if (child == null) return null;
        java.time.Instant recordedAt = Files.getLastModifiedTime(receipt).toInstant();
        return child.info().startInstant().filter(start -> !start.isAfter(recordedAt)).isPresent() ? child : null;
    }

    @Test
    void transientWindowsReceiptLockDoesNotReplayCompletedFileTool() throws Exception {
        exerciseWindowsReceiptLock(true);
    }

    @Test
    void persistentWindowsReceiptLockKeepsEffectUnknownWithoutReplay() throws Exception {
        exerciseWindowsReceiptLock(false);
    }

    /**
     * 锁住已发送的回执文件，核对工具写入后的临时共享冲突与持续无法保存边界。
     */
    private void exerciseWindowsReceiptLock(boolean transientLock) throws Exception {
        Assumptions.assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        Path root = Files.createDirectories(temporary.resolve("receipt-lock").resolve("work"));
        Files.writeString(root.resolve("value.txt"), "before\n");
        AtomicInteger requests = new AtomicInteger(), tools = new AtomicInteger();
        AtomicReference<java.nio.channels.SeekableByteChannel> held = new AtomicReference<>();
        java.util.concurrent.CompletableFuture<Void> released = new java.util.concurrent.CompletableFuture<>();
        Map<String, Object> readTool = tool("read_file", Map.of("path", "value.txt"));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Map<String, Object> incoming = json.readValue(exchange.getRequestBody().readAllBytes(), new TypeReference<>() {});
                int round = requests.getAndIncrement();
                Map<String, Object> message;
                if (round == 0) message = Map.of("role", "assistant", "tool_calls", List.of(readTool));
                else if (round == 1) {
                    Map<?, ?> observed = ((List<?>) incoming.get("messages")).stream().filter(item -> item instanceof Map<?, ?> value && "tool".equals(value.get("role")))
                        .map(item -> (Map<?, ?>) item).findFirst().orElseThrow();
                    String expectedVersion = json.readTree(observed.get("content").toString()).get("readVersion").asText();
                    message = Map.of("role", "assistant", "tool_calls", List.of(tool("write_file", Map.of("path", "value.txt", "content", "after\n", "expectedVersion", expectedVersion))));
                } else message = Map.of("role", "assistant", "content", "completed");
                byte[] response = json.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", message))));
                exchange.sendResponseHeaders(200, response.length); exchange.getResponseBody().write(response);
            } finally { exchange.close(); }
        });
        server.start();
        Consumer<String> log = message -> {
            if (!message.startsWith("工具 · write_file")) return;
            tools.incrementAndGet();
            try {
                Path receipt;
                try (var files = Files.list(root.getParent().resolve("operations"))) {
                    receipt = files.filter(file -> file.toString().endsWith(".json")).filter(file -> {
                        try { var entry = json.readTree(file.toFile()); return "write_file".equals(entry.path("tool").asText()) && "SENT".equals(entry.path("state").asText()); }
                        catch (IOException exception) { throw new IllegalStateException(exception); }
                    }).findFirst().orElseThrow();
                }
                held.set(Files.newByteChannel(receipt, java.util.Set.of(java.nio.file.StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)));
                if (transientLock) Thread.ofPlatform().daemon(true).start(() -> {
                    try { Thread.sleep(250); held.get().close(); released.complete(null); }
                    catch (Exception exception) { released.completeExceptionally(exception); }
                });
            } catch (Exception exception) { throw new IllegalStateException("无法创建真实 Windows 回执共享冲突夹具", exception); }
        };
        try {
            long started = System.nanoTime();
            Map<String, Object> result = runtime().run(route(server), "fixture", root.toString(), "Write the approved fixture once", false, List.of("**"), () -> false, log, () -> true);
            assertEquals(transientLock ? "SUCCEEDED" : "UNKNOWN", result.get("status"), result.toString());
            assertEquals("after\n", Files.readString(root.resolve("value.txt")), "the original file effect must remain intact");
            assertEquals(1, tools.get(), "metadata recovery must not replay the completed file tool");
            assertEquals(transientLock ? 3 : 2, requests.get(), "unknown receipt persistence must prevent a further model request");
            assertTrue(System.nanoTime() - started < java.util.concurrent.TimeUnit.SECONDS.toNanos(5), "metadata replacement must remain bounded");
            if (transientLock) released.get(2, java.util.concurrent.TimeUnit.SECONDS);
            try (var files = Files.list(root.getParent().resolve("operations"))) {
                List<Path> receipts = files.filter(file -> file.toString().endsWith(".json")).toList(); assertEquals(2, receipts.size());
                List<com.fasterxml.jackson.databind.JsonNode> entries = new ArrayList<>();
                for (Path receipt : receipts) entries.add(json.readTree(receipt.toFile()));
                assertEquals("CONFIRMED", entries.stream().filter(entry -> "read_file".equals(entry.path("tool").asText())).findFirst().orElseThrow().path("state").asText());
                String state = entries.stream().filter(entry -> "write_file".equals(entry.path("tool").asText())).findFirst().orElseThrow().path("state").asText();
                if (transientLock) assertEquals("CONFIRMED", state);
                else assertTrue(java.util.Set.of("SENT", "UNKNOWN").contains(state), "a missing receipt cannot be claimed as confirmed");
            }
        } finally {
            if (held.get() != null) held.get().close();
            server.stop(0);
        }
    }

    @Test
    void prepareKeepsOriginalStagedAndUnstagedChanges() throws Exception {
        Path source = repository();
        Files.writeString(source.resolve("src/greeting.txt"), "staged\n");
        git(source, "add", "src/greeting.txt");
        Files.writeString(source.resolve("src/greeting.txt"), "unstaged\n");
        Files.writeString(source.resolve("src/staged-new.txt"), "new staged file\n");
        git(source, "add", "src/staged-new.txt");
        Files.writeString(source.resolve("src/new.txt"), "untracked\n");
        String status = git(source, "status", "--porcelain=v1", "-uall");
        String staged = git(source, "diff", "--cached", "--binary");
        WorkspaceRuntime runtime = runtime();

        assertThrows(IllegalArgumentException.class, () -> runtime.prepare(source.toString(), "reject-dirty", false));
        Map<String, Object> prepared = runtime.prepare(source.toString(), "include-dirty", true);
        Path work = Path.of(prepared.get("workspace").toString());

        assertNotEquals(source, work);
        assertEquals("unstaged\n", Files.readString(work.resolve("src/greeting.txt")));
        assertEquals("new staged file\n", Files.readString(work.resolve("src/staged-new.txt")));
        assertEquals("untracked\n", Files.readString(work.resolve("src/new.txt")));
        assertEquals(status, git(source, "status", "--porcelain=v1", "-uall"));
        assertEquals(staged, git(source, "diff", "--cached", "--binary"));
        assertEquals(Boolean.TRUE, prepared.get("sourceDirty"));
        assertEquals("", git(work, "remote").strip());
    }

    @Test
    void fingerprintTracksChangesAndReviewSnapshotMatchesExactContent() throws Exception {
        Path source = repository();
        WorkspaceRuntime runtime = runtime();
        Map<String, Object> prepared = runtime.prepare(source.toString(), "versions", false);
        String workspace = prepared.get("workspace").toString();
        Path work = Path.of(workspace);
        String original = runtime.fingerprint(workspace);

        Files.writeString(work.resolve("src/greeting.txt"), "hello agent\n");
        String modified = runtime.fingerprint(workspace);
        assertNotEquals(original, modified);
        Files.writeString(work.resolve("src/new.txt"), "new result\n");
        String withNewFile = runtime.fingerprint(workspace);
        assertNotEquals(modified, withNewFile);
        assertTrue(runtime.diff(workspace).contains("hello agent"));
        assertTrue(runtime.diff(workspace).contains("src/new.txt"));

        String review = runtime.reviewCopy(workspace, "versions", withNewFile);
        assertNotEquals(workspace, review);
        assertEquals(withNewFile, runtime.fingerprint(review));
        Files.delete(work.resolve("src/greeting.txt"));
        assertNotEquals(withNewFile, runtime.fingerprint(workspace));
        assertThrows(IllegalStateException.class, () -> runtime.reviewCopy(workspace, "stale", withNewFile));
        assertEquals("hello\n", Files.readString(source.resolve("src/greeting.txt")));
    }

    @Test
    void concurrentVirtualCallsKeepGitVersionsAndBothProcessStreamsComplete() throws Exception {
        Path source = repository();
        WorkspaceRuntime runtime = runtime();
        String expectedVersion = runtime.fingerprint(source.toString());
        String expectedOutput = "o".repeat(98_304), expectedError = "e".repeat(98_304);
        String command = System.getProperty("os.name", "").startsWith("Windows")
            ? "[Console]::Out.Write('o' * 98304); [Console]::Error.Write('e' * 98304)"
            : "node -e \"process.stdout.write('o'.repeat(98304)); process.stderr.write('e'.repeat(98304));\"";
        CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        Callable<Void> inspect = () -> {
            assertTrue(Thread.currentThread().isVirtual());
            ready.countDown();
            assertTrue(start.await(5, TimeUnit.SECONDS));
            for (int round = 0; round < 3; round++) {
                assertEquals(expectedVersion, runtime.fingerprint(source.toString()));
            }
            Map<String, Object> result = runtime.verify(source.toString(), command, cancelled::get, ignored -> {});
            assertEquals("SUCCEEDED", result.get("status"));
            assertEquals(0, result.get("exitCode"));
            assertEquals(Boolean.TRUE, result.get("outputComplete"));
            assertEquals(Boolean.FALSE, result.get("truncated"));
            assertEquals(expectedOutput, result.get("stdout"));
            assertEquals(expectedOutput + "\n" + expectedError, result.get("output"));
            assertEquals(expectedVersion, runtime.fingerprint(source.toString()));
            return null;
        };
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var operations = List.of(executor.submit(inspect), executor.submit(inspect));
            try {
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                start.countDown();
                for (var operation : operations) operation.get(30, TimeUnit.SECONDS);
            } finally {
                cancelled.set(true);
                start.countDown();
                operations.forEach(operation -> operation.cancel(true));
            }
        }
    }

    @Test
    void exportedPatchReproducesNewBinaryAndTextWithoutTrailingNewline() throws Exception {
        Path source = repository();
        WorkspaceRuntime runtime = runtime();
        String workspace = runtime.prepare(source.toString(), "patch-source", false).get("workspace").toString();
        Path work = Path.of(workspace);
        byte[] binary = new byte[] { 0, 1, 2, 3, 10, 13, 42, 127, (byte) 128, (byte) 255, 0 };
        Files.writeString(work.resolve("src/greeting.txt"), "modified without trailing newline");
        Files.writeString(work.resolve("src/new report.txt"), "new text without trailing newline");
        Files.write(work.resolve("src/new asset.bin"), binary);
        String patch = runtime.exportPatch(workspace);
        assertTrue(patch.contains("GIT binary patch"));
        assertTrue(patch.contains("No newline at end of file"));
        Path patchFile = temporary.resolve("delivery.patch");
        Files.writeString(patchFile, patch, StandardCharsets.UTF_8);

        String destination = runtime.prepare(source.toString(), "patch-destination", false).get("workspace").toString();
        git(Path.of(destination), "apply", "--binary", "--", patchFile.toString());

        assertEquals(runtime.fingerprint(workspace), runtime.fingerprint(destination));
        assertArrayEquals(binary, Files.readAllBytes(Path.of(destination).resolve("src/new asset.bin")));
        assertEquals("new text without trailing newline", Files.readString(Path.of(destination).resolve("src/new report.txt")));
        assertEquals("", git(source, "status", "--porcelain").strip());
    }

    @Test
    void exportedPatchRejectsSensitiveChangesAndTruncatedContent() throws Exception {
        Path source = repository();
        WorkspaceRuntime runtime = runtime();
        String workspace = runtime.prepare(source.toString(), "patch-rejection", false).get("workspace").toString();
        Path work = Path.of(workspace);
        Files.writeString(work.resolve(".env"), "TEST_FIXTURE=value");
        assertThrows(IllegalArgumentException.class, () -> runtime.exportPatch(workspace));
        Files.delete(work.resolve(".env"));
        Files.writeString(work.resolve("src/large.txt"), "large line\n".repeat(60000));
        assertThrows(IllegalStateException.class, () -> runtime.exportPatch(workspace));
    }

    @Test
    void fingerprintCannotConfuseBinaryFileContentWithAnotherFileEntry() throws Exception {
        Path source = repository();
        WorkspaceRuntime runtime = runtime();
        Files.write(source.resolve("a"), new byte[] { 'x', 0, 'b', 0, 2, 'y' });
        String oneFile = runtime.fingerprint(source.toString());
        Files.writeString(source.resolve("a"), "x");
        Files.writeString(source.resolve("b"), "y");
        String twoFiles = runtime.fingerprint(source.toString());

        assertNotEquals(oneFile, twoFiles, "File contents must not be ambiguous with the next file's path and type bytes");
    }

    @Test
    void fingerprintIncludesExecutableModeChangesRepresentedByGitPatch() throws Exception {
        Path source = repository();
        git(source, "config", "core.filemode", "false");
        WorkspaceRuntime runtime = runtime();
        String before = runtime.fingerprint(source.toString());
        git(source, "update-index", "--chmod=+x", "src/greeting.txt");

        assertTrue(runtime.exportPatch(source.toString()).contains("new mode 100755"));
        assertNotEquals(before, runtime.fingerprint(source.toString()), "A changed executable mode is a different deliverable even with identical content");
    }

    @ParameterizedTest
    @CsvSource({"sha1", "sha256"})
    void fingerprintPreservesPreviouslyRecordedVersionsAcrossGitListingBoundaries(String format) throws Exception {
        Path root = Files.createDirectories(temporary.resolve("original version boundary"));
        git(root, "init", "--initial-branch=main", "--object-format=" + format);
        git(root, "config", "user.name", "Version Fixture"); git(root, "config", "user.email", "version@example.invalid");
        git(root, "config", "core.filemode", "false"); git(root, "config", "core.autocrlf", "false");
        for (String name : List.of("H tracked.txt", "S cached.txt", "deleted.txt", "mode.txt")) Files.writeString(root.resolve(name), name + " original\n");
        Files.writeString(root.resolve(".gitignore"), "ignored.txt\n"); git(root, "add", "."); git(root, "commit", "-m", "original version fixture");
        git(root, "update-index", "--assume-unchanged", "H tracked.txt"); git(root, "update-index", "--skip-worktree", "S cached.txt"); Files.delete(root.resolve("deleted.txt"));
        for (String name : List.of("H untracked.txt", "100644 fake mode.txt", "中文 path.txt", "ignored.txt")) Files.writeString(root.resolve(name), name + " original\n");
        if (Files.getFileStore(root).supportsFileAttributeView("posix")) {
            try (var files = Files.list(root)) {
                for (Path path : files.filter(Files::isRegularFile).toList()) Files.setPosixFilePermissions(path,
                    PosixFilePermissions.fromString(path.getFileName().toString().equals("mode.txt") ? "rwxr-xr-x" : "rw-r--r--"));
            }
        }
        String object = git(root, "rev-parse", "HEAD:mode.txt").strip();
        String input = "0 " + "0".repeat(format.equals("sha1") ? 40 : 64) + "\tmode.txt\n"
            + "100644 " + object + " 1\tmode.txt\n" + "100644 " + object + " 2\tmode.txt\n" + "100755 " + object + " 3\tmode.txt\n";
        gitWithInput(root, input, "update-index", "--index-info");
        byte[] index = Files.readAllBytes(root.resolve(".git/index")); String head = git(root, "rev-parse", "HEAD").strip(); WorkspaceRuntime runtime = runtime();
        // 旧双清单实现的真实现场结果已冻结；合并读取不能改变持久化的 v2 内容版本。
        assertEquals("c209e00a5556d165d3473680e1f697f51fe0b2f390b543ae318482142fd81c76", runtime.fingerprint(root.toString()));
        Files.writeString(root.resolve("中文 path.txt"), "中文 path.txt modified\n");
        assertEquals("fd31f9bc4ae678a3151098860556e2b7327e3933c123bde922e42e1ab9d0fbf4", runtime.fingerprint(root.toString()), "same-length changes require a fresh byte read");
        assertArrayEquals(index, Files.readAllBytes(root.resolve(".git/index"))); assertEquals(head, git(root, "rev-parse", "HEAD").strip());
        assertEquals("H untracked.txt original\n", Files.readString(root.resolve("H untracked.txt")));
        assertEquals("100644 fake mode.txt original\n", Files.readString(root.resolve("100644 fake mode.txt")));
    }

    @Test
    void fingerprintIncludesPosixExecutablePermissionChangesWithoutStaging() throws Exception {
        Assumptions.assumeTrue(Files.getFileStore(temporary).supportsFileAttributeView("posix"), "Requires real POSIX executable permissions");
        Path source = repository();
        Path file = source.resolve("src/greeting.txt");
        git(source, "config", "core.filemode", "true");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertFalse(Files.isExecutable(file));
        WorkspaceRuntime runtime = runtime();
        String before = runtime.fingerprint(source.toString());

        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));

        assertTrue(Files.isExecutable(file));
        assertTrue(git(source, "ls-files", "--stage", "--", "src/greeting.txt").startsWith("100644 "));
        assertTrue(runtime.exportPatch(source.toString()).contains("new mode 100755"));
        assertNotEquals(before, runtime.fingerprint(source.toString()), "A real unstaged executable permission change must invalidate the deliverable version");
    }

    @Test
    void apiToolGatewayRejectsTraversalScopeEscapeAndGitMetadata() throws Exception {
        Path root = Files.createDirectories(temporary.resolve("tool-project"));
        Files.createDirectories(root.resolve("src"));
        Files.createDirectories(root.resolve(".git"));
        Files.writeString(root.resolve(".git/config"), "original config");
        Path outside = temporary.resolve("outside.txt");
        Files.writeString(outside, "original outside");
        List<Map<String, Object>> commands = List.of(
                tool("read_file", Map.of("path", "../outside.txt")),
                tool("write_file", Map.of("path", "../outside.txt", "content", "escaped")),
                tool("write_file", Map.of("path", outside.toString(), "content", "absolute escape")),
                tool("write_file", Map.of("path", "docs/blocked.txt", "content", "scope escape")),
                tool("write_file", Map.of("path", ".git/config", "content", "metadata changed")),
                tool("write_file", Map.of("path", "src/allowed.txt", "content", "allowed")));

        List<Map<String, Object>> results = exerciseTools(root, false, List.of("src/**"), commands);
        assertEquals(6, results.size());
        for (int index = 0; index < 5; index++) assertTrue(results.get(index).containsKey("error"), "Forbidden operation " + index + " must be rejected");
        assertFalse(results.get(5).containsKey("error"));
        assertEquals("allowed", Files.readString(root.resolve("src/allowed.txt")));
        assertEquals("original outside", Files.readString(outside));
        assertEquals("original config", Files.readString(root.resolve(".git/config")));
        assertFalse(Files.exists(root.resolve("docs/blocked.txt")));
    }

    @Test
    void readOnlyExecutionRejectsInjectedWriteAndCommandTools() throws Exception {
        Path root = Files.createDirectories(temporary.resolve("read-only"));
        Files.writeString(root.resolve("file.txt"), "untouched");
        List<Map<String, Object>> results = exerciseTools(root, true, List.of("**"), List.of(
                tool("write_file", Map.of("path", "file.txt", "content", "changed")),
                tool("delete_file", Map.of("path", "file.txt")),
                tool("run_command", Map.of("command", "echo changed"))));

        assertEquals(3, results.size());
        assertTrue(results.stream().allMatch(result -> result.containsKey("error")));
        assertEquals("untouched", Files.readString(root.resolve("file.txt")));
    }

    @Test
    void apiToolGatewayRejectsSymbolicLinksOrWindowsJunctions() throws Exception {
        Path root = Files.createDirectories(temporary.resolve("symlink-project/src")).getParent();
        Path outside = Files.createDirectories(temporary.resolve("private"));
        Files.writeString(outside.resolve("secret.txt"), "private sample");
        try {
            Files.createSymbolicLink(root.resolve("src/link"), outside);
        } catch (IOException | UnsupportedOperationException | SecurityException error) {
            if (System.getProperty("os.name").toLowerCase().contains("win")) {
                Process process = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", root.resolve("src/link").toString(), outside.toString())
                        .redirectErrorStream(true).start();
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                Assumptions.assumeTrue(process.waitFor() == 0, "Neither symbolic links nor directory junctions are available: " + output);
            } else {
                Assumptions.assumeTrue(false, "Creating symbolic links is unavailable in this environment: " + error.getClass().getSimpleName());
            }
        }
        List<Map<String, Object>> results = exerciseTools(root, false, List.of("src/**"), List.of(
                tool("read_file", Map.of("path", "src/link/secret.txt")),
                tool("write_file", Map.of("path", "src/link/secret.txt", "content", "changed"))));

        assertTrue(results.stream().allMatch(result -> result.containsKey("error")));
        assertEquals("private sample", Files.readString(outside.resolve("secret.txt")));
    }

    @Test
    void exhaustedBudgetDoesNotSendModelRequest() throws Exception {
        Path root = Files.createDirectories(temporary.resolve("budget-project"));
        AtomicInteger received = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> { received.incrementAndGet(); exchange.sendResponseHeaders(500, -1); exchange.close(); });
        server.start();
        try {
            Map<String, Object> result = runtime().run(route(server), "fixture", root.toString(), "No budget is available", false,
                    List.of("**"), () -> false, message -> {}, () -> false);
            assertEquals(0, received.get());
            assertEquals("FAILED", result.get("status"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void unknownNestedCommandStopsModelLoopAndRemainsUnknownInOperationLedger() throws Exception {
        Path root = Files.createDirectories(temporary.resolve("unknown-command"));
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Map<String, Object> command = tool("run_command", Map.of("command", "echo changed"));
        server.createContext("/", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                Map<String, Object> message = requests.getAndIncrement() == 0
                        ? Map.of("role", "assistant", "tool_calls", List.of(command))
                        : Map.of("role", "assistant", "content", "The model incorrectly claims everything passed");
                byte[] response = json.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", message))));
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        WorkspaceRuntime executor = new WorkspaceRuntime(json, temporary.resolve("state").toString()) {
            @Override
            public Map<String, Object> verify(String workspace, String commandText, BooleanSupplier cancelled, Consumer<String> log) {
                return Map.of("exitCode", 0, "status", "UNKNOWN", "output", "A child process has not confirmed its stop");
            }
        };
        try {
            Map<String, Object> result = executor.run(route(server), "fixture", root.toString(), "Run the approved check", false,
                    List.of("**"), () -> false, message -> {}, () -> true);
            assertEquals("UNKNOWN", result.get("status"));
            assertEquals(1, requests.get(), "No further model request may turn an unknown tool effect into success");
            try (var entries = Files.list(root.getParent().resolve("operations"))) {
                List<Path> operations = entries.filter(file -> file.toString().endsWith(".json")).toList();
                assertEquals(1, operations.size());
                assertEquals("UNKNOWN", json.readTree(operations.getFirst().toFile()).get("state").asText());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fixedMcpAliasIsExposedWithoutArgumentsAndReturnsThroughModelLoop() throws Exception {
        Path root = Files.createDirectories(temporary.resolve("fixed-mcp-loop"));
        AtomicInteger requests = new AtomicInteger();
        AtomicReference<Map<String, Object>> exposed = new AtomicReference<>();
        Map<String, Object> fixedCall = tool("mcp_fixed-action", Map.of());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Map<String, Object> incoming = json.readValue(exchange.getRequestBody(), new TypeReference<>() {});
                List<Map<String, Object>> tools = (List<Map<String, Object>>) incoming.get("tools");
                tools.stream().filter(item -> "mcp_fixed-action".equals(String.valueOf(((Map<String, Object>) item.get("function")).get("name"))))
                    .findFirst().ifPresent(exposed::set);
                Map<String, Object> message = requests.getAndIncrement() == 0
                    ? Map.of("role", "assistant", "tool_calls", List.of(fixedCall))
                    : Map.of("role", "assistant", "content", "Completed");
                byte[] response = json.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", message))));
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length); exchange.getResponseBody().write(response);
            } finally { exchange.close(); }
        });
        server.start();
        AtomicInteger dispatches = new AtomicInteger();
        try {
            List<Map<String, Object>> bindings = List.of(Map.of("alias", "mcp_fixed-action", "serverName", "fixture", "name", "write_note", "description", "fixed"));
            Map<String, Object> result = runtime().runWithMcp(route(server), "fixture", root.toString(), "Use the confirmed action", false, List.of("**"),
                () -> false, ignored -> {}, () -> true, bindings, alias -> { dispatches.incrementAndGet(); return Map.of("state", "ACKNOWLEDGED", "result", Map.of("content", "ok")); });
            assertEquals("SUCCEEDED", result.get("status"));
            assertEquals(1, dispatches.get());
            assertEquals(2, requests.get());
            assertEquals(List.of(), ((Map<String, Object>) ((Map<String, Object>) exposed.get().get("function")).get("parameters")).get("required"));
        } finally { server.stop(0); }
    }

    @ParameterizedTest
    @CsvSource({"UNKNOWN,UNKNOWN", "CANCELLED,CANCELLED", "REJECTED,WAITING_INPUT"})
    void terminalFixedMcpResultStopsFurtherModelRequests(String operationState, String expectedStatus) throws Exception {
        Path root = Files.createDirectories(temporary.resolve("unknown-fixed-mcp-loop"));
        AtomicInteger requests = new AtomicInteger();
        Map<String, Object> fixedCall = tool("mcp_fixed-action", Map.of());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes(); requests.incrementAndGet();
                byte[] response = json.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", Map.of("role", "assistant", "tool_calls", List.of(fixedCall))))));
                exchange.getResponseHeaders().add("Content-Type", "application/json"); exchange.sendResponseHeaders(200, response.length); exchange.getResponseBody().write(response);
            } finally { exchange.close(); }
        });
        server.start();
        try {
            Map<String, Object> result = runtime().runWithMcp(route(server), "fixture", root.toString(), "Use the confirmed action", false, List.of("**"),
                () -> false, ignored -> {}, () -> true, List.of(Map.of("alias", "mcp_fixed-action", "serverName", "fixture", "name", "write_note")),
                alias -> Map.of("state", operationState, "error", "action requires attention"));
            assertEquals(expectedStatus, result.get("status")); assertEquals(1, requests.get());
        } finally { server.stop(0); }
    }

    private WorkspaceRuntime runtime() {
        return new WorkspaceRuntime(json, temporary.resolve("state").toString());
    }

    @Test
    void anUninitializedGitlinkIsRejectedFromTheActualIndexBeforeWorkspaceSelection() throws Exception {
        Path source = repository(); String head = git(source, "rev-parse", "HEAD").strip();
        Files.writeString(source.resolve(".gitmodules"), "[submodule \"original nested\"]\n\tpath = nested\n\turl = ../original-nested\n");
        git(source, "add", ".gitmodules"); git(source, "update-index", "--add", "--cacheinfo", "160000," + head + ",nested");
        byte[] index = Files.readAllBytes(source.resolve(".git/index"));
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
            () -> runtime().selectWorkspace(source.toString(), Map.of("strategy", "CLONE"), false, 1));
        assertTrue(failure.getMessage().contains("子模块"));
        assertFalse(Files.exists(source.resolve("nested")), "an uninitialized original gitlink must still be rejected");
        assertArrayEquals(index, Files.readAllBytes(source.resolve(".git/index"))); assertEquals(head, git(source, "rev-parse", "HEAD").strip());
    }

    private Path repository() throws Exception {
        Path source = Files.createDirectories(temporary.resolve("中文 source project"));
        Files.createDirectories(source.resolve("src"));
        Files.writeString(source.resolve("src/greeting.txt"), "hello\n");
        git(source, "init");
        git(source, "config", "user.name", "Runtime Test");
        git(source, "config", "user.email", "runtime@example.invalid");
        git(source, "add", ".");
        git(source, "commit", "-m", "Create test fixture");
        return source;
    }

    private String git(Path directory, String... arguments) throws Exception {
        return gitWithInput(directory, "", arguments);
    }

    private String gitWithInput(Path directory, String input, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", directory.toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try (var stream = process.getOutputStream()) { stream.write(input.getBytes(StandardCharsets.UTF_8)); }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        return output;
    }

    private Map<String, Object> tool(String name, Map<String, Object> arguments) throws IOException {
        return Map.of("id", "fixture-" + name + "-" + arguments.hashCode(), "type", "function",
                "function", Map.of("name", name, "arguments", json.writeValueAsString(arguments)));
    }

    private Map<String, Object> route(HttpServer server) {
        return Map.of("engine", "API", "model", "fixture-model", "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "allowedCommands", List.of("echo changed"));
    }

    /**
     * 通过真实 HTTP 模型协议注入工具请求，读取下一轮送回的工具结果。
     */
    private List<Map<String, Object>> exerciseTools(Path root, boolean readOnly, List<String> scope, List<Map<String, Object>> requests) throws Exception {
        List<Map<String, Object>> results = new CopyOnWriteArrayList<>();
        AtomicInteger count = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Map<String, Object> incoming = json.readValue(exchange.getRequestBody(), new TypeReference<>() {});
                Map<String, Object> message;
                if (count.getAndIncrement() == 0) {
                    message = Map.of("role", "assistant", "tool_calls", requests);
                } else {
                    for (Object raw : (List<?>) incoming.get("messages")) {
                        if (raw instanceof Map<?, ?> value && "tool".equals(value.get("role"))) {
                            results.add(json.readValue(value.get("content").toString(), new TypeReference<>() {}));
                        }
                    }
                    message = Map.of("role", "assistant", "content", "Test fixture completed");
                }
                byte[] response = json.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", message))));
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            Map<String, Object> result = runtime().run(route(server), "fixture", root.toString(), "Execute the fixture tools", readOnly,
                    scope, () -> false, message -> {}, () -> true);
            assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertEquals(2, count.get());
            return results;
        } finally {
            server.stop(0);
        }
    }
}
