package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RetrievalDiagnosticsServiceTest {
    private static final String PROJECT = "project-a", TASK = "task-a", TOKEN = "retrieval-feedback-local-fixture-over-24-chars";
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path directory;
    private ExecutionStore store;
    private WorkspaceRuntime runtime;
    private WorkbenchCatalog catalog;
    private PublicQueryService queries;
    private RetrievalDiagnosticsService service;
    private Map<String, Object> result, candidate;
    private Path data;

    @BeforeEach
    void open() throws Exception {
        Path source = Files.createDirectories(directory.resolve("source")).toRealPath(); data = Files.createDirectories(directory.resolve("data")).toRealPath();
        Files.writeString(source.resolve("main.ts"), "needle alpha\nneedle beta\nneedle gamma\n");
        store = new ExecutionStore(mapper, data.toString()); runtime = new WorkspaceRuntime(mapper, data.toString());
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        store.put("executionNode", obj("id", "node-a", "version", 1, "enabled", true));
        store.put("repositoryBinding", obj("id", "binding-a", "version", 1, "enabled", true, "projectId", PROJECT, "executionNodeId", "node-a", "path", source.toString()));
        store.put("project", obj("id", PROJECT, "path", source.toString(), "repositoryBindingId", "binding-a", "enabled", true));
        queries = new PublicQueryService(store, runtime); service = new RetrievalDiagnosticsService(store, catalog, runtime);
        result = queries.create(QuerySubject.localOwner(), PROJECT, obj("requestId", id(), "condition", QueryCondition.keyword("needle", Set.of(QueryCondition.SourceKind.PROJECT_FILES), 10).toMap()));
        candidate = objects(map(result, "page").get("candidates")).getFirst();
        store.put("task", obj("id", TASK, "projectId", PROJECT, "budget", obj("usedCalls", 3),
            "contract", obj("id", "contract-a", "version", 1, "confirmed", true, "permissions", List.of("read", "search", "write"), "scope", List.of("main.ts")),
            "plan", List.of(obj("id", "investigate", "kind", "INVESTIGATE", "role", "lead", "readOnly", true)),
            "execution", obj("version", 1, "repositoryBindingId", "binding-a", "bindingVersion", 1, "executionNodeId", "node-a", "nodeVersion", 1, "sourcePath", source.toString()),
            "retrievalSelection", List.of(
            obj("queryId", queryId(), "candidateId", candidate.get("id"), "sourceKind", "PROJECT_FILES", "excerptDigest", candidate.get("excerptDigest")))));
    }

    @AfterEach
    void close() throws Exception { if (queries != null) queries.close(); if (store != null) store.close(); }

    @Test
    void feedbackIsIdempotentAppendOnlyAndCannotChangeSelectionsOrCalls() throws Exception {
        String taskBefore = RetrievalLedger.json(store.get("task", TASK)), pageBefore = RetrievalLedger.json(queries.get(QuerySubject.localOwner(), PROJECT, queryId()));
        Map<String, Object> input = feedback("IRRELEVANT", obj("queryId", queryId(), "candidateId", candidate.get("id")), "与本任务无关");
        Map<String, Object> first = service.annotate(QuerySubject.localOwner(), PROJECT, "", input);
        assertEquals("LOCAL_OWNER_ANNOTATION", first.get("authorSource")); assertEquals("CURRENT", first.get("historyState"));
        assertFalse(RetrievalLedger.json(first).contains("needle alpha"));
        assertEquals(first.get("id"), service.annotate(QuerySubject.localOwner(), PROJECT, "", input).get("id"));
        assertEquals(409, assertThrows(ApiException.class, () -> service.annotate(QuerySubject.localOwner(), PROJECT, "", obj("requestId", input.get("requestId"), "kind", "IRRELEVANT", "target", input.get("target"), "comment", "changed"))).status());
        Map<String, Object> correction = feedback("IRRELEVANT", map(input, "target"), "修正判断"); correction.put("supersedesId", first.get("id"));
        Map<String, Object> next = service.annotate(QuerySubject.localOwner(), PROJECT, "", correction);
        assertEquals(first.get("chainId"), next.get("chainId"));
        Map<String, Object> withdrawn = service.annotate(QuerySubject.localOwner(), PROJECT, "", obj("requestId", id(), "kind", "WITHDRAWAL", "supersedesId", next.get("id")));
        assertEquals("WITHDRAWN", withdrawn.get("historyState"));
        List<Map<String, Object>> rows = objects(service.feedback(QuerySubject.localOwner(), PROJECT, "", 0, 10).get("feedback"));
        assertEquals(3, rows.size()); assertEquals(List.of("WITHDRAWN", "SUPERSEDED", "SUPERSEDED"), rows.stream().map(row -> str(row, "historyState")).toList());
        assertEquals(taskBefore, RetrievalLedger.json(store.get("task", TASK))); assertEquals(pageBefore, RetrievalLedger.json(queries.get(QuerySubject.localOwner(), PROJECT, queryId())));
        queries.close(); queries = null; store.close(); store = new ExecutionStore(mapper, data.toString());
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); service = new RetrievalDiagnosticsService(store, catalog, runtime);
        assertEquals(3, objects(service.feedback(QuerySubject.localOwner(), PROJECT, "", 0, 10).get("feedback")).size());
    }

    @Test
    void validatesOwnerTargetAndFrozenCandidateBeforeWritingAnything() {
        Map<String, Object> valid = feedback("IRRELEVANT", obj("queryId", queryId(), "candidateId", candidate.get("id")), "");
        assertEquals(403, assertThrows(ApiException.class, () -> service.annotate(null, PROJECT, "", valid)).status());
        List<Map<String, Object>> invalid = List.of(
            feedback("IRRELEVANT", obj("queryId", queryId()), ""),
            feedback("MISSING_REFERENCE", obj("queryId", queryId(), "candidateId", candidate.get("id")), "missing"),
            feedback("IRRELEVANT", obj("queryId", queryId(), "candidateId", "0".repeat(64)), ""),
            feedback("IRRELEVANT", obj("queryId", queryId(), "candidateId", candidate.get("id"), "excerpt", "forged"), ""),
            feedback("MISSING_REFERENCE", obj("queryId", queryId()), ""),
            feedback("MISSING_REFERENCE", obj("queryId", queryId()), "bad\ud800"));
        for (var input : invalid) assertTrue(assertThrows(ApiException.class, () -> service.annotate(QuerySubject.localOwner(), PROJECT, "", input)).status() < 500);
        assertEquals(0, objects(service.feedback(QuerySubject.localOwner(), PROJECT, "", 0, 10).get("feedback")).size());
        store.put("task", obj("id", "other-task", "projectId", PROJECT));
        assertEquals(404, assertThrows(ApiException.class, () -> service.annotate(QuerySubject.localOwner(), PROJECT, "other-task", valid)).status());
        Map<String, Object> node = store.get("executionNode", "node-a"); node.put("enabled", false); store.put("executionNode", node);
        assertEquals(409, assertThrows(ApiException.class, () -> service.annotate(QuerySubject.localOwner(), PROJECT, "", valid)).status());
        assertTrue(store.list("retrievalFeedback").isEmpty());
    }

    @Test
    void savedFeedbackCanBeReplayedCorrectedAndWithdrawnAfterItsQueryBindingChanges() {
        Map<String, Object> input = feedback("IRRELEVANT", obj("queryId", queryId(), "candidateId", candidate.get("id")), "最初意见");
        Map<String, Object> first = service.annotate(QuerySubject.localOwner(), PROJECT, "", input);
        Map<String, Object> binding = store.get("repositoryBinding", "binding-a"); binding.put("version", 2); store.put("repositoryBinding", binding);
        assertEquals(409, assertThrows(ApiException.class, () -> queries.get(QuerySubject.localOwner(), PROJECT, queryId())).status());
        assertEquals(first.get("id"), service.annotate(QuerySubject.localOwner(), PROJECT, "", input).get("id"));
        Map<String, Object> changed = new java.util.LinkedHashMap<>(input); changed.put("comment", "不同意见");
        assertEquals(409, assertThrows(ApiException.class, () -> service.annotate(QuerySubject.localOwner(), PROJECT, "", changed)).status());
        Map<String, Object> correction = feedback("IRRELEVANT", map(input, "target"), "来源失效后更正"); correction.put("supersedesId", first.get("id"));
        Map<String, Object> next = service.annotate(QuerySubject.localOwner(), PROJECT, "", correction);
        assertEquals(RetrievalLedger.json(first.get("targetVersion")), RetrievalLedger.json(next.get("targetVersion")));
        Map<String, Object> withdrawal = obj("requestId", id(), "kind", "WITHDRAWAL", "supersedesId", next.get("id"));
        Map<String, Object> last = service.annotate(QuerySubject.localOwner(), PROJECT, "", withdrawal);
        assertEquals(RetrievalLedger.json(first.get("targetVersion")), RetrievalLedger.json(last.get("targetVersion"))); assertEquals("WITHDRAWN", last.get("historyState"));
        assertEquals(last.get("id"), service.annotate(QuerySubject.localOwner(), PROJECT, "", withdrawal).get("id"));
        assertEquals(3, objects(service.feedback(QuerySubject.localOwner(), PROJECT, "", 0, 10).get("feedback")).size());
        assertFalse(RetrievalLedger.json(last).contains("needle alpha"));
        assertEquals(409, assertThrows(ApiException.class, () -> service.annotate(QuerySubject.localOwner(), PROJECT, "", feedback("IRRELEVANT", map(input, "target"), "新增不得借旧意见恢复来源"))).status());
    }

    @Test
    void diagnosticPaginationAndExactLookupPreserveProducerAndActualRequestStates() {
        seedSourceRun();
        List<String> ids = new ArrayList<>();
        for (int index = 0; index < 3; index++) {
            String diagnosticId = id(); ids.add(diagnosticId);
            store.put("retrievalDiagnostic", obj("id", diagnosticId, "kind", "SOURCE_QUERY", "projectId", PROJECT, "taskId", TASK,
                "agentRunId", "run-a", "modelRequestId", "producer-a", "toolCallId", "tool-" + index, "status", "COMPLETED", "presentation", "FULL_RESULT", "messageDigest", "a".repeat(64),
                "readAuthorization", sourceReadAuthorization(), "query", obj("operation", "symbols", "name", "unsubscribe"),
                "candidates", List.of(obj("candidateId", "b".repeat(64), "namespace", "PROJECT", "path", "main.ts", "ordinal", 1))));
        }
        store.put("modelRequest", obj("id", "consumer-a", "taskId", TASK, "state", "UNKNOWN", "requestKind", "MODEL_RESPONSE", "inputDigest", "c".repeat(64),
            "toolRetrievalContext", List.of(obj("diagnosticId", ids.getFirst(), "producerModelRequestId", "producer-a", "toolCallId", "tool-0", "messageIndex", 3, "messageDigest", "a".repeat(64), "omitted", false))));
        Map<String, Object> first = service.diagnostics(QuerySubject.localOwner(), TASK, 0, 1);
        assertEquals(1, objects(first.get("diagnostics")).size()); assertEquals(true, first.get("hasMore"));
        assertEquals(1, objects(first.get("selections")).size());
        Map<String, Object> exact = service.diagnostic(QuerySubject.localOwner(), TASK, ids.getFirst());
        assertEquals(ids.getFirst(), exact.get("id")); assertEquals("CAPTURED_OBSERVATION", exact.get("freshness"));
        assertEquals("UNKNOWN", objects(exact.get("consumptions")).getFirst().get("state"));
        assertEquals("query:" + queryId(), service.diagnostic(QuerySubject.localOwner(), TASK, "query:" + queryId()).get("id"));
        store.put("task", obj("id", "other-task", "projectId", PROJECT));
        assertEquals(404, assertThrows(ApiException.class, () -> service.diagnostic(QuerySubject.localOwner(), "other-task", ids.getFirst())).status());
        Map<String, Object> exported = service.export(QuerySubject.localOwner(), TASK);
        assertEquals(3, objects(exported.get("diagnostics")).size()); assertEquals(1, objects(exported.get("selections")).size());
        assertEquals("UNKNOWN", objects(objects(exported.get("diagnostics")).getLast().get("consumptions")).getFirst().get("state"));
    }

    @Test
    void sourceHistoryUsesCurrentRootReadPermissionsAndHidesRestrictedSourceFacts() {
        seedSourceRun(); String diagnosticId = id();
        store.put("retrievalDiagnostic", obj("id", diagnosticId, "kind", "SOURCE_QUERY", "projectId", PROJECT, "taskId", TASK,
            "agentRunId", "run-a", "modelRequestId", "producer-a", "toolCallId", "tool-a", "status", "COMPLETED", "resultCount", 7,
            "readAuthorization", sourceReadAuthorization(), "query", obj("operation", "symbols", "name", "privateSymbol"), "queryDigest", "d".repeat(64),
            "captureCoverage", obj("capturedCount", 9), "candidates", List.of(obj("candidateId", "b".repeat(64), "namespace", "PROJECT", "path", "main.ts", "ordinal", 1))));
        Map<String, Object> original = service.diagnostic(QuerySubject.localOwner(), TASK, diagnosticId);
        assertEquals("VISIBLE", original.get("visibility")); assertEquals(7, original.get("resultCount"));
        Map<String, Object> input = feedback("IRRELEVANT", obj("diagnosticId", diagnosticId, "candidateId", "b".repeat(64)), "待更正");
        Map<String, Object> first = service.annotate(QuerySubject.localOwner(), PROJECT, TASK, input);
        Map<String, Object> task = store.get("task", TASK); map(task, "contract").put("scope", List.of("other.ts")); store.put("task", task);
        assertEquals("VISIBLE", service.diagnostic(QuerySubject.localOwner(), TASK, diagnosticId).get("visibility"));
        map(task, "contract").put("permissions", List.of("read", "write")); store.put("task", task);
        Map<String, Object> hidden = service.diagnostic(QuerySubject.localOwner(), TASK, diagnosticId);
        assertEquals("SOURCE_UNAVAILABLE", hidden.get("visibility")); assertEquals("COMPLETED", hidden.get("status"));
        assertEquals(Map.of(), hidden.get("query")); assertEquals(List.of(), hidden.get("candidates"));
        assertFalse(hidden.containsKey("resultCount")); assertFalse(hidden.containsKey("captureCoverage"));
        assertFalse(RetrievalLedger.json(hidden).contains("privateSymbol")); assertFalse(RetrievalLedger.json(hidden).contains("main.ts"));
        assertEquals(409, assertThrows(ApiException.class, () -> service.annotate(QuerySubject.localOwner(), PROJECT, TASK, feedback("IRRELEVANT", map(input, "target"), "不能新标注"))).status());
        Map<String, Object> withdrawn = service.annotate(QuerySubject.localOwner(), PROJECT, TASK, obj("requestId", id(), "kind", "WITHDRAWAL", "supersedesId", first.get("id")));
        assertEquals("WITHDRAWN", withdrawn.get("historyState")); assertEquals(obj("visibility", "SOURCE_UNAVAILABLE"), withdrawn.get("targetVersion"));
        assertEquals(first.get("targetVersion"), store.get("retrievalFeedback", str(withdrawn, "id")).get("targetVersion"));
        assertTrue(objects(service.feedback(QuerySubject.localOwner(), PROJECT, TASK, 0, 10).get("feedback")).stream()
            .allMatch(row -> obj("visibility", "SOURCE_UNAVAILABLE").equals(row.get("targetVersion"))));
        map(task, "contract").put("permissions", List.of("read", "search", "write")); store.put("task", task);
        assertEquals("VISIBLE", service.diagnostic(QuerySubject.localOwner(), TASK, diagnosticId).get("visibility"));
        Map<String, Object> binding = store.get("repositoryBinding", "binding-a"); binding.put("version", 2); store.put("repositoryBinding", binding);
        assertEquals("SOURCE_UNAVAILABLE", service.diagnostic(QuerySubject.localOwner(), TASK, diagnosticId).get("visibility"));
        assertEquals("SOURCE_UNAVAILABLE", objects(service.export(QuerySubject.localOwner(), TASK).get("diagnostics")).getFirst().get("visibility"));
    }

    @Test
    void desktopRoutesRejectMcpAndUnauthenticatedAnnotations() throws Exception {
        WorkbenchController controller = new WorkbenchController(store, catalog, mock(WorkbenchEngine.class), runtime, new ResourceManager(), new PlanValidator(), mapper, null, queries);
        McpAccessRegistry grants = new McpAccessRegistry();
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiErrors()).addFilters(new LocalAccessFilter(TOKEN, grants)).build();
        String path = "/api/projects/" + PROJECT + "/retrieval-feedback";
        Map<String, Object> body = feedback("MISSING_REFERENCE", obj("queryId", queryId()), "缺少实现位置");
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body))).andExpect(status().isUnauthorized());
        String mcp = str(grants.issue(PROJECT), "token");
        mvc.perform(post(path).header("Authorization", "Bearer " + mcp).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body))).andExpect(status().isUnauthorized());
        mvc.perform(post(path).header("Authorization", "Bearer " + TOKEN).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.authorSource").value("LOCAL_OWNER_ANNOTATION"));
        mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isOk()).andExpect(jsonPath("$.feedback.length()").value(1));
        mvc.perform(get("/api/tasks/" + TASK + "/retrieval-diagnostics").header("Authorization", "Bearer " + TOKEN))
            .andExpect(status().isOk()).andExpect(jsonPath("$.selections.length()").value(1));
    }

    @Test
    void storageFailureLeavesNoHalfFeedbackAndStopsFurtherWrites() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var statement = connection.createStatement()) {
            statement.execute("CREATE TRIGGER reject_feedback BEFORE INSERT ON entities WHEN NEW.kind='retrievalFeedback' BEGIN SELECT RAISE(ABORT,'fixture'); END");
        }
        assertEquals(503, assertThrows(ApiException.class, () -> service.annotate(QuerySubject.localOwner(), PROJECT, "", feedback("MISSING_REFERENCE", obj("queryId", queryId()), "missing"))).status());
        assertFalse(store.healthy());
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT count(*) FROM entities WHERE kind='retrievalFeedback'")) {
            assertTrue(rows.next()); assertEquals(0, rows.getInt(1));
        }
    }

    private String queryId() { return str(map(result, "query"), "id"); }
    private void seedSourceRun() {
        store.put("agentRun", obj("id", "run-a", "taskId", TASK, "projectId", PROJECT, "stage", "investigate", "kind", "INVESTIGATE", "role", "lead", "state", "SUCCEEDED"));
    }
    private static Map<String, Object> sourceReadAuthorization() {
        return obj("repositoryBindingId", "binding-a", "bindingVersion", 1, "executionNodeId", "node-a", "nodeVersion", 1,
            "scope", obj("capabilities", List.of("read", "search"), "readScopeLayers", List.of(List.of("**"))));
    }
    private static Map<String, Object> feedback(String kind, Map<String, Object> target, String comment) { return obj("requestId", id(), "kind", kind, "target", target, "comment", comment); }
}
