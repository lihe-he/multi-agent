package dev.agentworkbench.publicsearch;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 查询入口的已解析主体；它只能由宿主认证或 authority resolver 创建。
 */
public final class QuerySubject {
    public static final String REQUEST_ATTRIBUTE = QuerySubject.class.getName();

    public enum Kind { LOCAL_OWNER, PROJECT_USER, TASK_USER, PROJECT_GRANT }

    private final Kind kind;
    private final Map<String, Object> fields;
    private final TaskQueryPolicy taskPolicy;

    private QuerySubject(Kind kind, Map<String, Object> fields, TaskQueryPolicy taskPolicy) {
        this.kind = Objects.requireNonNull(kind);
        this.fields = QueryAuthorityJson.freeze(fields);
        this.taskPolicy = taskPolicy;
    }

    public static QuerySubject localOwner() {
        return new QuerySubject(Kind.LOCAL_OWNER, Map.of("kind", Kind.LOCAL_OWNER.name()), null);
    }

    public static QuerySubject projectGrant(String projectId, String grantId) {
        return new QuerySubject(Kind.PROJECT_GRANT, Map.of("kind", Kind.PROJECT_GRANT.name(), "projectId", QueryAuthorityJson.id(projectId, "projectId"),
            "grantId", QueryAuthorityJson.id(grantId, "grantId")), null);
    }

    public Kind kind() { return kind; }
    public String projectId() { return optional("projectId"); }
    public String taskId() { return optional("taskId"); }
    public String grantId() { return optional("grantId"); }
    public String projectIdentityDigest() { return optional("projectIdentityDigest"); }
    public int bindingVersion() { return optionalVersion("bindingVersion"); }
    public int nodeVersion() { return optionalVersion("nodeVersion"); }
    public int authorizationVersion() { return optionalVersion("authorizationVersion"); }
    public int contractVersion() { return optionalVersion("contractVersion"); }
    public String contractId() { return optional("contractId"); }
    public String workspaceVersion() { return optional("workspaceVersion"); }
    public String workspaceIdentityDigest() { return optional("workspaceIdentityDigest"); }
    public String bindingId() { return optional("bindingId"); }
    public String nodeId() { return optional("nodeId"); }
    public String sourcePath() { return optional("sourcePath"); }
    public String scopeDigest() { return optional("scopeDigest"); }
    public Map<String, Object> asMap() { return fields; }
    /**
     * 返回完整已解析授权投影的稳定摘要；账本 CAS 与读取归属都以它为准。
     */
    public String authorityDigest() { return QueryAuthorityJson.digest(fields); }

    /**
     * 任务用户查询携带可执行的冻结范围；未解析令牌主体不能据此读取文件。
     */
    public boolean permits(String relativePath) {
        if (kind == Kind.TASK_USER) return taskPolicy != null && taskPolicy.permits(relativePath);
        return kind == Kind.PROJECT_USER && fields.containsKey("projectIdentityDigest");
    }

    /**
     * 祖先遍历不扩张正文权限；未解析令牌和 grant 不能直接访问本地来源。
     */
    public boolean mayDescend(String relativeDirectory) {
        if (kind == Kind.TASK_USER) return taskPolicy != null && taskPolicy.mayDescend(relativeDirectory);
        return kind == Kind.PROJECT_USER && fields.containsKey("projectIdentityDigest") && QueryPathScope.relative(relativeDirectory, true);
    }

    /**
     * 仅投影已解析主体的冻结范围；调用方仍须在捕获与发布边界重验当前授权。
     */
    public TextSnapshotCapture.Scope captureScope() {
        if (kind == Kind.TASK_USER && taskPolicy != null) return taskPolicy;
        if (kind != Kind.PROJECT_USER || !fields.containsKey("projectIdentityDigest")) throw QueryAuthorityJson.denied("查询主体尚未解析为本地读取范围");
        String digest = QueryAuthorityJson.digest(Map.of("policyVersion", "PROJECT_USER_READ_SEARCH_V1", "readScope", "**", "searchScope", "**"));
        return new TextSnapshotCapture.Scope() {
            @Override public String digest() { return digest; }
            @Override public boolean permits(String path) { return QueryPathScope.relative(path, false); }
            @Override public boolean mayDescend(String directory) { return QueryPathScope.relative(directory, true); }
        };
    }

    /**
     * 仅由 QueryAuthorityResolver 使用，字段来自存储重解算事实而不是 HTTP DTO。
     */
    static QuerySubject resolvedProject(String projectId, String projectIdentityDigest, String bindingId, int bindingVersion,
                                        String nodeId, int nodeVersion, String sourcePath) {
        return new QuerySubject(Kind.PROJECT_USER, projectFields(Kind.PROJECT_USER, projectId, projectIdentityDigest, bindingId,
            bindingVersion, nodeId, nodeVersion, sourcePath), null);
    }

    /**
     * 任务查询使用当前任务执行版本和独立 scope 摘要。
     */
    static QuerySubject resolvedTask(String projectId, String taskId, String projectIdentityDigest, String bindingId,
                                     int bindingVersion, String nodeId, int nodeVersion, String sourcePath,
                                     String workspaceVersion, String workspaceIdentityDigest, TaskQueryPolicy policy) {
        Map<String, Object> fields = projectFields(Kind.TASK_USER, projectId, projectIdentityDigest, bindingId, bindingVersion,
            nodeId, nodeVersion, sourcePath);
        fields.put("taskId", QueryAuthorityJson.id(taskId, "taskId"));
        fields.put("authorizationVersion", policy.authorizationVersion()); fields.put("contractId", policy.contractId()); fields.put("contractVersion", policy.contractVersion());
        fields.put("workspaceVersion", QueryAuthorityJson.hash(workspaceVersion, "workspaceVersion"));
        fields.put("workspaceIdentityDigest", QueryAuthorityJson.hash(workspaceIdentityDigest, "workspaceIdentityDigest"));
        fields.put("scopeDigest", policy.scopeDigest()); fields.put("queryPermissions", policy.asMap());
        return new QuerySubject(Kind.TASK_USER, fields, policy);
    }

    static QuerySubject resolvedGrant(String grantId, QuerySubject project) {
        Map<String, Object> fields = new LinkedHashMap<>(project.asMap());
        fields.put("kind", Kind.PROJECT_GRANT.name()); fields.put("grantId", QueryAuthorityJson.id(grantId, "grantId"));
        fields.remove("sourcePath");
        return new QuerySubject(Kind.PROJECT_GRANT, fields, null);
    }

    private static Map<String, Object> projectFields(Kind kind, String projectId, String projectDigest, String bindingId,
                                                    int bindingVersion, String nodeId, int nodeVersion, String sourcePath) {
        if (bindingVersion < 1 || nodeVersion < 1 || sourcePath == null || !Path.of(sourcePath).isAbsolute()) throw QueryAuthorityJson.denied("查询主体目录或版本无效");
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("kind", kind.name()); fields.put("projectId", QueryAuthorityJson.id(projectId, "projectId"));
        fields.put("projectIdentityDigest", QueryAuthorityJson.hash(projectDigest, "projectIdentityDigest"));
        fields.put("bindingId", QueryAuthorityJson.id(bindingId, "bindingId")); fields.put("bindingVersion", bindingVersion);
        fields.put("nodeId", QueryAuthorityJson.id(nodeId, "nodeId")); fields.put("nodeVersion", nodeVersion);
        fields.put("sourcePath", Path.of(sourcePath).normalize().toString());
        return fields;
    }

    @Override public boolean equals(Object other) { return other instanceof QuerySubject subject && fields.equals(subject.fields); }
    @Override public int hashCode() { return fields.hashCode(); }
    @Override public String toString() { return fields.toString(); }

    private String optional(String field) { return Objects.toString(fields.get(field), ""); }
    private int optionalVersion(String field) { return fields.containsKey(field) ? QueryAuthorityJson.version(fields, field) : 0; }
}
