package dev.agentworkbench;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.ModelCallObserver;
import dev.agentworkbench.runtime.NativeCliReceipt;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 正常 Engine 派发通过原 Worker 租约读取提示，历史证据夹具保留未脱敏文本。
 */
class NativeRootPromptRedactionTest {
    private static final String CREDENTIAL = "fixture-\"credential\"\\segment\nfinal";
    private static final String OTHER_CREDENTIAL = "other-\"credential\"\\segment\nfinal";
    private static final String QUOTED_TEXT = "Quoted \"evidence\"\\marker\n";
    private static final String BASELINE_OUTPUT = "baseline fixture: " + QUOTED_TEXT + CREDENTIAL + "x".repeat(8000) + "assertion tail";
    private static final String DIFF = "diff --git a/app.js b/app.js\n+" + QUOTED_TEXT + CREDENTIAL + "\n";
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicReference<String> version = new AtomicReference<>("version-1");
    private final AtomicReference<String> diff = new AtomicReference<>(DIFF);
    private final AtomicInteger changes = new AtomicInteger(1);
    private final AtomicInteger diffReads = new AtomicInteger();
    private final AtomicInteger reviews = new AtomicInteger();
    private final List<Map<String, Object>> inputs = new CopyOnWriteArrayList<>();
    private ExecutionStore store;
    private WorkbenchCatalog catalog;
    private WorkbenchEngine engine;
    private String taskId;
    private String memoryId;

    @AfterEach
    void close() throws Exception {
        if (engine != null) engine.shutdown();
        if (store != null) store.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"CODEX", "CLAUDE", "API"})
    void normalEngineRedactsNativeJsonValuesAndPreservesApiRendering(String selectedEngine) throws Exception {
        WorkspaceRuntime runtime = open(selectedEngine);
        when(runtime.run(anyMap(), anyString(), anyString(), anyString(), anyBoolean(), anyList(), any(), any(), any())).thenAnswer(invocation -> {
            ModelCallObserver observer = invocation.getArgument(8);
            assertTrue(observer.begin(obj()));
            Map<String, Object> request = store.get("modelRequest", observer.activeModelRequestId());
            Map<String, Object> run = store.get("agentRun", str(request, "agentRunId"));
            Map<String, Object> lease = store.get("workerLease", str(run, "workerLeaseId"));
            String kind = str(run, "kind"), executionPrompt = invocation.getArgument(3);
            boolean nativeEngine = !"API".equals(selectedEngine);
            Map<String, Object> taskBeforeRead = store.get("task", taskId);
            Map<String, Object> input;
            if (nativeEngine) {
                assertTrue(executionPrompt.contains("stage_input"));
                assertFalse(executionPrompt.contains("上下文快照"));
                input = observer.stageInput(lease);
                assertEquals(taskBeforeRead, store.get("task", taskId));
                assertEquals(run.get("id"), map(input, "identity").get("agentRunId"));
                assertEquals(run.get("inputVersion"), map(input, "identity").get("inputVersion"));
                if ("INVESTIGATE".equals(kind)) assertRawContextAuthority(observer, lease, taskBeforeRead);
                if (Set.of("REVIEW", "REPAIR").contains(kind)) assertFrozenExtra(observer, lease, input, kind);
            } else {
                assertTrue(observer.stageInput(lease).isEmpty());
                input = obj("prompt", executionPrompt);
            }
            inputs.add(obj("kind", kind, "prompt", input.get("prompt"), "task", taskBeforeRead));
            if (Set.of("IMPLEMENT", "REPAIR").contains(kind)) version.set("version-" + changes.incrementAndGet());
            String output = "stage evidence";
            if ("REVIEW".equals(kind)) {
                output = mapper.writeValueAsString(obj("approved", reviews.incrementAndGet() > 1,
                    "issues", reviews.get() == 1 ? List.of(obj("title", "repair fixture", "severity", "blocking", "evidence", QUOTED_TEXT + CREDENTIAL)) : List.of()));
            }
            Map<String, Object> result = success(output);
            Map<String, Object> observation = obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED");
            if (nativeEngine) {
                Map<String, Object> receipt = nativeReceipt(selectedEngine, output, input);
                observation.put("nativeReceipt", receipt); result.put("nativeReceipt", receipt);
            }
            observer.end(observation);
            return result;
        });

        engine.action(taskId, "approve", obj());
        Map<String, Object> ready = awaitReady();
        assertEquals(1, num(ready, "repairRounds", -1));
        assertEquals(5, inputs.size());
        assertEquals(List.of("INVESTIGATE", "IMPLEMENT", "REVIEW", "REPAIR", "REVIEW"), inputs.stream().map(value -> str(value, "kind")).toList());
        String expected = "API".equals(selectedEngine) ? QUOTED_TEXT + CREDENTIAL : QUOTED_TEXT + "[REDACTED]";
        String expectedCredential = "API".equals(selectedEngine) ? CREDENTIAL : "[REDACTED]";
        JsonNode expectedEvidenceDetails = mapper.valueToTree(List.of(expectedCredential, 7, true, obj("deep", expectedCredential)));
        String encoded = mapper.writeValueAsString(CREDENTIAL);
        for (Map<String, Object> input : inputs) {
            String prompt = str(input, "prompt"), kind = str(input, "kind");
            JsonNode contract = jsonSection(prompt, "完成约定（不得减少必要检查、权限或交付标准）：");
            assertEquals(expected, contract.path("acceptance").get(0).asText());
            assertEquals(mapper.valueToTree(List.of(expected, 7, true, obj("deep", expected))), contract.path("fixtureNested"));
            JsonNode context = jsonSection(prompt, "上下文快照：");
            JsonNode memory = null;
            for (JsonNode item : context) if (memoryId.equals(item.path("id").asText())) memory = item;
            assertNotNull(memory);
            assertEquals(expected, memory.path("content").asText());
            assertEquals(mapper.valueToTree(obj("array", List.of(expected, 7, true, obj("deep", expected)))), memory.path("fixtureNested"));
            if ("API".equals(selectedEngine)) assertTrue(prompt.contains(encoded.substring(1, encoded.length() - 1)));
            else {
                assertFalse(prompt.contains(CREDENTIAL));
                assertFalse(prompt.contains(encoded.substring(1, encoded.length() - 1)));
            }
            if (Set.of("INVESTIGATE", "IMPLEMENT").contains(kind)) {
                JsonNode checks = jsonSection(prompt, "本次输入版本的必要检查基线：\n");
                assertEquals(1, checks.size());
                JsonNode check = checks.get(0);
                assertEquals(4, check.size());
                assertEquals(objects(ready.get("evidence")).getFirst().get("id"), check.path("id").asText());
                assertEquals("PASSED", check.path("status").asText());
                assertEquals("node check.js", check.path("command").asText());
                String output = check.path("output").asText();
                assertTrue(output.startsWith("baseline fixture: " + QUOTED_TEXT + "[REDACTED]"));
                assertTrue(output.endsWith("assertion tail"));
                assertTrue(output.length() <= 4096);
            } else {
                assertFalse(prompt.contains("baseline fixture:"));
            }
            if (Set.of("IMPLEMENT", "REPAIR").contains(kind)) {
                JsonNode handoffs = jsonSection(prompt, "已完成阶段交接资料：");
                assertFalse(handoffs.isEmpty());
                assertEquals(expected, handoffs.get(0).path("output").asText());
            }
            if ("REVIEW".equals(kind)) {
                assertTrue(prompt.contains("最终差异（先于实现者说明）：\n" + ("API".equals(selectedEngine) ? DIFF : catalog.redact(DIFF))));
                JsonNode verification = jsonSection(prompt, "平台独立验证证据：\n");
                assertEquals(1, verification.size());
                for (JsonNode evidence : verification) {
                    assertEquals("VERIFICATION", evidence.path("kind").asText());
                    assertEquals(map(map(input, "task"), "verification").get("version"), evidence.path("version").asText());
                    assertEquals(expected, evidence.path("fixtureCredential").asText());
                    assertEquals(expectedEvidenceDetails, evidence.path("fixtureNested"));
                }
                JsonNode history = jsonSection(prompt, "基线和历史检查摘要（仅供归因，原始输出按证据编号保存在账本）：\n");
                assertEquals("BASELINE", history.get(0).path("kind").asText());
                for (JsonNode item : history) {
                    assertTrue(item.hasNonNull("id"));
                    assertFalse(item.has("output"));
                    assertFalse(item.has("fixtureCredential"));
                }
            }
            if ("REPAIR".equals(kind)) {
                JsonNode details = jsonSection(prompt, "平台最新证据与审查：\n");
                assertEquals(expected, details.path("issues").get(0).path("evidence").asText());
                for (JsonNode evidence : details.path("evidence")) {
                    assertEquals(expected, evidence.path("fixtureCredential").asText());
                    assertEquals(expectedEvidenceDetails, evidence.path("fixtureNested"));
                }
                assertEquals(QUOTED_TEXT + CREDENTIAL, objects(map(input, "task").get("issues")).getFirst().get("evidence"));
            }
        }
        assertEquals(QUOTED_TEXT + CREDENTIAL, strings(map(ready, "contract").get("acceptance")).getFirst());
        assertEquals(BASELINE_OUTPUT, objects(ready.get("evidence")).getFirst().get("output"));
        assertEquals(QUOTED_TEXT + CREDENTIAL, store.get("memory", memoryId).get("content"));
        assertEquals(QUOTED_TEXT + CREDENTIAL, objects(ready.get("context")).stream().filter(value -> memoryId.equals(str(value, "id"))).findFirst().orElseThrow().get("content"));
        for (Map<String, Object> evidence : objects(ready.get("evidence"))) {
            assertEquals(QUOTED_TEXT + CREDENTIAL, evidence.get("fixtureCredential"));
            assertEquals(QUOTED_TEXT + CREDENTIAL, store.get("evidence", str(evidence, "id")).get("fixtureCredential"));
        }
        assertEquals(5, store.list("modelRequest").size());
        assertTrue(store.list("modelRequest").stream().allMatch(value -> "SUCCEEDED".equals(str(value, "state"))));
        assertEquals("COMPLETED", engine.action(taskId, "accept", obj()).get("state"));
    }

    private WorkspaceRuntime open(String selectedEngine) throws Exception {
        store = new ExecutionStore(mapper, directory.resolve("data").toString()) {
            @Override synchronized void recordWorkerEvidence(String id, String operationId, Map<String, Object> evidence, Map<String, Object> lease) {
                // 历史证据可能保留原始诊断字段，读取投影不能回写这些记录。
                evidence.put("fixtureCredential", QUOTED_TEXT + CREDENTIAL);
                evidence.put("fixtureNested", List.of(CREDENTIAL, 7, true, obj("deep", CREDENTIAL)));
                if ("BASELINE".equals(evidence.get("kind"))) evidence.put("output", BASELINE_OUTPUT);
                if ("AGENT".equals(str(evidence, "kind")) && "analysis".equals(str(evidence, "stage"))) evidence.put("output", QUOTED_TEXT + CREDENTIAL);
                super.recordWorkerEvidence(id, operationId, evidence, lease);
            }
        };
        WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);
        Path source = Files.createDirectories(directory.resolve("source")), workspace = Files.createDirectories(directory.resolve("workspace"));
        Path review = Files.createDirectories(directory.resolve("review"));
        when(runtime.inspect(anyString())).thenReturn(obj("path", source.toString(), "head", "baseline-head", "branch", "main", "dirty", false, "fileCount", 1, "files", List.of("app.js"), "modules", List.of("app")));
        when(runtime.prepare(anyString(), anyString(), anyBoolean())).thenReturn(obj("workspace", workspace.toString(), "baseline", "baseline-head", "version", "version-1"));
        when(runtime.fingerprint(anyString())).thenAnswer(ignored -> version.get());
        when(runtime.diff(anyString())).thenAnswer(ignored -> { diffReads.incrementAndGet(); return diff.get(); });
        when(runtime.reviewCopy(anyString(), anyString(), anyString())).thenReturn(review.toString());
        when(runtime.verify(anyString(), anyString(), any(), any())).thenReturn(success("check passed"));
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); catalog.defaults();
        Map<String, Object> project = catalog.importProject(obj("name", "prompt redaction fixture", "path", source.toString()));
        Map<String, Object> route = catalog.saveRoute(obj("name", "prompt route", "engine", selectedEngine, "provider", "fixture", "model", "fixture", "baseUrl", "http://127.0.0.1:18999/v1", "enabled", true, "apiKey", CREDENTIAL));
        catalog.saveRoute(obj("name", "alternate credential fixture", "engine", "API", "provider", "fixture", "model", "fixture", "baseUrl", "http://127.0.0.1:18999/v1", "apiKey", OTHER_CREDENTIAL));
        assertEquals("[REDACTED]", catalog.redact(CREDENTIAL));
        assertEquals("[REDACTED]", catalog.redact(OTHER_CREDENTIAL));
        memoryId = str(catalog.saveMemory(obj("projectId", project.get("id"), "kind", "FACT", "content", QUOTED_TEXT + CREDENTIAL, "source", "fixture")), "id");
        taskId = str(catalog.createTask(obj("projectId", project.get("id"), "title", "prompt redaction", "goal", "implement sample behavior", "mode", "LEAD", "routeId", route.get("id"),
            "contract", obj("scope", List.of("**"), "acceptance", List.of(QUOTED_TEXT + CREDENTIAL), "commands", List.of("node check.js")), "budget", obj("maxCalls", 24, "reserveCalls", 6))), "id");
        store.editTask(taskId, task -> {
            map(task, "contract").put("fixtureNested", List.of(QUOTED_TEXT + CREDENTIAL, 7, true, obj("deep", QUOTED_TEXT + CREDENTIAL)));
            objects(task.get("context")).stream().filter(value -> memoryId.equals(str(value, "id"))).findFirst().orElseThrow()
                .put("fixtureNested", obj("array", List.of(QUOTED_TEXT + CREDENTIAL, 7, true, obj("deep", QUOTED_TEXT + CREDENTIAL))));
        }, "TEST_PROMPT_DATA", "结构化合成凭据夹具");
        engine = new WorkbenchEngine(store, catalog, runtime, new ResourceManager(), mapper, null, Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
        return runtime;
    }

    private void assertRawContextAuthority(ModelCallObserver observer, Map<String, Object> lease, Map<String, Object> originalTask) {
        assertEquals(catalog.redact(QUOTED_TEXT + CREDENTIAL), catalog.redact(QUOTED_TEXT + OTHER_CREDENTIAL));
        store.editTask(taskId, task -> objects(task.get("context")).stream().filter(value -> memoryId.equals(str(value, "id"))).findFirst().orElseThrow()
            .put("content", QUOTED_TEXT + OTHER_CREDENTIAL), "TEST_PROMPT_CHANGED", "原始上下文变更夹具");
        try {
            Map<String, Object> changed = store.get("task", taskId);
            assertEquals(409, assertThrows(ApiException.class, () -> observer.stageInput(lease)).status());
            assertEquals(changed, store.get("task", taskId));
        } finally {
            store.editTask(taskId, task -> task.put("context", originalTask.get("context")), "TEST_PROMPT_RESTORED", "恢复固定上下文夹具");
        }
    }

    private void assertFrozenExtra(ModelCallObserver observer, Map<String, Object> lease, Map<String, Object> originalInput, String kind) {
        Map<String, Object> originalTask = store.get("task", taskId);
        int reads = diffReads.get();
        diff.set("diff --git a/app.js b/app.js\n+later diff must not replace the dispatched snapshot\n");
        store.editTask(taskId, task -> {
            if ("REVIEW".equals(kind)) {
                for (Map<String, Object> item : objects(task.get("evidence"))) if (Set.of("BASELINE", "VERIFICATION").contains(str(item, "kind"))) item.put("fixtureCredential", "later evidence must not replace the dispatched snapshot");
            } else task.put("issues", List.of(obj("title", "later issues must not replace the dispatched snapshot", "severity", "blocking")));
        }, "TEST_EXTRA_CHANGED", "派发后资料变更夹具");
        try {
            assertEquals(originalInput, observer.stageInput(lease));
            assertEquals(reads, diffReads.get());
        } finally {
            diff.set(DIFF);
            store.editTask(taskId, task -> { task.put("evidence", originalTask.get("evidence")); task.put("issues", originalTask.get("issues")); }, "TEST_EXTRA_RESTORED", "恢复固定交接夹具");
        }
    }

    private Map<String, Object> nativeReceipt(String selectedEngine, String output, Map<String, Object> input) throws Exception {
        String stdout = "CODEX".equals(selectedEngine)
            ? mapper.writeValueAsString(obj("type", "thread.started", "thread_id", "019ac0d5-486f-7aa2-9434-3c9f7b9ae0b2")) + "\n{\"type\":\"turn.started\"}\n"
                + mapper.writeValueAsString(obj("type", "item.completed", "item", obj("id", "item_1", "type", "agent_message", "text", output)))
                + "\n{\"type\":\"turn.completed\",\"usage\":{\"input_tokens\":7,\"cached_input_tokens\":0,\"output_tokens\":3}}"
            : mapper.writeValueAsString(obj("type", "result", "subtype", "success", "is_error", false, "session_id", "bd9e4a36-5c41-43ec-b9d2-1ee9cf733054", "result", output));
        Map<String, Object> receipt = new LinkedHashMap<>(new NativeCliReceipt(mapper).parse(selectedEngine, stdout, false).metadata());
        receipt.putAll(obj("processState", "SUCCEEDED", "processExitCode", 0, "executionState", "SUCCEEDED", "outputComplete", true,
            "stageInputRequired", true, "stageInputConsumed", true, "stageInputDigest", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(input)))));
        assertEquals("SUCCEEDED", NativeCliReceipt.metadata(receipt).get("executionState"));
        return receipt;
    }

    private JsonNode jsonSection(String prompt, String marker) throws Exception {
        int start = prompt.indexOf(marker);
        assertTrue(start >= 0, marker);
        try (JsonParser parser = mapper.createParser(prompt.substring(start + marker.length()))) { return mapper.readTree(parser); }
    }

    private Map<String, Object> awaitReady() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (System.nanoTime() < deadline) {
            Map<String, Object> task = store.get("task", taskId);
            if (Set.of("AWAITING_ACCEPTANCE", "FAILED", "UNKNOWN", "WAITING_INPUT").contains(str(task, "state"))) {
                try { engine.requireExecutionSettled(taskId); }
                catch (ApiException exception) { if (exception.status() != 409) throw exception; Thread.sleep(20); continue; }
                assertEquals("AWAITING_ACCEPTANCE", task.get("state"), mapper.writeValueAsString(task));
                return task;
            }
            Thread.sleep(20);
        }
        fail("Prompt redaction task did not settle: " + mapper.writeValueAsString(store.get("task", taskId)));
        return obj();
    }

    private static Map<String, Object> success(String output) { return obj("status", "SUCCEEDED", "exitCode", 0, "output", output, "usage", obj("cost", "UNKNOWN")); }
}
