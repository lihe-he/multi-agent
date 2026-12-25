package dev.agentworkbench;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RoundtableAnswerTest {
    private static final Map<String, String> PROPOSALS = Map.of("P1", "建议隔离现场", "P2", "先读后写", "P3", "测试回放");
    private static final Map<String, String> PROPOSAL_IDS = Map.of("P1", "original-1", "P2", "original-2", "P3", "original-3");
    private static final Map<String, String> CRITIQUES = Map.of("C1", "范围有分歧", "C2", "变更风险", "C3", "回放缺证");
    private static final Map<String, String> CRITIQUE_IDS = Map.of("C1", "review-1", "C2", "review-2", "C3", "review-3");
    private static final List<Map<String, Object>> SOURCES = List.of(
        obj("label", "S1", "proposals", List.of("P1", "P2", "P3")),
        obj("label", "S2", "proposals", List.of("P1", "P2")));

    @Test
    void sourceMustHaveBeenAvailableToTheQuotedProposal() {
        var result = critique("""
            {"roundtable":"CRITIQUE","answer":"保留意见","assessments":[
              {"proposal":"P1","quote":"隔离","test":"范围","source":"S2"},
              {"proposal":"P2","quote":"先读","test":"内容","source":"S2"},
              {"proposal":"P3","quote":"测试","test":"计数","source":"S2"}]}
            """);
        assertGaps(result, "P3 的 source");
        assertEquals(List.of("P1", "P2"), objects(result.fields().get("assessments")).stream()
            .map(row -> row.get("proposal")).toList());
    }

    @Test
    void countsDecodedParagraphsAndPreservesOriginalData() {
        String raw = """
            {"longer-field-name":[123456789012345,false,null,{"note":"甲🌱\\r\\n乙 ，\\u4e01"}]}
            """;
        var result = RoundtableAnswer.parse("PROPOSAL", raw, Map.of(), Map.of(), List.of());
        assertEquals(4, result.longestParagraph());
        assertEquals(raw, result.answer());
        assertEquals(2, RoundtableAnswer.parse("PROPOSAL", "甲🌱\n乙\r丙", Map.of(), Map.of(), List.of()).longestParagraph());
        assertEquals(3, RoundtableAnswer.parse("PROPOSAL", "{甲}", Map.of(), Map.of(), List.of()).longestParagraph());
        var answer = synthesis("""
            {"roundtable":"SYNTHESIS","answer":{"判断":"成立"},"unknowns":"此说明独立于正文字数"}
            """);
        assertEquals(2, answer.longestParagraph());
    }

    @Test
    void preservesUserTextAndBindsSharedSourcesToOriginalsInPlanOrder() {
        var result = critique("""
            {"roundtable":"CRITIQUE","answer":"  正文 🗂️\\n","independentSupportStatus":"VERIFIED","assessments":[
              {"proposal":"P3","quote":"回放","test":"缺少运行记录","source":"UNKNOWN"},
              {"proposal":"P1","quote":"隔离现场","test":"需要单独副本","source":"S2","evidenceId":"original-3"},
              {"proposal":"P2","quote":"先读后写","test":"读取后文件可能变化","source":"S2","agentRunId":"fake"}]}
            """);
        assertEquals("  正文 🗂️\n", result.answer());
        assertTrue(result.gaps().isEmpty());
        assertEquals(obj("assessments", List.of(
            obj("proposal", "P1", "quote", "隔离现场", "test", "需要单独副本", "source", "S2", "evidenceId", "original-1"),
            obj("proposal", "P2", "quote", "先读后写", "test", "读取后文件可能变化", "source", "S2", "evidenceId", "original-2"),
            obj("proposal", "P3", "quote", "回放", "test", "缺少运行记录", "source", "UNKNOWN", "evidenceId", "original-3"))), result.fields());
    }

    @Test
    void preservesBusinessJsonAndBindsDecisionsToCritiques() {
        var result = synthesis("""
            {"roundtable":"SYNTHESIS","answer":{"answer":[1.123456789012345678901,false,null],"code":"中文"},
             "recommendation":"沿用隔离副本","counterexample":"跨版本读取会失效","unknowns":"等待回放结果",
             "decisions":[{"critique":"C3","reason":"待回放"},{"critique":"C1","reason":"保留异议","evidenceId":"fake"},
                          {"critique":"C2","reason":"采纳原子写入"}]}
            """);
        assertTrue(result.gaps().isEmpty());
        assertEquals("{\"answer\":[1.123456789012345678901,false,null],\"code\":\"中文\"}", result.answer());
        assertEquals(obj("decisions", List.of(
            obj("critique", "C1", "reason", "保留异议", "evidenceId", "review-1"),
            obj("critique", "C2", "reason", "采纳原子写入", "evidenceId", "review-2"),
            obj("critique", "C3", "reason", "待回放", "evidenceId", "review-3")),
            "recommendation", "沿用隔离副本", "counterexample", "跨版本读取会失效", "unknowns", "等待回放结果"), result.fields());
    }

    @Test
    void keepsUnmarkedTextAndJsonIntact() {
        for (String original : List.of(" 原方案\n", "{\"answer\":\"部分内容\",\"extra\":true}", "null", "[]",
                "{\"roundtable\":\"SYNTHESIS\",\"answer\":\"其他轮次\"}", "{\"roundtable\":1,\"answer\":{}}")) {
            var result = critique(original);
            assertEquals(original, result.answer());
            assertTrue(result.fields().isEmpty());
            assertFalse(result.gaps().isEmpty());
        }
    }

    @Test
    void rejectsTruncatedDuplicateNestedAndTrailingJsonWithoutUnwrapping() {
        String prefix = "{\"roundtable\":\"CRITIQUE\",\"answer\":";
        for (String suffix : List.of("\"原文\"", "\"原文\",\"answer\":\"改写\"}", "{\"x\":1,\"x\":2}}", "{} } {}", "{} } 解释",
                "{} ,\"assessments\":[{\"proposal\":\"P1\",\"proposal\":\"P2\"}]}", "[".repeat(80) + "]".repeat(80) + "}")) {
            var result = critique(prefix + suffix);
            assertEquals(prefix + suffix, result.answer());
            assertTrue(result.fields().isEmpty());
            assertFalse(result.gaps().isEmpty());
        }
    }

    @Test
    void excludesDuplicateAndUnknownLabelsKeepingUnambiguousEntries() {
        var result = critique("""
            {"roundtable":"CRITIQUE","answer":"保留 P2","assessments":[
              {"proposal":"P1","quote":"隔离","test":"采纳","source":"S1"},
              {"proposal":"P2","quote":"先读","test":"读取失败","source":"S1"},
              {"proposal":"P1","quote":"隔离","test":"反对","source":"S2"},
              {"proposal":"P4"},{"proposal":3},false,null]}
            """);
        assertEquals("保留 P2", result.answer());
        assertEquals(List.of(obj("proposal", "P2", "quote", "先读", "test", "读取失败", "source", "S1", "evidenceId", "original-2")),
            result.fields().get("assessments"));
        assertGaps(result, "P1 重复", "proposal", "补充 P3");
    }

    @Test
    void rejectsOtherProposalsQuotesInventedSourcesAndInvalidTypes() {
        var result = critique("""
            {"roundtable":"CRITIQUE","answer":false,"assessments":[
              {"proposal":"P1","quote":"先读","test":"　","source":"S8"},
              {"proposal":"P2","quote":" ","test":{"x":true},"source":1},
              {"proposal":"P3","quote":true,"test":"需回放","source":"unknown"}]}
            """);
        assertTrue(objects(result.fields().get("assessments")).isEmpty());
        assertGaps(result, "answer", "P1 的 quote", "P1 的 test", "P1 的 source", "P2 的 quote", "P2 的 source", "P3 的 quote", "P3 的 source");
    }

    @Test
    void acceptsQuotesAtVisibleEdgeButRejectsCrossingAndTruncationMarkers() {
        String raw = """
            {"roundtable":"CRITIQUE","answer":"边界","assessments":[
              {"proposal":"P1","quote":"🌳","test":"限内","source":"UNKNOWN"},
              {"proposal":"P2","quote":"🌳甲","test":"越界","source":"UNKNOWN"},
              {"proposal":"P3","quote":"摘要截断","test":"占位提示","source":"UNKNOWN"}]}
            """;
        String visible = "前".repeat(RoundtableAnswer.VISIBLE_LIMIT - 2) + "🌳";
        var result = RoundtableAnswer.parse("CRITIQUE", raw,
            Map.of("P1", visible, "P2", visible + "甲", "P3", visible + "\n[摘要截断；完整记录保存在任务证据中]"), PROPOSAL_IDS, List.of());
        var entries = objects(result.fields().get("assessments"));
        assertEquals(1, entries.size());
        assertEquals("P1", entries.getFirst().get("proposal"));
        assertGaps(result, "P2 的 quote", "P3 的 quote");
    }

    @Test
    void ignoresSelfReportedEvidenceWhenOriginalIsMissing() {
        String raw = """
            {"roundtable":"SYNTHESIS","answer":"保留异议","decisions":[
              {"critique":"C1","reason":"有效"}, {"critique":"C2","reason":"没有原件 ID","evidenceId":"fake"},
              {"critique":"C3","reason":"没有本轮原件"}]}
            """;
        var result = RoundtableAnswer.parse("SYNTHESIS", raw, Map.of("C1", "意见一", "C2", "意见二"),
            Map.of("C1", "original-1", "C3", "original-3"), List.of());
        assertEquals(List.of(obj("critique", "C1", "reason", "有效", "evidenceId", "original-1")), result.fields().get("decisions"));
        assertGaps(result, "C2 缺少", "C3 缺少", "recommendation", "counterexample", "unknowns");
    }

    @Test
    void reportsAllIncompleteSynthesisFieldsAndKeepsTheRecommendation() {
        var result = synthesis("""
            {"roundtable":"SYNTHESIS","answer":[],"decisions":[{"critique":"C1","reason":false},
               {"critique":"C2","reason":"意见"},{"critique":"C2","reason":"另一意见"}],
             "recommendation":"先做回放","counterexample":" ","unknowns":["待核实"]}
            """);
        assertEquals(obj("decisions", List.of(), "recommendation", "先做回放"), result.fields());
        assertGaps(result, "answer", "C1 的 reason", "C2 重复", "补充 C3", "counterexample", "unknowns");
    }

    @Test
    void rejectsInvisibleUnicodeInRequiredText() {
        var result = synthesis("""
            {"roundtable":"SYNTHESIS","answer":"\\u00a0","decisions":[{"critique":"C1","reason":"\\u200b"},
               {"critique":"C2","reason":"\\u0000"},{"critique":"C3","reason":"\\ufeff"}],
             "recommendation":"\\t\\r\\n","counterexample":" ","unknowns":"\\u3000"}
            """);
        assertEquals(obj("decisions", List.of()), result.fields());
        assertGaps(result, "answer", "C1 的 reason", "C2 的 reason", "C3 的 reason", "recommendation", "counterexample", "unknowns");
    }

    @Test
    void rejectsOversizedOrMalformedFieldsWithoutClipping() {
        String raw = """
            {"roundtable":"CRITIQUE","answer":"\\ud800","assessments":[
              {"proposal":"P1","quote":"%s","test":"检查","source":"S1"},
              {"proposal":"P2","quote":"先读","test":"%s","source":"S1"},
              {"proposal":"P3","quote":"测试","test":"\\udfff","source":"UNKNOWN"}]}
            """.formatted("长".repeat(301), "长".repeat(4_001));
        var result = RoundtableAnswer.parse("CRITIQUE", raw,
            Map.of("P1", "长".repeat(301), "P2", "先读", "P3", "测试"), PROPOSAL_IDS, SOURCES);
        assertEquals(raw, result.answer());
        assertEquals(List.of(), result.fields().get("assessments"));
        assertGaps(result, "answer", "P1 的 quote", "P2 的 test", "P3 的 test");
        assertGaps(critique(" ".repeat(512_001)), "512000");
        assertGaps(critique("{\"roundtable\":\"CRITIQUE\",\"answer\":\"正文\",\"assessments\":{}}"), "assessments");
    }

    private static RoundtableAnswer critique(String raw) {
        return RoundtableAnswer.parse("CRITIQUE", raw, PROPOSALS, PROPOSAL_IDS, SOURCES);
    }

    private static RoundtableAnswer synthesis(String raw) {
        return RoundtableAnswer.parse("SYNTHESIS", raw, CRITIQUES, CRITIQUE_IDS, List.of());
    }

    private static void assertGaps(RoundtableAnswer result, String... fragments) {
        for (String fragment : fragments) {
            assertTrue(result.gaps().stream().anyMatch(gap -> gap.contains(fragment)), () -> fragment + " 缺失：" + result.gaps());
        }
    }
}
