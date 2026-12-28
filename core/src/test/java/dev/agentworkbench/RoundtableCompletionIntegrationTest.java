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
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.strings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 独立 Worker 通过本地 HTTP 接口补证，按真实派发逐笔核对原件、工具权限和根预算。
 */
class RoundtableCompletionIntegrationTest {
    private enum Scenario { READ_AND_CORRECT, INCOMPLETE_SYNTHESIS, NO_DEVELOPMENT_BUDGET, SHORTEN_PROPOSAL, CORRECT_QUOTE, SHORTEN_TEXT, LOCAL_SCHEMA, LEGACY_HANDOFF, LEGACY_COMPARISON }

    private static final String FIXTURE_KEY = "roundtable-fixture-key";
    private static final String CUSTOM_ANSWER = "{\"answer\":\"保留结尾\",\"note\":\"" + FIXTURE_KEY + "\"}";
    private static final String LONG_DRAFT = "{\"answer\":\"" + "初稿".repeat(3100) + "\",\"note\":\"" + FIXTURE_KEY + "-end\"}";
    private static final Map<String, Object> CORRECTION = obj("finding", "源文件没有换行符", "verified", false);
    private static final List<Map<String, Object>> ASSESSMENTS = List.of(
        obj("proposal", "P1", "quote", "保留内容", "test", "只核对长度会漏掉同长度的替换", "source", "UNKNOWN"),
        obj("proposal", "P2", "quote", "保留结尾", "test", "追加换行会改变末尾字节", "source", "UNKNOWN"),
        obj("proposal", "P3", "quote", "逐字比较", "test", "忽略大小写会漏掉首字母变化", "source", "UNKNOWN"));
    private static final List<Map<String, Object>> DECISIONS = List.of(
        obj("critique", "C1", "reason", "采用完整内容比较以识别等长替换"),
        obj("critique", "C2", "reason", "保留末尾字节以免引入换行"),
        obj("critique", "C3", "reason", "比较时保留大小写"));

    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> requestIds = new CopyOnWriteArrayList<>();
    private final List<String> followups = new CopyOnWriteArrayList<>();
    private final List<String> errors = new CopyOnWriteArrayList<>();
    private ExecutionStore store;
    private WorkbenchEngine engine;
    private HttpServer server;

    @AfterEach
    void close() throws Exception {
        if (engine != null) engine.shutdown();
        if (server != null) server.stop(0);
        if (store != null) store.close();
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void earlierApiTasksKeepTheirOriginalHandoffThroughDispatchAndImplementation() throws Exception {
        var task = execute(Scenario.LEGACY_HANDOFF, 24);
        assertEquals("AWAITING_ACCEPTANCE", task.get("state"), str(task, "error"));
        var action = store.get("dispatchAction", str(task, "dispatchActionId"));
        assertEquals(3, map(action, "authorization").get("roundtableHandoffVersion"));
        var record = map(evidence(task, "synthesis"), "roundtable");
        assertFalse(record.containsKey("comparison"));
        assertEquals("COMPLETE", record.get("coverage"));
        assertEquals(6, objects(record.get("targets")).size());
        assertCharges(task, 8);
    }

    @Test
    void previousComparisonKeepsItsApprovedVersionThroughImplementation() throws Exception {
        var task = execute(Scenario.LEGACY_COMPARISON, 24);
        assertEquals("AWAITING_ACCEPTANCE", task.get("state"), str(task, "error"));
        var action = store.get("dispatchAction", str(task, "dispatchActionId"));
        assertEquals(4, map(action, "authorization").get("roundtableHandoffVersion"));
        var comparison = map(map(evidence(task, "synthesis"), "roundtable"), "comparison");
        assertEquals(9, objects(comparison.get("entries")).size());
        assertFalse(comparison.containsKey("sourceSummary"));
        assertCharges(task, 8);
    }

    @Test
    void targetedQuoteCorrectionKeepsTheBodyAndReachesSynthesisWithBothRequestIds() throws Exception {
        var task = execute(Scenario.CORRECT_QUOTE, 24);
        assertEquals("AWAITING_ACCEPTANCE", task.get("state"), str(task, "error"));
        assertCharges(task, 9);
        var action = store.get("dispatchAction", str(task, "dispatchActionId"));
        assertEquals(6, map(action, "authorization").get("roundtableHandoffVersion"));
        assertEquals(2, map(action, "authorization").get("roundtableCorrectionVersion"));
        var item = evidence(task, "critique-architect");
        assertRequests(item, 1);
        var record = map(item, "roundtable");
        assertNotEquals(record.get("initialRequestId"), record.get("finalRequestId"));
        assertEquals(obj("requested", List.of("P2"), "format", "FIELDS"), record.get("correction"));
        assertEquals("COMPLETE", record.get("coverage"));
        assertEquals("UNVERIFIED", record.get("independentSupportStatus"));
        assertEquals(CORRECTION, mapper.readValue(str(item, "output"), new TypeReference<Map<String, Object>>() { }));
        assertTrue(str(record, "initialOutput").contains("错误短引"));
        assertTrue(str(record, "finalOutput").contains("[REDACTED]"));
        assertFalse(str(record, "finalOutput").contains("answer"));
        var entries = objects(record.get("assessments"));
        assertEquals(3, entries.size());
        assertEquals(evidence(task, "proposal-developer").get("id"), entries.get(1).get("evidenceId"));
        assertEquals("保留结尾", entries.get(1).get("quote"));
        assertEquals("逐字比对 [REDACTED]", entries.get(1).get("test"));
        var synthesis = map(evidence(task, "synthesis"), "roundtable");
        var comparison = map(synthesis, "comparison");
        var verdicts = objects(synthesis.get("verdicts"));
        assertEquals(9, verdicts.size());
        assertEquals("REJECT", verdicts.get(3).get("stance"));
        assertEquals(item.get("id"), verdicts.get(3).get("evidenceId"));
        assertEquals("VERIFY", verdicts.getLast().get("stance"));
        assertTrue(strings(synthesis.get("pending")).contains("C3 对 P3 的质疑待核实"));
        assertEquals(0, comparison.get("references"));
        assertEquals(List.of(), comparison.get("citedSources"));
        assertEquals(obj("baselineReferences", 0, "fileReferences", 0, "confirmedFileReferences", 0,
            "distinctFileContents", 0), comparison.get("sourceSummary"));
        var index = objects(comparison.get("entries"));
        assertEquals(9, index.size());
        assertEquals("P2", index.get(3).get("proposal"));
        assertEquals("C1", index.get(3).get("critique"));
        assertEquals(RetrievalLedger.digest("4:保留结尾逐字比对 [REDACTED]"), index.get(3).get("opinionSha256"));
        assertEquals(index.get(3).get("opinionSha256"), verdicts.get(3).get("opinionSha256"));
        assertTrue(index.stream().allMatch(entry -> "FINAL".equals(entry.get("state")) && "UNKNOWN".equals(entry.get("source"))));
    }

    @Test
    void localSchemaConstrainsOnlyTheCorrectionAndPreservesTheOriginalReadOnlyRun() throws Exception {
        var task = execute(Scenario.LOCAL_SCHEMA, 24);
        assertEquals("AWAITING_ACCEPTANCE", task.get("state"), str(task, "error"));
        assertCharges(task, 9);
        var action = store.get("dispatchAction", str(task, "dispatchActionId"));
        assertEquals(4, map(action, "authorization").get("roundtableCorrectionVersion"));
        var item = evidence(task, "critique-architect");
        assertRequests(item, 1);
        var record = map(item, "roundtable");
        assertEquals("COMPLETE", record.get("coverage"));
        assertEquals(obj("requested", List.of("T2"), "format", "FIELDS", "textLimits", obj("T2", 20)), record.get("correction"));
        assertEquals(obj("file", "sample", "bytes", 6, "verified", false, "analysis", "保留原始文件字节"),
            mapper.readValue(str(item, "output"), new TypeReference<Map<String, Object>>() { }));
    }

    @Test
    void structuredCorrectionKeepsVerifiedDataAndForwardsOnlyTheCombinedBody() throws Exception {
        var task = execute(Scenario.SHORTEN_TEXT, 24);
        assertEquals("AWAITING_ACCEPTANCE", task.get("state"), str(task, "error"));
        assertCharges(task, 9);
        var item = evidence(task, "critique-architect");
        assertRequests(item, 1);
        var record = map(item, "roundtable");
        assertEquals("COMPLETE", record.get("coverage"));
        assertEquals(obj("requested", List.of("T2"), "format", "FIELDS"), record.get("correction"));
        assertEquals(obj("limit", 20, "initialLongest", 24, "finalLongest", 8), record.get("paragraphCheck"));
        assertEquals(3, objects(record.get("assessments")).size());
        assertEquals("{\"corrections\":{\"T2\":\"保留原始文件字节\"}}", record.get("finalOutput"));
        assertEquals(obj("file", "sample", "bytes", 6, "verified", false, "analysis", "保留原始文件字节"),
            mapper.readValue(str(item, "output"), new TypeReference<Map<String, Object>>() { }));
    }

    @Test
    void proposalLengthUsesTheOriginalReadOnlyRunAndOneAdditionalRequest() throws Exception {
        var task = execute(Scenario.SHORTEN_PROPOSAL, 24);
        assertEquals("AWAITING_ACCEPTANCE", task.get("state"), str(task, "error"));
        assertCharges(task, 9);
        var action = store.get("dispatchAction", str(task, "dispatchActionId"));
        assertEquals(20, map(action, "authorization").get("roundtableParagraphLimit"));
        var original = evidence(task, "proposal-architect");
        assertRequests(original, 1);
        var record = map(original, "roundtable");
        assertEquals("RECORDED", record.get("coverage"));
        assertEquals(obj("limit", 20, "initialLongest", 24, "finalLongest", 4), record.get("paragraphCheck"));
        assertTrue(str(record, "feedback").contains("24 字"));
        assertTrue(strings(record.get("gaps")).isEmpty());
        assertEquals("保留内容", original.get("output"));
        assertEquals("保留内容".repeat(6), record.get("initialOutput"));
        var critique = map(evidence(task, "critique-architect"), "roundtable");
        assertEquals(0, critique.get("followupCalls"));
        assertEquals(8, map(critique, "paragraphCheck").get("finalLongest"));
        assertEquals("UNVERIFIED", critique.get("independentSupportStatus"));
    }

    @Test
    void correctionKeepsFullRedactedDraftAndChargesBothReadAndFinalRequests() throws Exception {
        var task = execute(Scenario.READ_AND_CORRECT, 24);
        assertEquals("AWAITING_ACCEPTANCE", task.get("state"), str(task, "error"));
        assertCharges(task, 10);
        var evidence = evidence(task, "critique-architect");
        var roundtable = map(evidence, "roundtable");
        assertRequests(evidence, 2);
        assertEquals(true, store.get("modelRequest", str(roundtable, "initialRequestId")).get("outputTruncated"));
        assertEquals(LONG_DRAFT.replace(FIXTURE_KEY, "[REDACTED]"), roundtable.get("initialOutput"));
        assertEquals(critique(), roundtable.get("finalOutput"));
        assertEquals(CORRECTION, mapper.readValue(str(evidence, "output"), new TypeReference<Map<String, Object>>() { }));
        assertEquals("COMPLETE", roundtable.get("coverage"));
        assertEquals(3, objects(roundtable.get("assessments")).size());
        assertFalse(strings(roundtable.get("pending")).isEmpty());
        assertEquals("UNVERIFIED", roundtable.get("independentSupportStatus"));
    }

    @Test
    void teamSynthesisKeepsUnresolvedDecisionAfterOneReadOnlyFollowup() throws Exception {
        var task = execute(Scenario.INCOMPLETE_SYNTHESIS, 24);
        assertEquals("AWAITING_ACCEPTANCE", task.get("state"), str(task, "error"));
        assertCharges(task, 9);
        var evidence = evidence(task, "synthesis");
        var roundtable = map(evidence, "roundtable");
        assertRequests(evidence, 1);
        assertEquals("INCOMPLETE", roundtable.get("coverage"));
        assertEquals(synthesis("汇总初稿", 2), roundtable.get("initialOutput"));
        assertEquals(obj("requested", List.of("C3"), "format", "FULL"), roundtable.get("correction"));
        assertEquals(synthesis("保留两项判断，第三项待核对", 2), roundtable.get("finalOutput"));
        assertEquals("保留两项判断，第三项待核对", evidence.get("output"));
        assertEquals(List.of("C1", "C2"), objects(roundtable.get("decisions")).stream().map(item -> item.get("critique")).toList());
        assertEquals(roundtable.get("decisions"), map(roundtable, "initialFields").get("decisions"));
        assertTrue(strings(roundtable.get("gaps")).stream().anyMatch(gap -> gap.contains("C3")));
        assertTrue(store.list("subtask").isEmpty());
    }

    @Test
    void exhaustedDevelopmentBudgetPreservesCustomJsonAndOnlyFundsIndependentReview() throws Exception {
        var task = execute(Scenario.NO_DEVELOPMENT_BUDGET, 5);
        assertEquals("WAITING_INPUT", task.get("state"), str(task, "error"));
        assertCharges(task, 4);
        assertEquals(List.of("proposal-architect", "proposal-developer", "proposal-tester", "critique-architect", "review"),
            requestIds.stream().map(id -> store.get("modelRequest", id).get("stage")).toList());
        var evidence = evidence(task, "critique-architect");
        var roundtable = map(evidence, "roundtable");
        assertRequests(evidence, 0);
        assertEquals("INCOMPLETE", roundtable.get("coverage"));
        assertEquals(CUSTOM_ANSWER.replace(FIXTURE_KEY, "[REDACTED]"), evidence.get("output"));
        assertEquals(evidence.get("output"), roundtable.get("initialOutput"));
        assertTrue(strings(roundtable.get("pending")).stream().anyMatch(item -> item.contains("开发额度")));
        assertFalse(task.containsKey("acceptanceRecord"));
    }

    private void assertCharges(Map<String, Object> task, int developmentCalls) {
        var budget = map(task, "budget");
        assertEquals(developmentCalls, budget.get("usedDevelopmentCalls"));
        assertEquals(1, budget.get("usedReservedCalls"));
        assertEquals(developmentCalls + 1, budget.get("usedCalls"));
        assertEquals(developmentCalls + 1, requestIds.size());
        assertEquals(requestIds.size(), store.list("modelRequest").size());
        assertFalse(task.toString().contains(FIXTURE_KEY));
    }

    private void assertRequests(Map<String, Object> evidence, int followupCalls) {
        var roundtable = map(evidence, "roundtable");
        var run = store.get("agentRun", str(evidence, "agentRunId"));
        var requests = requestIds.stream().map(id -> store.get("modelRequest", id))
            .filter(request -> run.get("id").equals(request.get("agentRunId"))).toList();
        assertEquals(followupCalls + 1, requests.size());
        assertEquals(requests.size(), run.get("calls"));
        assertEquals(requests.getFirst().get("id"), roundtable.get("initialRequestId"));
        assertEquals(requests.getLast().get("id"), roundtable.get("finalRequestId"));
        assertEquals(followupCalls, roundtable.get("followupCalls"));
        assertEquals(followupCalls > 0 ? 1 : 0, followups.size());
        if (followupCalls > 0) {
            String feedback = str(roundtable, "feedback");
            assertTrue(feedback.contains("补证"));
            assertTrue(followups.getFirst().contains(feedback));
        }
        for (var request : requests) {
            assertEquals("SUCCEEDED", request.get("state"));
            assertEquals("reply-" + request.get("id"), request.get("responseId"));
            assertEquals(run.get("workerLeaseId"), request.get("workerLeaseId"));
            assertFalse(request.toString().contains(FIXTURE_KEY));
        }
    }

    private Map<String, Object> evidence(Map<String, Object> task, String stage) {
        return objects(task.get("evidence")).stream().filter(item -> stage.equals(item.get("stage"))
            && "AGENT".equals(item.get("kind"))).findFirst().orElseThrow();
    }

    private Map<String, Object> execute(Scenario scenario, int maxCalls) throws Exception {
        Path source = Files.createDirectory(directory.resolve("source"));
        Files.writeString(source.resolve("sample.txt"), "Sample");
        Files.writeString(source.resolve("verify.mjs"), "import {readFileSync} from 'node:fs'; if (readFileSync('sample.txt','utf8') !== 'Sample') process.exit(1);");
        git(source, "init", "--initial-branch=main");
        git(source, "add", ".");
        git(source, "-c", "user.name=Roundtable Fixture", "-c", "user.email=roundtable@example.invalid", "commit", "-m", "init");

        String data = directory.resolve("data").toString();
        store = new ExecutionStore(mapper, data);
        var runtime = new ProcessWorkspaceRuntime(mapper, data);
        var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        catalog.defaults();
        if (scenario == Scenario.READ_AND_CORRECT) {
            var profile = store.get("profile", "builtin-architect");
            profile.put("capabilities", List.of("read"));
            catalog.saveProfile(profile);
        }
        engine = new WorkbenchEngine(store, catalog, runtime, new ResourceManager(), mapper);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> respond(exchange, scenario));
        server.start();
        var route = catalog.saveRoute(obj("name", "Roundtable API", "engine", "API", "model", "fixture", "apiKey", FIXTURE_KEY,
            "provider", scenario == Scenario.LOCAL_SCHEMA ? "Ollama" : "fixture",
            "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"));
        var project = catalog.importProject(obj("name", "Roundtable", "path", source.toString()));
        String goal = "保留 sample.txt 的原始字节";
        boolean limited = scenario == Scenario.SHORTEN_PROPOSAL || scenario == Scenario.SHORTEN_TEXT || scenario == Scenario.LOCAL_SCHEMA;
        if (limited) goal += "。每段限 20 字。";
        var task = catalog.createTask(obj("projectId", project.get("id"), "routeId", route.get("id"), "mode", "ROUNDTABLE",
            "title", "核对文件内容", "goal", goal, "budget", obj("maxCalls", maxCalls, "reserveCalls", 1),
            "collaboration", obj("enabled", scenario == Scenario.INCOMPLETE_SYNTHESIS),
            "contract", obj("scope", List.of("sample.txt"), "acceptance", List.of("字节完全一致"), "commands", List.of("node verify.mjs"))));
        assertEquals(6, task.get("roundtableHandoffVersion"));
        assertEquals(scenario == Scenario.LOCAL_SCHEMA ? 4 : 2, task.get("roundtableCorrectionVersion"));
        assertEquals(limited, task.containsKey("roundtableParagraphLimit"));
        String taskId = str(task, "id");
        if (scenario == Scenario.LEGACY_HANDOFF) {
            store.editTask(taskId, draft -> draft.put("roundtableHandoffVersion", 3), null, "");
        } else if (scenario == Scenario.LEGACY_COMPARISON) {
            store.editTask(taskId, draft -> draft.put("roundtableHandoffVersion", 4), null, "");
        }
        engine.action(taskId, "approve", obj());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(240);
        while (System.nanoTime() < deadline) {
            task = store.get("task", taskId);
            String state = str(task, "state");
            if (Set.of("WAITING_INPUT", "AWAITING_ACCEPTANCE", "UNKNOWN", "FAILED", "CANCELLED").contains(state)
                    && store.get("taskExecution", str(task, "taskExecutionId")).containsKey("endedAt")) return task;
            Thread.sleep(50);
        }
        return fail("任务未结束 " + task.get("state") + " / " + task.get("currentStage") + " / " + errors);
    }

    private void respond(HttpExchange exchange, Scenario scenario) throws IOException {
        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String digest = RetrievalLedger.digest(body);
            var request = store.list("modelRequest").stream().filter(item -> digest.equals(item.get("inputDigest"))
                && "DISPATCHING".equals(item.get("state"))).findFirst().orElseThrow();
            requestIds.add(str(request, "id"));
            var run = store.get("agentRun", str(request, "agentRunId"));
            assertEquals(request.get("sequence"), run.get("calls"));
            assertEquals(requestIds.size(), map(store.get("task", str(request, "taskId")), "budget").get("usedCalls"));
            assertEquals("LOCAL_PROCESS", request.get("deployment"));
            assertNotEquals(ProcessHandle.current().pid(), ((Number) request.get("executorPid")).longValue());
            var reply = reply(scenario, request, mapper.readValue(body, new TypeReference<>() { }));
            byte[] response = mapper.writeValueAsBytes(obj("id", "reply-" + request.get("id"), "model", "fixture",
                "choices", List.of(obj("message", reply, "finish_reason", reply.containsKey("tool_calls") ? "tool_calls" : "stop")),
                "usage", obj("prompt_tokens", 10, "completion_tokens", 5)));
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        } catch (Throwable failure) {
            errors.add(failure.toString());
            exchange.sendResponseHeaders(500, -1);
        } finally {
            exchange.close();
        }
    }

    private Map<String, Object> reply(Scenario scenario, Map<String, Object> request, Map<String, Object> payload) throws IOException {
        String stage = str(request, "stage");
        int sequence = num(request, "sequence", 0);
        var messages = objects(payload.get("messages"));
        if (scenario == Scenario.LEGACY_HANDOFF && Set.of("synthesis", "implement").contains(stage)) {
            assertFalse(messages.toString().contains("crossChecks"));
            assertTrue(messages.toString().contains("assessments"));
            assertTrue(messages.toString().contains("忽略大小写会漏掉首字母变化"));
        }
        if ("synthesis".equals(stage)) {
            boolean current = scenario != Scenario.LEGACY_HANDOFF && scenario != Scenario.LEGACY_COMPARISON;
            assertEquals(current, messages.toString().contains("\"verdicts\""));
        }
        if (scenario == Scenario.CORRECT_QUOTE && "implement".equals(stage)) {
            assertTrue(messages.toString().contains("\"label\":\"P2C1\",\"stance\":\"REJECT\""));
            assertTrue(messages.toString().contains("C3 对 P3 的质疑待核实"));
        }
        var tools = objects(payload.get("tools")).stream().map(tool -> str(map(tool, "function"), "name")).toList();
        if (scenario == Scenario.READ_AND_CORRECT && stage.endsWith("-architect")) {
            assertTrue(tools.contains("read_file"));
            assertFalse(tools.contains("search_files"), tools.toString());
        }
        if (sequence > 1) {
            assertTrue(tools.contains("read_file"));
            assertTrue(Set.of("list_files", "read_file", "inspect_file", "search_files").containsAll(tools), tools.toString());
            if ("user".equals(messages.getLast().get("role"))) followups.add(str(messages.getLast(), "content"));
        }
        boolean constrained = scenario == Scenario.LOCAL_SCHEMA && stage.equals("critique-architect") && sequence == 2;
        assertEquals(constrained, payload.containsKey("response_format"));
        if (constrained) {
            var format = map(payload, "response_format");
            assertEquals("json_schema", format.get("type"));
            var schema = map(map(format, "json_schema"), "schema");
            assertEquals(List.of("corrections"), schema.get("required"));
            assertEquals(false, schema.get("additionalProperties"));
            var fields = map(map(schema, "properties"), "corrections");
            assertEquals(List.of("T2"), fields.get("required"));
            assertEquals(false, fields.get("additionalProperties"));
            assertEquals(obj("T2", obj("type", "string", "minLength", 1, "maxLength", 20)), fields.get("properties"));
        }
        if (scenario == Scenario.SHORTEN_TEXT || scenario == Scenario.LOCAL_SCHEMA) {
            if ("critique-architect".equals(stage)) {
                if (sequence == 1) {
                    var body = obj("file", "sample", "bytes", 6, "verified", false, "analysis", "文件原文".repeat(6));
                    return answer(mapper.writeValueAsString(obj("roundtable", "CRITIQUE", "answer", body, "assessments", ASSESSMENTS)));
                }
                assertEquals(2, sequence);
                String feedback = str(messages.getLast(), "content");
                assertTrue(feedback.contains("\"corrections\":{\"T2\""));
                assertFalse(feedback.contains("verified"));
                return answer("{\"corrections\":{\"T2\":\"保留原始文件字节\"}}");
            }
            if ("synthesis".equals(stage)) {
                String prompt = messages.toString();
                assertTrue(prompt.contains("保留原始文件字节"));
                assertTrue(prompt.contains("verified"));
                assertFalse(prompt.contains("文件原文".repeat(6)));
            }
        }
        if (scenario == Scenario.CORRECT_QUOTE) {
            if ("critique-architect".equals(stage)) {
                if (sequence == 1) return answer(critique().replace("保留结尾", "错误短引"));
                assertEquals(2, sequence);
                String feedback = str(messages.getLast(), "content");
                assertTrue(feedback.contains("\"corrections\":{\"P2\""));
                assertFalse(feedback.contains("\"P1\""));
                return answer(mapper.writeValueAsString(obj("corrections", obj("P2", obj("quote", "保留结尾",
                    "test", "逐字比对 " + FIXTURE_KEY, "source", "UNKNOWN")))));
            }
            if ("synthesis".equals(stage)) {
                String prompt = messages.toString();
                assertTrue(prompt.contains("逐字比对 [REDACTED]"));
                assertTrue(prompt.contains("crossChecks"));
                assertTrue(prompt.contains("0 条引用指向 0 份原件"));
                assertTrue(prompt.contains("源文件没有换行符"));
                assertFalse(prompt.contains("错误短引"));
                assertFalse(prompt.contains(FIXTURE_KEY));
            }
        }
        if ("proposal-architect".equals(stage) && scenario == Scenario.SHORTEN_PROPOSAL) {
            assertTrue(str(messages.getLast(), "content").contains("每段最多 20 字"));
            if (sequence == 1) return answer("保留内容".repeat(6));
            assertEquals(2, sequence);
            return answer("保留内容");
        }
        if ("critique-architect".equals(stage) && scenario == Scenario.READ_AND_CORRECT) {
            if (sequence == 1) return answer(LONG_DRAFT);
            if (sequence == 2) {
                return obj("role", "assistant", "content", null, "tool_calls", List.of(obj("type", "function", "id", "read-original",
                    "function", obj("name", "read_file", "arguments", "{\"path\":\"sample.txt\"}"))));
            }
            assertEquals(3, sequence);
            assertEquals("read-original", messages.getLast().get("tool_call_id"));
            assertEquals("Sample", mapper.readTree(str(messages.getLast(), "content")).path("content").asText());
        }
        if ("critique-architect".equals(stage) && scenario == Scenario.NO_DEVELOPMENT_BUDGET) return answer(CUSTOM_ANSWER);
        if ("synthesis".equals(stage) && scenario == Scenario.INCOMPLETE_SYNTHESIS) {
            if (sequence == 1) {
                assertTrue(tools.contains("delegate_agent"));
                return answer(synthesis("汇总初稿", 2));
            }
            assertEquals(2, sequence);
            return answer(synthesis("保留两项判断，第三项待核对", 2));
        }
        assertTrue(sequence == 1 || "critique-architect".equals(stage));
        return switch (stage) {
            case "proposal-architect" -> answer("保留内容");
            case "proposal-developer" -> answer("保留结尾");
            case "proposal-tester" -> answer("逐字比较");
            case "critique-architect", "critique-developer", "critique-tester" -> answer(critique());
            case "synthesis" -> answer(synthesis("保留原始字节", 3));
            case "implement" -> answer("已保留文件，待验证");
            case "review" -> answer("{\"approved\":true,\"issues\":[]}");
            default -> fail("意外阶段 " + stage);
        };
    }

    private Map<String, Object> answer(String content) {
        return obj("role", "assistant", "content", content);
    }

    private String critique() throws IOException {
        return mapper.writeValueAsString(obj("roundtable", "CRITIQUE", "answer", CORRECTION, "assessments", ASSESSMENTS));
    }

    private String synthesis(String answer, int count) throws IOException {
        return mapper.writeValueAsString(obj("roundtable", "SYNTHESIS", "answer", answer, "decisions", DECISIONS.subList(0, count),
            "verdicts", obj("P1C1", "ACCEPT", "P1C2", "ACCEPT", "P1C3", "ACCEPT", "P2C1", "REJECT", "P2C2", "ACCEPT",
                "P2C3", "ACCEPT", "P3C1", "ACCEPT", "P3C2", "ACCEPT", "P3C3", "VERIFY"),
            "recommendation", "保留文件原文", "counterexample", "只检查长度无法发现等长替换", "unknowns", "执行验证命令核对磁盘内容"));
    }

    private static void git(Path source, String... arguments) throws Exception {
        var command = new ArrayList<>(List.of("git", "-C", source.toString()));
        command.addAll(List.of(arguments));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("Git 命令超时 " + command);
        }
        assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }
}
