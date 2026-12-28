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
    void comparisonAlignsEachCritiqueWithItsProposalAndCountsOnlyCitedOriginals() {
        var inputs = comparisonInputs();
        var handoff = new RoundtableHandoff(READ, 4);
        assertTrue(handoff.bind("SYNTHESIS", inputs, BASELINE));
        var index = handoff.comparison();
        assertFalse(index.containsKey("sourceSummary"));
        assertFalse(index.toString().contains("basis"));
        assertEquals(3, index.get("references"));
        assertEquals(List.of("S2"), index.get("citedSources"));
        assertTrue(handoff.comparisonReminder().contains("3 条引用指向 1 份原件（S2）"));
        var entries = objects(index.get("entries"));
        assertEquals(9, entries.size());
        assertEquals(List.of("FINAL", "MISSING", "FINAL", "FINAL", "MISSING", "MISSING", "DRAFT", "MISSING", "FINAL"),
            entries.stream().map(entry -> entry.get("state")).toList());
        assertFalse(index.toString().contains("原文P"));
        var p1 = objects(handoff.materials().getFirst().get("crossChecks"));
        assertEquals(List.of("C1", "C2", "C3"), p1.stream().map(check -> check.get("critique")).toList());
        assertEquals("适用范围过窄", p1.getFirst().get("test"));
        assertEquals("范围足够", p1.getLast().get("test"));
        assertEquals("原文P1", p1.getLast().get("quote"));
        assertEquals(obj("critique", "C2", "state", "MISSING"), p1.get(1));
        assertEquals("UNKNOWN", objects(handoff.materials().get(1).get("crossChecks")).getFirst().get("source"));
        assertEquals("初稿异议", objects(handoff.materials().get(2).get("crossChecks")).getFirst().get("test"));
        assertFalse(handoff.materials().get(3).containsKey("assessments"));
        assertFalse(handoff.materials().get(3).containsKey("unresolvedDraft"));
        assertTrue(map(inputs.get(3), "roundtable").containsKey("unresolvedDraft"));

        var legacy = bind("SYNTHESIS", inputs, true);
        assertTrue(legacy.comparison().isEmpty());
        assertTrue(legacy.comparisonReminder().isEmpty());
        assertFalse(legacy.materials().getFirst().containsKey("crossChecks"));
        assertTrue(legacy.materials().get(3).containsKey("assessments"));
    }

    @Test
    void comparisonSeparatesBaselineFileReceiptsAndUnconfirmedCitations() {
        var inputs = comparisonInputs();
        var reader = map(inputs.get(3), "roundtable");
        String digest = RetrievalLedger.digest("C1 的读取回执");
        reader.put("fileReads", obj("sample.txt", obj("sha256", SHA, "receiptDigest", digest)));
        map(inputs.get(5), "roundtable").put("fileReads", obj("other.txt", obj("sha256", SHA, "receiptDigest", digest)));
        var handoff = new RoundtableHandoff(READ, 5);
        assertTrue(handoff.bind("SYNTHESIS", inputs, BASELINE));
        var comparison = handoff.comparison();
        assertEquals(obj("baselineReferences", 0, "fileReferences", 3, "confirmedFileReferences", 1,
            "distinctFileContents", 1), comparison.get("sourceSummary"));
        var entries = objects(comparison.get("entries"));
        assertEquals("FILE_READ", entries.getFirst().get("basis"));
        assertEquals(digest, entries.getFirst().get("readReceiptDigest"));
        assertEquals("FILE_UNCONFIRMED", entries.get(2).get("basis"));
        assertFalse(entries.get(2).containsKey("readReceiptDigest"));
        assertFalse(entries.get(3).containsKey("basis"));
        assertEquals("DRAFT", entries.get(6).get("state"));
        assertEquals("BASELINE", entries.get(6).get("basis"));
        var checks = objects(handoff.materials().getFirst().get("crossChecks"));
        assertEquals("FILE_READ", checks.getFirst().get("basis"));
        assertEquals("FILE_UNCONFIRMED", checks.getLast().get("basis"));
        assertFalse(handoff.materials().toString().contains(digest));
        assertTrue(handoff.comparisonReminder().contains("3 条文件引用中，1 条有质疑者本轮的完整读取回执"));
        assertTrue(handoff.pending().contains("C3 对 P1 的引用需回查原件"));
        assertTrue(handoff.pending().contains("C3 对 P3 的引用需回查原件"));
        assertFalse(handoff.pending().contains("C1 对 P1 的引用需回查原件"));
        assertTrue(handoff.pending().contains("请用独立验证核对同源质疑的结论"));
    }

    @Test
    void verdictsBindEachFinalOpinionAndKeepTheMinorityViewThroughImplementation() {
        var inputs = comparisonInputs();
        var handoff = new RoundtableHandoff(READ, 6);
        assertTrue(handoff.bind("SYNTHESIS", inputs, BASELINE));
        var check = new RoundtableCompletion("SYNTHESIS", handoff, 0, 4);
        assertTrue(check.instructions().contains("P1C1"));
        assertFalse(check.instructions().contains("P3C1"));
        String answer = verdictAnswer(obj("P3C3", "ACCEPT", "P1C1", "REJECT", "P1C3", "ACCEPT", "P2C1", "VERIFY"));
        assertTrue(check.check(answer, "first", 1, Map.of()).isEmpty());
        var summary = evidence("S", "SYNTHESIS", handoff);
        check.attach(summary, Map.of(), 1, observer);
        var record = map(summary, "roundtable");
        assertEquals("COMPLETE", record.get("coverage"));
        assertEquals("UNVERIFIED", record.get("independentSupportStatus"));
        var verdicts = objects(record.get("verdicts"));
        assertEquals(4, verdicts.size());
        assertEquals(obj("proposal", "P1", "critique", "C1", "stance", "REJECT", "evidenceId", "id-C1",
            "opinionSha256", RetrievalLedger.digest("4:原文P1适用范围过窄")), verdicts.getFirst());
        assertTrue(strings(record.get("pending")).stream().anyMatch(text -> text.contains("C1 对 P2")));
        inputs.add(summary);
        var implementation = new RoundtableHandoff(Map.of(), 6);
        assertTrue(implementation.bind("IMPLEMENT", inputs, BASELINE));
        var first = objects(implementation.materials().getFirst().get("crossChecks"));
        assertEquals("REJECT", first.getFirst().get("stance"));
        assertEquals("ACCEPT", first.getLast().get("stance"));
        assertFalse(first.get(1).containsKey("stance"));
        assertFalse(implementation.materials().toString().contains("S2"));
        assertEquals("VERIFY", objects(implementation.materials().get(1).get("crossChecks")).getFirst().get("stance"));
        record.put("pending", List.of());
        assertFalse(new RoundtableHandoff(READ, 6).bind("IMPLEMENT", inputs, BASELINE));
    }

    @Test
    void onlyTheMissingVerdictIsRequestedAndTheCombinedReplyIsRechecked() {
        var inputs = comparisonInputs();
        var handoff = new RoundtableHandoff(READ, 6);
        assertTrue(handoff.bind("SYNTHESIS", inputs, BASELINE));
        var check = new RoundtableCompletion("SYNTHESIS", handoff, 0, 4);
        String answer = verdictAnswer(obj("P1C1", "REJECT", "P1C3", "ACCEPT", "P2C1", "VERIFY", "P3C3", "AGREE"));
        var request = check.check(answer, "draft", 1, Map.of());
        assertEquals(List.of("P3C3"), request.get("correctionFields"));
        assertTrue(check.check("{\"corrections\":{\"P3C3\":\"REJECT\"}}", "final", 2, Map.of()).isEmpty());
        var summary = evidence("S", "SYNTHESIS", handoff);
        check.attach(summary, Map.of(), 2, observer);
        var record = map(summary, "roundtable");
        assertEquals("COMPLETE", record.get("coverage"));
        assertEquals(List.of("REJECT", "ACCEPT", "VERIFY", "REJECT"),
            objects(record.get("verdicts")).stream().map(item -> item.get("stance")).toList());
        inputs.add(summary);
        assertTrue(new RoundtableHandoff(READ, 6).bind("IMPLEMENT", inputs, BASELINE));
        record.put("finalOutput", "{\"corrections\":{\"P3C3\":\"REJECT\"},\"other\":true}");
        assertFalse(new RoundtableHandoff(READ, 6).bind("IMPLEMENT", inputs, BASELINE));
        record.put("finalOutput", "{\"corrections\":{\"P3C3\":\"REJECT\"}}");
        var corrected = objects(record.get("verdicts")).getLast();
        corrected.put("stance", "ACCEPT");
        assertFalse(new RoundtableHandoff(READ, 6).bind("IMPLEMENT", inputs, BASELINE));
        corrected.put("stance", "REJECT");
        corrected.put("opinionSha256", SHA);
        assertFalse(new RoundtableHandoff(READ, 6).bind("IMPLEMENT", inputs, BASELINE));
    }

    @Test
    void omittedStancesAreCheckedAgainstTheirOwnDraftBeforeImplementation() {
        var inputs = comparisonInputs();
        var handoff = new RoundtableHandoff(READ, 6);
        assertTrue(handoff.bind("SYNTHESIS", inputs, BASELINE));
        var check = new RoundtableCompletion("SYNTHESIS", handoff, 0, 4);
        String initial = verdictAnswer(obj("P1C1", "REJECT", "P1C3", "ACCEPT"));
        assertEquals(List.of("P2C1", "P3C3"), check.check(initial, "first", 1, Map.of()).get("correctionFields"));
        String finalOutput = verdictAnswer(obj("P1C3", "REJECT", "P2C1", "VERIFY", "P3C3", "REJECT"));
        check.check(finalOutput, "second", 2, Map.of());
        var item = evidence("S", "SYNTHESIS", handoff);
        check.attach(item, Map.of(), 2, observer);
        var record = map(item, "roundtable");
        assertEquals("INCOMPLETE", record.get("coverage"));
        assertEquals(3, objects(record.get("verdicts")).size());
        var draft = objects(map(record, "unresolvedDraft").get("verdicts"));
        assertEquals(1, draft.size());
        assertEquals("REJECT", draft.getFirst().get("stance"));
        inputs.add(item);
        var implementation = new RoundtableHandoff(READ, 6);
        assertTrue(implementation.bind("IMPLEMENT", inputs, BASELINE));
        assertFalse(objects(implementation.materials().getFirst().get("crossChecks")).getFirst().containsKey("stance"));
        draft.getFirst().put("stance", "ACCEPT");
        assertFalse(new RoundtableHandoff(READ, 6).bind("IMPLEMENT", inputs, BASELINE));
    }

    @Test
    void invalidBodyCannotTurnAPartialCorrectionIntoALostHandoff() {
        var inputs = comparisonInputs();
        var handoff = new RoundtableHandoff(READ, 6);
        assertTrue(handoff.bind("SYNTHESIS", inputs, BASELINE));
        var check = new RoundtableCompletion("SYNTHESIS", handoff, 0, 4);
        String raw = verdictAnswer(obj("P1C1", "REJECT", "P1C3", "ACCEPT", "P2C1", "VERIFY")).replace("保留原范围", "");
        assertFalse(check.check(raw, "first", 1, Map.of()).containsKey("correctionFields"));
        check.check("{\"corrections\":{\"answer\":null,\"P3C3\":\"REJECT\"}}", "second", 2, Map.of());
        var item = evidence("S", "SYNTHESIS", handoff);
        check.attach(item, Map.of(), 2, observer);
        var record = map(item, "roundtable");
        assertEquals("INCOMPLETE", record.get("coverage"));
        assertEquals(4, objects(record.get("verdicts")).size());
        inputs.add(item);
        assertTrue(new RoundtableHandoff(READ, 6).bind("IMPLEMENT", inputs, BASELINE));
    }

    @Test
    void aMissingOrDraftCritiqueCannotReceiveAFinalDecision() {
        var inputs = comparisonInputs();
        var handoff = new RoundtableHandoff(READ, 6);
        assertTrue(handoff.bind("SYNTHESIS", inputs, BASELINE));
        var check = new RoundtableCompletion("SYNTHESIS", handoff, 0, 4);
        String raw = verdictAnswer(obj("P3C1", "ACCEPT", "P2C2", "REJECT", "P1C1", "ACCEPT"));
        assertTrue(check.check(raw, "first", 1, obj("maxCalls", 1, "usedCalls", 1)).isEmpty());
        var item = evidence("S", "SYNTHESIS", handoff);
        check.attach(item, Map.of(), 1, observer);
        var record = map(item, "roundtable");
        assertEquals("INCOMPLETE", record.get("coverage"));
        assertEquals(1, objects(record.get("verdicts")).size());
        assertEquals(raw, record.get("finalOutput"));
        inputs.add(item);
        assertTrue(new RoundtableHandoff(READ, 6).bind("IMPLEMENT", inputs, BASELINE));
        var earlier = new RoundtableHandoff(READ, 5);
        assertTrue(earlier.bind("SYNTHESIS", inputs.subList(0, 6), BASELINE));
        var old = earlier.parse("SYNTHESIS", raw);
        assertTrue(old.gaps().isEmpty());
        assertFalse(old.fields().containsKey("verdicts"));
    }

    private String verdictAnswer(Map<String, Object> verdicts) {
        return RetrievalLedger.json(obj("roundtable", "SYNTHESIS", "answer", "保留原范围",
            "decisions", List.of(obj("critique", "C1", "reason", "P1 已满足范围要求，P2 需复验"),
                obj("critique", "C2", "reason", "未收到意见"), obj("critique", "C3", "reason", "P1 范围足够，P3 需核对前提")),
            "verdicts", verdicts, "recommendation", "保留", "counterexample", "超出范围", "unknowns", "待运行命令"));
    }

    @Test
    void sharedContentNeedsIndependentVerificationEvenWithCompleteReadReceipts() {
        var inputs = comparisonInputs();
        for (int index : List.of(3, 5)) {
            map(inputs.get(index), "roundtable").put("fileReads", obj("sample.txt",
                obj("sha256", SHA, "receiptDigest", RetrievalLedger.digest("读取" + index))));
        }
        var handoff = new RoundtableHandoff(READ, 5);
        assertTrue(handoff.bind("SYNTHESIS", inputs, BASELINE));
        var completion = new RoundtableCompletion("SYNTHESIS", handoff, 0);
        String response = """
            {"roundtable":"SYNTHESIS","answer":"意见一致","recommendation":"采纳","counterexample":"若有不符则撤回","unknowns":"无",
             "decisions":[{"critique":"C1","reason":"采纳"},{"critique":"C2","reason":"采纳"},{"critique":"C3","reason":"采纳"}]}
            """;
        assertTrue(completion.check(response, "summary", 1, Map.of()).isEmpty());
        var item = evidence("S", "SYNTHESIS", handoff);
        completion.attach(item, Map.of(), 1, observer);
        var record = map(item, "roundtable");
        assertEquals("COMPLETE", record.get("coverage"));
        assertEquals("UNVERIFIED", record.get("independentSupportStatus"));
        assertEquals(List.of("请用独立验证核对同源质疑的结论", "无"), record.get("pending"));
        for (var earlier : List.of(new RoundtableHandoff(READ, 4), new RoundtableHandoff(Map.of(), 5))) {
            assertTrue(earlier.bind("SYNTHESIS", inputs, BASELINE));
            assertTrue(earlier.pending().isEmpty());
        }
        inputs.add(item);
        var restricted = new RoundtableHandoff(Map.of(), 5);
        assertTrue(restricted.bind("IMPLEMENT", inputs, BASELINE));
        assertEquals(List.of("无"), restricted.materials().getLast().get("pending"));
        assertFalse(restricted.comparisonReminder().contains("同源"));
        assertTrue(strings(record.get("pending")).contains("请用独立验证核对同源质疑的结论"));
    }

    @Test
    void repeatedBaselineNeedsIndependentVerificationAfterTheFirstCitation() {
        var inputs = withCritiques(proposals());
        map(inputs.get(3), "roundtable").put("assessments", List.of(opinion("P1", "原始失败", "S1")));
        var single = new RoundtableHandoff(READ, 5);
        assertTrue(single.bind("SYNTHESIS", inputs, BASELINE));
        assertTrue(single.pending().isEmpty());
        map(inputs.get(5), "roundtable").put("assessments", List.of(opinion("P3", "复述失败", "S1")));
        var repeated = new RoundtableHandoff(READ, 5);
        assertTrue(repeated.bind("SYNTHESIS", inputs, BASELINE));
        assertTrue(repeated.comparisonReminder().contains("请用独立验证核对同源质疑的结论"));
        assertEquals(2, map(repeated.comparison(), "sourceSummary").get("baselineReferences"));
        assertEquals(List.of("S1"), repeated.comparison().get("citedSources"));
    }

    @Test
    void identicalContentUnderTwoPathsSharesOneContentCountButRequiresSeparateReads() {
        var proposals = proposals();
        var reads = obj("copy.txt", obj("sha256", SHA), "sample.txt", obj("sha256", SHA));
        map(proposals.getFirst(), "roundtable").put("fileReads", reads);
        var inputs = withCritiques(proposals);
        var review = map(inputs.get(3), "roundtable");
        review.put("assessments", List.of(opinion("P1", "核对副本", "S2"), opinion("P3", "核对原件", "S3")));
        review.put("fileReads", obj("sample.txt", obj("sha256", SHA, "receiptDigest", RetrievalLedger.digest("sample"))));
        var identical = new RoundtableHandoff(READ, 5);
        assertTrue(identical.bind("SYNTHESIS", inputs, BASELINE));
        assertTrue(identical.pending().contains("请用独立验证核对同源质疑的结论"));
        map(inputs.get(5), "roundtable").put("assessments", List.of(opinion("P3", "查看改前命令", "S1")));
        var handoff = new RoundtableHandoff(READ, 5);
        assertTrue(handoff.bind("SYNTHESIS", inputs, BASELINE));
        var index = handoff.comparison();
        assertEquals(List.of("S2", "S3", "S1"), index.get("citedSources"));
        assertEquals(obj("baselineReferences", 1, "fileReferences", 2, "confirmedFileReferences", 1,
            "distinctFileContents", 1), index.get("sourceSummary"));
        var entries = objects(index.get("entries"));
        assertEquals("FILE_UNCONFIRMED", entries.getFirst().get("basis"));
        assertEquals("FILE_READ", entries.get(6).get("basis"));
        assertEquals("BASELINE", entries.getLast().get("basis"));
        assertFalse(handoff.pending().contains("请用独立验证核对同源质疑的结论"));
    }

    @Test
    void implementationRechecksTheOriginalReadReceiptBeforeApplyingItsOwnScope() {
        var inputs = comparisonInputs();
        var receipt = obj("sha256", SHA, "receiptDigest", RetrievalLedger.digest("原回执"));
        map(inputs.get(3), "roundtable").put("fileReads", obj("sample.txt", receipt));
        var handoff = new RoundtableHandoff(READ, 5);
        assertTrue(handoff.bind("SYNTHESIS", inputs, BASELINE));
        var summary = evidence("S", "SYNTHESIS", handoff);
        map(summary, "roundtable").put("comparison", handoff.comparison());
        inputs.add(summary);
        var restricted = new RoundtableHandoff(Map.of(), 5);
        assertTrue(restricted.bind("IMPLEMENT", inputs, BASELINE));
        assertFalse(restricted.comparison().containsKey("sourceSummary"));
        assertFalse(restricted.comparison().toString().contains("basis"));
        assertFalse(restricted.materials().toString().contains("FILE_READ"));
        assertFalse(restricted.materials().toString().contains("receiptDigest"));
        assertFalse(restricted.comparisonReminder().contains("文件引用"));
        receipt.put("receiptDigest", RetrievalLedger.digest("后来读取同一文件"));
        assertFalse(new RoundtableHandoff(Map.of(), 5).bind("IMPLEMENT", inputs, BASELINE));
        receipt.put("receiptDigest", RetrievalLedger.digest("原回执"));
        receipt.put("sha256", RetrievalLedger.digest("其他内容"));
        assertFalse(new RoundtableHandoff(READ, 5).bind("IMPLEMENT", inputs, BASELINE));
    }

    @Test
    void implementationRebuildsTheSynthesisIndexBeforeApplyingCurrentReadScope() {
        for (boolean readable : List.of(true, false)) {
            var inputs = comparisonInputs();
            var handoff = new RoundtableHandoff(readable ? READ : Map.of(), 4);
            assertTrue(handoff.bind("SYNTHESIS", inputs, BASELINE));
            var synthesis = evidence("S", "SYNTHESIS", handoff);
            var completion = new RoundtableCompletion("SYNTHESIS", handoff, 0);
            completion.check("缺少汇总字段", "reply", 1, obj("maxCalls", 1, "usedCalls", 1));
            completion.attach(synthesis, Map.of(), 1, observer);
            var index = map(map(synthesis, "roundtable"), "comparison");
            assertEquals(handoff.comparison(), index);
            assertEquals(readable, index.containsKey("references"));
            assertEquals(readable, index.toString().contains("S2"));
            inputs.add(synthesis);
            var implement = new RoundtableHandoff(readable ? Map.of() : READ, 4);
            assertTrue(implement.bind("IMPLEMENT", inputs, BASELINE));
            var check = objects(implement.materials().getFirst().get("crossChecks")).getFirst();
            assertEquals(!readable, check.containsKey("source"));
            assertFalse(check.containsKey("quote"));
            assertEquals("适用范围过窄", check.get("test"));
            assertEquals(!readable, implement.comparisonReminder().contains("S2"));
            objects(map(inputs.get(3), "roundtable").get("assessments")).getFirst().put("test", "替换原意见");
            assertFalse(new RoundtableHandoff(READ, 4).bind("IMPLEMENT", inputs, BASELINE));
        }
    }

    @Test
    void opinionFingerprintCountsUtf16UnitsAndChecksVisibleQuoteBoundaries() {
        var plans = proposals();
        String phrase = "新🌱枝";
        plans.getFirst().put("output", "甲".repeat(11996) + phrase + "不可见");
        var inputs = withCritiques(plans);
        var opinion = opinion("P1", "复算\n\u001f", "S1");
        opinion.put("quote", phrase);
        map(inputs.get(3), "roundtable").put("assessments", List.of(opinion));
        var comparison = new RoundtableHandoff(READ, 4);
        assertTrue(comparison.bind("SYNTHESIS", inputs, BASELINE));
        var entry = objects(comparison.comparison().get("entries")).getFirst();
        assertEquals(RetrievalLedger.digest("4:新🌱枝复算\n\u001f"), entry.get("opinionSha256"));
        opinion.put("quote", phrase + "不");
        assertFalse(new RoundtableHandoff(READ, 4).bind("SYNTHESIS", inputs, BASELINE));
    }

    @Test
    void mismatchedOrDuplicateAssessmentsCannotBeCountedAsAdditionalSupport() {
        for (String key : List.of("proposal", "evidenceId", "source", "test", "quote")) {
            var inputs = comparisonInputs();
            var entry = objects(map(inputs.get(3), "roundtable").get("assessments")).getFirst();
            entry.put(key, "source".equals(key) ? "S9" : "");
            assertFalse(new RoundtableHandoff(READ, 4).bind("SYNTHESIS", inputs, BASELINE), key);
        }
        var inputs = comparisonInputs();
        var critique = map(inputs.get(3), "roundtable");
        var first = objects(critique.get("assessments")).getFirst();
        first.put("quote", "原文P2");
        assertFalse(new RoundtableHandoff(READ, 4).bind("SYNTHESIS", inputs, BASELINE));
        first.put("quote", "原文P1");
        critique.put("unresolvedDraft", obj("assessments", critique.get("assessments")));
        assertFalse(new RoundtableHandoff(READ, 4).bind("SYNTHESIS", inputs, BASELINE));
        assertFalse(new RoundtableHandoff(READ, 4).bind("PROPOSAL", List.of(), List.of(BASELINE.getFirst(), BASELINE.getFirst())));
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
    void targetedCorrectionRechecksTheMissingSourceAndPreservesTheExactUserAnswer() {
        var check = new RoundtableCompletion("CRITIQUE", bind("CRITIQUE", proposals(), true), 12, 1);
        var prompt = check.check(incompleteCritique(), "initial", 1, Map.of());
        assertTrue(prompt.toString().contains("\"corrections\":{\"P2\""));
        assertFalse(prompt.toString().contains("原文P1"));
        String correction = """
            {"corrections":{"P2":{"quote":"原文P2","test":"再核对原件","source":"UNKNOWN"}}}
            """;
        assertTrue(check.check(correction, "final", 2, Map.of()).isEmpty());
        var item = obj("status", "PASSED");
        check.attach(item, Map.of(), 2, observer);
        var record = map(item, "roundtable");
        assertEquals("COMPLETE", record.get("coverage"));
        assertEquals(obj("requested", List.of("P2"), "format", "FIELDS"), record.get("correction"));
        assertEquals(incompleteCritique(), record.get("initialOutput"));
        assertEquals(correction, record.get("finalOutput"));
        assertEquals("{\"z\":false,\"a\":1.123456789012345678901,\"text\":\"依据\"}", item.get("output"));
        assertEquals(obj("limit", 12, "initialLongest", 2, "finalLongest", 2), record.get("paragraphCheck"));
        var entries = objects(record.get("assessments"));
        assertEquals(List.of("id-P1", "id-P2", "id-P3"), entries.stream().map(entry -> entry.get("evidenceId")).toList());
        assertEquals(List.of("原意见一", "再核对原件", "原意见三"), entries.stream().map(entry -> entry.get("test")).toList());
        assertTrue(strings(record.get("pending")).stream().anyMatch(note -> note.contains("P2") && note.contains("缺少")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"corrections\":{}}", "{\"corrections\":{\"P1\":{},\"P2\":{}}}", "{\"corrections\":{\"P2\":{},\"P2\":{}}}",
        "{\"corrections\":{\"P2\":{\"quote\":\"原文P2\",\"test\":\"检验\",\"source\":\"UNKNOWN\",\"evidenceId\":\"伪造\"}}}",
        "{\"corrections\":{\"P2\":{\"quote\":\"原文P2\",\"test\":\"检验\",\"source\":\"UNKNOWN\"}},\"answer\":\"改写\"}",
        "{\"corrections\":{\"P2\":{\"quote\":\"原文P2\",\"test\":\"检验\",\"source\":\"S2\"}}}",
        "{\"corrections\":{\"P2\":{\"quote\":\"原文P1\",\"test\":\"检验\",\"source\":\"UNKNOWN\"}}}"
    })
    void malformedOrMisattributedCorrectionsNeverCompleteTheCritique(String raw) {
        var check = new RoundtableCompletion("CRITIQUE", bind("CRITIQUE", proposals(), true), 0, 1);
        check.check(incompleteCritique(), "first", 1, Map.of());
        assertTrue(check.check(raw, "second", 2, Map.of()).isEmpty());
        var item = obj("status", "PASSED");
        check.attach(item, Map.of(), 2, observer);
        var record = map(item, "roundtable");
        assertEquals("INCOMPLETE", record.get("coverage"));
        assertEquals(raw, record.get("finalOutput"));
        assertEquals(List.of("P2"), map(record, "correction").get("requested"));
        assertFalse(strings(record.get("gaps")).isEmpty());
        assertFalse(objects(record.get("assessments")).stream().anyMatch(entry -> "P2".equals(entry.get("proposal"))));
        assertEquals(2, objects(map(record, "initialFields").get("assessments")).size());
    }

    @Test
    void invalidCorrectedBodyExposesOnlyTheActualReplyAndKeepsIndependentEvidenceBindings() {
        var check = new RoundtableCompletion("CRITIQUE", bind("CRITIQUE", proposals(), true), 1, 1);
        var prompt = check.check(incompleteCritique(), "first", 1, Map.of());
        assertTrue(prompt.toString().contains("正文最长一段有 2 字"));
        String raw = """
            {"corrections":{"answer":false,"P2":{"quote":"原文P2","test":"复核","source":"UNKNOWN"}}}
            """;
        assertTrue(check.check(raw, "second", 2, Map.of()).isEmpty());
        var item = obj("status", "PASSED");
        check.attach(item, Map.of(), 2, observer);
        var record = map(item, "roundtable");
        assertEquals("INCOMPLETE", record.get("coverage"));
        assertEquals(obj("requested", List.of("answer", "P2"), "format", "INVALID"), record.get("correction"));
        assertEquals(raw, item.get("output"));
        assertEquals(raw, record.get("finalOutput"));
        assertFalse(map(record, "paragraphCheck").containsKey("finalLongest"));
        assertEquals("id-P2", objects(record.get("assessments")).get(1).get("evidenceId"));
    }

    @Test
    void shortenedSynthesisCanFillOneDecisionAndUnknownsTogether() {
        var check = new RoundtableCompletion("SYNTHESIS", bind("SYNTHESIS", withCritiques(proposals()), true), 3, 1);
        String draft = """
            {"roundtable":"SYNTHESIS","answer":"正文需要精简","decisions":[
              {"critique":"C1","reason":"确认来源"},{"critique":"C3","reason":"等待验证"}],
              "recommendation":"保留换行","counterexample":"空文件"}
            """;
        check.check(draft, "initial", 1, Map.of());
        check.check("{\"corrections\":{\"answer\":\"保留\",\"C2\":\"依据有效\",\"unknowns\":\"验证换行\"}}", "final", 2, Map.of());
        var item = obj("status", "PASSED");
        check.attach(item, Map.of(), 2, observer);
        var record = map(item, "roundtable");
        assertEquals("COMPLETE", record.get("coverage"));
        assertEquals("保留", item.get("output"));
        assertEquals(obj("limit", 3, "initialLongest", 6, "finalLongest", 2), record.get("paragraphCheck"));
        assertEquals(obj("requested", List.of("answer", "C2", "unknowns"), "format", "FIELDS"), record.get("correction"));
        assertEquals("保留换行", record.get("recommendation"));
        assertEquals("空文件", record.get("counterexample"));
        assertTrue(strings(record.get("pending")).contains("验证换行"));
        assertEquals("id-C2", objects(record.get("decisions")).get(1).get("evidenceId"));
    }

    @Test
    void interruptedCorrectionAndLegacyRepliesNeverMergeByOmission() {
        var handoff = bind("CRITIQUE", proposals(), true);
        for (boolean enabled : List.of(false, true)) {
            var check = new RoundtableCompletion("CRITIQUE", handoff, 0, enabled ? 1 : 0);
            check.check(incompleteCritique(), "first", 1, Map.of());
            var item = obj("status", "CANCELLED", "output", "已取消");
            check.attach(item, Map.of(), 2, observer);
            var record = map(item, "roundtable");
            assertEquals(enabled, record.containsKey("correction"));
            assertFalse(map(record, "correction").containsKey("format"));
            assertFalse(record.containsKey("finalRequestId"));
            assertEquals("已取消", item.get("output"));
            assertEquals("INCOMPLETE", record.get("coverage"));
        }
        String duplicate = incompleteCritique().replace("\"P2\"", "\"P1\"");
        var check = new RoundtableCompletion("CRITIQUE", handoff, 0, 1);
        assertTrue(check.check(duplicate, "first", 1, Map.of()).toString().contains("完整答复"));
    }

    @Test
    void onlyPinnedSchemaTasksConstrainCorrectionsWithKnownValueTypes() {
        var handoff = bind("CRITIQUE", proposals(), true);
        for (int version : List.of(0, 1, 2, 3, 4, 5)) {
            var check = new RoundtableCompletion("CRITIQUE", handoff, 0, version);
            var decision = check.check(incompleteCritique(), "first", 1, Map.of());
            if (version == 3 || version == 4) assertEquals(List.of("P2"), decision.get("correctionFields"));
            else assertFalse(decision.containsKey("correctionFields"));
            assertFalse(decision.containsKey("correctionTextLimits"));
        }
        var plain = new RoundtableCompletion("PROPOSAL", bind("PROPOSAL", List.of(), true), 2, 3);
        assertFalse(plain.check("需要精简", "first", 1, Map.of()).containsKey("correctionFields"));
        var missing = new RoundtableCompletion("CRITIQUE", handoff, 0, 3);
        assertFalse(missing.check("{\"roundtable\":\"CRITIQUE\",\"assessments\":[]}", "first", 1, Map.of()).containsKey("correctionFields"));
    }

    @Test
    void limitsOnlySingleParagraphCorrectionsAndRechecksTheActualResponse() {
        String draft = "{\"short\":\"好\",\"items\":[\"🌱苗木\",\"甲乙丙\\n丁戊\",true,3]}";
        var handoff = bind("PROPOSAL", List.of(), true);
        var legacy = new RoundtableCompletion("PROPOSAL", handoff, 2, 3);
        var oldDecision = legacy.check(draft, "initial", 1, Map.of());
        assertEquals(List.of("T2", "T3"), oldDecision.get("correctionFields"));
        assertFalse(oldDecision.containsKey("correctionTextLimits"));
        var check = new RoundtableCompletion("PROPOSAL", handoff, 2, 4);
        var decision = check.check(draft, "initial", 1, Map.of());
        assertEquals(List.of("T2", "T3"), decision.get("correctionFields"));
        assertEquals(obj("T2", 2), decision.get("correctionTextLimits"));
        assertTrue(check.check("{\"corrections\":{\"T2\":\"🌱还是超限\",\"T3\":\"甲乙\\n丁戊\"}}", "reply", 2, Map.of()).isEmpty());
        var item = obj("status", "PASSED");
        check.attach(item, Map.of(), 2, observer);
        var record = map(item, "roundtable");
        assertEquals("INCOMPLETE", record.get("coverage"));
        assertEquals(obj("T2", 2), map(record, "correction").get("textLimits"));
        assertEquals(5, map(record, "paragraphCheck").get("finalLongest"));
        assertEquals(1, record.get("followupCalls"));
    }

    @Test
    void largeCorrectionListsRetainTheOriginalSchemaAndParagraphCheck() {
        var check = new RoundtableCompletion("PROPOSAL", bind("PROPOSAL", List.of(), true), 1001, 4);
        String draft = RetrievalLedger.json(List.of("甲".repeat(1002), "乙".repeat(1002)));
        var decision = check.check(draft, "initial", 1, Map.of());
        assertEquals(List.of("T1", "T2"), decision.get("correctionFields"));
        assertFalse(decision.containsKey("correctionTextLimits"));
        assertTrue(decision.get("followupPrompt").toString().contains("1001"));
    }

    @Test
    void textSlotsFollowValueOrderThroughArraysAndRetainFactsWhenFillingACritique() {
        String draft = incompleteCritique().replace("\"text\":\"依据\"",
            "\"text\":[\"依据\",null,{\"T2\":\"重复原文\"},[false,\"重复原文\"]]");
        var check = new RoundtableCompletion("CRITIQUE", bind("CRITIQUE", proposals(), true), 2, 2);
        var prompt = check.check(draft, "first", 1, Map.of()).toString();
        assertTrue(prompt.contains("\"T2\""));
        assertTrue(prompt.contains("\"T3\""));
        assertFalse(prompt.contains("重复原文"));
        assertFalse(prompt.contains("1.123456"));
        String raw = """
            {"corrections":{"T3":"乙🌱","P2":{"quote":"原文P2","test":"再核对","source":"UNKNOWN"},"T2":"甲"}}
            """;
        assertTrue(check.check(raw, "second", 2, Map.of()).isEmpty());
        var item = obj("status", "PASSED");
        check.attach(item, Map.of(), 2, observer);
        var record = map(item, "roundtable");
        assertEquals(obj("requested", List.of("T2", "T3", "P2"), "format", "FIELDS"), record.get("correction"));
        assertEquals("{\"z\":false,\"a\":1.123456789012345678901,\"text\":[\"依据\",null,{\"T2\":\"甲\"},[false,\"乙🌱\"]]}", item.get("output"));
        assertEquals(raw, record.get("finalOutput"));
        assertEquals("COMPLETE", record.get("coverage"));
        assertEquals(obj("limit", 2, "initialLongest", 4, "finalLongest", 2), record.get("paragraphCheck"));
        assertEquals("id-P2", objects(record.get("assessments")).get(1).get("evidenceId"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"corrections\":{}}", "{\"corrections\":{\"T1\":\"错\",\"T2\":\"好\"}}",
        "{\"corrections\":{\"T2\":null}}", "{\"corrections\":{\"T2\":\" \"}}", "{\"corrections\":{\"T2\":false}}",
        "{\"corrections\":{\"T2\":\"甲\",\"T2\":\"乙\"}}", "{\"corrections\":{\"T2\":\"乙\"},\"value\":0}",
        "{\"corrections\":{\"answer\":\"摘要\"}}", "{\"corrections\":{\"T2\":\"好\"}}{}", "摘要",
        "[\"甲\",12,true,null,\"乙\"]", "[\"甲\",16,false,null,\"乙\"]", "[\"改\",12,false,null,\"乙\"]",
        "[\"甲\",12,false,0,\"乙\"]", "[\"甲\",12,false,null]", "[\"甲\",12,false,null,{}]",
        "[\"甲\",12,false,null,\"乙\",0]"
    })
    void invalidRevisionsKeepTheProposalInsteadOfPublishingTheRejectedAnswer(String raw) {
        String draft = "[\"甲\",12,false,null,\"需要精简\"]";
        var check = new RoundtableCompletion("PROPOSAL", bind("PROPOSAL", List.of(), true), 2, 2);
        assertTrue(check.check(draft, "first", 1, Map.of()).toString().contains("\"T2\""));
        assertTrue(check.check(raw, "second", 2, Map.of()).isEmpty());
        var item = obj("status", "PASSED");
        check.attach(item, Map.of(), 2, observer);
        var record = map(item, "roundtable");
        assertEquals(draft, item.get("output"));
        assertEquals(true, record.get("retainedInitialAnswer"));
        assertEquals(obj("requested", List.of("T2"), "format", "INVALID"), record.get("correction"));
        assertEquals(raw, record.get("finalOutput"));
        assertEquals("INCOMPLETE", record.get("coverage"));
        assertFalse(map(record, "paragraphCheck").containsKey("finalLongest"));
    }

    @Test
    void fullProposalCanReorderKeysButMayChangeOnlyLongText() {
        var check = new RoundtableCompletion("PROPOSAL", bind("PROPOSAL", List.of(), true), 2, 2);
        String draft = "{\"value\":12,\"parts\":[\"甲\",false,\"需要精简\"]}";
        String reply = "{\"parts\":[\"甲\",false,\"改好\"],\"value\":12}";
        check.check(draft, "first", 1, Map.of());
        check.check(reply, "second", 2, Map.of());
        var item = obj("status", "PASSED");
        check.attach(item, Map.of(), 2, observer);
        var record = map(item, "roundtable");
        assertEquals(reply, item.get("output"));
        assertEquals("RECORDED", record.get("coverage"));
        assertEquals(obj("requested", List.of("T2"), "format", "FULL"), record.get("correction"));
    }

    @Test
    void fullCritiqueCannotOverwriteAVerifiedBodyWhenOnlyTheOpinionIsMissing() {
        var check = new RoundtableCompletion("CRITIQUE", bind("CRITIQUE", proposals(), true), 0, 2);
        check.check(incompleteCritique(), "first", 1, Map.of());
        String changed = incompleteCritique().replace("false", "true").replace("S2", "UNKNOWN");
        check.check(changed, "second", 2, Map.of());
        var item = obj("status", "PASSED");
        check.attach(item, Map.of(), 2, observer);
        var record = map(item, "roundtable");
        assertEquals("{\"z\":false,\"a\":1.123456789012345678901,\"text\":\"依据\"}", item.get("output"));
        assertEquals("INCOMPLETE", record.get("coverage"));
        assertEquals(changed, record.get("finalOutput"));
        assertEquals(2, objects(map(record, "unresolvedDraft").get("assessments")).size());
    }

    @Test
    void encodedSynthesisRetainsItsArrayAndRecordsRemainingLengthViolation() {
        var check = new RoundtableCompletion("SYNTHESIS", bind("SYNTHESIS", withCritiques(proposals()), true), 2, 2);
        String draft = RetrievalLedger.json(obj("roundtable", "SYNTHESIS", "answer", "[42,\"需要精简\",null]",
            "decisions", List.of(obj("critique", "C1", "reason", "核对"), obj("critique", "C3", "reason", "核对")),
            "recommendation", "保留", "counterexample", "空文件", "unknowns", "换行"));
        check.check(draft, "first", 1, Map.of());
        assertTrue(check.check("{\"corrections\":{\"T1\":\"仍超长\",\"C2\":\"重测\"}}", "second", 2, Map.of()).isEmpty());
        var item = obj("status", "PASSED");
        check.attach(item, Map.of(), 2, observer);
        var record = map(item, "roundtable");
        assertEquals("[42,\"仍超长\",null]", item.get("output"));
        assertEquals("INCOMPLETE", record.get("coverage"));
        assertEquals(obj("requested", List.of("T1", "C2"), "format", "FIELDS"), record.get("correction"));
        assertEquals(3, objects(record.get("decisions")).size());
        assertEquals(obj("limit", 2, "initialLongest", 4, "finalLongest", 3), record.get("paragraphCheck"));
    }

    @Test
    void reservedProposalKeysAndLargeRevisionsUseFullAnswersWithOriginalValuesProtected() {
        for (String draft : List.of("{\"corrections\":{\"T1\":\"过长\"},\"value\":42}",
                "[42," + "\"过长\",".repeat(128) + "\"过长\"]")) {
            var check = new RoundtableCompletion("PROPOSAL", bind("PROPOSAL", List.of(), true), 1, 2);
            assertTrue(check.check(draft, "first", 1, Map.of()).toString().contains("完整答复"));
            String changed = draft.replace("42", "12").replace("过长", "短");
            check.check(changed, "second", 2, Map.of());
            var item = obj("status", "PASSED");
            check.attach(item, Map.of(), 2, observer);
            assertEquals(draft, item.get("output"));
            assertFalse(map(item, "roundtable").containsKey("correction"));
            assertEquals(true, map(item, "roundtable").get("retainedInitialAnswer"));
        }
    }

    private String incompleteCritique() {
        return """
            {"roundtable":"CRITIQUE","answer":{"z":false,"a":1.123456789012345678901,"text":"依据"},
            "assessments":[{"proposal":"P1","quote":"原文P1","test":"原意见一","source":"S1"},
              {"proposal":"P2","quote":"原文P2","test":"未核实","source":"S2"},
              {"proposal":"P3","quote":"原文P3","test":"原意见三","source":"S2"}]}
            """;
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

    private List<Map<String, Object>> comparisonInputs() {
        var inputs = withCritiques(proposals());
        var first = map(inputs.get(3), "roundtable");
        first.put("assessments", List.of(opinion("P1", "适用范围过窄", "S2"), opinion("P2", "尚待验证", "UNKNOWN")));
        first.put("unresolvedDraft", obj("assessments", List.of(opinion("P3", "初稿异议", "S1"))));
        map(inputs.get(5), "roundtable").put("assessments", List.of(opinion("P3", "检查前提", "S2"), opinion("P1", "范围足够", "S2")));
        return inputs;
    }

    private Map<String, Object> opinion(String proposal, String test, String source) {
        return obj("proposal", proposal, "evidenceId", "id-" + proposal, "quote", "原文" + proposal, "test", test, "source", source);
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
