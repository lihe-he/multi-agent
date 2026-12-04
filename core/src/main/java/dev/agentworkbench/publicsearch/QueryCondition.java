package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ApiException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 服务端重建的有界查询条件；调用方不能用它提交文件系统路径或快照身份。
 */
public record QueryCondition(String kind, String query, Set<SourceKind> sourceKinds, int limit) implements PublicQueryCondition {
    public static final String KEYWORD_V1 = "KEYWORD_V1";
    public static final String TYPESCRIPT_SYMBOL_V1 = "TYPESCRIPT_SYMBOL_V1";
    public static final int MAX_QUERY_UTF16 = 256;
    public static final int MIN_LIMIT = 1;
    public static final int MAX_LIMIT = 500;

    public enum SourceKind {
        PROJECT_FILES,
        TASK_WORKSPACE,
        PROJECT_MEMORY,
        SESSION_MESSAGES
    }

    public QueryCondition {
        kind = requireKind(kind);
        query = requireQuery(query);
        sourceKinds = normalizeSources(sourceKinds);
        if (limit < MIN_LIMIT || limit > MAX_LIMIT) {
            throw new ApiException(400, "查询结果上限必须在 1 至 500 之间");
        }
    }

    public static QueryCondition keyword(String query, Collection<SourceKind> sourceKinds, int limit) {
        return new QueryCondition(KEYWORD_V1, query, sourceKinds == null ? Set.of() : Set.copyOf(sourceKinds), limit);
    }

    public static QueryCondition keyword(String query, int limit) {
        return keyword(query, Set.of(SourceKind.PROJECT_FILES, SourceKind.PROJECT_MEMORY, SourceKind.SESSION_MESSAGES), limit);
    }

    /**
     * 严格解析公共 DTO，未知字段和正则选项一律拒绝。
     */
    public static QueryCondition fromMap(Map<String, Object> input) {
        Objects.requireNonNull(input, "input");
        Set<String> allowed = Set.of("kind", "query", "sourceKinds", "limit");
        if (!allowed.containsAll(input.keySet())) {
            throw new ApiException(400, "查询条件包含不支持的字段");
        }
        Object kind = input.get("kind");
        Object query = input.get("query");
        Object sourceKinds = input.get("sourceKinds");
        Object limit = input.get("limit");
        if (!(kind instanceof String) || !(query instanceof String) || !(limit instanceof Number number)) {
            throw new ApiException(400, "查询条件的 kind、query、sourceKinds、limit 类型无效");
        }
        final long parsedLimit;
        try {
            parsedLimit = new BigDecimal(number.toString()).longValueExact();
        } catch (NumberFormatException | ArithmeticException exception) {
            throw new ApiException(400, "limit 必须为整数");
        }
        if (parsedLimit < MIN_LIMIT || parsedLimit > MAX_LIMIT) {
            throw new ApiException(400, "查询结果上限必须在 1 至 500 之间");
        }
        if (!(sourceKinds instanceof Collection<?> values)) {
            throw new ApiException(400, "sourceKinds 必须为数组");
        }
        List<SourceKind> parsed = new ArrayList<>();
        for (Object value : values) {
            if (!(value instanceof String text)) {
                throw new ApiException(400, "sourceKinds 只能包含字符串");
            }
            try {
                parsed.add(SourceKind.valueOf(text));
            } catch (IllegalArgumentException exception) {
                throw new ApiException(400, "sourceKinds 包含未知来源类型");
            }
        }
        return new QueryCondition((String) kind, (String) query, new LinkedHashSet<>(parsed), (int) parsedLimit);
    }

    public Map<String, Object> toMap() {
        return new LinkedHashMap<>(Map.of("kind", kind, "query", query, "sourceKinds", sourceKinds.stream().map(Enum::name).sorted().toList(), "limit", limit));
    }

    /**
     * 固定条件字节的摘要用于查询记录绑定，不是权限凭据。
     */
    public String digest() {
        String canonical = kind + "\n" + query + "\n" + sourceKinds.stream().map(Enum::name).sorted().reduce((left, right) -> left + "," + right).orElse("") + "\n" + limit;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(64);
            for (byte value : digest) result.append(String.format("%02x", value));
            return result.toString();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static String requireKind(String value) {
        if (!KEYWORD_V1.equals(value) && !TYPESCRIPT_SYMBOL_V1.equals(value)) throw new ApiException(400, "当前只支持 KEYWORD_V1 或 TYPESCRIPT_SYMBOL_V1 查询");
        return value;
    }

    private static String requireQuery(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_QUERY_UTF16
                || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApiException(400, "关键词必须为 1 至 256 个 UTF-16 单元且不能包含控制字符");
        }
        if (value.isBlank()) throw new ApiException(400, "关键词不能只包含空白");
        if (QueryCoordinator.hasUnpairedSurrogate(value)) throw new ApiException(400, "关键词包含无效的 Unicode 字符");
        return value;
    }

    private static Set<SourceKind> normalizeSources(Collection<SourceKind> values) {
        if (values == null || values.isEmpty() || values.stream().anyMatch(Objects::isNull)) {
            throw new ApiException(400, "至少需要选择一种查询来源");
        }
        List<SourceKind> sorted = values.stream().distinct().sorted(Comparator.comparing(Enum::name)).toList();
        return Set.copyOf(new LinkedHashSet<>(sorted));
    }
}
