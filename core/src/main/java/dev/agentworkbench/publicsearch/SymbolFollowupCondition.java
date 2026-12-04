package dev.agentworkbench.publicsearch;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 宿主从已发布父候选派生的条件；保存原编号，不接受客户端坐标或视图。
 */
public sealed interface SymbolFollowupCondition extends PublicQueryCondition
        permits SymbolFollowupCondition.Definition, SymbolFollowupCondition.References {
    String TYPESCRIPT_DEFINITION_V1 = "TYPESCRIPT_DEFINITION_V1";
    String TYPESCRIPT_REFERENCES_V1 = "TYPESCRIPT_REFERENCES_V1";

    String parentQueryId();
    String candidateId();
    String rootQueryId();
    FollowupOperation operation();

    @Override
    default Map<String, Object> toMap() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("kind", kind()); result.put("parentQueryId", parentQueryId()); result.put("candidateId", candidateId());
        result.put("rootQueryId", rootQueryId()); result.put("sourceKinds", sourceKinds().stream().map(Enum::name).sorted().toList());
        result.put("limit", limit());
        if (this instanceof References references) result.put("includeDeclaration", references.includeDeclaration());
        return QueryAuthorityJson.freeze(result);
    }

    @Override
    default String digest() {
        return QueryAuthorityJson.digestBytes(("PUBLIC_QUERY_CONDITION_V2\n" + QueryAuthorityJson.canonical(toMap())).getBytes(StandardCharsets.UTF_8));
    }

    record Definition(String parentQueryId, String candidateId, String rootQueryId,
                      Set<QueryCondition.SourceKind> sourceKinds, int limit) implements SymbolFollowupCondition {
        public Definition {
            parentQueryId = ConditionInput.id(parentQueryId, "parentQueryId"); candidateId = ConditionInput.id(candidateId, "candidateId");
            rootQueryId = ConditionInput.id(rootQueryId, "rootQueryId"); sourceKinds = ConditionInput.fileSources(sourceKinds); limit = ConditionInput.limit(limit);
        }
        @Override public String kind() { return TYPESCRIPT_DEFINITION_V1; }
        @Override public FollowupOperation operation() { return FollowupOperation.DEFINITION; }
    }

    record References(String parentQueryId, String candidateId, String rootQueryId,
                      Set<QueryCondition.SourceKind> sourceKinds, int limit, boolean includeDeclaration) implements SymbolFollowupCondition {
        public References {
            parentQueryId = ConditionInput.id(parentQueryId, "parentQueryId"); candidateId = ConditionInput.id(candidateId, "candidateId");
            rootQueryId = ConditionInput.id(rootQueryId, "rootQueryId"); sourceKinds = ConditionInput.fileSources(sourceKinds); limit = ConditionInput.limit(limit);
        }
        @Override public String kind() { return TYPESCRIPT_REFERENCES_V1; }
        @Override public FollowupOperation operation() { return FollowupOperation.REFERENCES; }
    }
}
