package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 两款官方 CLI 使用本机确定性模型服务。Claude 须从声明交接和 Read 回执核对 Codex 的文件成果。
 */
@EnabledIfSystemProperty(named = "workbench.codex.executable", matches = ".+")
@EnabledIfSystemProperty(named = "workbench.claude.executable", matches = ".+")
@ExtendWith(CheckpointFailureEvidence.class)
@Timeout(200)
class OfficialWorkflowNativeStageInputTest extends WorkflowNativeStageInputFixture {
    @TempDir Path directory;
    private final Map<String, Map<String, Object>> snapshots = new ConcurrentHashMap<>();
    private final AtomicInteger providerCalls = new AtomicInteger();
    private long expiresAt;

    @Test
    void officialCodexAndClaudeHandOffDeclaredEvidenceAndSourceToApiReview() throws Exception {
        expiresAt = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(150);
        directory = directory.toRealPath();
        openWorkflowFixture(directory);
        server.createContext("/v1/responses", exchange -> provider(exchange, "CODEX"));
        server.createContext("/v1/messages", exchange -> provider(exchange, "CLAUDE"));
        codex = officialRoute("CODEX", "workbench.codex.executable", "gpt-5.1-codex", "codex-cli");
        claude = officialRoute("CLAUDE", "workbench.claude.executable", "claude-sonnet-4-6", "Claude");
        String taskId = approveWorkflow();
        assertSuccessfulWorkflow(taskId);
        assertTrue(providerCalls.get() >= 7);
        assertTrue(store.workerLeases("", taskId, "ACTIVE").isEmpty());
        String workerId = str(engine.workerIdentity(), "id");
        engine.shutdown();
        engine = null;
        Map<String, Object> worker = store.get("worker", workerId);
        assertEquals("STOPPED", worker.get("state"));
        assertEquals("CONFIRMED", worker.get("stopState"));
        assertEquals(true, map(worker, "processStopFacts").get("treeStopped"));
    }

    private Map<String, Object> officialRoute(String cliEngine, String property, String model, String versionName) throws Exception {
        Path executable = Path.of(System.getProperty(property)).toAbsolutePath().normalize();
        assertTrue(Files.isRegularFile(executable));
        Path cliDirectory = Files.createDirectories(directory.resolve(cliEngine));
        Path launcher = "CODEX".equals(cliEngine)
            ? OfficialCodexRootStageInputTest.launcher(cliDirectory, origin, executable, expiresAt)
            : OfficialClaudeRootStageInputTest.launcher(cliDirectory, origin, executable, expiresAt);
        Map<String, Object> route = post("/api/routes", obj("name", "Official Workflow " + cliEngine, "engine", cliEngine,
            "model", model, "provider", "local-fixture", "executable", launcher.toString(), "enabled", true));
        Map<String, Object> probe = post("/api/routes/" + route.get("id") + "/probe", obj());
        assertEquals(true, probe.get("available"), probe.toString());
        assertTrue(str(probe, "version").contains(versionName), probe.toString());
        return route;
    }

    private void provider(HttpExchange exchange, String cliEngine) throws IOException {
        try {
            if (!"POST".equals(exchange.getRequestMethod())) throw new IOException("Expected a model POST");
            boolean codexRequest = "CODEX".equals(cliEngine);
            if (!codexRequest) {
                if (!OfficialClaudeRootStageInputTest.LOCAL_PROVIDER_KEY.equals(exchange.getRequestHeaders().getFirst("x-api-key"))) {
                    throw new IOException("Unexpected Claude fixture credential");
                }
                if (exchange.getRequestURI().getPath().endsWith("/count_tokens")) {
                    OfficialClaudeRootStageInputTest.send(exchange, 200, "application/json", "{\"input_tokens\":32}");
                    return;
                }
            }
            int sequence = providerCalls.incrementAndGet();
            if (sequence > 24 || System.currentTimeMillis() >= expiresAt) throw new IOException("Local provider request limit reached");
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            String body = request.toString();
            for (var handle : registry.handles) assertFalse(body.contains(handle.token()), "Stage token reached the model");
            JsonNode snapshot = codexRequest ? OfficialCodexRootStageInputTest.stageSnapshot(request, mapper)
                : OfficialClaudeRootStageInputTest.stageSnapshot(request, mapper);
            if (snapshot == null) {
                assertFalse(body.contains(goal));
                assertFalse(body.contains(marker.toString()));
            } else {
                Map<String, Object> projection = mapper.convertValue(snapshot, new TypeReference<>() { });
                Map<String, Object> previous = snapshots.putIfAbsent(cliEngine, projection);
                if (previous != null) assertEquals(previous, projection);
            }
            if (codexRequest) {
                Map<String, Object> item = snapshot == null ? OfficialCodexRootStageInputTest.stageRead(request, sequence)
                    : codexImplementation(request, snapshot, sequence);
                OfficialCodexRootStageInputTest.sendResponse(exchange, item, sequence, mapper);
            } else {
                Map<String, Object> block = snapshot == null ? OfficialClaudeRootStageInputTest.stageRead(request, sequence)
                    : claudeImplementation(request, snapshot, sequence);
                OfficialClaudeRootStageInputTest.sendResponse(exchange, request, block, sequence, mapper);
            }
        } catch (Exception | AssertionError failure) {
            String message = cliEngine + " local provider " + failure;
            for (var handle : registry.handles) message = message.replace(handle.token(), "[REDACTED]");
            serverFailures.add(message);
            exchange.sendResponseHeaders(500, -1);
        } finally { exchange.close(); }
    }

    private Path sourceFile(JsonNode snapshot, String nodeId) {
        JsonNode identity = snapshot.path("identity");
        Map<String, Object> run = store.get("agentRun", identity.path("agentRunId").asText());
        assertEquals(nodeId, run.get("workflowNodeId"));
        assertEquals("RUNNING", run.get("state"));
        assertEquals(run.get("workflowNodeAttemptId"), identity.path("workflowNodeAttemptId").asText());
        return Path.of(str(run, "workspace"), "source.txt");
    }

    private Map<String, Object> codexImplementation(JsonNode request, JsonNode snapshot, int sequence) throws IOException {
        Path target = sourceFile(snapshot, "codex");
        String declaredGoal = snapshot.path("inputs").path("goal").asText();
        assertEquals(goal, declaredGoal);
        UUID id = UUID.nameUUIDFromBytes(declaredGoal.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> write = OfficialCodexRootStageInputTest.writeSource(request, target, "codex-" + id, sequence, mapper);
        if (!write.isEmpty()) return write;
        return obj("type", "message", "id", "stage-complete-" + sequence, "role", "assistant",
            "content", List.of(obj("type", "output_text", "text", "codex-evidence-" + id)));
    }

    private Map<String, Object> claudeImplementation(JsonNode request, JsonNode snapshot, int sequence) throws IOException {
        Path target = sourceFile(snapshot, "claude");
        JsonNode handoff = snapshot.path("inputs").path("codex:result");
        assertEquals("codex", handoff.path("sourceNodeId").asText());
        String output = handoff.path("output").asText();
        assertEquals("codex-evidence-" + marker, output);
        UUID id = UUID.fromString(output.substring("codex-evidence-".length()));
        JsonNode read = sourceReadResult(request);
        if (read == null) {
            assertEquals("codex-" + id + "\n", Files.readString(target));
            return obj("type", "tool_use", "id", "source-read-" + sequence, "name", "Read", "input", obj("file_path", target.toString()));
        }
        assertFalse(read.path("is_error").asBoolean());
        assertTrue(read.path("content").toString().contains("codex-" + id), "Claude did not read the named ancestor file");
        String text = "codex-" + id + "\nclaude-" + id + "\n";
        Map<String, Object> write = OfficialClaudeRootStageInputTest.writeSource(request, target, text, sequence);
        if (!write.isEmpty()) return write;
        return obj("type", "text", "text", "claude-evidence-" + id);
    }

    private JsonNode sourceReadResult(JsonNode request) {
        for (JsonNode message : request.path("messages")) {
            if (!"user".equals(message.path("role").asText())) continue;
            for (JsonNode block : message.path("content")) {
                if ("tool_result".equals(block.path("type").asText()) && block.path("tool_use_id").asText().startsWith("source-read-")) return block;
            }
        }
        return null;
    }

    /**
     * 启动参数来自透明转发器，节点输入来自官方 CLI 随后提交给本机模型的实际工具结果。
     */
    @Override
    List<Map<String, Object>> cliObservations() throws IOException {
        List<Map<String, Object>> observations = new ArrayList<>();
        for (String cliEngine : List.of("CODEX", "CLAUDE")) {
            try (var files = Files.list(directory.resolve(cliEngine).resolve("launcher-evidence"))) {
                for (Path file : files.filter(path -> path.getFileName().toString().startsWith("launch-")).toList()) {
                    Map<String, Object> launch = mapper.readValue(Files.readAllBytes(file), new TypeReference<>() { });
                    if (!Boolean.TRUE.equals(launch.get("session"))) continue;
                    assertEquals(0, launch.get("exitCode"));
                    assertEquals(false, launch.get("timedOut"));
                    assertEquals(false, launch.get("processAlive"));
                    assertEquals(true, launch.get("tokenPresent"));
                    assertEquals(false, launch.get("tokenInStdin"));
                    assertEquals(false, launch.get("tokenInCapturedOutput"));
                    assertEquals(true, launch.get("CODEX".equals(cliEngine) ? "originalArgumentsForwarded" : "mcpConfigParsedUnmodified"));
                    String arguments = launch.get("arguments").toString();
                    String endpoint = registry.handles.stream().map(handle -> origin + handle.endpoint()).filter(arguments::contains).findFirst().orElseThrow();
                    launch.putAll(obj("engine", cliEngine, "endpoint", endpoint, "snapshot", snapshots.get(cliEngine)));
                    observations.add(launch);
                }
            }
        }
        return observations;
    }
}
