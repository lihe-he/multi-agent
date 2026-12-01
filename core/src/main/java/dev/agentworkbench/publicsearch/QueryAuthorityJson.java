package dev.agentworkbench.publicsearch;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.ApiException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 查询授权使用封闭的规范 JSON；摘要只绑定事实，不授予权限。
 */
final class QueryAuthorityJson {
    static final int MAX_BYTES = 1_000_000;
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32).maxStringLength(MAX_BYTES).build())
        .build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private QueryAuthorityJson() { }

    static String canonical(Object value) {
        try {
            String result = JSON.writeValueAsString(canonicalValue(value, 0));
            if (result.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw denied("查询授权事实超过限额");
            return result;
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw denied("查询授权事实无法规范编码"); }
    }

    static Map<String, Object> parseObject(String value) {
        if (value == null || value.length() > MAX_BYTES || value.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw denied("查询准备回执超过限额");
        unicode(value);
        try {
            JsonNode node = JSON.readTree(value);
            if (node == null || !node.isObject()) throw denied("查询准备回执不是对象");
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) fromNode(node, 0);
            return result;
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw denied("查询准备回执结构无效"); }
    }

    static Map<String, Object> freeze(Map<String, Object> value) {
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) canonicalValue(value, 0);
        return result;
    }

    static String digest(Object value) { return digestBytes(canonical(value).getBytes(StandardCharsets.UTF_8)); }

    static String digestBytes(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (java.security.NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }

    static Map<String, Object> object(Object value, String field) {
        if (!(value instanceof Map<?, ?> values) || values.keySet().stream().anyMatch(key -> !(key instanceof String))) throw denied(field + " 缺失或不是对象");
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) values;
        return result;
    }

    static String text(Map<String, Object> value, String field) {
        if (!(value.get(field) instanceof String result) || result.isBlank()) throw denied(field + " 缺失或不是非空字符串");
        unicode(result);
        return result;
    }

    static String id(Map<String, Object> value, String field) { return id(text(value, field), field); }

    static String id(String value, String field) {
        if (value == null || value.isBlank() || value.length() > 160 || value.contains("/") || value.contains("\\") || value.contains("..") || value.codePoints().anyMatch(Character::isISOControl)) throw denied(field + " 身份无效");
        unicode(value);
        return value;
    }

    static int version(Map<String, Object> value, String field) {
        if (!(value.get(field) instanceof Number number)) throw denied(field + " 不是正整数版本");
        try {
            int result = new BigDecimal(number.toString()).intValueExact();
            if (result < 1) throw denied(field + " 不是正整数版本");
            return result;
        } catch (NumberFormatException | ArithmeticException exception) { throw denied(field + " 不是正整数版本"); }
    }

    static String hash(String value, String field) {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw denied(field + " 摘要无效");
        return value;
    }

    static void unicode(String text) {
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            if (Character.isHighSurrogate(character)) {
                if (++index >= text.length() || !Character.isLowSurrogate(text.charAt(index))) throw denied("查询授权包含无效 Unicode");
            } else if (Character.isLowSurrogate(character)) throw denied("查询授权包含无效 Unicode");
        }
    }

    private static Object canonicalValue(Object value, int depth) {
        if (depth > 32) throw denied("查询授权嵌套超过限额");
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new TreeMap<>();
            for (var entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) throw denied("查询授权对象键无效");
                unicode(key); result.put(key, canonicalValue(entry.getValue(), depth + 1));
            }
            return Collections.unmodifiableMap(result);
        }
        if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>();
            for (Object item : list) result.add(canonicalValue(item, depth + 1));
            return Collections.unmodifiableList(result);
        }
        if (value instanceof String text) { unicode(text); return text; }
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long || value instanceof Boolean || value == null) return value;
        throw denied("查询授权值类型无效");
    }

    private static Object fromNode(JsonNode value, int depth) {
        if (depth > 32) throw denied("查询准备回执嵌套超过限额");
        if (value.isObject()) {
            Map<String, Object> result = new LinkedHashMap<>();
            value.fields().forEachRemaining(entry -> { unicode(entry.getKey()); result.put(entry.getKey(), fromNode(entry.getValue(), depth + 1)); });
            return Collections.unmodifiableMap(result);
        }
        if (value.isArray()) {
            List<Object> result = new ArrayList<>();
            for (JsonNode item : value) result.add(fromNode(item, depth + 1));
            return Collections.unmodifiableList(result);
        }
        if (value.isTextual()) { unicode(value.textValue()); return value.textValue(); }
        if (value.isIntegralNumber() && value.canConvertToLong()) return value.longValue();
        if (value.isBoolean()) return value.booleanValue();
        if (value.isNull()) return null;
        throw denied("查询准备回执值类型无效");
    }

    static ApiException denied(String message) { return new ApiException(409, message); }
}
