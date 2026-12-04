package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ApiException;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 续查请求与持久条件的封闭字段校验，不改变原查询条件的字节约定。
 */
final class ConditionInput {
    private ConditionInput() { }

    static void exactKeys(Map<String, Object> input, Set<String> keys) {
        if (input == null || !keys.equals(input.keySet())) throw new ApiException(400, "续查字段不完整或包含额外字段");
    }

    static String id(Object input, String field) {
        if (!(input instanceof String value) || value.isBlank() || value.length() > 160 || value.contains("/")
                || value.contains("\\") || value.contains("..") || value.codePoints().anyMatch(Character::isISOControl)
                || QueryCoordinator.hasUnpairedSurrogate(value)) throw new ApiException(400, field + " 身份无效");
        return value;
    }

    static String requestId(Object input) {
        if (!(input instanceof String value) || !value.matches("[A-Za-z0-9_-]{8,160}")) throw new ApiException(400, "requestId 必须为 8 至 160 个安全字符");
        return value;
    }

    static int limit(Object input) {
        if (!(input instanceof Number number)) throw new ApiException(400, "limit 必须为整数");
        try {
            int result = new BigDecimal(number.toString()).intValueExact();
            if (result < QueryCondition.MIN_LIMIT || result > QueryCondition.MAX_LIMIT) throw new ApiException(400, "limit 必须在 1 至 500 之间");
            return result;
        } catch (NumberFormatException | ArithmeticException exception) { throw new ApiException(400, "limit 必须为整数"); }
    }

    static boolean bool(Object input) {
        if (!(input instanceof Boolean value)) throw new ApiException(400, "includeDeclaration 必须为布尔值");
        return value;
    }

    static Set<QueryCondition.SourceKind> fileSources(Collection<QueryCondition.SourceKind> input) {
        if (input == null || input.size() != 1 || input.stream().anyMatch(value -> value == null
                || value != QueryCondition.SourceKind.PROJECT_FILES && value != QueryCondition.SourceKind.TASK_WORKSPACE)) {
            throw new ApiException(400, "续查只接受单个当前文件来源");
        }
        return Set.copyOf(input);
    }

    static Set<QueryCondition.SourceKind> storedSources(Object input) {
        if (!(input instanceof Collection<?> values)) throw new ApiException(400, "sourceKinds 必须为数组");
        Set<QueryCondition.SourceKind> result = new LinkedHashSet<>();
        for (Object value : values) {
            if (!(value instanceof String name)) throw new ApiException(400, "sourceKinds 只能包含字符串");
            try { result.add(QueryCondition.SourceKind.valueOf(name)); }
            catch (IllegalArgumentException exception) { throw new ApiException(400, "sourceKinds 包含未知来源"); }
        }
        if (values.size() != result.size()) throw new ApiException(400, "持久续查来源不能重复");
        return fileSources(result);
    }
}
