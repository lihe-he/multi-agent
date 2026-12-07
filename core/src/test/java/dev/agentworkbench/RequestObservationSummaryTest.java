package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.ContextCompaction;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 核心规范摘要、来源与凭据集合在准备和持久化之间保持同一份事实。
 */
class RequestObservationSummaryTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    private final class Fixture implements AutoCloseable {
        final ExecutionStore store;
        final WorkbenchCatalog catalog;
        final String runId;
        final RequestObservation observer;
        final AtomicBoolean cancelled = new AtomicBoolean();
        final String sourceId;
        String compactionId;

        Fixture(String credential) throws Exception {
            store = new ExecutionStore(mapper, directory.toString());
            catalog = new WorkbenchCatalog(store, new WorkspaceRuntime(mapper, directory.toString()), new PlanValidator());
            catalog.saveRoute(route("route", credential));
            store.createTask(obj("id", "task", "projectId", "project", "evidence", new ArrayList<>(), "routeSnapshot", store.get("route", "route"),
                "budget", obj("maxCalls", 20, "reserveCalls", 1, "usedCalls", 0, "usedDevelopmentCalls", 0, "usedReservedCalls", 0)));
            ApiModelRequestFixture.claim(store, "task");
            runId = str(store.queueAgentRun("task", obj("id", "implement", "role", "developer"), "workspace", "version", false), "id");
            store.beginOperation("task", "implement", "MODEL", "workspace", runId);
            observer = anotherObserver();
            assertTrue(observer.begin(Map.of())); observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED")); sourceId = observer.lastRequestId();
            nextCompaction();
        }

        RequestObservation anotherObserver() {
            return new RequestObservation(store, catalog, "task", runId, false, cancelled::get, new AtomicBoolean(), () -> { }, null, 0);
        }

        void nextCompaction() {
            assertTrue(observer.begin(obj("requestKind", "CONTEXT_COMPACTION", "contextCompaction", obj("trigger", "TURN_LIMIT", "turnStart", 1,
                "turnEnd", 1, "turnsSincePrevious", 1, "sourceMessageCount", 2, "sourceDigest", "a".repeat(64), "sourceRequestIds", List.of(sourceId)))));
            observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED")); compactionId = observer.lastRequestId();
        }

        Map<String, Object> prepared(String objective) throws Exception {
            String safe = observer.redactContextSummary(mapper.writeValueAsString(summary(objective, sourceId)));
            return details(safe);
        }

        Map<String, Object> persisted() { return map(store.get("modelRequest", compactionId), "contextCompaction"); }
        int usedCalls() { return num(map(store.get("task", "task"), "budget"), "usedCalls", -1); }
        void apply(Map<String, Object> details) { observer.contextCompactionFinished(compactionId, "APPLIED", details); }
        @Override public void close() throws Exception { store.close(); }
    }

    @Test
    void repeatedCanonicalReplyIsNotRedactedOrReplacedAgain() throws Exception {
        try (var fixture = new Fixture("REDACTED")) {
            var details = fixture.prepared("Preserve REDACTED");
            assertEquals(details.get("summary"), fixture.observer.redactContextSummary(str(details, "summary")));
            fixture.apply(details);
            assertEquals("Preserve [REDACTED]", mapper.readTree(str(fixture.persisted(), "summary")).path("objective").asText());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"MARKER", "FIELD_LIMIT", "UNICODE", "ESCAPED_CREDENTIAL"})
    void preparedSummaryAndJacksonDigestAreTheSameInMemoryOnDiskAndAfterReopen(String example) throws Exception {
        String credential = example.equals("ESCAPED_CREDENTIAL") ? "key-\"quoted\\凭据" : "REDACTED";
        String objective = switch (example) {
            case "FIELD_LIMIT" -> "x".repeat(3_990) + credential;
            case "UNICODE" -> "原始任务😀\nPreserve " + credential;
            default -> "Preserve " + credential;
        };
        String requestId, persistedSummary, persistedDigest;
        try (var fixture = new Fixture(credential)) {
            var details = fixture.prepared(objective); requestId = fixture.compactionId;
            fixture.apply(details);
            var persisted = fixture.persisted(); persistedSummary = str(persisted, "summary"); persistedDigest = str(persisted, "summaryDigest");
            assertEquals("APPLIED", persisted.get("status")); assertEquals(details.get("summary"), persistedSummary);
            assertEquals(digest(persistedSummary), persistedDigest);
            assertEquals(objective.replace(credential, "[REDACTED]"), mapper.readTree(persistedSummary).path("objective").asText());
            if (example.equals("FIELD_LIMIT")) assertEquals(4_000, mapper.readTree(persistedSummary).path("objective").asText().length());
            if (example.equals("UNICODE")) {
                String stringDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(persistedSummary.getBytes(StandardCharsets.UTF_8)));
                assertNotEquals(stringDigest, persistedDigest, "Runtime hashes Jackson bytes, including its supplementary-character escaping");
            }
            ContextCompaction.verifyPreparedSummary(mapper, persistedSummary, Set.of(fixture.sourceId), persistedDigest);
            assertTrue(fixture.observer.begin(Map.of())); fixture.observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED")); assertEquals(3, fixture.usedCalls());
        }
        try (var reopened = new ExecutionStore(mapper, directory.toString())) {
            var persisted = map(reopened.get("modelRequest", requestId), "contextCompaction");
            assertEquals("APPLIED", persisted.get("status")); assertEquals(persistedSummary, persisted.get("summary")); assertEquals(persistedDigest, persisted.get("summaryDigest"));
        }
    }

    @Test
    void unchangedDistinctCredentialSetDoesNotInvalidatePreparedSummary() throws Exception {
        try (var fixture = new Fixture("REDACTED")) {
            var details = fixture.prepared("Preserve REDACTED"); long generation = fixture.catalog.credentialSetGeneration();
            fixture.catalog.saveRoute(route("route", "REDACTED"));
            fixture.catalog.saveRoute(route("second-route", "REDACTED"));
            fixture.catalog.saveRoute(route("second-route", ""));
            assertEquals(generation, fixture.catalog.credentialSetGeneration());
            fixture.apply(details); assertEquals("APPLIED", fixture.persisted().get("status"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"OTHER_OBSERVER", "OTHER_REQUEST", "SUMMARY_TAMPER", "DIGEST_TAMPER", "NO_PREPARATION", "INVALID_STRUCTURE", "INVALID_SOURCE", "NEW_CREDENTIAL", "AFTER_BEGIN", "AFTER_END", "REPREPARED", "CANCELLED"})
    void invalidApplicationCannotMarkPreparedReceiptApplied(String example) throws Exception {
        try (var fixture = new Fixture("REDACTED")) {
            var details = Set.of("NO_PREPARATION", "INVALID_STRUCTURE", "INVALID_SOURCE").contains(example)
                ? details(mapper.writeValueAsString(summary("Preserve REDACTED", fixture.sourceId))) : fixture.prepared("Preserve REDACTED");
            RequestObservation receiver = fixture.observer; String requestId = fixture.compactionId;
            switch (example) {
                case "OTHER_OBSERVER" -> receiver = fixture.anotherObserver();
                case "OTHER_REQUEST" -> requestId = fixture.sourceId;
                case "SUMMARY_TAMPER" -> details.put("summary", str(details, "summary").replace("Preserve", "Changed"));
                case "DIGEST_TAMPER" -> details.put("summaryDigest", "b".repeat(64));
                case "NO_PREPARATION" -> { fixture.nextCompaction(); requestId = fixture.compactionId; }
                case "INVALID_STRUCTURE" -> details = details(fixture.observer.redactContextSummary("{\"objective\":\"partial\"}"));
                case "INVALID_SOURCE" -> details = details(fixture.observer.redactContextSummary(mapper.writeValueAsString(summary("Preserve REDACTED", "foreign-request"))));
                case "NEW_CREDENTIAL" -> fixture.catalog.saveRoute(route("second-route", "Preserve"));
                case "AFTER_BEGIN" -> { assertTrue(fixture.observer.begin(Map.of())); fixture.observer.end(obj("state", "FAILED", "remoteOutcome", "RESPONSE_RECEIVED")); }
                case "AFTER_END" -> fixture.observer.end(Map.of());
                case "REPREPARED" -> {
                    String replacement = mapper.writeValueAsString(summary("Different REDACTED", fixture.sourceId));
                    assertEquals(409, assertThrows(ApiException.class, () -> fixture.observer.redactContextSummary(replacement)).status());
                }
                case "CANCELLED" -> fixture.cancelled.set(true);
                default -> throw new AssertionError(example);
            }
            int usedCalls = fixture.usedCalls();
            RequestObservation target = receiver; String targetId = requestId; Map<String, Object> targetDetails = details;
            ApiException rejected = assertThrows(ApiException.class, () -> target.contextCompactionFinished(targetId, "APPLIED", targetDetails));
            assertTrue(Set.of(400, 409).contains(rejected.status())); assertEquals("PREPARED", fixture.persisted().get("status"));
            assertFalse(fixture.persisted().containsKey("summary")); assertEquals(usedCalls, fixture.usedCalls()); assertTrue(fixture.store.healthy());
            fixture.observer.contextCompactionFinished(fixture.compactionId, "FAILED", obj("reason", "application rejected", "summary", "must not persist"));
            assertEquals("FAILED", fixture.persisted().get("status")); assertFalse(fixture.persisted().containsKey("summary"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"HIGH", "LOW", "ESCAPED_HIGH", "FIELD_NAME", "ARRAY_ENTRY", "REDACTION_SPLITS_PAIR"})
    void unpairedUtf16CannotCreateAnApplicableSummary(String example) throws Exception {
        try (var fixture = new Fixture(example.equals("REDACTION_SPLITS_PAIR") ? String.valueOf('\uD83D') : "secret")) {
            String raw = switch (example) {
                case "HIGH" -> mapper.writeValueAsString(summary("Unicode " + '\uD800', fixture.sourceId));
                case "LOW" -> mapper.writeValueAsString(summary("Unicode " + '\uDC00', fixture.sourceId));
                case "ESCAPED_HIGH" -> "{\"objective\":\"Unicode \\uD800\"}";
                case "FIELD_NAME" -> "{\"\\uDC00\":\"value\"}";
                case "REDACTION_SPLITS_PAIR" -> mapper.writeValueAsString(summary("Original task 😀", fixture.sourceId));
                default -> "{\"unknowns\":[\"\\uD800\"]}";
            };
            assertEquals(400, assertThrows(ApiException.class, () -> fixture.observer.redactContextSummary(raw)).status());
            var unprepared = details(mapper.writeValueAsString(summary("valid but unprepared", fixture.sourceId)));
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.apply(unprepared)).status());
            assertEquals("PREPARED", fixture.persisted().get("status")); assertFalse(fixture.persisted().containsKey("summary")); assertEquals(2, fixture.usedCalls());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"APPLIED", "FAILED"})
    void applicationAndFailureConsumeThePreparedSummary(String outcome) throws Exception {
        try (var fixture = new Fixture("REDACTED")) {
            var details = fixture.prepared("Preserve REDACTED");
            fixture.observer.contextCompactionFinished(fixture.compactionId, outcome, details);
            var before = new LinkedHashMap<>(fixture.persisted());
            assertEquals(409, assertThrows(ApiException.class, () -> fixture.apply(details)).status());
            assertEquals(before, fixture.persisted()); assertEquals(outcome, before.get("status"));
            assertEquals(outcome.equals("APPLIED"), before.containsKey("summary"));
        }
    }

    private Map<String, Object> details(String summary) throws Exception {
        return obj("summary", summary, "summaryDigest", digest(summary), "retainedTurns", 0);
    }

    private String digest(String summary) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(mapper.readValue(summary, LinkedHashMap.class))));
    }

    private Map<String, Object> route(String id, String credential) {
        return obj("id", id, "name", "fixture route", "engine", "API", "model", "fixture", "baseUrl", "http://127.0.0.1:1", "apiKey", credential);
    }

    private Map<String, Object> summary(String objective, String sourceId) {
        var summary = obj("objective", objective);
        for (String field : List.of("requirements", "decisions", "completed", "active", "blocked", "failures", "unknowns", "unresolved", "nextSteps")) summary.put(field, List.of());
        summary.put("completed", List.of(obj("text", "Observed original work", "sourceRequestIds", List.of(sourceId))));
        return summary;
    }
}
