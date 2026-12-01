package dev.agentworkbench.publicsearch;

import dev.agentworkbench.AgentPermissions;
import dev.agentworkbench.ApiException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.publicsearch.QueryAuthorityJson.denied;

/**
 * 任务用户查询采用完成约定内的独立只读策略，不借用 AgentRun 或 ROOT_STAGE 权限。
 */
public final class TaskQueryPolicy implements TextSnapshotCapture.Scope {
    public static final String POLICY_VERSION = "TASK_USER_CONTRACT_SCOPE_V1";
    private final Map<String, Object> fields;
    private final String scopeDigest;

    private TaskQueryPolicy(Map<String, Object> fields) {
        this.fields = QueryAuthorityJson.freeze(fields);
        scopeDigest = QueryAuthorityJson.digest(obj("capabilities", fields.get("capabilities"), "readScopeLayers", fields.get("readScopeLayers"), "searchScopeLayers", fields.get("searchScopeLayers")));
    }

    /**
     * 创建和执行重新授权时仅由宿主调用；不读取客户端提交的 queryPermissions。
     */
    public static Map<String, Object> snapshot(Map<String, Object> contract, int authorizationVersion) {
        if (authorizationVersion < 1) throw denied("任务查询执行授权版本无效");
        String contractId = QueryAuthorityJson.id(contract, "id");
        int contractVersion = QueryAuthorityJson.version(contract, "version");
        List<String> capabilities;
        try { capabilities = AgentPermissions.capabilities(contract.get("permissions")).stream().filter(Set.of("read", "search")::contains).toList(); }
        catch (ApiException exception) { throw denied("任务查询完成约定能力无效"); }
        List<String> scope = scope(contract.get("scope"));
        return QueryAuthorityJson.freeze(obj("protocolVersion", 1, "actorKind", "TASK_USER", "policyVersion", POLICY_VERSION,
            "authorizationVersion", authorizationVersion, "contractId", contractId, "contractVersion", contractVersion,
            "capabilities", capabilities, "readScopeLayers", List.of(scope), "searchScopeLayers", List.of(scope)));
    }

    /**
     * 每次从当前完成约定重算并核对冻结策略；旧任务缺少显式字段时拒绝。
     */
    public static TaskQueryPolicy resolve(Map<String, Object> contract, Map<String, Object> execution) {
        if (!Boolean.TRUE.equals(contract.get("confirmed"))) throw denied("任务完成约定尚未确认");
        int authorizationVersion = QueryAuthorityJson.version(execution, "version");
        Map<String, Object> expected = snapshot(contract, authorizationVersion);
        Map<String, Object> saved = QueryAuthorityJson.object(execution.get("queryPermissions"), "execution.queryPermissions");
        if (!QueryAuthorityJson.canonical(expected).equals(QueryAuthorityJson.canonical(saved))) throw denied("任务查询策略已变化或缺少冻结事实，请重新授权");
        if (!((List<?>) expected.get("capabilities")).containsAll(List.of("read", "search"))) throw denied("任务查询缺少 read/search 能力");
        return new TaskQueryPolicy(expected);
    }

    public Map<String, Object> asMap() { return fields; }
    public String scopeDigest() { return scopeDigest; }
    @Override public String digest() { return scopeDigest; }
    public int authorizationVersion() { return QueryAuthorityJson.version(fields, "authorizationVersion"); }
    public int contractVersion() { return QueryAuthorityJson.version(fields, "contractVersion"); }
    public String contractId() { return QueryAuthorityJson.id(fields, "contractId"); }

    /**
     * 层内为并集，read/search 各层和完成约定范围共同取交集。
     */
    public boolean permits(String relativePath) {
        if (!QueryPathScope.relative(relativePath, false)) return false;
        try {
            QueryAuthorityJson.unicode(relativePath);
            if (relativePath.codePoints().anyMatch(Character::isISOControl)) return false;
            return AgentPermissions.permits(fields, "read", relativePath) && AgentPermissions.permits(fields, "search", relativePath);
        } catch (RuntimeException exception) { return false; }
    }

    /**
     * 只允许可能通向授权文件的祖先；不能用此结果读取文件正文或披露路径。
     */
    @Override
    public boolean mayDescend(String relativeDirectory) {
        return QueryPathScope.mayDescend(AgentPermissions.layers(fields, "read"), relativeDirectory)
            && QueryPathScope.mayDescend(AgentPermissions.layers(fields, "search"), relativeDirectory);
    }

    private static List<String> scope(Object value) {
        if (!(value instanceof List<?> list) || list.isEmpty() || list.size() > 100 || list.stream().anyMatch(item -> !(item instanceof String))) throw denied("任务查询缺少显式范围");
        List<String> checked = new ArrayList<>();
        for (Object raw : list) {
            String pattern = (String) raw; QueryAuthorityJson.unicode(pattern);
            if (pattern.codePoints().anyMatch(Character::isISOControl)) throw denied("任务查询范围包含控制字符");
            checked.add(pattern);
        }
        try { return AgentPermissions.scope(checked).stream().distinct().sorted().toList(); }
        catch (ApiException exception) { throw denied("任务查询范围无效"); }
    }
}
