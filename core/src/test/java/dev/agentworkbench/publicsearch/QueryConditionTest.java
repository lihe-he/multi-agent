package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ApiException;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class QueryConditionTest {
    @Test
    void keywordConditionIsCanonicalAndBounded() {
        QueryCondition condition = QueryCondition.keyword("退款撤销", Set.of(QueryCondition.SourceKind.PROJECT_MEMORY, QueryCondition.SourceKind.PROJECT_FILES), 5);
        assertEquals(QueryCondition.KEYWORD_V1, condition.kind());
        assertEquals(5, condition.limit());
        assertEquals(64, condition.digest().length());
        assertEquals(condition, QueryCondition.fromMap(condition.toMap()));
        assertEquals(condition.digest(), QueryCondition.fromMap(condition.toMap()).digest());
    }

    @Test
    void rejectsUnknownFieldsAndRegexOptions() {
        Map<String, Object> input = new LinkedHashMap<>(QueryCondition.keyword("text", 1).toMap());
        input.put("regex", true);
        assertEquals(400, assertThrows(ApiException.class, () -> QueryCondition.fromMap(input)).status());
    }

    @Test
    void rejectsUnknownKindAndSource() {
        assertEquals(400, assertThrows(ApiException.class, () -> QueryCondition.fromMap(Map.of(
                "kind", "SEMANTIC", "query", "x", "sourceKinds", Set.of("PROJECT_FILES"), "limit", 1))).status());
        assertEquals(400, assertThrows(ApiException.class, () -> QueryCondition.fromMap(Map.of(
                "kind", QueryCondition.KEYWORD_V1, "query", "x", "sourceKinds", Set.of("ROOT"), "limit", 1))).status());
    }

    @Test
    void enforcesUtf16AndLimitBoundaries() {
        assertDoesNotThrow(() -> QueryCondition.keyword("a".repeat(256), 500));
        assertEquals(400, assertThrows(ApiException.class, () -> QueryCondition.keyword("a".repeat(257), 1)).status());
        assertEquals(400, assertThrows(ApiException.class, () -> QueryCondition.keyword("\u0000", 1)).status());
        assertEquals(400, assertThrows(ApiException.class, () -> QueryCondition.keyword(" ", 1)).status());
        assertEquals(400, assertThrows(ApiException.class, () -> QueryCondition.keyword("x", 0)).status());
        assertEquals(400, assertThrows(ApiException.class, () -> QueryCondition.keyword("x", 501)).status());
        Map<String, Object> oversized = new LinkedHashMap<>(QueryCondition.keyword("x", 1).toMap());
        oversized.put("limit", 4_294_967_297L);
        assertEquals(400, assertThrows(ApiException.class, () -> QueryCondition.fromMap(oversized)).status());
    }

    @Test
    void rejectsIsolatedSurrogatesBeforeCaptureAndAcceptsFullSupplementaryCharacters() {
        String valid = "😀".repeat(128);
        var input = new LinkedHashMap<>(QueryCondition.keyword(valid, Set.of(QueryCondition.SourceKind.PROJECT_MEMORY), 1).toMap());
        assertEquals(valid, QueryCondition.fromMap(input).query());
        for (String invalid : List.of("\uD800", "x\uDC00y", "\uD800x", "\uDC00\uD800")) {
            input.put("query", invalid);
            assertEquals(400, assertThrows(ApiException.class, () -> QueryCondition.fromMap(input)).status());
        }
    }

    @Test
    void capabilitySummaryKeepsDegradationExplicit() {
        QueryCapabilities capabilities = QueryCapabilities.keywordOnly();
        assertEquals(QueryCapabilities.State.AVAILABLE, capabilities.capabilities().get("KEYWORD").state());
        assertEquals(QueryCapabilities.State.ACTOR_UNSUPPORTED, capabilities.capabilities().get("SYMBOL").state());
        assertEquals(QueryCapabilities.State.NOT_CONFIGURED, capabilities.capabilities().get("SEMANTIC").state());
        assertEquals(3, capabilities.asList().size());
    }
}
