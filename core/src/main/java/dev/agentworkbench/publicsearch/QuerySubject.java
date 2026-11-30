package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ApiException;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 查询入口的已解析主体；它只能由宿主认证或 authority resolver 创建。
 */
public final class QuerySubject {
    public static final String REQUEST_ATTRIBUTE = QuerySubject.class.getName();

    public enum Kind {
        LOCAL_OWNER,
        PROJECT_USER,
        TASK_USER,
        PROJECT_GRANT
    }

    private final Kind kind;
    private final String projectId;
    private final String taskId;
    private final String grantId;
    private final int projectVersion;
    private final int taskVersion;
    private final int bindingVersion;
    private final int nodeVersion;
    private final String bindingId;
    private final String nodeId;
    private final String sourcePath;
    private final String scopeDigest;

    private QuerySubject(Kind kind, String projectId, String taskId, String grantId, int projectVersion, int taskVersion,
                         int bindingVersion, int nodeVersion, String bindingId, String nodeId, String sourcePath, String scopeDigest) {
        this.kind = Objects.requireNonNull(kind);
        this.projectId = checkedId(projectId, "projectId", kind == Kind.LOCAL_OWNER);
        this.taskId = checkedId(taskId, "taskId", kind != Kind.TASK_USER);
        this.grantId = checkedId(grantId, "grantId", kind != Kind.PROJECT_GRANT);
        this.projectVersion = positiveVersion(projectVersion, kind == Kind.LOCAL_OWNER || kind == Kind.PROJECT_GRANT);
        this.taskVersion = positiveVersion(taskVersion, kind != Kind.TASK_USER);
        this.bindingVersion = positiveVersion(bindingVersion, kind == Kind.LOCAL_OWNER || kind == Kind.PROJECT_GRANT);
        this.nodeVersion = positiveVersion(nodeVersion, kind == Kind.LOCAL_OWNER || kind == Kind.PROJECT_GRANT);
        this.bindingId = checkedId(bindingId, "bindingId", kind == Kind.LOCAL_OWNER || kind == Kind.PROJECT_GRANT);
        this.nodeId = checkedId(nodeId, "nodeId", kind == Kind.LOCAL_OWNER || kind == Kind.PROJECT_GRANT);
        this.sourcePath = checkedPath(sourcePath, kind == Kind.LOCAL_OWNER || kind == Kind.PROJECT_GRANT);
        this.scopeDigest = checkedDigest(scopeDigest, kind != Kind.TASK_USER);
    }

    public static QuerySubject localOwner() {
        return new QuerySubject(Kind.LOCAL_OWNER, "", "", "", 0, 0, 0, 0, "", "", "", "");
    }

    public static QuerySubject projectGrant(String projectId, String grantId) {
        return new QuerySubject(Kind.PROJECT_GRANT, projectId, "", grantId, 0, 0, 0, 0, "", "", "", "");
    }

    public static QuerySubject projectGrant(String projectId, String grantId, int projectVersion, int bindingVersion,
                                            int nodeVersion, String bindingId, String nodeId) {
        return new QuerySubject(Kind.PROJECT_GRANT, projectId, "", grantId, projectVersion, 0, bindingVersion,
                nodeVersion, bindingId, nodeId, "", "");
    }

    public Kind kind() { return kind; }
    public String projectId() { return projectId; }
    public String taskId() { return taskId; }
    public String grantId() { return grantId; }
    public int projectVersion() { return projectVersion; }
    public int taskVersion() { return taskVersion; }
    public int bindingVersion() { return bindingVersion; }
    public int nodeVersion() { return nodeVersion; }
    public String bindingId() { return bindingId; }
    public String nodeId() { return nodeId; }
    public String sourcePath() { return sourcePath; }
    public String scopeDigest() { return scopeDigest; }

    public Map<String, Object> asMap() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("kind", kind.name());
        if (!projectId.isBlank()) result.put("projectId", projectId);
        if (!taskId.isBlank()) result.put("taskId", taskId);
        if (!grantId.isBlank()) result.put("grantId", grantId);
        if (projectVersion > 0) result.put("projectVersion", projectVersion);
        if (taskVersion > 0) result.put("taskVersion", taskVersion);
        if (bindingVersion > 0) result.put("bindingVersion", bindingVersion);
        if (nodeVersion > 0) result.put("nodeVersion", nodeVersion);
        if (!bindingId.isBlank()) result.put("bindingId", bindingId);
        if (!nodeId.isBlank()) result.put("nodeId", nodeId);
        if (!sourcePath.isBlank()) result.put("sourcePath", sourcePath);
        if (!scopeDigest.isBlank()) result.put("scopeDigest", scopeDigest);
        return Map.copyOf(result);
    }

    /**
     * 仅由 QueryAuthorityResolver 使用，字段来自存储重解算事实而不是 HTTP DTO。
     */
    public static QuerySubject resolvedProject(String projectId, int projectVersion, String bindingId, int bindingVersion,
                                               String nodeId, int nodeVersion, String sourcePath) {
        return new QuerySubject(Kind.PROJECT_USER, projectId, "", "", projectVersion, 0, bindingVersion, nodeVersion,
                bindingId, nodeId, sourcePath, "");
    }

    /**
     * 任务查询使用当前任务执行版本和独立 scope 摘要。
     */
    public static QuerySubject resolvedTask(String projectId, String taskId, int projectVersion, int taskVersion,
                                            String bindingId, int bindingVersion, String nodeId, int nodeVersion,
                                            String sourcePath, String scopeDigest) {
        return new QuerySubject(Kind.TASK_USER, projectId, taskId, "", projectVersion, taskVersion, bindingVersion,
                nodeVersion, bindingId, nodeId, sourcePath, scopeDigest);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof QuerySubject subject && asMap().equals(subject.asMap());
    }

    @Override
    public int hashCode() { return asMap().hashCode(); }

    @Override
    public String toString() { return asMap().toString(); }

    private static String checkedId(String value, String field, boolean emptyAllowed) {
        if (value == null || value.length() > 160 || (!emptyAllowed && value.isBlank()) || value.indexOf('/') >= 0 || value.indexOf('\\') >= 0 || value.contains("..")) {
            throw new ApiException(400, field + " 主体标识无效");
        }
        return value;
    }

    private static int positiveVersion(int value, boolean emptyAllowed) {
        if (emptyAllowed && value == 0) return 0;
        if (value < 1) throw new ApiException(500, "主体版本无效");
        return value;
    }

    private static String checkedPath(String value, boolean emptyAllowed) {
        if (emptyAllowed && (value == null || value.isBlank())) return "";
        if (value == null || value.isBlank() || !Path.of(value).isAbsolute()) throw new ApiException(500, "主体工作目录不是绝对路径");
        return Path.of(value).normalize().toString();
    }

    private static String checkedDigest(String value, boolean emptyAllowed) {
        if (emptyAllowed && (value == null || value.isBlank())) return "";
        if (value == null || !value.matches("[0-9a-fA-F]{64}")) throw new ApiException(500, "主体范围摘要无效");
        return value.toLowerCase(java.util.Locale.ROOT);
    }
}
