package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class ModelRequestStoreTest {
    @TempDir Path directory;

    private String running(ExecutionStore store, String taskId) {
        return running(store, taskId, "API");
    }

    private String running(ExecutionStore store, String taskId, String engine) {
        store.put("project", obj("id", "project"));
        store.createTask(obj("id", taskId, "projectId", "project", "evidence", new ArrayList<>(),
            "routeSnapshot", obj("engine", engine, "model", "fixture", "apiKey", "never-copy-key"),
            "budget", obj("maxCalls", 3, "reserveCalls", 1, "usedCalls", 0, "usedDevelopmentCalls", 0, "usedReservedCalls", 0)));
        ApiModelRequestFixture.claim(store, taskId);
        var run = store.queueAgentRun(taskId, obj("id", "implement", "role", "developer"), "workspace", "version", false);
        store.beginOperation(taskId, "implement", "MODEL", "workspace", str(run, "id"));
        return str(run, "id");
    }

    @Test
    void nativeTerminalMetadataAndSessionBudgetSurviveReopenWithoutRawPayloadsOrSecrets() throws Exception {
        String requestId, routeCredential = "route-only-private-key", sessionIdentity = "bd9e4a36-5c41-43ec-b9d2-1ee9cf733054";
        var mapper = new ObjectMapper();
        try (var store = new ExecutionStore(mapper, directory.toString())) {
            String runId = running(store, "native-task", "CLAUDE");
            var runtime = new dev.agentworkbench.runtime.WorkspaceRuntime(mapper, directory.toString());
            var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            catalog.saveRoute(obj("name", "native receipt redaction", "engine", "API", "baseUrl", "http://127.0.0.1:19000/v1", "apiKey", routeCredential));
            var observer = new RequestObservation(store, catalog, "native-task", runId, false, () -> false, new java.util.concurrent.atomic.AtomicBoolean(), () -> {}, null, 0);
            assertTrue(observer.begin(Map.of()));
            String stdout = mapper.writeValueAsString(obj("type", "result", "subtype", "success", "is_error", false, "session_id", sessionIdentity, "result", "done"));
            var parsed = new dev.agentworkbench.runtime.NativeCliReceipt(mapper).parse("CLAUDE", stdout, false);
            Map<String, Object> metadata = new java.util.LinkedHashMap<>(parsed.metadata());
            metadata.put("processState", "SUCCEEDED"); metadata.put("processExitCode", 0); metadata.put("outputComplete", true); metadata.put("executionState", "SUCCEEDED");
            metadata.put("stdout", stdout); metadata.put("errors", obj("message", routeCredential));
            observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "UNKNOWN", "nativeReceipt", metadata, "outputPreview", "done " + routeCredential,
                "usage", obj("unit", "CLI_SESSION", "softBudget", true, "modelRequests", "UNKNOWN", "cost", "UNKNOWN")));
            requestId = observer.lastRequestId(); assertFalse(requestId.isBlank());
            var request = store.get("modelRequest", requestId);
            assertEquals("SUCCEEDED", request.get("state"));
            assertEquals("CLI_SESSION", request.get("unit"));
            assertEquals("UNKNOWN", request.get("remoteOutcome"));
            assertEquals("RESULT_SUCCESS", map(request, "nativeReceipt").get("reason"));
            assertEquals(parsed.metadata().get("stdoutSha256"), map(request, "nativeReceipt").get("stdoutSha256"));
            assertEquals(parsed.metadata().get("sessionIdSha256"), map(request, "nativeReceipt").get("sessionIdSha256"));
            assertFalse(map(request, "nativeReceipt").containsKey("sessionId"));
            assertFalse(map(request, "nativeReceipt").containsKey("stdout")); assertFalse(map(request, "nativeReceipt").containsKey("errors"));
            assertTrue(str(request, "outputPreview").contains("[REDACTED]")); assertFalse(request.toString().contains(routeCredential));
            assertFalse(request.toString().contains(sessionIdentity));
            assertEquals(1, num(map(store.get("task", "native-task"), "budget"), "usedCalls", -1));
        }
        try (var reopened = new ExecutionStore(mapper, directory.toString())) {
            var request = reopened.get("modelRequest", requestId);
            assertEquals("SUCCEEDED", map(request, "nativeReceipt").get("executionState"));
            assertEquals("UNKNOWN", request.get("remoteOutcome"));
            assertEquals("UNKNOWN", map(request, "usage").get("modelRequests"));
            assertFalse(request.toString().contains(routeCredential)); assertFalse(request.toString().contains(sessionIdentity));
            assertEquals(409, assertThrows(ApiException.class, () -> reopened.finishModelRequest(requestId, obj("state", "UNKNOWN"))).status());
        }
    }

    @Test
    void nativeSuccessWithoutAValidTerminalReceiptRemainsUnknownAndKeepsTheCommittedBudget() throws Exception {
        String requestId;
        var mapper = new ObjectMapper();
        try (var store = new ExecutionStore(mapper, directory.toString())) {
            String runId = running(store, "missing-native-terminal", "CODEX");
            var runtime = new dev.agentworkbench.runtime.WorkspaceRuntime(mapper, directory.toString());
            var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            var observer = new RequestObservation(store, catalog, "missing-native-terminal", runId, false, () -> false, new java.util.concurrent.atomic.AtomicBoolean(), () -> {}, null, 0);
            assertTrue(observer.begin(Map.of()));
            requestId = str(store.list("modelRequest").getFirst(), "id");
            observer.end(obj("state", "SUCCEEDED", "nativeReceipt", obj("state", "SUCCEEDED", "reason", "private error text", "stdout", "private output"), "outputPreview", "partial answer"));
            assertEquals("", observer.lastRequestId());
            var request = store.get("modelRequest", requestId);
            assertEquals("UNKNOWN", request.get("state")); assertEquals("UNKNOWN", request.get("remoteOutcome"));
            assertEquals("CLI_RECEIPT_INVALID", request.get("errorType")); assertEquals("", request.get("outputPreview"));
            assertEquals("INVALID_RECEIPT_METADATA", map(request, "nativeReceipt").get("reason"));
            assertFalse(request.toString().contains("private error text")); assertFalse(request.toString().contains("private output"));
            assertEquals(1, num(map(store.get("task", "missing-native-terminal"), "budget"), "usedCalls", -1));
        }
        try (var reopened = new ExecutionStore(mapper, directory.toString())) {
            assertEquals("UNKNOWN", reopened.get("modelRequest", requestId).get("state"));
            assertEquals(409, assertThrows(ApiException.class, () -> reopened.finishModelRequest(requestId, obj("state", "SUCCEEDED"))).status());
            assertEquals(1, reopened.list("modelRequest").size());
        }
    }

    @Test
    void declaredTruncationDoesNotDisappearWhenTheStoredPreviewFits() throws Exception {
        try (var store = new ExecutionStore(new ObjectMapper(), directory.toString())) {
            String runId = running(store, "truncated-preview");
            var runtime = new dev.agentworkbench.runtime.WorkspaceRuntime(new ObjectMapper(), directory.toString());
            var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            var observer = new RequestObservation(store, catalog, "truncated-preview", runId, false, () -> false, new java.util.concurrent.atomic.AtomicBoolean(), () -> {}, null, 0);
            assertTrue(observer.begin(Map.of()));
            observer.end(obj("state", "UNKNOWN", "outputPreview", "short captured prefix", "outputTruncated", true));
            assertEquals(Boolean.TRUE, store.list("modelRequest").getFirst().get("outputTruncated"));
        }
    }

    @Test
    void requestAndBudgetCommitAtomicallyOrRollbackTogether() throws Exception {
        String runId;
        var store = new ExecutionStore(new ObjectMapper(), directory.toString());
        try {
            runId = running(store, "task");
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("workbench.sqlite")); var sql = connection.createStatement()) {
                sql.execute("CREATE TRIGGER reject_request BEFORE INSERT ON entities WHEN new.kind='modelRequest' BEGIN SELECT RAISE(ABORT,'injected request persistence failure'); END");
            }
            assertEquals(503, assertThrows(ApiException.class, () -> store.beginModelRequest("task", runId, false, Map.of())).status());
            assertFalse(store.healthy());
        } finally { store.close(); }
        var reopened = new ExecutionStore(new ObjectMapper(), directory.toString());
        try {
            assertEquals(0, num(map(reopened.get("task", "task"), "budget"), "usedCalls", -1));
            assertEquals(0, num(reopened.get("agentRun", runId), "calls", -1));
            assertTrue(reopened.list("modelRequest").isEmpty());
        } finally { reopened.close(); }
    }

    @Test
    void requestFactsSurviveReopenAndMissingReceiptStaysUnknown() throws Exception {
        String requestId;
        var store = new ExecutionStore(new ObjectMapper(), directory.toString());
        try {
            String runId = running(store, "task");
            requestId = store.beginModelRequest("task", runId, false, obj("inputDigest", "digest", "apiKey", "never-copy-key", "input", "private prompt"));
            store.finishModelRequest(requestId, obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "responseId", "response-1", "usage", obj("inputTokens", 0, "outputTokens", "UNKNOWN"), "apiKey", "never-copy-key"));
            assertEquals(409, assertThrows(ApiException.class, () -> store.finishModelRequest(requestId, obj("state", "FAILED"))).status());
            String pending = store.beginModelRequest("task", runId, false, Map.of());
            assertEquals("", store.beginModelRequest("task", runId, false, Map.of()), "development reserve cannot be consumed");
            store.finishAgentRun(runId, "UNKNOWN", "restart");
            assertEquals("UNKNOWN", str(store.get("modelRequest", pending), "state"));
            assertEquals(2, num(store.get("agentRun", runId), "calls", 0));
            assertFalse(store.list("modelRequest").toString().contains("never-copy-key"));
            assertFalse(store.list("modelRequest").toString().contains("private prompt"));
        } finally { store.close(); }
        var reopened = new ExecutionStore(new ObjectMapper(), directory.toString());
        try {
            var request = reopened.get("modelRequest", requestId);
            assertEquals("SUCCEEDED", str(request, "state"));
            assertEquals(0, num(map(request, "usage"), "inputTokens", -1));
            assertEquals("UNKNOWN", str(map(request, "usage"), "outputTokens"));
            assertTrue(request.containsKey("elapsedMs"));
        } finally { reopened.close(); }
    }

    @Test
    void contextCompactionRequiresPriorSuccessfulRequestsAndMustBeAppliedBeforeRunSuccess() throws Exception {
        try (var store = new ExecutionStore(new ObjectMapper(), directory.toString())) {
            String runId = running(store, "context-compaction");
            String sourceId = store.beginModelRequest("context-compaction", runId, false, Map.of());
            store.finishModelRequest(sourceId, obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED"));

            String otherRunId = running(store, "other-context-compaction");
            String otherSourceId = store.beginModelRequest("other-context-compaction", otherRunId, false, Map.of());
            store.finishModelRequest(otherSourceId, obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED"));
            Map<String, Object> metadata = obj("requestKind", "CONTEXT_COMPACTION", "contextCompaction", obj(
                "trigger", "TURN_LIMIT", "turnStart", 1, "turnEnd", 1, "turnsSincePrevious", 1,
                "sourceMessageCount", 2, "sourceDigest", "a".repeat(64), "sourceRequestIds", List.of(sourceId)));
            Map<String, Object> foreignSource = new LinkedHashMap<>(metadata);
            foreignSource.put("contextCompaction", new LinkedHashMap<>(map(metadata, "contextCompaction")));
            map(foreignSource, "contextCompaction").put("sourceRequestIds", List.of(otherSourceId));
            assertEquals(400, assertThrows(ApiException.class, () -> store.beginModelRequest("context-compaction", runId, false, foreignSource)).status());

            String compactionId = store.beginModelRequest("context-compaction", runId, false, metadata);
            assertEquals("PREPARED", str(map(store.get("modelRequest", compactionId), "contextCompaction"), "status"));
            store.finishModelRequest(compactionId, obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED"));
            assertEquals(409, assertThrows(ApiException.class, () -> store.finishAgentRun(runId, "SUCCEEDED", "done")).status());

            store.finishContextCompaction(compactionId, "APPLIED", obj("summaryDigest", "b".repeat(64), "summary", "{}", "retainedTurns", 1));
            Map<String, Object> savedCompaction = map(store.get("modelRequest", compactionId), "contextCompaction");
            assertEquals("APPLIED", str(savedCompaction, "status"));
            assertEquals("{}", str(savedCompaction, "summary"));
            assertEquals(409, assertThrows(ApiException.class, () -> store.finishContextCompaction(compactionId, "FAILED", Map.of())).status());
            store.finishAgentRun(runId, "SUCCEEDED", "done");
        }
    }

    @Test
    void unfinishedCompactionKeepsBothUnknownStatesAfterRunFinishAndReopen() throws Exception {
        String compactionId;
        try (var store = new ExecutionStore(new ObjectMapper(), directory.toString())) {
            String runId = running(store, "unfinished-context-compaction");
            String sourceId = store.beginModelRequest("unfinished-context-compaction", runId, false, Map.of());
            store.finishModelRequest(sourceId, obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED"));
            compactionId = store.beginModelRequest("unfinished-context-compaction", runId, false,
                obj("requestKind", "CONTEXT_COMPACTION", "contextCompaction", obj("trigger", "TURN_LIMIT", "turnStart", 1,
                    "turnEnd", 1, "turnsSincePrevious", 1, "sourceMessageCount", 4, "sourceDigest", "a".repeat(64),
                    "sourceRequestIds", List.of(sourceId))));

            store.finishAgentRun(runId, "UNKNOWN", "worker stopped before compaction observation");

            Map<String, Object> request = store.get("modelRequest", compactionId);
            assertEquals("UNKNOWN", str(request, "state"));
            assertEquals("UNKNOWN", str(map(request, "contextCompaction"), "status"));
            assertTrue(map(request, "contextCompaction").containsKey("finishedAt"));
        }
        try (var reopened = new ExecutionStore(new ObjectMapper(), directory.toString())) {
            Map<String, Object> request = reopened.get("modelRequest", compactionId);
            assertEquals("UNKNOWN", str(request, "state"));
            assertEquals("UNKNOWN", str(map(request, "contextCompaction"), "status"));
            assertEquals(409, assertThrows(ApiException.class, () -> reopened.finishModelRequest(compactionId, obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED"))).status());
        }
    }

    @Test
    void contextSummaryRedactsDecodedJsonStringsBeforeTheyCanBeReused() throws Exception {
        var mapper = new ObjectMapper();
        String secret = "fixture-\"quoted\\credential";
        try (var store = new ExecutionStore(mapper, directory.toString())) {
            String runId = running(store, "escaped-context-summary");
            var runtime = new dev.agentworkbench.runtime.WorkspaceRuntime(mapper, directory.toString());
            var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            catalog.saveRoute(obj("name", "escaped credential", "engine", "API", "baseUrl", "http://127.0.0.1:19000/v1", "apiKey", secret));
            var observer = new RequestObservation(store, catalog, "escaped-context-summary", runId, false, () -> false,
                new java.util.concurrent.atomic.AtomicBoolean(), () -> {}, null, 0);
            String raw = mapper.writeValueAsString(obj("objective", secret, "requirements", List.of(obj("text", secret, "sourceRequestIds", List.of("request-1")))))
                .replace("fixture", "\\u0066ixture");

            Map<?, ?> safe = mapper.readValue(observer.redactContextSummary(raw), Map.class);

            assertEquals("[REDACTED]", safe.get("objective"));
            assertEquals("[REDACTED]", ((Map<?, ?>) ((List<?>) safe.get("requirements")).getFirst()).get("text"));
            assertThrows(ApiException.class, () -> observer.redactContextSummary(raw + " {}"));
        }
    }

    @Test
    void apiStructuredPreviewsDoNotPersistEscapedCredentialsFromNestedJsonStrings() throws Exception {
        var mapper = new ObjectMapper();
        String secret = "api-\"quoted\\credential", requestId;
        try (var store = new ExecutionStore(mapper, directory.toString())) {
            String runId = running(store, "nested-api-preview");
            var runtime = new dev.agentworkbench.runtime.WorkspaceRuntime(mapper, directory.toString());
            var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            catalog.saveRoute(obj("name", "structured preview credential", "engine", "API", "baseUrl", "http://127.0.0.1:19000/v1", "apiKey", secret));
            var observer = new RequestObservation(store, catalog, "nested-api-preview", runId, false, () -> false,
                new java.util.concurrent.atomic.AtomicBoolean(), () -> {}, null, 0);
            String nested = mapper.writeValueAsString(obj("credential", secret, secret, "credential used as a field name"));
            String wrapped = mapper.writeValueAsString(obj("encoded", nested, "items", List.of(secret)));
            String input = mapper.writeValueAsString(obj("model", "fixture", "messages", List.of(
                obj("role", "user", "content", "Direct credential " + secret), obj("role", "user", "content", wrapped))))
                .replace("api-", "\\u0061pi-");
            String output = mapper.writeValueAsString(obj("role", "assistant", "content", wrapped)).replace("api-", "\\u0061pi-");

            assertTrue(observer.begin(obj("inputPreview", input, "inputDigest", "a".repeat(64), "inputBytes", input.length())));
            observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "outputPreview", output,
                "outputTruncated", false, "usage", obj("inputTokens", 1, "outputTokens", 1)));

            requestId = observer.lastRequestId();
            assertFalse(requestId.isBlank());
            Map<String, Object> request = store.get("modelRequest", requestId);
            assertEquals("SUCCEEDED", request.get("state"));
            assertEquals("a".repeat(64), request.get("inputDigest"));
            assertDecodedPreviewDoesNotContainCredential(mapper, str(request, "inputPreview"), secret);
            assertDecodedPreviewDoesNotContainCredential(mapper, str(request, "outputPreview"), secret);
            assertEquals(1, num(map(store.get("task", "nested-api-preview"), "budget"), "usedCalls", -1));
        }
        try (var reopened = new ExecutionStore(mapper, directory.toString())) {
            Map<String, Object> request = reopened.get("modelRequest", requestId);
            assertEquals("SUCCEEDED", request.get("state"));
            assertDecodedPreviewDoesNotContainCredential(mapper, str(request, "inputPreview"), secret);
            assertDecodedPreviewDoesNotContainCredential(mapper, str(request, "outputPreview"), secret);
        }
    }

    @Test
    void invalidCompactionSummaryNeverPersistsItsRawOutputPreview() throws Exception {
        var mapper = new ObjectMapper();
        String secret = "summary-\"quoted\\credential", compactionId;
        try (var store = new ExecutionStore(mapper, directory.toString())) {
            String runId = running(store, "invalid-summary-preview");
            var runtime = new dev.agentworkbench.runtime.WorkspaceRuntime(mapper, directory.toString());
            var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            catalog.saveRoute(obj("name", "invalid summary credential", "engine", "API", "baseUrl", "http://127.0.0.1:19000/v1", "apiKey", secret));
            var observer = new RequestObservation(store, catalog, "invalid-summary-preview", runId, false, () -> false,
                new java.util.concurrent.atomic.AtomicBoolean(), () -> {}, null, 0);
            assertTrue(observer.begin(obj("inputPreview", mapper.writeValueAsString(obj("messages", List.of(obj("role", "user", "content", "original goal")))))));
            observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "outputPreview", mapper.writeValueAsString(obj("role", "assistant", "content", "observed fact"))));
            String sourceId = observer.lastRequestId();
            assertTrue(observer.begin(obj("requestKind", "CONTEXT_COMPACTION", "contextCompaction", obj(
                "trigger", "TURN_LIMIT", "turnStart", 1, "turnEnd", 1, "turnsSincePrevious", 1,
                "sourceMessageCount", 4, "sourceDigest", "a".repeat(64), "sourceRequestIds", List.of(sourceId)),
                "inputPreview", mapper.writeValueAsString(obj("messages", List.of(obj("role", "user", "content", "summarize known facts")))))));
            String invalid = "never-store-this-invalid-summary " + secret + " {broken";
            String output = mapper.writeValueAsString(obj("role", "assistant", "content", invalid)).replace("summary-", "\\u0073ummary-");

            observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "outputPreview", output, "outputTruncated", false));
            compactionId = observer.lastRequestId();
            assertThrows(ApiException.class, () -> observer.redactContextSummary(invalid));
            observer.contextCompactionFinished(compactionId, "FAILED", obj("reason", "invalid structured summary"));

            Map<String, Object> request = store.get("modelRequest", compactionId);
            assertEquals("SUCCEEDED", request.get("state"));
            assertEquals("FAILED", map(request, "contextCompaction").get("status"));
            assertEquals("", str(request, "outputPreview"));
            assertFalse(map(request, "contextCompaction").containsKey("summary"));
            assertFalse(request.toString().contains("never-store-this-invalid-summary"));
            assertDecodedPreviewDoesNotContainCredential(mapper, str(request, "inputPreview"), secret);
            assertDecodedPreviewDoesNotContainCredential(mapper, str(request, "outputPreview"), secret);
            assertEquals(2, num(map(store.get("task", "invalid-summary-preview"), "budget"), "usedCalls", -1));
        }
        try (var reopened = new ExecutionStore(mapper, directory.toString())) {
            Map<String, Object> request = reopened.get("modelRequest", compactionId);
            assertEquals("FAILED", map(request, "contextCompaction").get("status"));
            assertEquals("", str(request, "outputPreview"));
            assertFalse(request.toString().contains("never-store-this-invalid-summary"));
            assertFalse(map(request, "contextCompaction").containsKey("summary"));
            assertDecodedPreviewDoesNotContainCredential(mapper, str(request, "outputPreview"), secret);
        }
    }

    @Test
    void unsafeStructuredPreviewsAreOmittedWithoutChangingRequestReceipts() throws Exception {
        var mapper = new ObjectMapper();
        String secret = "preview-\"quoted\\credential";
        try (var store = new ExecutionStore(mapper, directory.toString())) {
            String runId = running(store, "unsafe-api-preview");
            var runtime = new dev.agentworkbench.runtime.WorkspaceRuntime(mapper, directory.toString());
            var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            catalog.saveRoute(obj("name", "unsafe preview credential", "engine", "API", "baseUrl", "http://127.0.0.1:19000/v1", "apiKey", secret));
            var observer = new RequestObservation(store, catalog, "unsafe-api-preview", runId, false, () -> false,
                new java.util.concurrent.atomic.AtomicBoolean(), () -> {}, null, 0);
            Object deep = secret;
            for (int level = 0; level < 20; level++) deep = obj("nested", deep);
            String malformed = mapper.writeValueAsString(obj("credential", secret)) + " trailing invalid JSON";
            assertTrue(observer.begin(obj("inputPreview", malformed)));
            observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "outputPreview", mapper.writeValueAsString(deep)));
            var first = store.get("modelRequest", observer.lastRequestId());
            assertEquals("SUCCEEDED", first.get("state"));
            assertEquals("[REDACTED_PREVIEW]", first.get("inputPreview"));
            assertDecodedPreviewDoesNotContainCredential(mapper, str(first, "outputPreview"), secret);
            assertTrue(str(first, "outputPreview").contains("[REDACTED_PREVIEW]"));

            assertTrue(observer.begin(Map.of()));
            observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "outputPreview", mapper.writeValueAsString(obj(secret, "first", "[REDACTED]", "second"))));
            var second = store.get("modelRequest", observer.lastRequestId());
            assertEquals("SUCCEEDED", second.get("state"));
            assertFalse(str(second, "outputPreview").contains("first"));
            assertFalse(str(second, "outputPreview").contains("second"));
            assertDecodedPreviewDoesNotContainCredential(mapper, str(second, "outputPreview"), secret);
            assertEquals(2, num(map(store.get("task", "unsafe-api-preview"), "budget"), "usedCalls", -1));
        }
    }

    private void assertDecodedPreviewDoesNotContainCredential(ObjectMapper mapper, String encoded, String credential) {
        var pending = new java.util.ArrayDeque<com.fasterxml.jackson.databind.JsonNode>();
        var seen = new java.util.HashSet<String>();
        pending.add(mapper.getNodeFactory().textNode(encoded));
        while (!pending.isEmpty()) {
            var node = pending.removeFirst();
            if (node.isContainerNode()) {
                if (node.isObject()) node.fieldNames().forEachRemaining(name -> pending.addLast(mapper.getNodeFactory().textNode(name)));
                node.elements().forEachRemaining(pending::addLast);
            } else if (node.isTextual() && seen.add(node.textValue())) {
                String text = node.textValue(), escaped = credential;
                for (int layer = 0; layer < 5; layer++) {
                    assertFalse(text.contains(escaped), "Stored request previews must not retain a credential after JSON decoding");
                    try {
                        String quoted = mapper.writeValueAsString(escaped);
                        escaped = quoted.substring(1, quoted.length() - 1);
                    } catch (java.io.IOException exception) { throw new AssertionError(exception); }
                }
                try {
                    var decoded = mapper.readTree(text);
                    if (decoded != null && (decoded.isContainerNode() || decoded.isTextual())) pending.add(decoded);
                } catch (java.io.IOException ignored) { }
            }
        }
    }

    @Test
    void scopedLiteralFiltersAndStablePaginationKeepHistory() throws Exception {
        var store = new ExecutionStore(new ObjectMapper(), directory.toString());
        try {
            String runId = running(store, "task"), otherRun = running(store, "other");
            String firstId = store.beginModelRequest("task", runId, false, Map.of());
            store.finishModelRequest(firstId, obj("state", "FAILED", "reason", "中文 HTTP_429 100%_literal"));
            String secondId = store.beginModelRequest("task", runId, false, Map.of());
            var newest = store.modelRequestPage("task", "", 0, 1, "", "");
            assertEquals(secondId, objects(newest.get("requests")).getFirst().get("id"));
            store.finishModelRequest(secondId, obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED"));
            var older = store.modelRequestPage("task", "", ((Number) newest.get("cursor")).longValue(), 1, "", "");
            assertEquals(firstId, objects(older.get("requests")).getFirst().get("id"));
            assertFalse(bool(older, "hasMore", true));
            assertEquals(1, objects(store.modelRequestPage("task", runId, 0, 1000, "FAILED", "http_429 100%_literal").get("requests")).size());
            assertTrue(objects(store.modelRequestPage("other", "", 0, 30, "", "").get("requests")).isEmpty());
            assertEquals(404, assertThrows(ApiException.class, () -> store.modelRequestPage("task", otherRun, 0, 30, "", "")).status());
            assertEquals(400, assertThrows(ApiException.class, () -> store.modelRequestPage("task", "", -1, 30, "", "")).status());
            assertEquals(400, assertThrows(ApiException.class, () -> store.modelRequestPage("task", "", 0, 30, "bad", "")).status());
            assertEquals(400, assertThrows(ApiException.class, () -> store.modelRequestPage("task", "", 0, 30, "", "x".repeat(201))).status());
        } finally { store.close(); }
    }

    @Test
    void transportTypesAreRedactedBoundedSearchableAndDurableWithoutChangingUnknown() throws Exception {
        String requestId, secret = "transport-fixture-secret";
        try (var store = new ExecutionStore(new ObjectMapper(), directory.toString())) {
            String runId = running(store, "task");
            var runtime = new dev.agentworkbench.runtime.WorkspaceRuntime(new ObjectMapper(), directory.toString());
            var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            catalog.saveRoute(obj("name", "diagnostic fixture", "engine", "API", "baseUrl", "http://127.0.0.1:19000/v1", "apiKey", secret));
            var observer = new RequestObservation(store, catalog, "task", runId, false, () -> false, new java.util.concurrent.atomic.AtomicBoolean(), () -> {}, null, 0);
            assertTrue(observer.begin(Map.of()));
            observer.end(obj("state", "UNKNOWN", "errorType", "ExecutionException", "remoteOutcome", "UNKNOWN", "usage", obj("cost", "UNKNOWN"),
                "errorChain", "java.util.concurrent.ExecutionException -> java.net.ConnectException " + secret + "x".repeat(6500),
                "errorMessage", "private response body"));
            var request = objects(store.modelRequestPage("task", runId, 0, 30, "UNKNOWN", "ConnectException").get("requests")).getFirst();
            requestId = str(request, "id");
            assertEquals("", observer.lastRequestId());
            assertEquals(1, num(map(store.get("task", "task"), "budget"), "usedCalls", -1));
            assertEquals(409, assertThrows(ApiException.class, () -> store.finishModelRequest(requestId, obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED"))).status());
        }
        try (var reopened = new ExecutionStore(new ObjectMapper(), directory.toString())) {
            var request = reopened.get("modelRequest", requestId);
            assertEquals("UNKNOWN", str(request, "state"));
            assertEquals("UNKNOWN", str(request, "remoteOutcome"));
            assertEquals("UNKNOWN", str(map(request, "usage"), "cost"));
            assertEquals("ExecutionException", str(request, "errorType"));
            assertEquals(6000, str(request, "errorChain").length());
            assertTrue(str(request, "errorChain").contains("[REDACTED]"));
            assertFalse(request.toString().contains(secret));
            assertFalse(request.toString().contains("private response body"));
        }
    }
}
