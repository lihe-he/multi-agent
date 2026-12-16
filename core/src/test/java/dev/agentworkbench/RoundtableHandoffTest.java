package dev.agentworkbench;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.strings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RoundtableHandoffTest {
    private static final Map<String, Object> READ = obj("capabilities", List.of("read"), "readScopeLayers", List.of(List.of("**")));
    private static final List<Map<String, Object>> BASELINE = List.of(obj("id", "baseline-original"));
    private static final String SHA = RetrievalLedger.digest("原文件");
    private static final List<Map<String, Object>> SHARED = List.of(
        obj("label", "S1", "kind", "BASELINE", "evidenceId", "baseline-original", "proposals", List.of("P1", "P3")),
        obj("label", "S2", "kind", "FILE", "path", "sample.txt", "sha256", SHA, "proposals", List.of("P1", "P3")));
    private final RequestObservation observer = new RequestObservation(null, new WorkbenchCatalog(null, null, new PlanValidator()),
        "task", "run", false, null, null, null, null, 0);

    @Test
    void readersGetAuthorizedSourcesAndVerifyEarlierBindings() {
        var proposals = proposals();
        for (boolean readable : List.of(true, false)) {
            var critique = bind("CRITIQUE", proposals, readable);
            assertEquals(readable ? SHARED : List.of(), critique.sources());
            assertEquals(3, critique.targets().size());
            var synthesis = bind("SYNTHESIS", withCritiques(proposals), readable);
            assertEquals(readable ? SHARED : List.of(), synthesis.sources());
            assertEquals(6, synthesis.targets().size());
        }
        var restricted = obj("capabilities", List.of("read"), "readScopeLayers", List.of(List.of("**"), List.of("src/")));
        assertFalse(RoundtableHandoff.permitsSources(restricted));
        var inputs = withCritiques(proposals);
        map(inputs.get(4), "roundtable").put("sources", SHARED);
        assertFalse(new RoundtableHandoff(READ).bind("SYNTHESIS", inputs, BASELINE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "output", "inputVersion", "agentRunId", "role"})
    void replacedInputsInvalidateBothCritiqueAndSynthesisBindings(String field) {
        var inputs = withCritiques(proposals());
        var synthesis = evidence("S", "SYNTHESIS", bind("SYNTHESIS", inputs, true));
        Object original = inputs.getFirst().put(field, "replaced");
        assertFalse(new RoundtableHandoff(READ).bind("SYNTHESIS", inputs, BASELINE));
        inputs.getFirst().put(field, original);
        inputs.add(synthesis);
        inputs.get(3).put(field, "replaced");
        assertFalse(new RoundtableHandoff(READ).bind("IMPLEMENT", inputs, BASELINE));
    }

    @Test
    void duplicateEvidenceAndDifferentBaselineCannotBeReused() {
        var inputs = withCritiques(proposals());
        assertFalse(new RoundtableHandoff(READ).bind("SYNTHESIS", inputs, List.of(obj("id", "other-baseline"))));
        inputs.get(5).put("id", inputs.get(3).get("id"));
        assertFalse(new RoundtableHandoff(READ).bind("SYNTHESIS", inputs, BASELINE));
    }

    @Test
    void excerptsExcludeSplitSurrogatesAndInvisibleQuotes() {
        var inputs = proposals();
        String prefix = "甲".repeat(1199) + "😀" + "乙".repeat(10798);
        String full = prefix + "😀隐藏引文";
        inputs.getFirst().put("output", full);
        var handoff = bind("CRITIQUE", inputs, true);
        assertEquals(prefix, handoff.materials().getFirst().get("output"));
        assertEquals(true, handoff.targets().getFirst().get("truncated"));
        assertEquals(RetrievalLedger.digest(full), handoff.targets().getFirst().get("outputSha256"));
        var parsed = handoff.parse("CRITIQUE", assessment("P1", "隐藏引文"));
        assertTrue(objects(parsed.fields().get("assessments")).isEmpty());
        String reminder = handoff.quoteReminder(parsed.gaps());
        assertTrue(reminder.contains("甲".repeat(1199) + "\""));
        assertFalse(reminder.contains("隐藏引文"));
    }

    @Test
    void omittedDraftObjectionReachesSynthesisAndImplementationWithoutFillingFinalCoverage() {
        var proposals = proposals();
        var inputs = withCritiques(proposals);
        var check = new RoundtableCompletion("CRITIQUE", bind("CRITIQUE", proposals, true));
        assertTrue(check.check(assessment("P1", "原文P1"), "first", 1, Map.of()).containsKey("followupPrompt"));
        assertTrue(check.check(assessment("P3", "原文P3"), "final", 2, Map.of()).isEmpty());
        check.attach(inputs.get(3), Map.of(), 2, observer);
        var record = map(inputs.get(3), "roundtable");
        assertEquals("INCOMPLETE", record.get("coverage"));
        assertEquals(List.of("P3"), objects(record.get("assessments")).stream().map(item -> item.get("proposal")).toList());
        var draft = map(record, "unresolvedDraft");
        assertEquals("id-P1", objects(draft.get("assessments")).getFirst().get("evidenceId"));
        var synthesis = bind("SYNTHESIS", inputs, true);
        inputs.add(evidence("S", "SYNTHESIS", synthesis));
        var implementation = bind("IMPLEMENT", inputs, true);
        var assessment = objects(implementation.materials().get(3).get("assessments")).getFirst();
        assertEquals(obj("proposal", "P3", "test", "有争议，需独立验证", "source", "UNKNOWN"), assessment);
        assertEquals("原文P3", objects(synthesis.materials().get(3).get("assessments")).getFirst().get("quote"));
        for (var next : List.of(synthesis, implementation)) {
            assertEquals(draft, next.materials().get(3).get("unresolvedDraft"));
            assertTrue(next.pending().stream().anyMatch(item -> item.contains("C1") && item.contains("P1") && item.contains("初稿")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNKNOWN", "CANCELLED"})
    void interruptedFollowupKeepsDraftAndOriginalStatus(String status) {
        var check = new RoundtableCompletion("CRITIQUE", bind("CRITIQUE", proposals(), true));
        String draft = assessment("P1", "原文P1");
        assertTrue(check.check(draft, "first", 1, Map.of()).containsKey("followupPrompt"));
        var item = obj("status", status, "output", "中断回执");
        check.attach(item, Map.of(), 2, observer);
        var record = map(item, "roundtable");
        assertEquals(status, item.get("status"));
        assertEquals("中断回执", item.get("output"));
        assertEquals("INCOMPLETE", record.get("coverage"));
        assertEquals(draft, record.get("initialOutput"));
        assertEquals(1, record.get("followupCalls"));
        assertFalse(record.containsKey("finalRequestId"));
        assertFalse(record.containsKey("finalOutput"));
        assertFalse(strings(record.get("pending")).isEmpty());
    }

    private String assessment(String proposal, String quote) {
        var entry = obj("proposal", proposal, "quote", quote, "test", "有争议，需独立验证", "source", "UNKNOWN");
        return RetrievalLedger.json(obj("roundtable", "CRITIQUE", "answer", "质疑", "assessments", List.of(entry)));
    }

    private List<Map<String, Object>> proposals() {
        return List.of("P1", "P2", "P3").stream()
            .map(label -> evidence(label, "PROPOSAL", bind("PROPOSAL", List.of(), !label.equals("P2")))).toList();
    }

    private List<Map<String, Object>> withCritiques(List<Map<String, Object>> proposals) {
        var inputs = new ArrayList<>(proposals);
        for (String label : List.of("C1", "C2", "C3")) {
            inputs.add(evidence(label, "CRITIQUE", bind("CRITIQUE", proposals, !label.equals("C2"))));
        }
        return inputs;
    }

    private Map<String, Object> evidence(String label, String phase, RoundtableHandoff handoff) {
        var record = obj("phase", phase, "schemaVersion", 1, "targets", handoff.targets(),
            "sources", handoff.sources(), "sourceAccess", handoff.sourceAccess());
        if ("PROPOSAL".equals(phase) && handoff.sourceAccess()) record.put("fileReads", obj("sample.txt", obj("sha256", SHA)));
        return obj("id", "id-" + label, "agentRunId", "run-" + label, "role", "role-" + label, "inputVersion", "version",
            "status", "PASSED", "output", "原文" + label, "roundtable", record);
    }

    private RoundtableHandoff bind(String phase, List<Map<String, Object>> inputs, boolean readable) {
        var handoff = new RoundtableHandoff(readable ? READ : Map.of());
        assertTrue(handoff.bind(phase, inputs, BASELINE));
        return handoff;
    }
}
