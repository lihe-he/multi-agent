package dev.agentworkbench.publicsearch;

import java.util.Set;
import java.util.Map;

/**
 * HTTP 只提交父候选编号和有界操作；规范化后的声明开关参与幂等条件。
 */
public sealed interface FollowupRequest permits FollowupRequest.Definition, FollowupRequest.References {
    String requestId();
    String candidateId();
    int limit();
    FollowupOperation operation();

    static FollowupRequest fromMap(Map<String, Object> input) {
        if (input == null) throw new dev.agentworkbench.ApiException(400, "续查请求缺失");
        FollowupOperation operation = FollowupOperation.fromWire(input.get("operation"));
        Set<String> required = Set.of("requestId", "operation", "candidateId", "limit");
        return switch (operation) {
            case DEFINITION -> {
                ConditionInput.exactKeys(input, required);
                yield new Definition(ConditionInput.requestId(input.get("requestId")), ConditionInput.id(input.get("candidateId"), "candidateId"), ConditionInput.limit(input.get("limit")));
            }
            case REFERENCES -> {
                ConditionInput.exactKeys(input, input.containsKey("includeDeclaration")
                    ? Set.of("requestId", "operation", "candidateId", "limit", "includeDeclaration") : required);
                yield new References(ConditionInput.requestId(input.get("requestId")), ConditionInput.id(input.get("candidateId"), "candidateId"),
                    ConditionInput.limit(input.get("limit")), !input.containsKey("includeDeclaration") || ConditionInput.bool(input.get("includeDeclaration")));
            }
        };
    }

    default SymbolFollowupCondition bind(String parentQueryId, String rootQueryId, QueryCondition.SourceKind source) {
        return switch (this) {
            case Definition definition -> new SymbolFollowupCondition.Definition(parentQueryId, candidateId(), rootQueryId, Set.of(source), limit());
            case References references -> new SymbolFollowupCondition.References(parentQueryId, candidateId(), rootQueryId, Set.of(source), limit(), references.includeDeclaration());
        };
    }

    record Definition(String requestId, String candidateId, int limit) implements FollowupRequest {
        public Definition {
            requestId = ConditionInput.requestId(requestId); candidateId = ConditionInput.id(candidateId, "candidateId"); limit = ConditionInput.limit(limit);
        }
        @Override public FollowupOperation operation() { return FollowupOperation.DEFINITION; }
    }

    record References(String requestId, String candidateId, int limit, boolean includeDeclaration) implements FollowupRequest {
        public References {
            requestId = ConditionInput.requestId(requestId); candidateId = ConditionInput.id(candidateId, "candidateId"); limit = ConditionInput.limit(limit);
        }
        @Override public FollowupOperation operation() { return FollowupOperation.REFERENCES; }
    }
}
