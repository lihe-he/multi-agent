package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class RetrievalDiagnosticsStoreTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    private void owner(ExecutionStore store, String runId, String requestId) {
        if (store.find("task", "task") == null) {
            store.put("project", obj("id", "project"));
            store.createTask(obj("id", "task", "projectId", "project", "evidence", new ArrayList<>(),
                "budget", obj("maxCalls", 10, "reserveCalls", 2, "usedCalls", 1)));
        }
        store.put("agentRun", obj("id", runId, "taskId", "task", "rootTaskId", "task", "projectId", "project",
            "state", "RUNNING", "stage", "analysis", "createdAt", now(), "startedAt", now()));
        store.put("modelRequest", obj("id", requestId, "taskId", "task", "projectId", "project", "agentRunId", runId,
            "requestKind", "MODEL_RESPONSE", "state", "SUCCEEDED", "sequence", 1));
    }

    private Map<String, Object> prepared(String diagnosticId, String runId, String producerId, String toolId) {
        return obj("id", diagnosticId, "schemaVersion", 1, "kind", "SOURCE_QUERY", "taskId", "task", "projectId", "project",
            "agentRunId", runId, "modelRequestId", producerId, "toolCallId", toolId, "operationId", "operation",
            "workerLeaseId", "worker-lease", "queryDigest", "a".repeat(64), "authorityDigest", "b".repeat(64),
            "query", obj("operation", "symbols", "name", "Invoice"),
            "readAuthorization", obj("repositoryBindingId", "binding", "bindingVersion", 1, "executionNodeId", "node", "nodeVersion", 1,
                "scopeDigest", "c".repeat(64), "scope", obj("read", List.of("src/**"), "search", List.of("src/**"))),
            "status", "PREPARED", "presentation", "NO_MESSAGE", "toolState", "PENDING", "createdAt", now(), "candidates", List.of());
    }

    private Map<String, Object> completed(Map<String, Object> prepared) {
        Map<String, Object> terminal = new LinkedHashMap<>(prepared);
        terminal.putAll(obj("status", "COMPLETED", "presentation", "FULL_RESULT", "toolState", "ACKNOWLEDGED", "endedAt", now(),
            "messageDigest", "d".repeat(64), "messageBytes", 32, "resultDigest", "e".repeat(64)));
        return terminal;
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUNNING", "WAITING_TOOL"})
    void beginsOnlyForAnActiveRunAndItsSuccessfulProducer(String state) throws Exception {
        try (var store = new ExecutionStore(json, directory.toString())) {
            owner(store, "run", "producer");
            Map<String, Object> run = store.get("agentRun", "run"); run.put("state", state); store.put("agentRun", run);
            var record = prepared("diagnostic", "run", "producer", "source-call");
            store.beginSourceRetrievalDiagnostic(record);
            assertEquals(record, store.get("retrievalDiagnostic", "diagnostic"));
            assertEquals(1, store.retrievalDiagnosticCalls("run").size());
            assertEquals(1, num(map(store.get("task", "task"), "budget"), "usedCalls", -1));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"WAITING_RESOURCE", "WAITING_CHILDREN", "SUCCEEDED", "FAILED", "CANCELLED", "WAITING_INPUT"})
    void cannotBeginAfterTheRunLeavesItsToolReceivingStates(String state) throws Exception {
        try (var store = new ExecutionStore(json, directory.toString())) {
            owner(store, "run", "producer");
            Map<String, Object> run = store.get("agentRun", "run"); run.put("state", state); store.put("agentRun", run);
            assertEquals(409, assertThrows(ApiException.class, () -> store.beginSourceRetrievalDiagnostic(prepared("diagnostic", "run", "producer", "source-call"))).status());
            assertTrue(store.retrievalDiagnosticCalls("run").isEmpty()); assertTrue(store.healthy());
        }
    }

    @Test
    void recordAndProducerMustRetainTheSameTaskProjectAndRun() throws Exception {
        List<Consumer<Map<String, Object>>> recordChanges = List.of(
            value -> value.put("taskId", "other-task"), value -> value.put("projectId", "other-project"), value -> value.put("status", "COMPLETED"));
        List<Consumer<Map<String, Object>>> producerChanges = List.of(
            value -> value.put("taskId", "other-task"), value -> value.put("projectId", "other-project"),
            value -> value.put("agentRunId", "other-run"), value -> value.put("state", "UNKNOWN"),
            value -> value.put("state", "FAILED"), value -> value.put("requestKind", "CONTEXT_COMPACTION"));
        int caseNumber = 0;
        for (var change : recordChanges) {
            try (var store = new ExecutionStore(json, directory.resolve("record-" + caseNumber++).toString())) {
                owner(store, "run", "producer"); var record = prepared("diagnostic", "run", "producer", "source-call"); change.accept(record);
                assertEquals(409, assertThrows(ApiException.class, () -> store.beginSourceRetrievalDiagnostic(record)).status());
                assertTrue(store.list("retrievalDiagnostic").isEmpty()); assertTrue(store.healthy());
            }
        }
        for (var change : producerChanges) {
            try (var store = new ExecutionStore(json, directory.resolve("producer-" + caseNumber++).toString())) {
                owner(store, "run", "producer"); Map<String, Object> producer = store.get("modelRequest", "producer"); change.accept(producer); store.put("modelRequest", producer);
                assertEquals(409, assertThrows(ApiException.class, () -> store.beginSourceRetrievalDiagnostic(prepared("diagnostic", "run", "producer", "source-call"))).status());
                assertTrue(store.list("retrievalDiagnostic").isEmpty()); assertTrue(store.healthy());
            }
        }
    }

    @Test
    void oneProducerToolTupleCannotCreateASecondDiagnostic() throws Exception {
        Path data = directory.resolve("unique");
        try (var store = new ExecutionStore(json, data.toString())) {
            owner(store, "run", "producer"); var record = prepared("first", "run", "producer", "source-call");
            store.beginSourceRetrievalDiagnostic(record);
            assertThrows(ApiException.class, () -> store.beginSourceRetrievalDiagnostic(prepared("second", "run", "producer", "source-call")));
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var query = connection.createStatement();
                 var rows = query.executeQuery("SELECT count(*) FROM entities WHERE kind='retrievalDiagnostic'")) {
                assertTrue(rows.next()); assertEquals(1, rows.getInt(1));
            }
            assertEquals(record, store.get("retrievalDiagnostic", "first"));
        }
    }

    @Test
    void finishingCannotReplaceTheOriginalTupleQueryOrReadAuthorization() throws Exception {
        try (var store = new ExecutionStore(json, directory.toString())) {
            owner(store, "run", "producer"); var original = prepared("diagnostic", "run", "producer", "source-call");
            store.beginSourceRetrievalDiagnostic(original);
            for (String field : List.of("projectId", "taskId", "agentRunId", "modelRequestId", "toolCallId", "queryDigest", "authorityDigest", "operationId", "workerLeaseId")) {
                var changed = completed(original); changed.put(field, "changed");
                assertEquals(409, assertThrows(ApiException.class, () -> store.finishSourceRetrievalDiagnostic(changed)).status(), field);
                assertEquals(original, store.get("retrievalDiagnostic", "diagnostic"));
            }
            for (var change : List.of(obj("query", obj("operation", "symbols", "name", "Different")), obj("readAuthorization", obj("scope", "**")))) {
                var changed = completed(original); changed.putAll(change);
                assertEquals(409, assertThrows(ApiException.class, () -> store.finishSourceRetrievalDiagnostic(changed)).status());
                assertEquals(original, store.get("retrievalDiagnostic", "diagnostic"));
            }
            var invalidState = completed(original); invalidState.put("status", "PREPARED");
            assertEquals(409, assertThrows(ApiException.class, () -> store.finishSourceRetrievalDiagnostic(invalidState)).status());
            var terminal = completed(original); store.finishSourceRetrievalDiagnostic(terminal);
            for (String state : List.of("COMPLETED", "FAILED", "UNKNOWN")) {
                var replacement = new LinkedHashMap<>(terminal); replacement.put("status", state);
                assertEquals(409, assertThrows(ApiException.class, () -> store.finishSourceRetrievalDiagnostic(replacement)).status());
            }
            assertEquals(terminal, store.get("retrievalDiagnostic", "diagnostic")); assertTrue(store.healthy());
        }
    }

    @Test
    void numericJsonRoundTripsDoNotChangeTheFrozenQueryOrReadAuthorization() throws Exception {
        try (var store = new ExecutionStore(json, directory.toString())) {
            owner(store, "run", "producer"); var original = prepared("diagnostic", "run", "producer", "source-call");
            original.put("query", obj("operation", "symbols", "name", "Invoice", "limit", 100L));
            original.put("readAuthorization", obj("repositoryBindingId", "binding", "bindingVersion", 1L,
                "executionNodeId", "node", "nodeVersion", 1L, "scopeDigest", "c".repeat(64),
                "scope", obj("readScopeLayers", List.of(List.of("src/**")), "searchScopeLayers", List.of(List.of("src/**")))));
            store.beginSourceRetrievalDiagnostic(original);
            assertEquals(RetrievalLedger.json(original), RetrievalLedger.json(store.get("retrievalDiagnostic", "diagnostic")));
            var terminal = completed(original); store.finishSourceRetrievalDiagnostic(terminal);
            assertEquals(RetrievalLedger.json(terminal), RetrievalLedger.json(store.get("retrievalDiagnostic", "diagnostic")));
            assertTrue(store.healthy());
        }
    }

    @Test
    void endingOneRunClosesOnlyItsPendingDiagnosticsAndKeepsCompletedEvidence() throws Exception {
        try (var store = new ExecutionStore(json, directory.toString())) {
            owner(store, "run", "producer"); owner(store, "other-run", "other-producer");
            var pending = prepared("pending", "run", "producer", "pending-call");
            var originalCompleted = prepared("completed", "run", "producer", "completed-call");
            var unrelated = prepared("unrelated", "other-run", "other-producer", "pending-call");
            store.beginSourceRetrievalDiagnostic(pending); store.beginSourceRetrievalDiagnostic(originalCompleted); store.beginSourceRetrievalDiagnostic(unrelated);
            var terminal = completed(originalCompleted); store.finishSourceRetrievalDiagnostic(terminal);
            store.finishAgentRun("run", "CANCELLED", "fixture cancellation");
            var closed = store.get("retrievalDiagnostic", "pending");
            assertEquals("UNKNOWN", closed.get("status")); assertEquals("NO_MESSAGE", closed.get("presentation")); assertEquals("RUN_ENDED_NO_REPLAY", closed.get("reason"));
            assertEquals(terminal, store.get("retrievalDiagnostic", "completed")); assertEquals(unrelated, store.get("retrievalDiagnostic", "unrelated"));
            assertEquals(409, assertThrows(ApiException.class, () -> store.finishSourceRetrievalDiagnostic(completed(pending))).status());
            assertEquals("CANCELLED", store.get("agentRun", "run").get("state"));
        }
    }

    @Test
    void coreReopenDoesNotReplayPendingDiagnosticsOrOverwriteTerminalEvidence() throws Exception {
        Map<String, Object> terminal;
        try (var store = new ExecutionStore(json, directory.toString())) {
            owner(store, "run", "producer"); var pending = prepared("pending", "run", "producer", "pending-call");
            var initial = prepared("completed", "run", "producer", "completed-call");
            store.beginSourceRetrievalDiagnostic(pending); store.beginSourceRetrievalDiagnostic(initial);
            terminal = completed(initial); store.finishSourceRetrievalDiagnostic(terminal);
        }
        try (var store = new ExecutionStore(json, directory.toString())) {
            var closed = store.get("retrievalDiagnostic", "pending");
            assertEquals("UNKNOWN", closed.get("status")); assertEquals("NO_MESSAGE", closed.get("presentation")); assertEquals("CORE_REOPENED_NO_REPLAY", closed.get("reason"));
            assertEquals(terminal, store.get("retrievalDiagnostic", "completed"));
            assertEquals(2, store.retrievalDiagnosticCalls("run").size());
        }
    }
}
