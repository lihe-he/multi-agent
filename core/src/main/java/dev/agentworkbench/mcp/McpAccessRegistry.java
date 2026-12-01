package dev.agentworkbench.mcp;

import dev.agentworkbench.ApiException;
import dev.agentworkbench.publicsearch.QuerySubject;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import static dev.agentworkbench.Json.*;

/**
 * 外部 MCP 客户端使用项目限定的会话令牌，不能取得桌面管理权限。
 */
@Component
public class McpAccessRegistry implements dev.agentworkbench.publicsearch.QueryAuthorityResolver.GrantFacts {
    private final Map<String, Grant> grants = new ConcurrentHashMap<>();

    public Map<String, Object> issue(String projectId) {
        if (grants.size() >= 256) { throw new ApiException(409, "MCP 会话授权已达 256 项，请撤销不再使用的令牌"); }
        byte[] entropy = new byte[32]; new SecureRandom().nextBytes(entropy);
        String token = "mcp_" + Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
        Grant grant = new Grant(id(), projectId, digest(token), now());
        grants.put(grant.id(), grant);
        Map<String, Object> result = visible(grant); result.put("token", token); return result;
    }

    public List<Map<String, Object>> list() { return grants.values().stream().map(this::visible).toList(); }

    public void revoke(String id) {
        if (grants.remove(id) == null) { throw new ApiException(404, "MCP 会话授权不存在或已过期"); }
    }

    public boolean permits(String authorization, String requestPath, String method) {
        if (authorization == null || !authorization.startsWith("Bearer mcp_") || !Set.of("GET", "POST").contains(method)) { return false; }
        Grant grant = find(authorization);
        return grant != null && requestPath.equals("/api/mcp/rpc/" + grant.projectId());
    }

    /**
     * 返回已验证的项目主体；未知、撤销或重启后的 MCP 令牌不产生主体。
     */
    public QuerySubject subject(String authorization) {
        Grant grant = find(authorization);
        return grant == null ? null : QuerySubject.projectGrant(grant.projectId(), grant.id());
    }

    /**
     * 返回当前 grant 绑定的项目；撤销或未知 grant 不产生授权事实。
     */
    @Override
    public String projectId(String grantId) {
        if (grantId == null || grantId.isBlank()) throw new ApiException(409, "MCP 项目授权不存在或已撤销");
        return grants.values().stream().filter(grant -> grant.id().equals(grantId)).map(Grant::projectId).findFirst()
            .orElseThrow(() -> new ApiException(409, "MCP 项目授权不存在或已撤销"));
    }

    private Map<String, Object> visible(Grant grant) { return obj("id", grant.id(), "projectId", grant.projectId(), "endpoint", "/api/mcp/rpc/" + grant.projectId(), "createdAt", grant.createdAt(), "scope", "PROJECT_READ_ONLY", "credentialStorage", "SESSION_ONLY"); }

    private Grant find(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer mcp_")) return null;
        byte[] actual = digest(authorization.substring("Bearer ".length()));
        return grants.values().stream().filter(grant -> MessageDigest.isEqual(grant.tokenHash(), actual)).findFirst().orElse(null);
    }

    private byte[] digest(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); }
        catch (java.security.NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }

    private record Grant(String id, String projectId, byte[] tokenHash, String createdAt) { }
}
