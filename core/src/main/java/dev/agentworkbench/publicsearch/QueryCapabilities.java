package dev.agentworkbench.publicsearch;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 查询能力与降级原因的结构化摘要；能力状态不由模型或查询文本决定。
 */
public record QueryCapabilities(Map<String, Capability> capabilities) {
    public enum State {
        AVAILABLE,
        NOT_CONFIGURED,
        UNAVAILABLE,
        ACTOR_UNSUPPORTED
    }

    public record Capability(State state, String reason) {
        public Capability {
            Objects.requireNonNull(state, "state");
            reason = reason == null ? "" : reason;
            if (reason.length() > 512) throw new IllegalArgumentException("能力原因超过 512 个字符");
        }
    }

    public QueryCapabilities {
        Objects.requireNonNull(capabilities, "capabilities");
        Map<String, Capability> copy = new LinkedHashMap<>();
        capabilities.forEach((name, capability) -> {
            if (name == null || name.isBlank() || capability == null) throw new IllegalArgumentException("能力记录无效");
            copy.put(name, capability);
        });
        capabilities = Map.copyOf(copy);
    }

    public static QueryCapabilities keywordOnly() {
        return new QueryCapabilities(Map.of(
                "KEYWORD", new Capability(State.AVAILABLE, "固定快照上的字面关键词查询"),
                "SYMBOL", new Capability(State.ACTOR_UNSUPPORTED, "当前入口没有可证明的任务或 SOURCE actor"),
                "SEMANTIC", new Capability(State.NOT_CONFIGURED, "未配置语义检索服务")));
    }

    public List<Map<String, Object>> asList() {
        return capabilities.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("name", entry.getKey());
            value.put("state", entry.getValue().state().name());
            value.put("reason", entry.getValue().reason());
            return value;
        }).toList();
    }
}
