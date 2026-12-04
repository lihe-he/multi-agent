package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ApiException;
import java.util.Map;
import java.util.Set;

/**
 * 持久条件的封闭总解析入口；创建根查询仍使用原条件解析器。
 */
public final class PublicQueryConditions {
    private PublicQueryConditions() { }

    public static PublicQueryCondition fromMap(Map<String, Object> input) {
        if (input == null || !(input.get("kind") instanceof String kind)) throw new ApiException(400, "查询 kind 缺失或无效");
        return switch (kind) {
            case QueryCondition.KEYWORD_V1, QueryCondition.TYPESCRIPT_SYMBOL_V1 -> QueryCondition.fromMap(input);
            case SymbolFollowupCondition.TYPESCRIPT_DEFINITION_V1 -> {
                ConditionInput.exactKeys(input, Set.of("kind", "parentQueryId", "candidateId", "rootQueryId", "sourceKinds", "limit"));
                yield new SymbolFollowupCondition.Definition(ConditionInput.id(input.get("parentQueryId"), "parentQueryId"), ConditionInput.id(input.get("candidateId"), "candidateId"),
                    ConditionInput.id(input.get("rootQueryId"), "rootQueryId"), ConditionInput.storedSources(input.get("sourceKinds")), ConditionInput.limit(input.get("limit")));
            }
            case SymbolFollowupCondition.TYPESCRIPT_REFERENCES_V1 -> {
                ConditionInput.exactKeys(input, Set.of("kind", "parentQueryId", "candidateId", "rootQueryId", "sourceKinds", "limit", "includeDeclaration"));
                yield new SymbolFollowupCondition.References(ConditionInput.id(input.get("parentQueryId"), "parentQueryId"), ConditionInput.id(input.get("candidateId"), "candidateId"),
                    ConditionInput.id(input.get("rootQueryId"), "rootQueryId"), ConditionInput.storedSources(input.get("sourceKinds")), ConditionInput.limit(input.get("limit")), ConditionInput.bool(input.get("includeDeclaration")));
            }
            default -> throw new ApiException(400, "不支持的查询 kind");
        };
    }

    public static boolean isTypeScriptKind(String kind) {
        return QueryCondition.TYPESCRIPT_SYMBOL_V1.equals(kind) || SymbolFollowupCondition.TYPESCRIPT_DEFINITION_V1.equals(kind)
            || SymbolFollowupCondition.TYPESCRIPT_REFERENCES_V1.equals(kind);
    }
}
