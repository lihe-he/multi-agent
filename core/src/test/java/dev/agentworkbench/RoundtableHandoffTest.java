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
            assertEquals(readable, critique.sharedSourceReminder().contains("P1、P3 同源于 S1、S2"));
            assertFalse(critique.sharedSourceReminder().contains("P2"));
            assertFalse(critique.sharedSourceReminder().contains("sample.txt"));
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
        var check = new RoundtableCompletion("CRITIQUE", bind("CRITIQUE", proposals, true), 0);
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
        var check = new RoundtableCompletion("CRITIQUE", bind("CRITIQUE", proposals(), true), 0);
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

    @Test
    void onlyUnambiguousGoalInstructionsDefineTheParagraphLimit() {
        assertEquals(87, RoundtableCompletion.paragraphLimit("分别调查。每段限 87 字。再汇总。"));
        assertEquals(42, RoundtableCompletion.paragraphLimit("每段正文不超过42个字符。\n每段最多 42 字"));
        assertEquals(98, RoundtableCompletion.paragraphLimit("原文为“未发布。每段限 10 字。”。每段最多 98 字。"));
        for (String goal : List.of("每段限 0 字", "每段限 80 字。每段限 60 字。", "需求文档每段限 30 字。",
                "原需求为「写明目标。每段限 100 字。确认版本」。", "`例子。每段限 20 字。`", "\"旧版。每段限 50 字。\"",
                "示例：每段限 80 字。", "每段限 123456789012 字", "> 每段限 20 字。", "~~~\n每段限 30 字\n~~~")) {
            assertEquals(0, RoundtableCompletion.paragraphLimit(goal), goal);
        }
    }

    @Test
    void unresolvedLengthRetainsBothRepliesAndNeverRequestsASecondCorrection() {
        var check = new RoundtableCompletion("PROPOSAL", bind("PROPOSAL", List.of(), true), 4);
        assertTrue(check.check("保留换行符号", "first", 1, Map.of()).containsKey("followupPrompt"));
        assertTrue(check.check("保留换行符", "final", 2, Map.of()).isEmpty());
        var evidence = obj("status", "PASSED");
        check.attach(evidence, Map.of(), 2, observer);
        var record = map(evidence, "roundtable");
        assertEquals(obj("limit", 4, "initialLongest", 6, "finalLongest", 5), record.get("paragraphCheck"));
        assertEquals("保留换行符号", record.get("initialOutput"));
        assertEquals("保留换行符", evidence.get("output"));
        assertEquals("INCOMPLETE", record.get("coverage"));
        assertEquals(1, record.get("followupCalls"));
        assertTrue(strings(record.get("gaps")).getFirst().contains("5 字"));
    }

    @Test
    void missingBodyDoesNotChargeProtocolFieldsAgainstTheParagraphLimit() {
        var check = new RoundtableCompletion("CRITIQUE", bind("CRITIQUE", proposals(), true), 3);
        String raw = """
            {"roundtable":"CRITIQUE","assessments":[
              {"proposal":"P1","quote":"原文P1","test":"确认是否在范围内","source":"UNKNOWN"}]}
            """;
        var followup = check.check(raw, "first", 1, Map.of());
        assertTrue(followup.containsKey("followupPrompt"));
        assertFalse(followup.toString().contains("正文最长一段"));
        check.check(raw, "second", 2, Map.of());
        var evidence = obj("status", "PASSED");
        check.attach(evidence, Map.of(), 2, observer);
        var record = map(evidence, "roundtable");
        assertEquals(obj("limit", 3), record.get("paragraphCheck"));
        assertEquals(raw, evidence.get("output"));
        assertEquals(1, objects(record.get("assessments")).size());
        assertEquals("INCOMPLETE", record.get("coverage"));
    }

    @Test
    void interruptedLengthCorrectionHasNoFinalMeasurement() {
        var check = new RoundtableCompletion("PROPOSAL", bind("PROPOSAL", List.of(), true), 2);
        assertTrue(check.check("修改前", "draft", 1, Map.of()).containsKey("followupPrompt"));
        var evidence = obj("status", "UNKNOWN", "output", "未收到回执");
        check.attach(evidence, Map.of(), 2, observer);
        var record = map(evidence, "roundtable");
        assertEquals(obj("limit", 2, "initialLongest", 3), record.get("paragraphCheck"));
        assertFalse(record.containsKey("finalRequestId"));
        assertEquals("未收到回执", evidence.get("output"));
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
