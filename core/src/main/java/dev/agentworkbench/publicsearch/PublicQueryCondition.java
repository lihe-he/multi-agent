package dev.agentworkbench.publicsearch;

import java.util.Map;
import java.util.Set;

/**
 * 公共账本的封闭条件；名称文本只存在于原名称及关键词条件。
 */
public sealed interface PublicQueryCondition permits QueryCondition, SymbolFollowupCondition {
    String kind();
    Set<QueryCondition.SourceKind> sourceKinds();
    int limit();
    Map<String, Object> toMap();
    String digest();
}
