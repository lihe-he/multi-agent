package dev.agentworkbench;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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

    private Map<String, Object> command(String id, String version, boolean passed, String output) {
        boolean baseline = id.startsWith("base");
        var item = receipt(id, baseline ? BEFORE : AFTER);
        item.putAll(obj("kind", baseline ? "BASELINE" : "VERIFICATION", "stage", baseline ? "baseline" : "verify",
            "version", version, "resultVersion", version, "output", output, "status", passed ? "PASSED" : "FAILED",
            "exitCode", passed ? 0 : 1, "executionNodeId", "node", "repositoryBindingId", "binding", "bindingVersion", 2,
            "environment", obj("os", "Linux", "osVersion", "6.8", "arch", "amd64", "java", "21", "workspace", "/sample")));
        return item;
    }

    private Map<String, Object> comparison(Map<String, Object> task, List<Map<String, Object>> entries) {
        task.put("evidence", entries);
        var timeline = new VerificationTimeline(task);
        for (var item : entries) {
            timeline.check(item, operation(str(item, "createdAt")), !"missing".equals(item.get("id")));
        }
        return objects(timeline.snapshot().get("comparisons")).getLast();
    }

    private Map<String, Object> baselineTask() {
        return obj("id", "task", "baselineVersion", "v1", "contract", obj("commands", List.of("node test.js")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"os", "osVersion", "arch", "java", "workspace", "executionNodeId", "repositoryBindingId", "bindingVersion", "missing", "extra", "blank"})
    void reproductionRequiresMatchingRecordedEnvironment(String field) {
        var before = command("base", "v1", false, "failure");
        var after = command("check", "v1", true, "passed once");
        assertTrue(VerificationTimeline.sameRecordedEnvironment(before, after));
        switch (field) {
            case "executionNodeId", "repositoryBindingId" -> after.put(field, "another");
            case "bindingVersion" -> after.put(field, 3);
            case "missing" -> map(after, "environment").remove("java");
            case "extra" -> map(after, "environment").put("unrecorded", "unknown");
            case "blank" -> map(after, "environment").put("java", " ");
            default -> map(after, "environment").put(field, "another");
        }
        assertFalse(VerificationTimeline.sameRecordedEnvironment(before, after));
    }

    @ParameterizedTest
    @CsvSource({"true,true,v2,ok,BOTH_PASSED", "true,false,v2,error,POSSIBLE_REGRESSION",
        "false,false,v2,error,REPEATED_FAILURE", "false,false,v2,other,DIFFERENT_FAILURE",
        "false,false,v1,error,REPEATED_FAILURE", "false,true,v2,ok,PASSED_AFTER_FAILURE",
        "true,false,v1,error,SUSPECTED_FLAKY", "false,true,v1,ok,SUSPECTED_FLAKY"})
    void comparesOriginalCommandResults(boolean before, boolean after, String version, String output, String result) {
        var baseline = command("base", "v1", before, before ? "ok" : "error");
        var check = command("check", version, after, output);
        var actual = comparison(baselineTask(), List.of(baseline, check));
        assertEquals(result, actual.get("result"));
        assertEquals(List.of("base"), actual.get("baselineEvidenceIds"));
        assertEquals("check", actual.get("evidenceId"));
        assertEquals(version, actual.get("version"));
        assertEquals("v1", actual.get("baselineVersion"));
        assertEquals(List.of(), actual.get("environmentChanges"));
    }

    @Test
    void recordsOnlyObservedEnvironmentChangesAndKeepsEachCommandSeparate() {
        var baseline = command("base", "v1", true, "ok");
        var check = command("check", "v2", false, "error");
        map(check, "environment").put("java", "25");
        check.put("executionNodeId", "another");
        var result = comparison(baselineTask(), List.of(baseline, check));
        assertEquals("ENVIRONMENT_CHANGED", result.get("result"));
        assertEquals(Set.of("java", "executionNodeId"), Set.copyOf(strings(result.get("environmentChanges"))));
        baseline.put("command", "node another.js");
        assertEquals("BASELINE_MISSING", comparison(baselineTask(), List.of(baseline, check)).get("result"));
    }

    @Test
    void comparesSeparatelyBoundExecutionsOfTheSameTask() {
        var baseline = command("base", "v1", false, "original failure");
        var check = command("check", "v1", true, "passed once");
        check.put("taskExecutionId", "revalidation");
        check.put("dispatchActionId", "revalidation-dispatch");
        check.put("workspaceWriteLeaseId", "revalidation-lease");
        var result = comparison(baselineTask(), List.of(baseline, check));
        assertEquals("SUSPECTED_FLAKY", result.get("result"));
        assertEquals(List.of("base"), result.get("baselineEvidenceIds"));
    }

    @Test
    void repeatedCommandsRetainAllRequiredBaselineReceipts() {
        var first = command("base1", "v1", true, "ok");
        var second = command("base2", "v1", false, "error");
        var check = command("check", "v2", false, "error");
        var task = baselineTask();
        map(task, "contract").put("commands", List.of("node test.js", "node test.js"));
        assertEquals("UNKNOWN", comparison(task, List.of(first, check)).get("result"));
        var result = comparison(task, List.of(first, second, check));
        assertEquals("BASELINE_UNSTABLE", result.get("result"));
        assertEquals(List.of("base1", "base2"), result.get("baselineEvidenceIds"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"withdrawn", "incomplete", "missing", "duplicate", "restricted", "late", "older",
        "wrongBaseline", "unbound", "missingBinding", "missingVersion", "changedDuringCheck", "exitCode", "differentExecution"})
    void inconclusiveResultsStayUnknown(String fault) {
        var task = baselineTask();
        var baseline = command("base", "v1", true, "ok");
        var check = command("check", "v2", false, "error");
        switch (fault) {
            case "withdrawn" -> task.put("invalidatedEvidence", List.of("base"));
            case "incomplete" -> map(baseline, "environment").remove("osVersion");
            case "missing" -> check.put("id", "missing");
            case "duplicate" -> check.put("id", "base");
            case "restricted" -> check.put("handoffRestricted", true);
            case "late" -> baseline.put("createdAt", AFTER);
            case "older" -> check.put("createdAt", BEFORE);
            case "wrongBaseline" -> task.put("baselineVersion", "old");
            case "unbound" -> check.remove("executionNodeId");
            case "missingBinding" -> baseline.put("bindingVersion", 0);
            case "missingVersion" -> task.remove("baselineVersion");
            case "changedDuringCheck" -> check.put("resultVersion", "v3");
            case "exitCode" -> baseline.put("exitCode", 1);
            case "differentExecution" -> check.put("dispatchActionId", "other");
        }
        var result = comparison(task, List.of(baseline, check));
        assertEquals("UNKNOWN", result.get("result"));
        assertEquals(List.of(), result.get("baselineEvidenceIds"));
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
