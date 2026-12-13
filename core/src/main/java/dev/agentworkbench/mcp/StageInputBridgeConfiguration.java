package dev.agentworkbench.mcp;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.Locale;

/**
 * 原生 Worker 使用的阶段输入桥连接参数。
 *
 * <p>该类型只描述并校验一次调用的桥地址和短期令牌，不负责启动任何运行器。</p>
 */
public record StageInputBridgeConfiguration(URI endpoint, String token) {
    private static final String PATH_PREFIX = "/api/mcp/stage-input/";
    private static final Pattern TOKEN = Pattern.compile("stage_[A-Za-z0-9_-]{43}");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Set<String> FIELDS = Set.of("endpoint", "token");

    public StageInputBridgeConfiguration {
        endpoint = validateEndpoint(endpoint);
        token = validateToken(token);
    }

    /**
     * 解析可选的调用参数。缺少桥参数表示本次调用不使用阶段输入。
     */
    public static Optional<StageInputBridgeConfiguration> optional(Object raw) {
        if (raw == null) {
            return Optional.empty();
        }
        if (!(raw instanceof Map<?, ?> value)) {
            throw invalid("stageInputBridge 必须是对象");
        }
        if (value.isEmpty()) {
            return Optional.empty();
        }
        Set<String> keys = new LinkedHashSet<>();
        for (Object key : value.keySet()) {
            if (!(key instanceof String name)) {
                throw invalid("stageInputBridge 字段名无效");
            }
            keys.add(name);
        }
        if (!FIELDS.equals(keys)) {
            throw invalid("stageInputBridge 只能包含 endpoint 和 token");
        }
        Object rawEndpoint = value.get("endpoint");
        Object rawToken = value.get("token");
        if (!(rawEndpoint instanceof String endpoint) || !(rawToken instanceof String token)) {
            throw invalid("stageInputBridge 的 endpoint 和 token 必须是字符串");
        }
        try {
            return Optional.of(new StageInputBridgeConfiguration(new URI(endpoint), token));
        } catch (URISyntaxException | IllegalArgumentException exception) {
            if (exception instanceof IllegalArgumentException invalid) {
                throw invalid(invalid.getMessage());
            }
            throw invalid("stageInputBridge endpoint 无效");
        }
    }

    /**
     * 要求调用参数包含完整的阶段输入桥配置。
     */
    public static StageInputBridgeConfiguration required(Object raw) {
        return optional(raw).orElseThrow(() -> invalid("缺少 stageInputBridge"));
    }

    /**
     * 返回不含令牌的诊断信息，供进程回执和日志使用。
     */
    public Map<String, Object> redactedMetadata() {
        return Map.of("endpoint", endpoint.toString(), "tokenConfigured", true);
    }

    @Override
    public String toString() {
        return "StageInputBridgeConfiguration[endpoint=" + endpoint + ", token=[redacted]]";
    }

    private static URI validateEndpoint(URI value) {
        if (value == null || !value.isAbsolute() || value.isOpaque()
                || !"http".equalsIgnoreCase(value.getScheme())
                || value.getUserInfo() != null || value.getQuery() != null || value.getFragment() != null
                || value.getPort() < 1 || value.getPort() > 65535
                || !isLoopback(value.getHost())) {
            throw invalid("stageInputBridge endpoint 必须是带端口的本机 HTTP 地址");
        }
        String path = value.getRawPath();
        if (path == null || !path.startsWith(PATH_PREFIX)) {
            throw invalid("stageInputBridge endpoint 路径无效");
        }
        String id = path.substring(PATH_PREFIX.length());
        if (!ID.matcher(id).matches()) {
            throw invalid("stageInputBridge endpoint 不是单次阶段输入地址");
        }
        return value;
    }

    private static boolean isLoopback(String host) {
        return Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(host == null ? "" : host.toLowerCase(Locale.ROOT));
    }

    private static String validateToken(String value) {
        if (value == null || !TOKEN.matcher(value).matches()) {
            throw invalid("stageInputBridge token 无效");
        }
        return value;
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message == null || message.isBlank() ? "stageInputBridge 无效" : message);
    }
}
