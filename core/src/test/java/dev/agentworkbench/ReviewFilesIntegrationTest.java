package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static dev.agentworkbench.Json.id;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 本地 HTTP 模型通过实际 Worker 读取 Git 副本，分别核对方案和独立审查的读取来源。
 */
class ReviewFilesIntegrationTest {
    private enum ReviewMode { NO_READ, INSPECT_ONLY, PARTIAL_READ, FULL_READ, EDIT_AND_REVIEW, ORDERED_REPAIR }

    private static final String APPROVAL = "{\"approved\":true,\"issues\":[]}";
    private static final List<String> REVIEW_FILES = List.of("rules.md", "src/source.txt", "verify.mjs");
    private static final List<Map<String, Object>> EDIT_STEPS = List.of(obj("tool", "read_file", "path", "rules.md"),
        obj("tool", "read_file", "path", "src/source.txt"), obj("tool", "write_file", "path", "src/source.txt"));
    private static final Map<String, String> CONTENT = Map.of(
        "rules.md", "Source must contain the verified value.\n",
        "src/source.txt", "verified value\n",
        "verify.mjs", "import {readFileSync} from 'node:fs'; if (readFileSync('src/source.txt', 'utf8') !== 'verified value\\n') process.exit(1);\n");

    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> errors = new CopyOnWriteArrayList<>();
    private final List<String> followups = new CopyOnWriteArrayList<>();
    private ExecutionStore store;
    private ProcessWorkspaceRuntime runtime;
    private WorkbenchEngine engine;
    private HttpServer server;
    private String taskId;

    @AfterEach
    void close() throws Exception {
        if (engine != null) engine.shutdown();
        if (server != null) server.stop(0);
        if (store != null) store.close();
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @ParameterizedTest
    @EnumSource(value = ReviewMode.class, names = {"NO_READ", "INSPECT_ONLY"})
    void approvalWithoutFullReadsWaitsForInputAfterOneReadOnlyFollowup(ReviewMode mode) throws Exception {
        Map<String, Object> task = execute(mode);

        assertEquals("WAITING_INPUT", task.get("state"), str(task, "error"));
        assertEquals(1, followups.size());
        for (String path : REVIEW_FILES) assertTrue(followups.getFirst().contains(path));
        assertEquals(0, num(task, "repairRounds", 0));
        assertFalse(task.containsKey("pendingRepair"));
        assertTrue(store.list("agentRun").stream().noneMatch(run -> "REPAIR".equals(run.get("kind"))));
        assertNotEquals("APPROVED", map(task, "review").get("status"));
        assertAcceptanceBlocked("WAITING_INPUT");

        Map<String, Object> review = reviewEvidence(task);
        assertEquals("FAILED", review.get("status"));
        assertEquals(REVIEW_FILES, review.get("missingReviewFiles"));
        List<Map<String, Object>> operations = journal(str(review, "reviewWorkspace"));
        assertEquals(mode == ReviewMode.INSPECT_ONLY ? REVIEW_FILES.size() : 0, operations.size());
        for (Map<String, Object> operation : operations) {
            assertEquals("inspect_file", operation.get("tool"));
            assertEquals(false, map(operation, "fileReceipt").get("contentRead"));
        }
    }

    @Test
    void partialReadsCanBeCompletedInOneReadOnlyFollowup() throws Exception {
        Map<String, Object> task = execute(ReviewMode.PARTIAL_READ);

        assertEquals("AWAITING_ACCEPTANCE", task.get("state"), str(task, "error"));
        assertEquals(1, followups.size());
        assertFalse(followups.getFirst().contains("rules.md"));
        assertTrue(followups.getFirst().contains("src/source.txt"));
        assertTrue(followups.getFirst().contains("verify.mjs"));
        List<Map<String, Object>> operations = journal(str(map(task, "review"), "workspace"));
        assertEquals(REVIEW_FILES.size(), operations.size());
        assertEquals(2, operations.stream().map(operation -> operation.get("modelRequestId")).distinct().count());
        assertEquals(Set.copyOf(REVIEW_FILES), map(reviewEvidence(task), "reviewFileReads").keySet());
        assertAccepted();
    }

    @Test
    void acceptanceRejectsMissingAndRewrittenOriginalReadEntries() throws Exception {
        Map<String, Object> task = execute(ReviewMode.FULL_READ);

        assertEquals("AWAITING_ACCEPTANCE", task.get("state"), str(task, "error"));
        assertTrue(followups.isEmpty());
        String reviewWorkspace = str(map(task, "review"), "workspace");
        Map<String, Object> read = journal(reviewWorkspace).getFirst();
        assertEquals("read_file", read.get("tool"));
        assertEquals("CONFIRMED", read.get("state"));
        Map<String, Object> designRead = journal(str(task, "workspace")).stream()
            .filter(item -> read.get("path").equals(item.get("path"))).findFirst().orElseThrow();
        Path reviewDirectory = Path.of(reviewWorkspace).toRealPath();
        assertTrue(reviewDirectory.startsWith(directory.resolve("data").toRealPath()));
        Path original = reviewDirectory.getParent().resolve("operations").resolve(read.get("id") + ".json");
        byte[] originalBytes = Files.readAllBytes(original);
        try {
            Files.delete(original);
            assertAcceptanceBlocked("AWAITING_ACCEPTANCE");

            String json = new String(originalBytes, StandardCharsets.UTF_8).strip();
            for (String invalid : List.of("null", json + "{}", "{\"state\":\"REJECTED\"," + json.substring(1))) {
                Files.writeString(original, invalid);
                assertAcceptanceBlocked("AWAITING_ACCEPTANCE");
            }
            for (String field : List.of("modelRequestId", "toolCallId")) {
                Map<String, Object> rewritten = mapper.readValue(originalBytes, new TypeReference<>() { });
                assertNotEquals(rewritten.get(field), designRead.get(field));
                rewritten.put(field, designRead.get(field));
                Files.write(original, mapper.writeValueAsBytes(rewritten));
                assertAcceptanceBlocked("AWAITING_ACCEPTANCE");
            }
        } finally {
            Files.write(original, originalBytes);
        }

        // 工具清单仍在原处时，验收也必须能重新核对独立审查副本。
        Path moved = Files.move(reviewDirectory, reviewDirectory.resolveSibling("review-unavailable"));
        assertTrue(Files.isRegularFile(original));
        assertAcceptanceBlocked("AWAITING_ACCEPTANCE");
        assertTrue(Files.notExists(reviewDirectory), "验收不得在审查副本缺失时重建目录");
        Files.move(moved, reviewDirectory);
        assertAccepted();
    }

    @Test
    void eachImplementationAndRepairUsesFreshOrderedReceiptsAndAcceptanceRechecksTheJournal() throws Exception {
        var task = execute(ReviewMode.ORDERED_REPAIR);
        assertEquals("AWAITING_ACCEPTANCE", task.get("state"), str(task, "error"));
        assertEquals(EDIT_STEPS, map(task, "contract").get("editSteps"));
        assertEquals(1, task.get("repairRounds"));
        var writers = objects(task.get("evidence")).stream().filter(item -> item.containsKey("editStepReceipts")).toList();
        assertEquals(List.of("implement", "repair-1"), writers.stream().map(item -> item.get("stage")).toList());
        var journal = journal(str(task, "workspace"));
        for (var writer : writers) {
            var steps = objects(writer.get("editStepReceipts"));
            assertEquals(3, steps.size());
            assertEquals(3, steps.stream().map(item -> item.get("modelRequestId")).distinct().count());
            for (int i = 0; i < steps.size(); i++) {
                var step = steps.get(i);
                assertEquals(i + 1, step.get("step"));
                var entry = journal.stream().filter(item -> step.get("fileOperationId").equals(item.get("id"))).findFirst().orElseThrow();
                assertEquals(EDIT_STEPS.get(i), obj("tool", entry.get("tool"), "path", entry.get("path")));
                assertEquals(writer.get("agentRunId"), store.get("modelRequest", str(entry, "modelRequestId")).get("agentRunId"));
                assertEquals(SourceRetrievalDiagnostics.canonicalDigest(entry), step.get("receiptDigest"));
                if (i == 2) assertEquals(steps.get(1).get("fileOperationId"), map(entry, "fileReceipt").get("sourceReadOperationId"));
            }
        }
        assertEquals(Set.copyOf(REVIEW_FILES), map(reviewEvidence(task), "reviewFileReads").keySet());
        var last = objects(writers.getLast().get("editStepReceipts")).getLast();
        var request = store.get("modelRequest", str(last, "modelRequestId"));
        var altered = store.get("modelRequest", str(last, "modelRequestId"));
        objects(altered.get("toolCallSources")).getFirst().put("argumentsDigest", "0".repeat(64));
        try {
            store.put("modelRequest", altered);
            assertAcceptanceBlocked("AWAITING_ACCEPTANCE");
        } finally {
            store.put("modelRequest", request);
        }
        Path record = Path.of(str(task, "workspace")).getParent().resolve("operations").resolve(last.get("fileOperationId") + ".json");
        byte[] original = Files.readAllBytes(record);
        var replaced = mapper.readValue(original, new TypeReference<Map<String, Object>>() { });
        replaced.put("toolOrdinal", 2);
        try {
            Files.write(record, mapper.writeValueAsBytes(replaced));
            assertAcceptanceBlocked("AWAITING_ACCEPTANCE");
        } finally {
            Files.write(record, original);
        }
        assertAccepted();
        assertEquals(CONTENT.get("src/source.txt"), Files.readString(directory.resolve("source/src/source.txt")));
    }

    @Test
    void combinationBindsOriginalWorkerPreparationAndReviewAndRejectsChangedCopies() throws Exception {
        Map<String, Object> parent = execute(ReviewMode.EDIT_AND_REVIEW);
        assertAccepted();
        Path source = directory.resolve("source/src/source.txt");
        String candidateId = str(store.get("task", taskId), "repositoryIntegrationCandidateId");
        Map<String, Object> preview = engine.integrationPreview(candidateId);
        assertEquals("REQUIRED", preview.get("combinationValidation"));
        assertEquals(false, preview.get("canAdopt"));
        assertEquals(List.of("src/source.txt"), preview.get("selectedPaths"));
        Map<String, Object> selection = obj("paths", preview.get("selectedPaths"), "selectionDigest", preview.get("selectionDigest"),
            "expectedTargetVersion", map(map(preview, "currentTarget"), "source").get("version"));
        Map<String, Object> receipt = engine.integrationValidate(candidateId, selection);
        String validationId = str(receipt, "taskId");
        String digest = str(preview, "selectionDigest");
        Map<String, Object> request = obj("paths", selection.get("paths"), "selectionDigest", digest,
            "expectedTargetVersion", selection.get("expectedTargetVersion"), "validationTaskId", validationId, "confirmReview", true);
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(validationId, "resume", obj())).status());
        Map<String, Object> approval = awaitValidation(candidateId, digest);
        assertEquals("APPROVED", approval.get("status"), approval.toString());
        assertEquals("initial value\n", Files.readString(source));
        Map<String, Object> validation = store.get("task", validationId);
        assertEquals(validation.get("preparedIntegrationVersion"), approval.get("version"));
        assertEquals(Set.copyOf(REVIEW_FILES), map(reviewEvidence(validation), "reviewFileReads").keySet());
        int originalCalls = num(map(parent, "budget"), "usedCalls", 0);
        assertEquals(2, approval.get("usedCalls"));
        assertEquals(originalCalls + 2, map(store.get("task", taskId), "budget").get("usedCalls"));
        assertEquals(parent.get("evidence"), store.get("task", taskId).get("evidence"));

        Map<String, Object> preparation = store.list("operation").stream().filter(record -> validationId.equals(record.get("taskId"))
            && "WORKSPACE".equals(record.get("kind"))).findFirst().orElseThrow();
        String preparedVersion = str(preparation, "preparedIntegrationVersion");
        assertEquals(approval.get("version"), preparedVersion);
        preparation.put("preparedIntegrationVersion", "0".repeat(64));
        store.put("operation", preparation);
        assertEquals("INVALIDATED", engine.integrationValidationStatus(candidateId, digest).get("status"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.integrationAdopt(candidateId, request)).status());
        preparation.put("preparedIntegrationVersion", preparedVersion);
        store.put("operation", preparation);
        assertEquals("APPROVED", engine.integrationValidationStatus(candidateId, digest).get("status"));

        Files.writeString(Path.of(str(map(validation, "review"), "workspace")).resolve("src/source.txt"), "unexpected edit\n");
        assertEquals("INVALIDATED", engine.integrationValidationStatus(candidateId, digest).get("status"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.integrationAdopt(candidateId, request)).status());
        assertEquals("initial value\n", Files.readString(source));
        assertTrue(store.list("repositoryIntegrationAttempt").isEmpty());
        String freshId = str(engine.integrationValidate(candidateId, selection), "taskId");
        assertNotEquals(validationId, freshId);
        assertEquals("APPROVED", awaitValidation(candidateId, digest).get("status"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.integrationAdopt(candidateId, request)).status());
        request.put("validationTaskId", freshId);
        Map<String, Object> result = engine.integrationAdopt(candidateId, request);
        assertEquals("ADOPTED", result.get("state"));
        assertEquals("PASSED", result.get("revalidation"));
        assertEquals(freshId, map(result, "combinationEvidence").get("validationTaskId"));
        assertEquals(CONTENT.get("src/source.txt"), Files.readString(source));
    }

    private Map<String, Object> awaitValidation(String candidateId, String digest) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(360);
        while (System.nanoTime() < deadline) {
            Map<String, Object> result = engine.integrationValidationStatus(candidateId, digest);
            if (!Set.of("QUEUED", "RUNNING").contains(result.get("status"))) return result;
            Thread.sleep(250);
        }
        return fail("Validation timed out " + engine.integrationValidationStatus(candidateId, digest));
    }

    private Map<String, Object> execute(ReviewMode mode) throws Exception {
        Path source = Files.createDirectories(directory.resolve("source"));
        Files.createDirectory(source.resolve("src"));
        for (String path : REVIEW_FILES) Files.writeString(source.resolve(path), CONTENT.get(path));
        if (mode == ReviewMode.EDIT_AND_REVIEW) Files.writeString(source.resolve("src/source.txt"), "initial value\n");
        git(source, "init", "--initial-branch=main");
        git(source, "config", "core.autocrlf", "false");
        git(source, "add", ".");
        git(source, "-c", "user.name=Review Fixture", "-c", "user.email=review@example.invalid", "commit", "-m", "init");

        String dataDirectory = directory.resolve("data").toString();
        store = new ExecutionStore(mapper, dataDirectory);
        runtime = new ProcessWorkspaceRuntime(mapper, dataDirectory);
        WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        catalog.defaults();
        engine = new WorkbenchEngine(store, catalog, runtime, new ResourceManager(), mapper);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> respond(exchange, mode));
        server.start();
        Map<String, Object> route = catalog.saveRoute(obj("name", "Review API", "engine", "API", "model", "fixture", "enabled", true,
            "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"));
        Map<String, Object> project = catalog.importProject(obj("name", "Review source", "path", source.toString()));
        Map<String, Object> input = obj("projectId", project.get("id"), "routeId", route.get("id"),
            "title", "Verify review file reads", "goal", "Preserve the source files and check the review evidence",
            "mode", "PIPELINE", "contract", obj("scope", List.of("src/**"), "reviewFiles", REVIEW_FILES,
                "acceptance", List.of("Review the source and its validation rule"), "commands", List.of("node verify.mjs")),
            "budget", obj("maxCalls", 32, "reserveCalls", 8));
        if (mode == ReviewMode.EDIT_AND_REVIEW) input.put("workspaceSelection", obj("strategy", "CLONE", "ref", "HEAD"));
        if (mode == ReviewMode.ORDERED_REPAIR) {
            map(input, "contract").put("editSteps", EDIT_STEPS);
            input.put("collaboration", obj("enabled", true));
        }
        taskId = str(catalog.createTask(input), "id");
        engine.action(taskId, "approve", obj());
        return awaitTask();
    }

    private void respond(HttpExchange exchange, ReviewMode mode) throws IOException {
        try {
            Map<String, Object> payload = mapper.readValue(exchange.getRequestBody().readAllBytes(), new TypeReference<>() { });
            Map<String, Object> reply = reply(payload, mode);
            byte[] response = mapper.writeValueAsBytes(obj("id", "review-response-" + id(), "model", "fixture",
                "choices", List.of(obj("message", reply, "finish_reason", reply.containsKey("tool_calls") ? "tool_calls" : "stop")),
                "usage", obj("prompt_tokens", 12, "completion_tokens", 8)));
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        } catch (Throwable failure) {
            errors.add(failure.toString());
            exchange.sendResponseHeaders(500, -1);
        } finally {
            exchange.close();
        }
    }

    private Map<String, Object> reply(Map<String, Object> payload, ReviewMode mode) throws IOException {
        List<Map<String, Object>> messages = objects(payload.get("messages"));
        String instructions = str(messages.getFirst(), "content");
        assertFalse(instructions.contains(directory.toString()), "系统消息不得暴露本机工作目录");
        assertTrue(instructions.contains("项目相对路径"));
        for (Map<String, Object> tool : objects(payload.get("tools"))) {
            Map<String, Object> function = map(tool, "function");
            String name = str(function, "name");
            if (Set.of("list_files", "read_file", "inspect_file", "write_file", "delete_file").contains(name)) {
                Map<String, Object> properties = map(map(function, "parameters"), "properties");
                assertTrue(str(map(properties, "path"), "description").contains("项目相对路径"), name);
            }
        }
        boolean review = messages.stream().anyMatch(message -> str(message, "content").contains("阶段 kind=REVIEW"));
        boolean design = messages.stream().anyMatch(message -> str(message, "content").contains("阶段 kind=DESIGN"));
        if (mode == ReviewMode.ORDERED_REPAIR && !review && !design) {
            var completed = messages.stream().filter(message -> "tool".equals(message.get("role"))).toList();
            var tools = objects(payload.get("tools"));
            if (completed.size() == EDIT_STEPS.size()) {
                assertTrue(tools.isEmpty());
                var handoff = messages.getLast();
                assertEquals("user", handoff.get("role"));
                var lines = str(handoff, "content").lines().toList();
                assertTrue(lines.getLast().contains("新版验证尚未开始"));
                var expected = new ArrayList<Map<String, Object>>();
                for (int i = 0; i < completed.size(); i++) {
                    var step = EDIT_STEPS.get(i);
                    var receipt = mapper.readTree(str(completed.get(i), "content"));
                    expected.add(obj("tool", step.get("tool"), "path", step.get("path"),
                        "fileOperationId", receipt.get("sourceOperationId").asText()));
                }
                assertEquals(expected, mapper.readValue(lines.get(1), new TypeReference<List<Map<String, Object>>>() { }));
                return answer("Change saved. Platform check pending.");
            }
            var step = EDIT_STEPS.get(completed.size());
            assertEquals(1, tools.size());
            var function = map(tools.getFirst(), "function");
            assertEquals(step.get("tool"), function.get("name"));
            var properties = map(map(function, "parameters"), "properties");
            assertEquals(List.of(step.get("path")), map(properties, "path").get("enum"));
            if ("read_file".equals(step.get("tool"))) return toolCalls("read_file", List.of(str(step, "path")));
            Map<String, Object> read = mapper.readValue(str(completed.getLast(), "content"), new TypeReference<>() { });
            assertEquals(List.of(read.get("readVersion")), map(properties, "expectedVersion").get("enum"));
            boolean repair = messages.stream().anyMatch(message -> str(message, "content").contains("阶段 kind=REPAIR"));
            var args = obj("path", step.get("path"), "expectedVersion", read.get("readVersion"),
                "content", repair ? CONTENT.get("src/source.txt") : "needs correction\n");
            return obj("role", "assistant", "content", null, "tool_calls", List.of(obj("id", "ordered-" + id(), "type", "function",
                "function", obj("name", "write_file", "arguments", mapper.writeValueAsString(args)))));
        }
        if (mode == ReviewMode.EDIT_AND_REVIEW && messages.stream().anyMatch(message -> str(message, "content").contains("阶段 kind=IMPLEMENT"))) {
            List<Map<String, Object>> tools = messages.stream().filter(message -> "tool".equals(message.get("role"))).toList();
            if (tools.isEmpty()) return toolCalls("read_file", List.of("src/source.txt"));
            Map<String, Object> result = mapper.readValue(str(tools.getLast(), "content"), new TypeReference<>() { });
            assertFalse(result.containsKey("error"), result.toString());
            if (tools.size() == 1) {
                assertEquals("initial value\n", result.get("content"));
                Map<String, Object> edit = obj("path", "src/source.txt", "expectedVersion", result.get("readVersion"), "content", CONTENT.get("src/source.txt"));
                return obj("role", "assistant", "content", null, "tool_calls", List.of(obj("id", "edit-" + id(), "type", "function",
                    "function", obj("name", "write_file", "arguments", mapper.writeValueAsString(edit)))));
            }
            assertEquals(2, tools.size());
            return answer("Updated the required value.");
        }
        if (!review && !design) return answer("Source preserved.");

        List<String> received = new ArrayList<>();
        for (Map<String, Object> message : messages) {
            if (!"tool".equals(message.get("role"))) continue;
            Map<String, Object> result = mapper.readValue(str(message, "content"), new TypeReference<>() { });
            String path = str(result, "path");
            assertTrue(CONTENT.containsKey(path), result.toString());
            if (review && mode == ReviewMode.INSPECT_ONLY) {
                assertEquals(false, result.get("contentRead"));
                assertFalse(result.containsKey("content"));
            } else {
                boolean initial = design && mode == ReviewMode.EDIT_AND_REVIEW && "src/source.txt".equals(path);
                assertEquals(initial ? "initial value\n" : CONTENT.get(path), result.get("content"));
            }
            received.add(path);
        }
        if (design) {
            if (received.isEmpty()) return toolCalls("read_file", REVIEW_FILES);
            assertEquals(REVIEW_FILES, received);
            return answer("Source and validation rules checked.");
        }

        List<String> tools = objects(payload.get("tools")).stream().map(tool -> str(map(tool, "function"), "name")).toList();
        assertTrue(tools.contains("read_file"), tools.toString());
        assertTrue(Set.of("list_files", "read_file", "inspect_file", "search_files").containsAll(tools), tools.toString());
        boolean followup = "user".equals(messages.getLast().get("role"))
            && messages.stream().anyMatch(message -> "assistant".equals(message.get("role")) && APPROVAL.equals(message.get("content")));
        if (followup) {
            followups.add(str(messages.getLast(), "content"));
            if (mode == ReviewMode.PARTIAL_READ) return toolCalls("read_file", REVIEW_FILES.subList(1, REVIEW_FILES.size()));
            return answer(APPROVAL);
        }
        if (received.isEmpty()) {
            return switch (mode) {
                case NO_READ -> answer(APPROVAL);
                case INSPECT_ONLY -> toolCalls("inspect_file", REVIEW_FILES);
                case PARTIAL_READ -> toolCalls("read_file", List.of(REVIEW_FILES.getFirst()));
                case FULL_READ, EDIT_AND_REVIEW, ORDERED_REPAIR -> toolCalls("read_file", REVIEW_FILES);
            };
        }
        if (mode == ReviewMode.PARTIAL_READ && followups.isEmpty()) assertEquals(List.of(REVIEW_FILES.getFirst()), received);
        else assertEquals(REVIEW_FILES, received);
        return answer(APPROVAL);
    }

    private Map<String, Object> toolCalls(String name, List<String> paths) throws IOException {
        List<Map<String, Object>> calls = new ArrayList<>();
        for (String path : paths) {
            calls.add(obj("id", "review-tool-" + id(), "type", "function", "function",
                obj("name", name, "arguments", " " + mapper.writeValueAsString(obj("path", path)) + " ")));
        }
        return obj("role", "assistant", "content", null, "tool_calls", calls);
    }

    private Map<String, Object> answer(String content) {
        return obj("role", "assistant", "content", content);
    }

    private Map<String, Object> awaitTask() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(240);
        while (System.nanoTime() < deadline) {
            Map<String, Object> task = store.get("task", taskId);
            String state = str(task, "state");
            if (Set.of("WAITING_INPUT", "AWAITING_ACCEPTANCE").contains(state)) {
                try {
                    engine.requireExecutionSettled(taskId);
                    return task;
                } catch (ApiException exception) {
                    if (exception.status() != 409) throw exception;
                }
            }
            if (Set.of("FAILED", "UNKNOWN", "CANCELLED").contains(state)) {
                fail("Unexpected task state " + state + " error=" + task.get("error") + " server=" + errors);
            }
            Thread.sleep(50);
        }
        fail("Task timed out " + store.get("task", taskId) + " server=" + errors);
        return obj();
    }

    private Map<String, Object> reviewEvidence(Map<String, Object> task) {
        return objects(task.get("evidence")).stream().filter(item -> "REVIEW".equals(item.get("kind"))).findFirst().orElseThrow();
    }

    private List<Map<String, Object>> journal(String workspace) {
        return objects(runtime.fileToolJournal(workspace).get("operations"));
    }

    private void assertAcceptanceBlocked(String expectedState) {
        ApiException failure = assertThrows(ApiException.class, () -> engine.action(taskId, "accept", obj()));
        assertEquals(409, failure.status());
        Map<String, Object> task = store.get("task", taskId);
        assertEquals(expectedState, task.get("state"));
        assertFalse(task.containsKey("acceptanceRecord"));
        assertTrue(store.list("repositoryIntegrationCandidate").isEmpty());
    }

    private void assertAccepted() {
        engine.action(taskId, "accept", obj());
        Map<String, Object> task = store.get("task", taskId);
        assertEquals("COMPLETED", task.get("state"));
        assertEquals(task.get("version"), map(task, "acceptanceRecord").get("version"));
        assertEquals(1, store.list("repositoryIntegrationCandidate").size());
    }

    private static void git(Path cwd, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", cwd.toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("Git command timed out " + command);
        }
        assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }
}
