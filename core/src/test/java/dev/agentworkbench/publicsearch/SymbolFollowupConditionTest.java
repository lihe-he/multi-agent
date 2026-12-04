package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ApiException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class SymbolFollowupConditionTest {
    @Test
    void referenceDefaultsNormalizeAndLegacyConditionBytesRemainUnchanged() {
        var request = obj("requestId", "references-id", "operation", "references", "candidateId", "a".repeat(64), "limit", 100);
        var implicit = FollowupRequest.fromMap(request).bind("parent", "root", QueryCondition.SourceKind.PROJECT_FILES);
        request.put("includeDeclaration", true);
        var explicit = FollowupRequest.fromMap(request).bind("parent", "root", QueryCondition.SourceKind.PROJECT_FILES);
        assertEquals(implicit.digest(), explicit.digest()); assertEquals(implicit.toMap(), explicit.toMap());
        assertEquals(implicit, PublicQueryConditions.fromMap(implicit.toMap()));
        var legacy = QueryCondition.keyword("sharedSubscription", Set.of(QueryCondition.SourceKind.PROJECT_FILES), 100);
        assertEquals("9e6112e35f35a5875d2e99399ae9d51fbed30cde52e5e8bc666ffdee55c23c51",
            new QueryCondition(QueryCondition.TYPESCRIPT_SYMBOL_V1, "sharedSubscription", legacy.sourceKinds(), 100).digest());
        assertEquals(legacy.toMap(), PublicQueryConditions.fromMap(legacy.toMap()).toMap());
        assertEquals(legacy.digest(), PublicQueryConditions.fromMap(legacy.toMap()).digest());
    }

    @ParameterizedTest
    @ValueSource(strings = {"path", "position", "rootQueryId", "sourceKinds", "analysisViewId", "condition", "actor", "snapshotId", "includeDeclaration"})
    void definitionRequestRejectsEveryUntrustedField(String field) {
        var request = obj("requestId", "definition-id", "operation", "definition", "candidateId", "a".repeat(64), "limit", 100, field, true);
        assertEquals(400, assertThrows(ApiException.class, () -> FollowupRequest.fromMap(request)).status());
    }

    @Test
    void referencesBindEverySemanticChoiceAndRejectUnknownKindsOrMalformedLimits() {
        var original = new SymbolFollowupCondition.References("parent", "candidate", "root", Set.of(QueryCondition.SourceKind.PROJECT_FILES), 100, false);
        for (var changed : List.of(new SymbolFollowupCondition.References("other", "candidate", "root", original.sourceKinds(), 100, false),
                new SymbolFollowupCondition.References("parent", "other", "root", original.sourceKinds(), 100, false),
                new SymbolFollowupCondition.References("parent", "candidate", "other", original.sourceKinds(), 100, false),
                new SymbolFollowupCondition.References("parent", "candidate", "root", original.sourceKinds(), 101, false),
                new SymbolFollowupCondition.References("parent", "candidate", "root", original.sourceKinds(), 100, true))) assertNotEquals(original.digest(), changed.digest());
        assertThrows(ApiException.class, () -> QueryCondition.fromMap(original.toMap()));
        assertThrows(ApiException.class, () -> PublicQueryConditions.fromMap(Map.of("kind", "TYPESCRIPT_UNKNOWN_V1")));
        for (Object limit : List.of(0, 501, 1.5, "100")) assertThrows(ApiException.class, () -> FollowupRequest.fromMap(obj("requestId", "references-id", "operation", "references", "candidateId", "candidate", "limit", limit)));
        assertThrows(ApiException.class, () -> new SymbolFollowupCondition.Definition("parent", "candidate", "root", Set.of(QueryCondition.SourceKind.PROJECT_MEMORY), 100));
    }
}
