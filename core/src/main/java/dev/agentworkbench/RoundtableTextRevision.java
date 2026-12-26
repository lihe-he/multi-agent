package dev.agentworkbench;

import dev.agentworkbench.runtime.CompletionFollowup;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 正文中的文本值按初稿顺序编号。位置由平台根据原件确定，补答只能替换超长的文本值。
 */
final class RoundtableTextRevision {
    private static final int MAX_TARGETS = 128;
    private final Object original;
    private final int limit;
    private final boolean encoded;
    private final List<String> texts = new ArrayList<>();
    private final Map<String, Integer> positions = new LinkedHashMap<>();

    private RoundtableTextRevision(Object original, int limit, boolean encoded) {
        this.original = original;
        this.limit = limit;
        this.encoded = encoded;
        if (limit > 0) collect(original);
    }

    static RoundtableTextRevision from(RoundtableAnswer draft, Object answer, int limit) {
        if (!draft.hasBody()) return null;
        Object body = answer instanceof String ? draft.structuredBody() : answer;
        if (!(body instanceof Map<?, ?> || body instanceof List<?>)) return null;
        return new RoundtableTextRevision(body, limit, answer instanceof String);
    }

    private void collect(Object value) {
        if (positions.size() > MAX_TARGETS) return;
        if (value instanceof String text) {
            texts.add(text);
            if (RoundtableAnswer.longestText(text) > limit) positions.put("T" + texts.size(), texts.size() - 1);
        } else if (value instanceof Map<?, ?> fields) {
            fields.values().forEach(this::collect);
        } else if (value instanceof List<?> elements) {
            elements.forEach(this::collect);
        }
    }

    boolean request(Map<String, Object> requested) {
        if (positions.isEmpty() || positions.size() > MAX_TARGETS) return false;
        positions.forEach((label, index) -> requested.put(label, "将最长 "
            + RoundtableAnswer.longestText(texts.get(index)) + " 字的文本精简至每段最多 " + limit + " 字"));
        return true;
    }

    /**
     * Schema 限制整个字符串的长度。多段正文继续逐段核对，避免误删其他段落。
     */
    Map<String, Integer> singleParagraphLimits() {
        Map<String, Integer> limits = new LinkedHashMap<>();
        for (var entry : positions.entrySet()) {
            String text = texts.get(entry.getValue());
            if (RoundtableAnswer.longestText(text) != text.codePointCount(0, text.length())) continue;
            limits.put(entry.getKey(), limit);
            if (limits.size() * limit > CompletionFollowup.MAX_TEXT_REPETITIONS) return Map.of();
        }
        return limits;
    }

    Object apply(Map<String, Object> values) {
        var revised = new ArrayList<>(texts);
        for (var entry : positions.entrySet()) {
            Object value = values.get(entry.getKey());
            if (!(value instanceof String text) || RoundtableAnswer.body(text) == null) return null;
            revised.set(entry.getValue(), text);
        }
        Object answer = rebuild(original, revised.iterator());
        return encoded ? RoundtableAnswer.encode(answer) : answer;
    }

    private static Object rebuild(Object value, Iterator<String> replacements) {
        if (value instanceof String) return replacements.next();
        if (value instanceof Map<?, ?> fields) {
            var result = new LinkedHashMap<String, Object>();
            fields.forEach((key, item) -> result.put((String) key, rebuild(item, replacements)));
            return result;
        }
        if (value instanceof List<?> elements) {
            var result = new ArrayList<>();
            for (Object element : elements) result.add(rebuild(element, replacements));
            return result;
        }
        return value;
    }

    /**
     * 模型交回整份答复时，按初稿的键和数组位置核对。字段顺序不影响归属。
     */
    boolean permits(RoundtableAnswer reply, Object submitted) {
        if (!reply.hasBody() || encoded != (submitted instanceof String)) return false;
        Object body = encoded ? reply.structuredBody() : submitted;
        return limit > 0 ? matches(original, body) : original.equals(body);
    }

    private boolean matches(Object before, Object after) {
        if (before instanceof String text && RoundtableAnswer.longestText(text) > limit) {
            return after instanceof String && RoundtableAnswer.body(after) != null;
        }
        if (before instanceof Map<?, ?> fields && after instanceof Map<?, ?> values) {
            if (!fields.keySet().equals(values.keySet())) return false;
            for (var entry : fields.entrySet()) {
                if (!matches(entry.getValue(), values.get(entry.getKey()))) return false;
            }
            return true;
        }
        if (before instanceof List<?> items && after instanceof List<?> values) {
            if (items.size() != values.size()) return false;
            for (int i = 0; i < items.size(); i++) {
                if (!matches(items.get(i), values.get(i))) return false;
            }
            return true;
        }
        return Objects.equals(before, after);
    }
}
