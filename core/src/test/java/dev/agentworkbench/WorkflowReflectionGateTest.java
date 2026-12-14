package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.management.HotSpotDiagnosticMXBean.ThreadDumpFormat;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.mcp.StageInputMcpController;
import dev.agentworkbench.mcp.StageInputMcpRegistry;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 校验圆桌证据去重审计、REFLECT 节点类型与单次受控反思核查闭环。
 */
class WorkflowReflectionGateTest {
    private static final String STAGE_DESKTOP_TOKEN = "reflection-stage-desktop-token-over-24-characters";
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private ExecutionStore store;
    private WorkspaceRuntime runtime;
    private WorkbenchCatalog catalog;
    private WorkbenchEngine engine;
    private HttpServer server;
    private ExecutorService httpWorkers;
    private Map<String, Object> project;
    private Map<String, Object> rootRoute;
    private final AtomicInteger calls = new AtomicInteger();
    private final List<String> prompts = new CopyOnWriteArrayList<>();
    private final List<String> errors = new CopyOnWriteArrayList<>();
    private final AtomicReference<Fixture> fixture = new AtomicReference<>();
    private final CapturingStageInputs stageInputs = new CapturingStageInputs();
    private MockMvc stageMvc;

    @FunctionalInterface
    private interface Fixture {
        Map<String, Object> respond(String prompt, List<Map<String, Object>> results, List<String> tools) throws Exception;
    }

    @BeforeEach
    void setUp() throws Exception {
        Path source = Files.createDirectories(directory.resolve("reflect-fixture"));
        Files.createDirectories(source.resolve("src"));
        Files.writeString(source.resolve("src/app.txt"), "verified-fact\n");
        Files.writeString(source.resolve("verify.mjs"), "console.log('verified');\n");
        git(source, "init", "--initial-branch=main");
        git(source, "config", "user.name", "Reflect Fixture");
        git(source, "config", "user.email", "reflect@example.invalid");
        git(source, "config", "core.autocrlf", "false");
        git(source, "add", ".");
        git(source, "commit", "-m", "init reflect fixture");

        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        runtime = new ProcessWorkspaceRuntime(mapper, directory.resolve("data").toString(), stageInputs);
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        catalog.defaults();
        ResourceManager resources = new ResourceManager();
        engine = new WorkbenchEngine(store, catalog, runtime, resources, mapper);
        project = catalog.importProject(obj("name", "Reflect Project", "path", source.toString()));

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpWorkers = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(httpWorkers);
        server.createContext("/", exchange -> {
            try {
                Map<String, Object> payload = mapper.readValue(exchange.getRequestBody().readAllBytes(), new TypeReference<>() {});
                int index = calls.incrementAndGet();
                String mergedPrompt = objects(payload.get("messages")).stream()
                    .map(message -> str(message, "content"))
                    .reduce("", (left, right) -> left + "\n" + right);
                prompts.add(mergedPrompt);
                List<Map<String, Object>> results = objects(payload.get("messages")).stream()
                    .filter(message -> "tool".equals(str(message, "role"))).toList();
                List<String> tools = objects(payload.get("tools")).stream().map(tool -> str(map(tool, "function"), "name")).toList();
                Map<String, Object> reply;
                if (fixture.get() != null) {
                    reply = fixture.get().respond(mergedPrompt, results, tools);
                } else if (mergedPrompt.contains("阶段 kind=REVIEW")) {
                    reply = answer("{\"approved\":true,\"issues\":[]}");
                } else if (mergedPrompt.contains("【反思核查轮次】")) {
                    if (results.isEmpty()) {
                        reply = toolCalls(tool("read_file", obj("path", "src/app.txt")));
                    } else {
                        assertTrue(str(results.getFirst(), "content").contains("verified-fact"));
                        reply = answer("已读取 src/app.txt 的真实内容 verified-fact，并剔除重复来源假设。");
                    }
                } else if (mergedPrompt.contains("节点：reflect-check")) {
                    reply = answer("初步结论仍需核查源文件 " + WorkflowReflectionGate.UNVERIFIED_MARKER);
                } else {
                    reply = answer("独立提案：基于仓库基线的可验证事实。");
                }
                byte[] bytes = mapper.writeValueAsBytes(obj(
                    "id", "reflect-resp-" + index,
                    "model", "fixture",
                    "choices", List.of(obj("message", reply, "finish_reason", reply.containsKey("tool_calls") ? "tool_calls" : "stop")),
                    "usage", obj("prompt_tokens", 12, "completion_tokens", 8)
                ));
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (Throwable error) {
                errors.add(error.toString());
                exchange.sendResponseHeaders(500, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        rootRoute = catalog.saveRoute(obj(
            "name", "Reflect API",
            "engine", "API",
            "model", "fixture",
            "provider", "fixture",
            "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
            "enabled", true
        ));
        stageMvc = MockMvcBuilders.standaloneSetup(new StageInputMcpController(stageInputs, mapper))
            .setControllerAdvice(new ApiErrors()).addFilters(new LocalAccessFilter(STAGE_DESKTOP_TOKEN, new McpAccessRegistry(), stageInputs)).build();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (engine != null) engine.shutdown();
        if (server != null) server.stop(0);
        if (httpWorkers != null) httpWorkers.shutdownNow();
        if (store != null) store.close();
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void detectsDuplicateProposalEchoesWithoutInflatingIndependentCount() {
        Map<String, Object> first = proposal("att-1", "同一猜测内容");
        Map<String, Object> second = proposal("att-2", "  同一猜测内容 \n");
        List<Map<String, Object>> ancestors = List.of(first, second, first);
        Map<String, Object> audit = WorkflowReflectionGate.auditAncestors(store, ancestors);
        assertEquals(2, num(audit, "proposalNodeCount", 0));
        assertEquals(2, num(audit, "validatedAncestorCount", 0));
        assertEquals(1, num(audit, "distinctProposalOutputCount", 0));
        assertEquals("UNVERIFIED", str(audit, "independentSupportStatus"));
        assertFalse(audit.containsKey("independentProposalCount"));
        assertTrue(bool(audit, "duplicateProposalEchoDetected", false));

        WorkflowReflectionGate.Decision decision = WorkflowReflectionGate.evaluate(
            obj("id", "synthesis", "kind", "SYNTHESIS"),
            "汇总方案直接采纳两票一致结论；duplicate 仅作为文字出现",
            1,
            4,
            obj("maxCalls", 16, "reserveCalls", 4, "usedCalls", 2),
            audit
        );
        assertTrue(decision.shouldReflect());
        assertEquals("DUPLICATE_PROPOSAL_ECHO_UNADDRESSED", decision.reason());

        WorkflowReflectionGate.Decision exhausted = WorkflowReflectionGate.evaluate(
            obj("id", "synthesis", "kind", "SYNTHESIS"),
            "仍缺证据 " + WorkflowReflectionGate.UNVERIFIED_MARKER,
            4,
            4,
            obj("maxCalls", 16, "reserveCalls", 4, "usedCalls", 2),
            audit
        );
        assertFalse(exhausted.shouldReflect());
        assertEquals("NODE_CALL_LIMIT_REACHED", exhausted.reason());
    }

    @Test
    void differentProposalTextDoesNotProveIndependentFactsAndForeignEvidenceIsRejected() {
        Map<String, Object> first = proposal("att-1", "同一猜测由第一位角色转述");
        Map<String, Object> second = proposal("att-2", "第二位角色换了一种表达复述同一猜测");
        Map<String, Object> audit = WorkflowReflectionGate.auditAncestors(store, List.of(first, second));
        assertEquals(2, num(audit, "distinctProposalOutputCount", 0));
        assertEquals("UNVERIFIED", str(audit, "independentSupportStatus"));
        second.put("evidenceId", first.get("evidenceId"));
        assertEquals(409, assertThrows(ApiException.class,
            () -> WorkflowReflectionGate.auditAncestors(store, List.of(first, second))).status());
    }

    @Test
    void budgetCheckUsesRemainingReserveWithoutSpendingIt() {
        Map<String, Object> budget = obj("maxCalls", 8, "reserveCalls", 4, "usedCalls", 5, "usedReservedCalls", 2);
        WorkflowReflectionGate.Decision allowed = WorkflowReflectionGate.evaluate(obj("id", "reflect", "kind", "REFLECT"),
            WorkflowReflectionGate.UNVERIFIED_MARKER, 1, 4, budget, obj());
        assertTrue(allowed.shouldReflect());
        assertEquals(5, num(budget, "usedCalls", 0));
        budget.put("usedCalls", 6);
        WorkflowReflectionGate.Decision denied = WorkflowReflectionGate.evaluate(obj("id", "reflect", "kind", "REFLECT"),
            WorkflowReflectionGate.UNVERIFIED_MARKER, 1, 4, budget, obj());
        assertFalse(denied.shouldReflect());
        assertEquals("ROOT_DEVELOPMENT_BUDGET_EXHAUSTED", denied.reason());
    }

    @Test
    void legacyTaskWaitsForCorrectedInputsBeforeAnyDispatchAndPreservesItsSnapshot() throws Exception {
        Map<String, Object> first = node("first", false, 2, List.of());
        first.put("kind", "PROPOSAL");
        Map<String, Object> second = node("second", false, 2, List.of("first"));
        second.put("kind", "PROPOSAL");
        second.put("inputs", List.of("goal"));
        String taskId = str(createTask(List.of(first, second), 16, 4), "id");
        Map<String, Object> task = store.get("task", taskId);
        Map<String, Object> snapshot = map(task, "workflow");
        Map<String, Object> selection = obj("definitionId", snapshot.get("definitionId"), "version", snapshot.get("version"),
            "digest", snapshot.get("digest"), "rootRouteVersion", rootRoute.get("version"), "allowedRouteVersions", obj());
        Map<String, Object> dsl = map(snapshot, "dsl");
        objects(dsl.get("nodes")).getLast().put("inputs", List.of("first:result"));
        snapshot.put("digest", catalog.workflows().digest(dsl, objects(snapshot.get("agentDefinitions"))));
        snapshot.put("snapshotDigest", catalog.workflows().snapshotDigest(snapshot));
        store.put("task", task);

        engine.action(taskId, "approve", obj());
        Map<String, Object> waiting = awaitTask(taskId, Set.of("WAITING_INPUT", "AWAITING_ACCEPTANCE"));
        assertEquals("WAITING_INPUT", waiting.get("state"));
        assertTrue(str(waiting, "error").contains("独立提案"));
        assertEquals(snapshot, waiting.get("workflow"));
        assertTrue(store.list("workflowRun").isEmpty());
        assertTrue(store.list("workflowNodeAttempt").isEmpty());
        assertTrue(store.list("modelRequest").isEmpty());
        assertEquals(0, calls.get());

        engine.action(taskId, "workflow-restart", obj("selection", selection, "expectedSnapshotDigest", snapshot.get("snapshotDigest"),
            "expectedRunId", "", "expectedVersion", runtime.fingerprint(str(waiting, "workspace")), "note", "已核对独立提案的输入"));
        engine.action(taskId, "approve", obj());
        Map<String, Object> settled = awaitTask(taskId);
        assertEquals(snapshot, objects(settled.get("workflowHistory")).getFirst().get("snapshot"));
        assertEquals(1, store.list("workflowRun").size());
        assertEquals(2, store.list("workflowNodeAttempt").size());
    }

    @Test
    void synthesisAuditsRelayedProposalsOnceAndKeepsIndirectEvidenceLocalOnRetry() throws Exception {
        Map<String, Object> first = node("first", false, 2, List.of());
        Map<String, Object> second = node("second", false, 2, List.of("first"));
        second.put("inputs", List.of());
        Map<String, Object> excluded = node("excluded", false, 2, List.of());
        for (Map<String, Object> proposal : List.of(first, second, excluded)) {
            proposal.put("kind", "PROPOSAL");
        }
        Map<String, Object> left = node("left", false, 2, List.of("first"));
        left.put("kind", "CRITIQUE");
        left.put("outputs", List.of("objections"));
        Map<String, Object> right = node("right", false, 2, List.of("first", "second"));
        right.put("kind", "CRITIQUE");
        Map<String, Object> synthesis = node("synthesis", false, 2, List.of("left", "right", "excluded"));
        synthesis.put("kind", "SYNTHESIS");
        synthesis.put("inputs", List.of("objections", "right:result"));

        AtomicInteger followups = new AtomicInteger();
        fixture.set((prompt, results, tools) -> {
            if (prompt.contains("阶段 kind=REVIEW")) return answer("{\"approved\":true,\"issues\":[]}");
            if (prompt.contains("阶段 kind=PROPOSAL")) return answer("proposal-private-text");
            if (prompt.contains("阶段 kind=CRITIQUE")) return answer("distinct-objection");
            if (!prompt.contains("【反思核查轮次】")) return answer("汇总两份质疑意见");
            if (followups.incrementAndGet() == 1) return answer("需要复核 " + WorkflowReflectionGate.UNVERIFIED_MARKER);
            return answer("同一猜测被重复转述，保留分歧和未决项。");
        });
        String taskId = str(createTask(List.of(synthesis, left, right, first, second, excluded), 32, 4), "id");
        engine.action(taskId, "approve", obj());
        Map<String, Object> waiting = awaitTask(taskId, Set.of("WAITING_INPUT", "AWAITING_ACCEPTANCE"));
        assertEquals("WAITING_INPUT", waiting.get("state"));
        engine.action(taskId, "resume", obj());
        assertEquals(waiting.get("workflowRunId"), awaitTask(taskId).get("workflowRunId"));

        List<Map<String, Object>> attempts = store.list("workflowNodeAttempt");
        assertEquals(7, attempts.size());
        Map<String, Map<String, Object>> sources = new LinkedHashMap<>();
        for (Map<String, Object> attempt : attempts) {
            if (!"synthesis".equals(str(attempt, "nodeId"))) sources.put(str(attempt, "nodeId"), attempt);
        }
        assertEquals(5, sources.size());
        assertTrue(map(sources.get("second"), "inputs").isEmpty());
        List<Map<String, Object>> summaries = attempts.stream().filter(attempt -> "synthesis".equals(str(attempt, "nodeId"))).toList();
        assertEquals(2, summaries.size());
        assertEquals(Set.of("WAITING_INPUT", "SUCCEEDED"), Set.of(str(summaries.getFirst(), "state"), str(summaries.getLast(), "state")));
        for (Map<String, Object> attempt : summaries) {
            assertEquals(Set.of("objections", "right:result"), map(attempt, "inputs").keySet());
            Map<String, Object> reflection = map(store.get("evidence", str(attempt, "evidenceId")), "reflection");
            assertEquals("DUPLICATE_PROPOSAL_ECHO_UNADDRESSED", reflection.get("reason"));
            assertEquals(1, reflection.get("passes"));
            Map<String, Object> audit = map(reflection, "ancestorAudit");
            assertEquals(4, audit.get("validatedAncestorCount"));
            assertEquals(2, audit.get("proposalNodeCount"));
            assertEquals(1, audit.get("distinctProposalOutputCount"));
            assertEquals("UNVERIFIED", audit.get("independentSupportStatus"));
            assertEquals(List.of(sources.get("first").get("evidenceId"), sources.get("second").get("evidenceId")), audit.get("proposalEvidenceIds"));
        }
        List<String> summaryPrompts = prompts.stream().filter(prompt -> prompt.contains("阶段 kind=SYNTHESIS")).toList();
        assertEquals(4, summaryPrompts.size());
        for (String prompt : summaryPrompts) {
            assertTrue(prompt.contains("distinct-objection"));
            assertTrue(prompt.contains("UNVERIFIED"));
            assertFalse(prompt.contains("proposal-private-text"));
            for (String id : List.of("first", "second", "excluded")) {
                assertFalse(prompt.contains(str(sources.get(id), "id")));
                assertFalse(prompt.contains(str(sources.get(id), "evidenceId")));
            }
        }
    }

    @Test
    void executesReflectNodeWithControlledFollowupAndPersistsStateMachineSummary() throws Exception {
        List<Map<String, Object>> nodes = List.of(
            obj("id", "proposal-one", "kind", "PROPOSAL", "title", "独立提案", "role", "researcher",
                "goal", "提出初始方案", "definitionId", "agent-research", "definitionVersion", 1,
                "dependencies", List.of(), "inputs", List.of("goal", "contract", "context", "baseline"),
                "outputs", List.of("proposal-one:result"), "scope", List.of("**"), "permissions", List.of("read", "search"),
                "maxCalls", 4, "timeoutSeconds", 60, "acceptance", List.of("保留原始事实"), "termination", "完成"),
            obj("id", "reflect-check", "kind", "REFLECT", "title", "证据反思自检", "role", "reviewer",
                "goal", "核对提案证据缺口", "definitionId", "agent-reviewer", "definitionVersion", 1,
                "dependencies", List.of("proposal-one"), "inputs", List.of("proposal-one:result"),
                "outputs", List.of("reflect-check:result"), "scope", List.of("**"), "permissions", List.of("read", "search"),
                "maxCalls", 4, "timeoutSeconds", 60, "acceptance", List.of("核实未证实假设"), "termination", "完成")
        );
        Map<String, Object> published = catalog.workflows().save(obj(
            "name", "Reflect Workflow",
            "projectId", project.get("id"),
            "dsl", obj("dslVersion", 1, "inputs", List.of("goal", "contract", "context", "baseline"), "maxParallel", 2, "nodes", nodes)
        ));
        Map<String, Object> version = map(published, "version");
        Map<String, Object> task = catalog.createTask(obj(
            "projectId", project.get("id"),
            "routeId", rootRoute.get("id"),
            "title", "Run reflect workflow",
            "goal", "Verify reflective loop and state machine",
            "mode", "ROUNDTABLE",
            "contract", obj("scope", List.of("src/**"), "commands", List.of("node verify.mjs"), "acceptance", List.of("Verified")),
            "budget", obj("maxCalls", 24, "reserveCalls", 4),
            "collaboration", obj("enabled", false),
            "workflow", obj("definitionId", version.get("definitionId"), "version", version.get("version"),
                "digest", version.get("digest"), "rootRouteVersion", rootRoute.get("version"), "allowedRouteVersions", obj())
        ));

        engine.action(str(task, "id"), "approve", obj());
        Map<String, Object> settled = awaitTask(str(task, "id"));
        assertEquals("AWAITING_ACCEPTANCE", str(settled, "state"));

        Map<String, Object> reflectAttempt = store.list("workflowNodeAttempt").stream()
            .filter(item -> "reflect-check".equals(str(item, "nodeId")))
            .findFirst()
            .orElseThrow();
        assertEquals("SUCCEEDED", str(reflectAttempt, "state"));
        Map<String, Object> reflectAgent = store.get("agentRun", str(reflectAttempt, "agentRunId"));
        assertEquals(3, num(reflectAgent, "calls", 0), "首次草稿、反思读取与反思结论均须计入节点和根预算");
        assertEquals(3, num(map(reflectAgent, "usage"), "modelRequests", 0));
        assertEquals(36, num(map(reflectAgent, "usage"), "inputTokens", 0));
        assertEquals(24, num(map(reflectAgent, "usage"), "outputTokens", 0));

        Map<String, Object> reflectEvidence = store.get("evidence", str(reflectAttempt, "evidenceId"));
        Map<String, Object> reflection = map(reflectEvidence, "reflection");
        assertTrue(bool(reflection, "triggered", false));
        assertEquals(1, num(reflection, "passes", 0));
        assertEquals("UNVERIFIED_EVIDENCE_MARKER", str(reflection, "reason"));
        assertTrue(str(reflection, "initialOutput").contains(WorkflowReflectionGate.UNVERIFIED_MARKER));
        assertEquals("EXECUTION_ONLY", str(reflection, "gateState"));

        Map<String, Object> workflowRun = store.get("workflowRun", str(settled, "workflowRunId"));
        Map<String, Object> stateMachine = map(workflowRun, "stateMachine");
        assertEquals("SUCCEEDED", str(map(stateMachine, "phases"), "reflect-check"));
        assertTrue(num(stateMachine, "transitionCount", 0) >= 6);
    }

    @Test
    void unresolvedReflectiveOutputStopsTheDependentNodeAndKeepsBothOutputs() throws Exception {
        fixture.set((prompt, results, tools) -> answer("仍然无法证实关键假设 " + WorkflowReflectionGate.UNVERIFIED_MARKER));
        String taskId = str(createTask(List.of(node("reflect-check", false, 4, List.of()),
            node("dependent", false, 4, List.of("reflect-check"))), 24, 4), "id");
        engine.action(taskId, "approve", obj());
        Map<String, Object> waiting = awaitTask(taskId, Set.of("WAITING_INPUT"));
        assertEquals(1, store.list("workflowNodeAttempt").size());
        Map<String, Object> attempt = store.list("workflowNodeAttempt").getFirst();
        assertEquals("WAITING_INPUT", str(attempt, "state"));
        Map<String, Object> run = store.get("agentRun", str(attempt, "agentRunId"));
        assertEquals(2, num(run, "calls", 0));
        Map<String, Object> evidence = store.get("evidence", str(run, "evidenceId"));
        assertEquals(evidence.get("id"), attempt.get("evidenceId"));
        assertEquals("WAITING_INPUT", str(evidence, "status"));
        assertTrue(str(evidence, "output").contains(WorkflowReflectionGate.UNVERIFIED_MARKER));
        assertTrue(str(map(evidence, "reflection"), "initialOutput").contains(WorkflowReflectionGate.UNVERIFIED_MARKER));
        Map<String, Object> workflow = store.get("workflowRun", str(waiting, "workflowRunId"));
        assertEquals("WAITING_INPUT", str(map(map(workflow, "stateMachine"), "phases"), "reflect-check"));
        assertEquals("PENDING", str(map(map(workflow, "stateMachine"), "phases"), "dependent"));
    }

    @Test
    void nodeCallLimitDoesNotTurnAnUnresolvedOutputIntoSuccessfulEvidence() throws Exception {
        fixture.set((prompt, results, tools) -> answer(prompt.contains("阶段 kind=REVIEW")
            ? "{\"approved\":true,\"issues\":[]}" : "缺少依据 " + WorkflowReflectionGate.UNVERIFIED_MARKER));
        String taskId = str(createTask(List.of(node("reflect-check", false, 1, List.of())), 24, 4), "id");
        engine.action(taskId, "approve", obj());
        awaitTask(taskId, Set.of("WAITING_INPUT"));
        Map<String, Object> attempt = store.list("workflowNodeAttempt").getFirst();
        assertEquals("BUDGET_EXHAUSTED", str(attempt, "state"));
        Map<String, Object> run = store.get("agentRun", str(attempt, "agentRunId"));
        assertEquals(1, num(run, "calls", 0));
        Map<String, Object> evidence = store.get("evidence", str(run, "evidenceId"));
        assertEquals("BUDGET_EXHAUSTED", str(evidence, "status"));
        assertFalse(bool(map(evidence, "reflection"), "triggered", true));
        assertEquals("NODE_CALL_LIMIT_REACHED", str(map(evidence, "reflection"), "reason"));
    }

    @Test
    void rootDevelopmentBudgetCannotBorrowTheVerificationReserveForReflection() throws Exception {
        fixture.set((prompt, results, tools) -> answer(prompt.contains("阶段 kind=REVIEW")
            ? "{\"approved\":true,\"issues\":[]}" : "待补充依据 " + WorkflowReflectionGate.UNVERIFIED_MARKER));
        String taskId = str(createTask(List.of(node("reflect-check", false, 4, List.of())), 5, 4), "id");
        engine.action(taskId, "approve", obj());
        Map<String, Object> waiting = awaitTask(taskId, Set.of("WAITING_INPUT"));
        Map<String, Object> attempt = store.list("workflowNodeAttempt").getFirst();
        assertEquals("BUDGET_EXHAUSTED", str(attempt, "state"));
        Map<String, Object> run = store.get("agentRun", str(attempt, "agentRunId"));
        assertEquals(1, num(run, "calls", 0));
        Map<String, Object> reflection = map(store.get("evidence", str(run, "evidenceId")), "reflection");
        assertFalse(bool(reflection, "triggered", true));
        assertEquals("ROOT_DEVELOPMENT_BUDGET_EXHAUSTED", str(reflection, "reason"));
        assertEquals(1, num(map(waiting, "budget"), "usedDevelopmentCalls", 0));
        assertEquals("PASSED", str(map(waiting, "verification"), "status"));
        assertEquals("APPROVED", str(map(waiting, "review"), "status"));
    }

    @Test
    void writerReflectionCannotUseWriteDelegationAdoptionOrSharedMessages() throws Exception {
        fixture.set((prompt, results, tools) -> {
            if (prompt.contains("阶段 kind=REVIEW")) return answer("{\"approved\":true,\"issues\":[]}");
            if (!prompt.contains("【反思核查轮次】")) return answer("待核实 " + WorkflowReflectionGate.UNVERIFIED_MARKER);
            assertFalse(tools.contains("write_file"));
            assertFalse(tools.contains("delegate_agent"));
            assertFalse(tools.contains("adopt_agent_changes"));
            assertFalse(tools.contains("send_team_message"));
            if (results.isEmpty()) return toolCalls(
                tool("write_file", obj("path", "src/app.txt", "content", "bad", "expectedVersion", "absent")),
                tool("delegate_agent", obj("definitionId", "agent-developer", "title", "bypass", "goal", "write", "scope", List.of("**"))),
                tool("adopt_agent_changes", obj("subtaskId", "foreign-child")),
                tool("send_team_message", obj("content", "untrusted message")),
                tool("read_file", obj("path", "verify.mjs")));
            assertEquals(5, results.size());
            for (Map<String, Object> result : results) {
                assertTrue(str(result, "content").contains("error"), str(result, "content"));
            }
            return answer("已确认超范围读取、写入和团队工具被拒绝。");
        });
        String taskId = str(createTask(List.of(node("writer-check", true, 4, List.of())), 24, 4), "id");
        engine.action(taskId, "approve", obj());
        Map<String, Object> settled = awaitTask(taskId);
        Map<String, Object> attempt = store.list("workflowNodeAttempt").getFirst();
        Map<String, Object> run = store.get("agentRun", str(attempt, "agentRunId"));
        assertEquals(3, num(run, "calls", 0));
        assertTrue(store.list("subtask").isEmpty());
        assertTrue(store.list("teamMessage").isEmpty());
        assertEquals("verified-fact\n", Files.readString(Path.of(str(settled, "workspace")).resolve("src/app.txt")));
        assertEquals(str(attempt, "inputVersion"), str(attempt, "resultVersion"));
    }

    @Test
    void externalWorkspaceChangeDuringReflectionRetainsUnknownOutputsAndBudgetWithoutRedispatch() throws Exception {
        AtomicInteger reflectedCalls = new AtomicInteger();
        fixture.set((prompt, results, tools) -> {
            if (!prompt.contains("【反思核查轮次】")) {
                return answer("原始假设待核实 " + WorkflowReflectionGate.UNVERIFIED_MARKER);
            }
            reflectedCalls.incrementAndGet();
            Map<String, Object> attempt = store.list("workflowNodeAttempt").getFirst();
            Path workspace = Path.of(str(attempt, "workspace"));
            Files.writeString(workspace.resolve("src/app.txt"), "external-change-during-reflection\n");
            return answer("保留反思模型的原始观测，不将现场变化解释为成功。");
        });
        String taskId = str(createTask(List.of(node("reflect-check", false, 4, List.of())), 24, 4), "id");
        engine.action(taskId, "approve", obj());
        Map<String, Object> unknown = awaitTask(taskId, Set.of("UNKNOWN"));
        assertEquals(1, reflectedCalls.get());
        assertEquals(1, store.list("workflowNodeAttempt").size());
        Map<String, Object> attempt = store.list("workflowNodeAttempt").getFirst();
        assertEquals("UNKNOWN", str(attempt, "state"));
        Map<String, Object> run = store.get("agentRun", str(attempt, "agentRunId"));
        assertEquals("UNKNOWN", str(run, "state"));
        assertEquals(2, num(run, "calls", 0));
        assertEquals(2, num(map(unknown, "budget"), "usedDevelopmentCalls", 0));
        assertEquals(0, num(map(unknown, "budget"), "usedReservedCalls", 0));
        Map<String, Object> evidence = store.get("evidence", str(attempt, "evidenceId"));
        assertEquals("UNKNOWN", str(evidence, "status"));
        assertEquals("NOT_EVALUATED_WORKSPACE_CHANGED", str(evidence, "scopeCheckState"));
        assertEquals("保留反思模型的原始观测，不将现场变化解释为成功。", str(evidence, "output"));
        Map<String, Object> reflection = map(evidence, "reflection");
        assertTrue(bool(reflection, "triggered", false));
        assertEquals("UNKNOWN", str(reflection, "gateState"));
        assertTrue(str(reflection, "initialOutput").contains("原始假设待核实"));
        assertFalse(str(reflection, "inputVersion").equals(str(evidence, "resultVersion")));
        assertEquals(2, num(map(evidence, "usage"), "modelRequests", 0));
        assertEquals(24, num(map(evidence, "usage"), "inputTokens", 0));
        assertEquals(16, num(map(evidence, "usage"), "outputTokens", 0));
        assertEquals("UNKNOWN", str(store.get("operation", str(evidence, "operationId")), "state"));
        List<Map<String, Object>> requests = store.list("modelRequest");
        assertEquals(2, requests.size());
        assertTrue(requests.stream().allMatch(request -> "SUCCEEDED".equals(str(request, "state"))));
        Map<String, Object> workflow = store.get("workflowRun", str(unknown, "workflowRunId"));
        assertEquals("UNKNOWN", str(workflow, "state"));
        assertEquals("UNKNOWN", str(map(map(workflow, "stateMachine"), "phases"), "reflect-check"));
        assertEquals(409, assertThrows(ApiException.class, () -> engine.action(taskId, "resume", obj())).status());
        assertEquals(1, store.list("workflowNodeAttempt").size());
        assertEquals(2, calls.get());
    }

    @Test
    @ExtendWith(CheckpointFailureEvidence.class)
    void reflectionKeepsTheSameNinetyNineTurnCounterAndPersistsTheOriginalCompactionSources() throws Exception {
        AtomicInteger ordinaryTurns = new AtomicInteger();
        AtomicInteger summaries = new AtomicInteger();
        fixture.set((prompt, results, tools) -> {
            if (prompt.contains("阶段 kind=REVIEW")) return answer("{\"approved\":true,\"issues\":[]}");
            if (tools.isEmpty() && prompt.contains("请将当前 AgentRun 对话整理为一个严格 JSON 对象")) {
                summaries.incrementAndGet();
                List<Map<String, Object>> sourceRequests = store.list("modelRequest").stream()
                    .filter(request -> !str(request, "workflowNodeAttemptId").isBlank()
                        && "MODEL_RESPONSE".equals(str(request, "requestKind")) && "SUCCEEDED".equals(str(request, "state"))).toList();
                assertEquals(99, sourceRequests.size());
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("objective", "继续核对原始事实与证据缺口");
                for (String field : List.of("requirements", "decisions", "completed", "active", "blocked", "failures", "unknowns", "unresolved", "nextSteps")) {
                    summary.put(field, List.of());
                }
                summary.put("completed", List.of(obj("text", "已完成原范围内读取，仍需最终核查", "sourceRequestIds", List.of(str(sourceRequests.getFirst(), "id")))));
                return answer(mapper.writeValueAsString(summary));
            }
            int turn = ordinaryTurns.incrementAndGet();
            if (turn < 98) return toolCalls(tool("read_file", obj("path", "src/app.txt")));
            if (turn == 98) return answer("第98轮保留关键未决假设 " + WorkflowReflectionGate.UNVERIFIED_MARKER);
            if (turn == 99) {
                assertTrue(prompt.contains("【反思核查轮次】"));
                assertTrue(prompt.contains("第98轮保留关键未决假设"));
                return toolCalls(tool("read_file", obj("path", "src/app.txt")));
            }
            assertEquals(100, turn);
            assertEquals(1, summaries.get(), "第99个普通响应之后必须先完成原运行的上下文压缩");
            assertTrue(prompt.contains("上下文检查点"));
            return answer("最终证据核查完成，来源与先前响应保持同一运行。");
        });
        Map<String, Object> definition = store.get("agentDefinition", "agent-reviewer");
        definition.put("expectedVersion", definition.get("version"));
        definition.put("maxCalls", 110);
        catalog.saveAgentDefinition(definition);
        Map<String, Object> inspect = node("reflect-check", false, 110, List.of());
        inspect.put("definitionVersion", 2);
        inspect.put("timeoutSeconds", 180);
        String taskId = str(createTask(List.of(inspect), 120, 4), "id");
        engine.action(taskId, "approve", obj());
        Map<String, Object> settled = awaitCompactedReflectionTask(taskId, num(inspect, "timeoutSeconds", 180));
        assertEquals(100, ordinaryTurns.get());
        assertEquals(1, summaries.get());
        Map<String, Object> attempt = store.list("workflowNodeAttempt").getFirst();
        assertEquals("SUCCEEDED", str(attempt, "state"));
        Map<String, Object> run = store.get("agentRun", str(attempt, "agentRunId"));
        assertEquals(101, num(run, "calls", 0));
        assertEquals(101, num(map(run, "usage"), "modelRequests", 0));
        assertEquals(1212, num(map(run, "usage"), "inputTokens", 0));
        assertEquals(808, num(map(run, "usage"), "outputTokens", 0));
        List<Map<String, Object>> compactions = store.list("modelRequest").stream()
            .filter(request -> str(run, "id").equals(str(request, "agentRunId")) && "CONTEXT_COMPACTION".equals(str(request, "requestKind"))).toList();
        assertEquals(1, compactions.size());
        Map<String, Object> compaction = map(compactions.getFirst(), "contextCompaction");
        assertEquals("APPLIED", str(compaction, "status"));
        assertEquals(99, num(compaction, "turnEnd", 0));
        assertEquals(99, num(compaction, "turnsSincePrevious", 0));
        assertEquals(99, ((List<?>) compaction.get("sourceRequestIds")).size());
        assertEquals(101, num(map(settled, "budget"), "usedDevelopmentCalls", 0));
    }

    @Test
    void readOnlyContinuationRevokesTheOriginalStageInputGrantWithoutSpendingAnotherCall() throws Exception {
        AtomicInteger checkedBefore = new AtomicInteger();
        AtomicInteger checkedAfter = new AtomicInteger();
        fixture.set((prompt, results, tools) -> {
            if (prompt.contains("阶段 kind=REVIEW")) return answer("{\"approved\":true,\"issues\":[]}");
            assertEquals(1, stageInputs.handles.size());
            StageInputMcpRegistry.Handle handle = stageInputs.handles.getFirst();
            String authorization = "Bearer " + handle.token();
            Map<String, Object> attempt = store.list("workflowNodeAttempt").getFirst();
            String taskId = str(attempt, "taskId");
            Map<String, Object> budgetBefore = map(store.get("task", taskId), "budget");
            int requestCount = store.list("modelRequest").size();
            if (!prompt.contains("【反思核查轮次】")) {
                checkedBefore.incrementAndGet();
                assertTrue(stageInputs.permits(authorization, handle.endpoint(), "POST"));
                assertEquals(taskId, map(stageInputs.read(authorization, handle.id()), "identity").get("taskId"));
                assertEquals(taskId, map(stageInputs.readers.getFirst().get(), "identity").get("taskId"));
                MvcResult response = stageCall(handle);
                assertEquals(200, response.getResponse().getStatus());
                Map<String, Object> body = mapper.readValue(response.getResponse().getContentAsByteArray(), new TypeReference<>() {});
                Map<String, Object> projection = mapper.readValue(str(objects(map(body, "result").get("content")).getFirst(), "text"), new TypeReference<>() {});
                assertEquals(taskId, map(projection, "identity").get("taskId"));
                assertEquals(Set.of("identity", "node", "inputs", "projectRules"), projection.keySet());
            } else {
                checkedAfter.incrementAndGet();
                assertFalse(stageInputs.permits(authorization, handle.endpoint(), "POST"), "原调用已成功读取阶段输入，反思开始后旧阶段令牌必须失效");
                assertEquals(403, assertThrows(ApiException.class, () -> stageInputs.read(authorization, handle.id())).status());
                assertEquals(403, assertThrows(ApiException.class, () -> stageInputs.readers.getFirst().get()).status());
                int status = stageCall(handle).getResponse().getStatus();
                assertTrue(status == 401 || status == 403, "旧令牌必须由本机过滤器或阶段服务拒绝");
                assertFalse(tools.contains("write_file"));
                assertFalse(tools.contains("delegate_agent"));
                assertFalse(tools.contains("adopt_agent_changes"));
                assertFalse(tools.contains("send_team_message"));
                assertFalse(tools.contains("stage_input"));
            }
            assertEquals(requestCount, store.list("modelRequest").size());
            assertEquals(budgetBefore, map(store.get("task", taskId), "budget"));
            return answer(prompt.contains("【反思核查轮次】") ? "原阶段桥已撤销，反思继续受原只读权限限制。"
                : "需要核查原始依据 " + WorkflowReflectionGate.UNVERIFIED_MARKER);
        });
        Map<String, Object> inspect = node("reflect-check", false, 4, List.of());
        inspect.put("scope", List.of("**"));
        String taskId = str(createTask(List.of(inspect), 24, 4, List.of("**")), "id");
        engine.action(taskId, "approve", obj());
        Map<String, Object> settled = awaitTask(taskId);
        assertEquals(1, checkedBefore.get());
        assertEquals(1, checkedAfter.get());
        Map<String, Object> attempt = store.list("workflowNodeAttempt").getFirst();
        Map<String, Object> run = store.get("agentRun", str(attempt, "agentRunId"));
        assertEquals(2, num(run, "calls", 0));
        assertEquals(List.of("read", "search"), map(run, "permissions").get("capabilities"));
        assertEquals(2, num(map(settled, "budget"), "usedDevelopmentCalls", 0));
        assertTrue(store.list("subtask").isEmpty());
        assertTrue(store.list("teamMessage").isEmpty());
        String token = stageInputs.handles.getFirst().token();
        assertTrue(prompts.stream().noneMatch(prompt -> prompt.contains(token)));
    }

    private MvcResult stageCall(StageInputMcpRegistry.Handle handle) throws Exception {
        return stageMvc.perform(post(handle.endpoint()).with(request -> {
            request.setRemoteAddr("127.0.0.1");
            return request;
        }).header("Authorization", "Bearer " + handle.token()).header("MCP-Protocol-Version", "2025-03-26")
            .contentType("application/json").content(mapper.writeValueAsBytes(obj("jsonrpc", "2.0", "id", 1,
                "method", "tools/call", "params", obj("name", "stage_input", "arguments", obj()))))).andReturn();
    }

    private static final class CapturingStageInputs extends StageInputMcpRegistry {
        private final List<Handle> handles = new CopyOnWriteArrayList<>();
        private final List<Supplier<Map<String, Object>>> readers = new CopyOnWriteArrayList<>();

        @Override
        public Handle open(Map<String, Object> identity, Supplier<Map<String, Object>> reader, Duration lifetime) {
            Handle handle = super.open(identity, reader, lifetime);
            readers.add(reader);
            handles.add(handle);
            return handle;
        }
    }

    private Map<String, Object> proposal(String attemptId, String output) {
        String evidenceId = "ev-" + attemptId;
        String agentRunId = "run-" + attemptId;
        store.put("evidence", obj("id", evidenceId, "workflowNodeAttemptId", attemptId, "workflowRunId", "workflow-1",
            "agentRunId", agentRunId, "status", "PASSED", "output", output, "independent", true));
        return obj("id", attemptId, "nodeId", attemptId, "workflowRunId", "workflow-1", "agentRunId", agentRunId,
            "evidenceId", evidenceId, "node", obj("kind", "PROPOSAL"));
    }

    private Map<String, Object> node(String nodeId, boolean write, int maxCalls, List<String> dependencies) {
        return obj("id", nodeId, "kind", write ? "IMPLEMENT" : "REFLECT", "title", nodeId, "role", write ? "developer" : "reviewer",
            "goal", "核对原始资料与假设", "definitionId", write ? "agent-developer" : "agent-reviewer", "definitionVersion", 1,
            "dependencies", dependencies, "inputs", dependencies.isEmpty() ? List.of("goal", "contract", "context", "baseline")
                : dependencies.stream().map(dependency -> dependency + ":result").toList(),
            "outputs", List.of(nodeId + ":result"), "scope", List.of("src/**"),
            "permissions", write ? List.of("read", "search", "write") : List.of("read", "search"),
            "maxCalls", maxCalls, "timeoutSeconds", 60, "acceptance", List.of("保留原始回执与未决事实"), "termination", "完成或阻塞");
    }

    private Map<String, Object> createTask(List<Map<String, Object>> nodes, int maxCalls, int reserveCalls) {
        return createTask(nodes, maxCalls, reserveCalls, List.of("src/**"));
    }

    private Map<String, Object> createTask(List<Map<String, Object>> nodes, int maxCalls, int reserveCalls, List<String> rootScope) {
        Map<String, Object> published = catalog.workflows().save(obj("name", "Bounded reflection", "projectId", project.get("id"),
            "dsl", obj("dslVersion", 1, "inputs", List.of("goal", "contract", "context", "baseline"), "maxParallel", 2, "nodes", nodes)));
        Map<String, Object> version = map(published, "version");
        return catalog.createTask(obj("projectId", project.get("id"), "routeId", rootRoute.get("id"), "title", "Bounded reflection",
            "goal", "核对反思权限与证据门禁", "mode", "LEAD", "contract", obj("scope", rootScope,
                "commands", List.of("node verify.mjs"), "acceptance", List.of("门禁保持有效")),
            "budget", obj("maxCalls", maxCalls, "reserveCalls", reserveCalls), "collaboration", obj("enabled", false),
            "workflow", obj("definitionId", version.get("definitionId"), "version", version.get("version"), "digest", version.get("digest"),
                "rootRouteVersion", rootRoute.get("version"), "allowedRouteVersions", obj())));
    }

    private Map<String, Object> answer(String output) {
        return obj("role", "assistant", "content", output);
    }

    private Map<String, Object> tool(String name, Map<String, Object> arguments) throws Exception {
        return obj("id", "reflect-call-" + calls.get() + "-" + name, "type", "function",
            "function", obj("name", name, "arguments", mapper.writeValueAsString(arguments)));
    }

    @SafeVarargs
    private final Map<String, Object> toolCalls(Map<String, Object>... calls) {
        return obj("role", "assistant", "content", null, "tool_calls", List.of(calls));
    }

    /**
     * 原流程完成后，再按独立时限核验根验证、审查与收尾。
     */
    private Map<String, Object> awaitCompactedReflectionTask(String taskId, int nodeTimeoutSeconds) throws Exception {
        String phase = "ORIGINAL_WORKFLOW_COMPLETION";
        try {
            awaitOriginalWorkflowCompletion(taskId, nodeTimeoutSeconds);
            phase = "ROOT_TERMINAL_AND_SETTLED";
            return awaitTask(taskId);
        } catch (Exception | AssertionError failure) {
            preserveReflectionFailure(taskId, phase, nodeTimeoutSeconds, failure);
            throw failure;
        }
    }

    private void awaitOriginalWorkflowCompletion(String taskId, int nodeTimeoutSeconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(nodeTimeoutSeconds);
        String originalWorkflowRunId = "";
        while (System.nanoTime() < deadline) {
            Map<String, Object> task = store.get("task", taskId);
            String workflowRunId = str(task, "workflowRunId");
            if (!workflowRunId.isBlank()) {
                if (originalWorkflowRunId.isBlank()) originalWorkflowRunId = workflowRunId;
                assertEquals(originalWorkflowRunId, workflowRunId, "The original workflow run must not be replaced");
                Map<String, Object> workflow = store.get("workflowRun", workflowRunId);
                assertEquals(taskId, str(workflow, "taskId"));
                if ("SUCCEEDED".equals(str(workflow, "state"))) {
                    List<Map<String, Object>> attempts = store.list("workflowNodeAttempt").stream()
                        .filter(attempt -> workflowRunId.equals(str(attempt, "workflowRunId"))).toList();
                    assertEquals(1, attempts.size(), "The original reflection must complete in its only node attempt");
                    Map<String, Object> attempt = attempts.getFirst();
                    assertEquals(taskId, str(attempt, "taskId"));
                    assertEquals("reflect-check", str(attempt, "nodeId"));
                    assertEquals("SUCCEEDED", str(attempt, "state"));
                    return;
                }
                if (Set.of("FAILED", "UNKNOWN", "WAITING_INPUT", "CANCELLED", "PAUSED", "BUDGET_EXHAUSTED").contains(str(workflow, "state"))) {
                    fail("Original reflection workflow did not succeed: " + workflow);
                }
            }
            if (Set.of("FAILED", "UNKNOWN", "WAITING_INPUT", "CANCELLED").contains(str(task, "state"))) {
                fail("Workflow unexpected state: " + task);
            }
            Thread.sleep(30);
        }
        fail("Timed out waiting for the original reflection workflow within its node limit: " + store.get("task", taskId));
    }

    /**
     * 失败时保存原账本与线程；JUnit 清理前由扩展保留整个夹具。
     */
    private void preserveReflectionFailure(String taskId, String phase, int nodeTimeoutSeconds, Throwable failure) {
        try {
            Map<String, Object> facts = obj("recordedAt", Instant.now().toString(), "failure", failure.toString(), "phase", phase,
                "taskId", taskId, "workflowPhaseTimeoutSeconds", nodeTimeoutSeconds, "rootPhaseTimeoutSeconds", 120,
                "httpRequests", calls.get(), "fixtureErrors", errors);
            Path evidence = directory.resolve("reflection-original-failure.json");
            Files.write(evidence, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(facts));
            try {
                Path threads = directory.resolve("reflection-original-threads.json").toAbsolutePath();
                ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class).dumpThreads(threads.toString(), ThreadDumpFormat.JSON);
                facts.put("threadDump", threads.toString());
            } catch (Exception threadFailure) {
                facts.put("threadDumpGap", threadFailure.toString());
                failure.addSuppressed(threadFailure);
            }
            for (String kind : List.of("task", "workflowRun", "workflowNodeAttempt", "agentRun", "modelRequest", "operation",
                    "workerLease", "worker", "processSession", "processObservation", "checkpoint", "taskExecution", "dispatchAction")) {
                facts.put(kind, store.list(kind));
            }
            facts.put("recentEvents", store.events(taskId, Math.max(0, store.latestEvent() - 200), 200));
            Files.write(evidence, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(facts));
            System.err.println("reflection-original-failure=" + evidence);
        } catch (Exception evidenceFailure) {
            failure.addSuppressed(evidenceFailure);
        }
    }

    private Map<String, Object> awaitTask(String taskId) throws Exception {
        return awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
    }

    private Map<String, Object> awaitTask(String taskId, Set<String> expectedStates) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < deadline) {
            Map<String, Object> current = store.get("task", taskId);
            if (expectedStates.contains(str(current, "state"))) {
                try {
                    engine.requireExecutionSettled(taskId);
                    return current;
                } catch (ApiException exception) {
                    if (exception.status() != 409) throw exception;
                }
            }
            if (!expectedStates.contains(str(current, "state")) && Set.of("FAILED", "UNKNOWN", "WAITING_INPUT", "CANCELLED").contains(str(current, "state"))) {
                fail("Workflow unexpected state: " + current);
            }
            Thread.sleep(30);
        }
        fail("Timed out waiting for workflow task: " + store.get("task", taskId));
        return obj();
    }

    private static void git(Path cwd, String... command) throws Exception {
        List<String> full = new ArrayList<>(List.of("git"));
        full.addAll(List.of(command));
        Process process = new ProcessBuilder(full).directory(cwd.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new IllegalStateException("git failed: " + output);
        }
    }
}
