package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 输出核查只消费当前成功普通响应的完整正文，原运行、停止与预算边界继续生效。
 */
class RequestObservationCompletionTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void ordinaryTextInsideAnEscapedReplyKeepsTheEntireOriginalLayout() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            String original = "  {\n  \"answer\" : \"[待核实] 保留原文\\n第二行 😀\",\n"
                + "  \"quote\" : \"{片段} 先核实\", \"note\": \"\\\"问题\\\" 待核实\", \"weight\": 1.0000e+2\n}\n";
            assertEquals(original, fixture.observer.redactCompletion(original));
            String plain = "[异议] 资料路径 C:\\项目\\答复 记录 fixture-session-credential";
            assertEquals("[异议] 资料路径 C:\\项目\\答复 记录 [REDACTED]", fixture.observer.redactCompletion(plain));
            fixture.finish("SUCCEEDED", obj("role", "assistant", "content", original));
            var request = fixture.store.get("modelRequest", fixture.observer.lastRequestId());
            assertEquals("[REDACTED_PREVIEW]", request.get("outputPreview"));
        }
    }

    @Test
    void escapedCredentialsInEveryOccurrenceAreRedactedWithoutCollapsingDuplicateKeys() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            String escaped = "fixture\\u002dsession-credential";
            String original = "{\n  \"answer\": \"" + escaped + "\", \"answer\": \"[异议] 原答复\\n保留\",\n"
                + "  \"" + escaped + "\": [\"fixture-session-credential\", \"" + escaped + "\"], \"count\": 1.00\n}";
            String expected = original.replace(escaped, "[REDACTED]").replace("fixture-session-credential", "[REDACTED]");
            assertEquals(expected, fixture.observer.redactCompletion(original));
            assertEquals(mapper.writeValueAsString(expected), fixture.observer.redactCompletion(mapper.writeValueAsString(original)));
            String quotedKey = "键名\"片段\\结束";
            fixture.catalog.saveRoute(obj("name", "Quoted fixture", "engine", "API", "model", "fixture",
                "baseUrl", "http://127.0.0.1:1", "apiKey", quotedKey));
            String nested = mapper.writeValueAsString(obj("answer", List.of(quotedKey, "原话[未决]")));
            assertEquals(mapper.writeValueAsString(obj("answer", List.of("[REDACTED]", "原话[未决]"))),
                fixture.observer.redactCompletion(nested));
        }
    }

    @Test
    void discussionRedactsModelDetailsAndKeepsEvidenceBindingsAndOriginalFields() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            String nested = "[\"fixture\\u002dsession-credential\"]";
            String redacted = "[\"[REDACTED]\"]";
            var assessment = obj("proposal", "P1", "quote", nested, "test", "[未知] fixture-session-credential",
                "source", "UNKNOWN", "evidenceId", "original-proposal");
            var decision = obj("critique", "C3", "reason", nested, "evidenceId", "original-critique");
            var fields = obj("assessments", List.of(assessment), "decisions", List.of(decision), "unknowns", nested);
            var safe = fixture.observer.redactDiscussion(fields);
            assertEquals(obj("assessments", List.of(obj("proposal", "P1", "quote", redacted, "test", "[未知] [REDACTED]",
                    "source", "UNKNOWN", "evidenceId", "original-proposal")),
                "decisions", List.of(obj("critique", "C3", "reason", redacted, "evidenceId", "original-critique")),
                "unknowns", redacted), safe);
            assertEquals(nested, assessment.get("quote"));
            assertEquals(nested, decision.get("reason"));
            assertEquals(nested, fields.get("unknowns"));
        }
    }

    @Test
    void completeUnicodeOutputIsCheckedOnceWithoutRereadingTheTruncatedRedactedPreview() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            String output = "原始依据😀\nfixture-session-credential " + "x".repeat(1050000) + " 保留完整尾部";
            fixture.finish("SUCCEEDED", obj("role", "assistant", "content", output));
            String receiptId = fixture.observer.lastRequestId();
            Map<String, Object> receipt = fixture.store.get("modelRequest", receiptId);
            assertTrue(Boolean.TRUE.equals(receipt.get("outputTruncated")));
            assertTrue(str(receipt, "outputPreview").length() <= 6000);
            assertFalse(str(receipt, "outputPreview").contains("fixture-session-credential"));
            assertTrue(str(receipt, "outputPreview").contains("[REDACTED]"));
            long event = fixture.store.latestEvent();

            assertEquals(obj("followupPrompt", "核对原始证据。"), fixture.observer.completionCheck(output));
            assertEquals(List.of(output), fixture.checkedOutputs);
            assertEquals(receiptId, fixture.observer.lastRequestId());
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck(output)).status());
            assertEquals(1, fixture.checkerCalls.get());
            assertEquals(1, fixture.usedCalls());
            assertEquals(event, fixture.store.latestEvent());
            assertEquals(receipt, fixture.store.get("modelRequest", receiptId));
        }
    }

    @Test
    void forgedOrTruncatedContentCannotConsumeTheOriginalSuccessfulOutput() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            String output = "完整原始依据😀\n未决条件";
            fixture.finish("SUCCEEDED", obj("role", "assistant", "content", output, "tool_calls", List.of()));
            for (String forged : List.of("", output + "伪造", output.substring(0, 4), output.replace("😀", "?"))) {
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck(forged)).status());
            }
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck(null)).status());
            assertEquals(409, assertThrows(ApiException.class,
                () -> fixture.observer.completionCheck("forged" + (char) 0xD800)).status());
            assertEquals(0, fixture.checkerCalls.get());
            fixture.observer.completionCheck(output);
            assertEquals(List.of(output), fixture.checkedOutputs);
            assertEquals(1, fixture.usedCalls());
        }
    }

    @Test
    void noResponseOrAnInflightRequestCannotAuthorizeOutputChecking() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck("original")).status());
            assertTrue(fixture.observer.begin(Map.of()));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck("original")).status());
            fixture.observer.end(obj("state", "FAILED", "remoteOutcome", "RESPONSE_RECEIVED"));
            assertEquals(0, fixture.checkerCalls.get());
            assertEquals(1, fixture.usedCalls());
        }
    }

    @Test
    void failedCancelledAndUnknownReceiptsCannotAuthorizeOutputChecking() throws Exception {
        for (String state : List.of("FAILED", "CANCELLED", "UNKNOWN")) {
            try (Fixture fixture = new Fixture(true)) {
                fixture.finish(state, obj("role", "assistant", "content", "original"));
                assertTrue(fixture.observer.lastRequestId().isBlank());
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck("original"), state).status());
                assertEquals(0, fixture.checkerCalls.get());
                assertEquals(1, fixture.usedCalls());
            }
        }
    }

    @Test
    void toolCallsNonAssistantAndIncompleteMessagesCannotAuthorizeOutputChecking() throws Exception {
        List<Map<String, Object>> messages = List.of(
            obj("role", "assistant", "content", "original", "tool_calls", List.of(obj("id", "call-one", "type", "function",
                "function", obj("name", "read_file", "arguments", "{}")))),
            obj("role", "tool", "content", "original"),
            obj("role", "assistant", "content", null),
            obj("role", "assistant", "content", 42),
            obj("role", "assistant", "content", "original", "tool_calls", "invalid")
        );
        for (Map<String, Object> message : messages) {
            try (Fixture fixture = new Fixture(true)) {
                fixture.finish("SUCCEEDED", message);
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck("original"), message.toString()).status());
                assertEquals(0, fixture.checkerCalls.get());
                assertEquals(1, fixture.usedCalls());
            }
        }
        for (String malformed : List.of("{", "[]", "null", "{\"role\":\"assistant\",\"content\":\"original\"} trailing")) {
            try (Fixture fixture = new Fixture(true)) {
                assertTrue(fixture.observer.begin(Map.of()));
                fixture.observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "outputPreview", malformed));
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck("original")).status());
                assertEquals(0, fixture.checkerCalls.get());
            }
        }
    }

    @Test
    void changedReceiptTaskRunKindOrTerminalStateCannotReuseTheInMemoryOutput() throws Exception {
        for (Map<String, Object> change : List.of(
                obj("taskId", "foreign-task"), obj("agentRunId", "foreign-run"),
                obj("requestKind", "CONTEXT_COMPACTION"), obj("state", "FAILED", "remoteOutcome", "RESPONSE_RECEIVED"))) {
            try (Fixture fixture = new Fixture(true)) {
                fixture.finish("SUCCEEDED", obj("role", "assistant", "content", "original"));
                Map<String, Object> receipt = fixture.store.get("modelRequest", fixture.observer.lastRequestId());
                receipt.putAll(change);
                fixture.store.put("modelRequest", receipt);
                assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck("original"), change.toString()).status());
                assertEquals(0, fixture.checkerCalls.get());
                assertEquals(1, fixture.usedCalls());
            }
        }
    }

    @Test
    void cancellationBeforeOrDuringAuthorizationAndRevokedAuthorizationStopTheHook() throws Exception {
        for (String condition : List.of("CANCELLED", "CANCEL_DURING_CHECK", "REVOKED")) {
            try (Fixture fixture = new Fixture(true)) {
                fixture.finish("SUCCEEDED", obj("role", "assistant", "content", "original"));
                switch (condition) {
                    case "CANCELLED" -> fixture.cancelled.set(true);
                    case "CANCEL_DURING_CHECK" -> fixture.cancelDuringAuthorization.set(true);
                    case "REVOKED" -> fixture.authorized.set(false);
                    default -> throw new IllegalStateException("未知停止条件");
                }
                int expectedStatus = "REVOKED".equals(condition) ? 403 : 409;
                assertEquals(expectedStatus, assertThrows(ApiException.class, () -> fixture.observer.completionCheck("original"), condition).status());
                assertEquals(0, fixture.checkerCalls.get());
                assertEquals(1, fixture.usedCalls());
            }
        }
    }

    @Test
    void beginningAnotherRequestEndingAgainOrUsingAnotherObserverCannotReuseAnOldOutput() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            fixture.finish("SUCCEEDED", obj("role", "assistant", "content", "original"));
            RequestObservation another = fixture.anotherObserver();
            assertEquals(409, assertThrows(ApiException.class, () -> another.completionCheck("original")).status());
            assertTrue(fixture.observer.begin(Map.of()));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck("original")).status());
            fixture.observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "outputPreview", mapper.writeValueAsString(obj("role", "assistant", "content", "next"))));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck("original")).status());
            fixture.observer.end(Map.of());
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck("next")).status());
            assertEquals(0, fixture.checkerCalls.get());
            assertEquals(2, fixture.usedCalls());
        }
    }

    @Test
    void contextCompactionCannotMasqueradeAsACompletionResponse() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            fixture.finish("SUCCEEDED", obj("role", "assistant", "content", "source"));
            String sourceId = fixture.observer.lastRequestId();
            assertTrue(fixture.observer.begin(obj("requestKind", "CONTEXT_COMPACTION", "contextCompaction", obj(
                "trigger", "TURN_LIMIT", "turnStart", 1, "turnEnd", 1, "turnsSincePrevious", 1,
                "sourceMessageCount", 2, "sourceDigest", "a".repeat(64), "sourceRequestIds", List.of(sourceId)))));
            fixture.observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "outputPreview", mapper.writeValueAsString(obj("role", "assistant", "content", "summary"))));
            String compactionId = fixture.observer.lastRequestId();
            assertEquals("CONTEXT_COMPACTION", str(fixture.store.get("modelRequest", compactionId), "requestKind"));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck("summary")).status());
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck("source")).status());
            assertEquals(0, fixture.checkerCalls.get());
            assertEquals(2, fixture.usedCalls());
        }
    }

    @Test
    void aCheckerFailureStillConsumesTheOriginalResponseExactlyOnce() throws Exception {
        try (Fixture fixture = new Fixture(true)) {
            fixture.finish("SUCCEEDED", obj("role", "assistant", "content", "original"));
            fixture.failChecker.set(true);
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck("original")).status());
            fixture.failChecker.set(false);
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.completionCheck("original")).status());
            assertEquals(1, fixture.checkerCalls.get());
            assertEquals(1, fixture.usedCalls());
        }
    }

    @Test
    void anObserverWithoutACompletionCheckerPreservesNormalBeginAndEndBehavior() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            assertFalse(fixture.observer.hasCompletionCheck());
            fixture.finish("SUCCEEDED", obj("role", "assistant", "content", "original"));
            assertTrue(fixture.observer.completionCheck("forged").isEmpty());
            assertTrue(fixture.observer.completionCheck(null).isEmpty());
            assertEquals("SUCCEEDED", str(fixture.store.get("modelRequest", fixture.observer.lastRequestId()), "state"));
            assertEquals(0, fixture.checkerCalls.get());
            assertEquals(1, fixture.usedCalls());
        }
    }

    private final class Fixture implements AutoCloseable {
        private final ExecutionStore store;
        private final WorkbenchCatalog catalog;
        private final String runId;
        private final RequestObservation observer;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean authorized = new AtomicBoolean(true);
        private final AtomicBoolean cancelDuringAuthorization = new AtomicBoolean();
        private final AtomicBoolean failChecker = new AtomicBoolean();
        private final AtomicInteger checkerCalls = new AtomicInteger();
        private final List<String> checkedOutputs = new ArrayList<>();

        private Fixture(boolean withChecker) throws Exception {
            String dataDirectory = directory.resolve(UUID.randomUUID().toString()).toString();
            store = new ExecutionStore(mapper, dataDirectory);
            catalog = new WorkbenchCatalog(store, new WorkspaceRuntime(mapper, dataDirectory), new PlanValidator());
            catalog.saveRoute(obj("id", "route", "name", "Completion fixture", "engine", "API", "model", "fixture",
                "baseUrl", "http://127.0.0.1:1", "apiKey", "fixture-session-credential"));
            store.createTask(obj("id", "task", "projectId", "project", "evidence", new ArrayList<>(),
                "routeSnapshot", store.get("route", "route"), "budget", obj("maxCalls", 20, "reserveCalls", 1,
                    "usedCalls", 0, "usedDevelopmentCalls", 0, "usedReservedCalls", 0)));
            ApiModelRequestFixture.claim(store, "task");
            runId = str(store.queueAgentRun("task", obj("id", "implement", "role", "developer"), "workspace", "version", false), "id");
            store.beginOperation("task", "implement", "MODEL", "workspace", runId);
            observer = withChecker ? anotherObserver() : new RequestObservation(store, catalog, "task", runId, false,
                cancelled::get, new AtomicBoolean(), this::checkAuthorization, null, 20);
        }

        private RequestObservation anotherObserver() {
            return new RequestObservation(store, catalog, "task", runId, false, cancelled::get, new AtomicBoolean(),
                this::checkAuthorization, null, 20, null, null, null, output -> {
                    checkerCalls.incrementAndGet();
                    if (failChecker.get()) {
                        throw new ApiException(409, "证据核查失败");
                    }
                    checkedOutputs.add(output);
                    return obj("followupPrompt", "核对原始证据。");
                });
        }

        private void checkAuthorization() {
            if (!authorized.get()) {
                throw new ApiException(403, "原运行授权已撤回");
            }
            if (cancelDuringAuthorization.get()) {
                cancelled.set(true);
            }
        }

        private void finish(String state, Map<String, Object> message) throws Exception {
            assertTrue(observer.begin(Map.of()));
            observer.end(obj("state", state, "remoteOutcome", "RESPONSE_RECEIVED", "outputPreview", mapper.writeValueAsString(message)));
        }

        private int usedCalls() {
            return num(map(store.get("task", "task"), "budget"), "usedCalls", -1);
        }

        @Override
        public void close() throws Exception {
            store.close();
        }
    }
}
