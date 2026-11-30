package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ApiException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.bool;

/**
 * 从当前服务端事实重解算项目或任务查询主体；不接受客户端提交的路径、快照或摘要作为授权。
 */
public final class QueryAuthorityResolver {
    public interface Facts {
        Map<String, Object> project(String projectId);
        Map<String, Object> task(String taskId);
        Map<String, Object> binding(String bindingId);
        Map<String, Object> node(String nodeId);
    }

    public interface GrantFacts {
        String projectId(String grantId);
    }

    @FunctionalInterface
    public interface DirectoryVerifier {
        String verify(String path);
    }

    private final Facts facts;
    private final DirectoryVerifier directories;

    public QueryAuthorityResolver(Facts facts) {
        this(facts, QueryAuthorityResolver::canonicalDirectory);
    }

    public QueryAuthorityResolver(Facts facts, DirectoryVerifier directories) {
        this.facts = Objects.requireNonNull(facts, "facts");
        this.directories = Objects.requireNonNull(directories, "directories");
    }

    public QuerySubject resolveProjectUser(String projectId) {
        requireId(projectId, "projectId");
        Map<String, Object> project = required(facts.project(projectId), "project");
        equal(projectId, str(project, "id"), "项目身份已变化");
        Map<String, Object> binding = binding(project);
        Map<String, Object> node = node(binding);
        String sourcePath = verifiedPath(str(binding, "path"));
        return QuerySubject.resolvedProject(projectId, version(project, "project"), str(binding, "id"), version(binding, "binding"),
                str(node, "id"), version(node, "node"), sourcePath);
    }

    public QuerySubject resolveTaskUser(String taskId) {
        requireId(taskId, "taskId");
        Map<String, Object> task = required(facts.task(taskId), "task");
        equal(taskId, str(task, "id"), "任务身份已变化");
        String projectId = requiredId(str(task, "projectId"), "task.projectId");
        QuerySubject project = resolveProjectUser(projectId);
        Map<String, Object> execution = map(task, "execution");
        if (execution.isEmpty()) throw new ApiException(409, "任务尚未建立可查询的执行授权");
        String bindingId = requiredId(str(execution, "repositoryBindingId"), "execution.repositoryBindingId");
        String nodeId = requiredId(str(execution, "executionNodeId"), "execution.executionNodeId");
        Map<String, Object> binding = required(facts.binding(bindingId), "repositoryBinding");
        Map<String, Object> node = required(facts.node(nodeId), "executionNode");
        equal(projectId, str(binding, "projectId"), "任务绑定不属于项目");
        equal(nodeId, str(binding, "executionNodeId"), "任务节点与绑定不一致");
        requireEnabled(binding, "仓库绑定"); requireEnabled(node, "执行节点");
        int bindingVersion = version(binding, "binding");
        int nodeVersion = version(node, "node");
        if (num(execution, "bindingVersion", -1) != bindingVersion || num(execution, "nodeVersion", -1) != nodeVersion) {
            throw new ApiException(409, "任务执行授权版本已变化，请重新确认");
        }
        String sourcePath = verifiedPath(str(binding, "path"));
        equal(sourcePath, verifiedPath(str(execution, "sourcePath")), "任务工作目录与绑定不一致");
        String scopeDigest = str(execution, "scopeDigest");
        if (!scopeDigest.matches("[0-9a-fA-F]{64}")) throw new ApiException(409, "任务查询范围摘要缺失或无效");
        return QuerySubject.resolvedTask(projectId, taskId, project.projectVersion(), version(task, "task"), bindingId,
                bindingVersion, nodeId, nodeVersion, sourcePath, scopeDigest);
    }

    public QuerySubject resolveProjectGrant(String grantId, GrantFacts grants) {
        requireId(grantId, "grantId");
        Objects.requireNonNull(grants, "grants");
        String projectId = requiredId(grants.projectId(grantId), "grant.projectId");
        // Resolve the project to ensure the grant cannot outlive a removed/disabled project.
        QuerySubject project = resolveProjectUser(projectId);
        return QuerySubject.projectGrant(projectId, grantId, project.projectVersion(), project.bindingVersion(),
                project.nodeVersion(), project.bindingId(), project.nodeId());
    }

    /**
     * HTTP 与 MCP 输入只允许这两个公开主体；ROOT_STAGE claim 保持内部 SOURCE 入口。
     */
    public QuerySubject resolve(String kind, String projectId, String taskId, String grantId, GrantFacts grants) {
        if ("PROJECT_USER".equals(kind)) return resolveProjectUser(projectId);
        if ("TASK_USER".equals(kind)) return resolveTaskUser(taskId);
        if ("PROJECT_GRANT".equals(kind)) return resolveProjectGrant(grantId, grants);
        if ("ROOT_STAGE".equals(kind)) throw new ApiException(403, "ROOT_STAGE 只能由核心内部入口使用");
        throw new ApiException(400, "查询主体类型无效");
    }

    public QuerySubject requireCurrent(QuerySubject subject) {
        Objects.requireNonNull(subject, "subject");
        return switch (subject.kind()) {
            case PROJECT_USER -> same(subject, resolveProjectUser(subject.projectId()));
            case TASK_USER -> same(subject, resolveTaskUser(subject.taskId()));
            case PROJECT_GRANT -> throw new ApiException(409, "MCP 项目主体必须重新验证授权");
            case LOCAL_OWNER -> subject;
        };
    }

    public QuerySubject requireCurrent(QuerySubject subject, GrantFacts grants) {
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(grants, "grants");
        if (subject.kind() != QuerySubject.Kind.PROJECT_GRANT) return requireCurrent(subject);
        return same(subject, resolveProjectGrant(subject.grantId(), grants));
    }

    private QuerySubject same(QuerySubject expected, QuerySubject actual) {
        if (!expected.equals(actual)) throw new ApiException(409, "查询授权版本已变化，请重新查询");
        return actual;
    }

    private Map<String, Object> binding(Map<String, Object> project) {
        String id = requiredId(str(project, "repositoryBindingId"), "project.repositoryBindingId");
        Map<String, Object> binding = required(facts.binding(id), "repositoryBinding");
        equal(str(project, "id"), str(binding, "projectId"), "项目绑定不属于当前项目");
        requireEnabled(binding, "仓库绑定");
        return binding;
    }

    private Map<String, Object> node(Map<String, Object> binding) {
        String id = requiredId(str(binding, "executionNodeId"), "binding.executionNodeId");
        Map<String, Object> node = required(facts.node(id), "executionNode");
        requireEnabled(node, "执行节点");
        return node;
    }

    private String verifiedPath(String path) {
        if (path == null || path.isBlank()) throw new ApiException(409, "查询工作目录缺失");
        return directories.verify(path);
    }

    private static String canonicalDirectory(String path) {
        try {
            Path actual = Path.of(path).toRealPath();
            if (!Files.isDirectory(actual)) throw new ApiException(409, "查询工作目录不是目录");
            return actual.toString();
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new ApiException(409, "查询工作目录无法解析");
        }
    }

    private static Map<String, Object> required(Map<String, Object> value, String kind) {
        if (value == null || value.isEmpty()) throw new ApiException(404, "查询授权记录不存在：" + kind);
        return value;
    }

    private static int version(Map<String, Object> value, String kind) {
        int result = num(value, "version", 1);
        if (result < 1) throw new ApiException(409, kind + "版本无效");
        return result;
    }

    private static void requireEnabled(Map<String, Object> value, String kind) {
        if (!bool(value, "enabled", false)) throw new ApiException(409, kind + "已停用");
    }

    private static void equal(String expected, String actual, String message) {
        if (!Objects.equals(expected, actual)) throw new ApiException(403, message);
    }

    private static String requiredId(String value, String field) {
        requireId(value, field);
        return value;
    }

    private static void requireId(String value, String field) {
        if (value == null || value.isBlank() || value.length() > 160 || value.contains("/") || value.contains("\\") || value.contains("..")) {
            throw new ApiException(400, field + " 无效");
        }
    }
}
