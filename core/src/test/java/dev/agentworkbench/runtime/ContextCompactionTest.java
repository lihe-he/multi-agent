package dev.agentworkbench.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContextCompactionTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void validatesExactSummaryShapeAndKnownRequestSources() throws Exception {
        Map<String, Object> summary = validSummary();
        @SuppressWarnings("unchecked")
        Map<String, Object> fact = (Map<String, Object>) ((List<?>) summary.get("requirements")).getFirst();
        fact.put("sourceRequestIds", List.of("request-1"));

        Map<String, Object> accepted = ContextCompaction.validateSummary(json, json.writeValueAsString(summary), Set.of("request-1"));

        assertEquals(summary, accepted);
        fact.put("sourceRequestIds", List.of("unknown-request"));
        assertThrows(IllegalArgumentException.class, () -> ContextCompaction.validateSummary(json, json.writeValueAsString(summary), Set.of("request-1")));
    }

    @Test
    void rejectsFactsWithoutRequestEvidence() throws Exception {
        Map<String, Object> summary = validSummary();
        @SuppressWarnings("unchecked")
        Map<String, Object> fact = (Map<String, Object>) ((List<?>) summary.get("requirements")).getFirst();
        fact.put("sourceRequestIds", List.of());
        assertThrows(IllegalArgumentException.class, () -> ContextCompaction.validateSummary(json, json.writeValueAsString(summary), Set.of("request-1")));
    }

    @Test
    void rejectsMissingOrUnexpectedSummaryFields() throws Exception {
        Map<String, Object> missingFieldSummary = validSummary();
        missingFieldSummary.remove("unknowns");
        assertThrows(IllegalArgumentException.class, () -> ContextCompaction.validateSummary(json, json.writeValueAsString(missingFieldSummary), Set.of()));

        Map<String, Object> withExtraField = validSummary();
        withExtraField.put("extra", "unexpected");
        assertThrows(IllegalArgumentException.class, () -> ContextCompaction.validateSummary(json, json.writeValueAsString(withExtraField), Set.of()));
        assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class,
            () -> ContextCompaction.validateSummary(json, json.writeValueAsString(validSummary()) + " {}", Set.of("request-1")));
    }

    @Test
    void refusesToProjectToolCallsWithoutTheirMatchingReceipts() throws Exception {
        List<Map<String, Object>> missingReceipt = baseMessages();
        missingReceipt.add(assistantToolCall("call-1"));
        assertThrows(IllegalArgumentException.class, () -> ContextCompaction.project(json, missingReceipt, "summary"));

        List<Map<String, Object>> mismatchedReceipt = baseMessages();
        mismatchedReceipt.add(assistantToolCall("call-1"));
        mismatchedReceipt.add(toolReceipt("other-call"));
        assertThrows(IllegalArgumentException.class, () -> ContextCompaction.project(json, mismatchedReceipt, "summary"));
    }

    @Test
    void keepsOriginalRulesGoalAndMostRecentEightCompleteTurns() throws Exception {
        List<Map<String, Object>> messages = baseMessages();
        for (int index = 0; index < 10; index++) messages.add(message("assistant", "turn-" + index));

        List<Map<String, Object>> projected = ContextCompaction.project(json, messages, "verified-summary");

        assertEquals(messages.getFirst(), projected.getFirst());
        assertEquals(messages.get(1), projected.get(1));
        assertEquals("assistant", projected.get(2).get("role"));
        assertTrue(projected.get(2).get("content").toString().contains("verified-summary"));
        assertEquals(8, projected.size() - 3);
        assertFalse(projected.stream().anyMatch(message -> "turn-0".equals(message.get("content"))));
        assertFalse(projected.stream().anyMatch(message -> "turn-1".equals(message.get("content"))));
        List<Object> contents = projected.stream().map(message -> message.get("content")).toList();
        for (int index = 2; index < 10; index++) assertTrue(contents.contains("turn-" + index));
    }

    @Test
    void keepsEveryReceiptInACompleteParallelToolTurn() throws Exception {
        List<Map<String, Object>> messages = baseMessages();
        messages.add(assistantToolCalls("call-a", "call-b"));
        messages.add(toolReceipt("call-a"));
        messages.add(toolReceipt("call-b"));

        List<Map<String, Object>> projected = ContextCompaction.project(json, messages, "summary");

        assertEquals(6, projected.size());
        assertEquals("call-a", projected.get(4).get("tool_call_id"));
        assertEquals("call-b", projected.get(5).get("tool_call_id"));
    }

    @Test
    void triggersAtNinetyNineTurnsOrTheSoftByteLimit() {
        assertFalse(ContextCompaction.due(98, ContextCompaction.SOFT_LIMIT_BYTES - 1));
        assertTrue(ContextCompaction.due(99, 0));
        assertTrue(ContextCompaction.due(0, ContextCompaction.SOFT_LIMIT_BYTES));
        assertFalse(ContextCompaction.due(0, ContextCompaction.SOFT_LIMIT_BYTES - 1));
    }

    @Test
    void projectedMessagesStayAtOrBelowTheSoftByteLimit() throws Exception {
        List<Map<String, Object>> messages = baseMessages();
        for (int index = 0; index < 9; index++) messages.add(message("assistant", "large-turn-" + index + "-" + "x".repeat(160_000)));

        List<Map<String, Object>> projected = ContextCompaction.project(json, messages, "summary");

        assertTrue(ContextCompaction.messageBytes(json, projected) <= ContextCompaction.SOFT_LIMIT_BYTES);
        assertTrue(projected.size() < messages.size());
    }

    @Test
    void preservesUnansweredTeamMessagesWhenOlderTurnsMustBeDropped() throws Exception {
        List<Map<String, Object>> messages = baseMessages();
        messages.add(message("assistant", "old-response-" + "x".repeat(900_000)));
        Map<String, Object> inbox = message("user", "pending-team-message-" + "y".repeat(150_000));
        messages.add(inbox);

        List<Map<String, Object>> projected = ContextCompaction.project(json, messages, "summary");

        assertEquals(inbox, projected.getLast());
        assertEquals(4, projected.size());
        assertEquals(0, ContextCompaction.turnCount(projected));
        assertTrue(ContextCompaction.messageBytes(json, projected) <= ContextCompaction.SOFT_LIMIT_BYTES);
    }

    @Test
    void refusesToDropPendingMessagesThatAloneExceedTheSoftLimit() {
        List<Map<String, Object>> messages = baseMessages();
        messages.add(message("assistant", "old-response"));
        messages.add(message("user", "x".repeat(ContextCompaction.SOFT_LIMIT_BYTES)));

        assertThrows(IllegalArgumentException.class, () -> ContextCompaction.project(json, messages, "summary"));
    }

    @Test
    void modelEchoOfCheckpointPrefixKeepsItsToolGroupAndPrecedingInbox() throws Exception {
        List<Map<String, Object>> messages = baseMessages();
        Map<String, Object> inbox = message("user", "team-message-before-response");
        Map<String, Object> echoed = assistantToolCall("call-echo");
        echoed.put("content", ContextCompaction.CHECKPOINT_PREFIX + "ordinary model echo");
        messages.add(inbox); messages.add(echoed); messages.add(toolReceipt("call-echo"));

        List<Map<String, Object>> first = ContextCompaction.project(json, messages, "first-summary");
        List<Map<String, Object>> second = ContextCompaction.project(json, first, "second-summary");

        assertEquals(1, ContextCompaction.turnCount(second));
        assertEquals(List.of(inbox, echoed, toolReceipt("call-echo")), second.subList(3, second.size()));
        assertEquals(6, second.size());
        assertFalse(json.writeValueAsString(second).contains("first-summary"));
        assertEquals("assistant", json.readTree(json.writeValueAsString(second)).get(2).get("role").asText());
    }

    private Map<String, Object> validSummary() {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("objective", "Complete the requested task");
        for (String field : List.of("requirements", "decisions", "completed", "active", "blocked", "failures", "unknowns", "unresolved", "nextSteps")) summary.put(field, new ArrayList<>());
        summary.put("requirements", new ArrayList<>(List.of(new LinkedHashMap<>(Map.of("text", "Keep the original objective", "sourceRequestIds", List.of("request-1"))))));
        return summary;
    }

    private List<Map<String, Object>> baseMessages() {
        return new ArrayList<>(List.of(message("system", "original-rules"), message("user", "original-goal")));
    }

    private Map<String, Object> message(String role, String content) {
        return new LinkedHashMap<>(Map.of("role", role, "content", content));
    }

    private Map<String, Object> assistantToolCall(String id) {
        return assistantToolCalls(id);
    }

    private Map<String, Object> assistantToolCalls(String... ids) {
        List<Map<String, Object>> calls = new ArrayList<>();
        for (String id : ids) calls.add(Map.of("id", id));
        return new LinkedHashMap<>(Map.of("role", "assistant", "tool_calls", calls, "content", ""));
    }

    private Map<String, Object> toolReceipt(String id) {
        return new LinkedHashMap<>(Map.of("role", "tool", "tool_call_id", id, "content", "receipt-" + id));
    }
}
