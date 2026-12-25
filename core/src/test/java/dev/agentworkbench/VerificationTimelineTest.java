package dev.agentworkbench;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class VerificationTimelineTest {
    private static final String BEFORE = "2026-12-25T01:02:03.200000001Z";
    private static final String REPORT = "2026-12-25T01:02:03.200000002Z";
    private static final String AFTER = "2026-12-25T01:02:03.200000003Z";

    private Map<String, Object> receipt(String id, String time) {
        return obj("id", id, "taskExecutionId", "execution", "dispatchActionId", "dispatch", "workspaceWriteLeaseId", "lease",
            "version", "v1", "command", "node test.js", "createdAt", time, "status", "PASSED", "exitCode", 0);
    }

    private Map<String, Object> operation(String time) {
        return obj("createdAt", "2026-12-25T01:02:00Z", "updatedAt", time);
    }

    private List<Map<String, Object>> checks(VerificationTimeline timeline) {
        var report = objects(timeline.snapshot().get("reports")).getFirst();
        assertEquals("BOUND", report.get("state"));
        return objects(report.get("checks"));
    }

    @Test
    void comparesInstantsWithNanosecondPrecisionAndKeepsEachAttempt() {
        var timeline = new VerificationTimeline(obj("id", "task"));
        var failure = receipt("failed", BEFORE);
        failure.putAll(obj("status", "FAILED", "exitCode", 1));
        timeline.check(failure, operation(BEFORE), true);
        timeline.report(receipt("writer", REPORT), operation(REPORT), true);
        timeline.check(receipt("passed", AFTER), operation(AFTER), true);
        assertEquals(List.of("BEFORE", "AFTER"), checks(timeline).stream().map(item -> item.get("timing")).toList());
        assertEquals(List.of("FAILED", "PASSED"), checks(timeline).stream().map(item -> item.get("status")).toList());
    }

    @Test
    void legacyAbsenceMustAgreeAcrossTheOriginals() {
        var writer = receipt("writer", REPORT);
        var check = receipt("verify", AFTER);
        check.remove("workspaceWriteLeaseId");
        assertFalse(VerificationTimeline.sameExecution(writer, check));
        writer.remove("workspaceWriteLeaseId");
        assertTrue(VerificationTimeline.sameExecution(writer, check));
        check.put("workspaceWriteLeaseId", " ");
        assertFalse(VerificationTimeline.sameExecution(writer, check));
        check.remove("taskExecutionId");
        writer.remove("taskExecutionId");
        assertFalse(VerificationTimeline.sameExecution(writer, check));
    }

    @Test
    void excludesOtherExecutionsLeasesAndContent() {
        var timeline = new VerificationTimeline(obj());
        timeline.report(receipt("writer", REPORT), operation(REPORT), true);
        for (String field : List.of("taskExecutionId", "dispatchActionId", "workspaceWriteLeaseId", "version")) {
            var other = receipt(field, AFTER);
            other.put(field, "different");
            timeline.check(other, operation(AFTER), true);
        }
        assertTrue(checks(timeline).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "delayed", "reversed", "tie", "duplicate", "broken", "restricted", "exitCode"})
    void uncertainChecksNeverSupplyAPassingReceipt(String fault) {
        var check = receipt("verify", BEFORE);
        var op = operation(BEFORE);
        switch (fault) {
            case "missing" -> op.remove("updatedAt");
            case "delayed" -> op.put("updatedAt", AFTER);
            case "reversed" -> op.put("createdAt", REPORT);
            case "tie" -> op.put("updatedAt", REPORT);
            case "restricted" -> check.put("handoffRestricted", true);
            case "exitCode" -> check.put("exitCode", 1);
        }
        var timeline = new VerificationTimeline(obj("evidence", "duplicate".equals(fault) ? List.of(check, check) : List.of(check)));
        timeline.check(check, op, !"broken".equals(fault));
        timeline.report(receipt("writer", REPORT), operation(REPORT), true);
        var result = checks(timeline).getFirst();
        assertEquals("UNKNOWN", result.get("timing"));
        assertFalse(result.containsKey("status"));
    }

    @Test
    void withdrawnAndInconsistentResultsStayDistinct() {
        var timeline = new VerificationTimeline(obj("invalidatedEvidence", List.of("withdrawn")));
        timeline.report(receipt("writer", REPORT), operation(REPORT), true);
        timeline.check(receipt("withdrawn", AFTER), operation(AFTER), true);
        timeline.check(receipt("clock-skew", BEFORE), operation(BEFORE), true);
        assertEquals(List.of("INVALIDATED", "UNKNOWN"), checks(timeline).stream().map(item -> item.get("timing")).toList());
        assertTrue(checks(timeline).stream().noneMatch(item -> item.containsKey("status")));
    }
}
