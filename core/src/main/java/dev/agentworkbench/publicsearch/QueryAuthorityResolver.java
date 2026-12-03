package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ApiException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.publicsearch.QueryAuthorityJson.denied;

/**
 * 从当前服务端事实重解算项目或任务查询主体；不接受客户端提交的路径、快照或摘要作为授权。
 */
public final class QueryAuthorityResolver {
    public interface Facts {
        Map<String, Object> project(String projectId);
        Map<String, Object> task(String taskId);
        Map<String, Object> binding(String bindingId);
        Map<String, Object> node(String nodeId);

        /**
         * 生产适配器返回 ExecutionStore；数据库事实读取在该锁内，物理 I/O 在锁外。
         */
        default Object monitor() { return this; }
    }

    public interface GrantFacts { String projectId(String grantId); }

    @FunctionalInterface
    public interface DirectoryVerifier { String verify(String path); }

    @FunctionalInterface
    public interface TaskWorkspaceVerifier { Map<String, Object> verify(TaskWorkspace workspace); }

    public record TaskWorkspace(String taskId, String workspace, String sourcePath, Map<String, Object> taskFacts) {
        public TaskWorkspace { taskFacts = QueryAuthorityJson.freeze(taskFacts); }
    }

    private final Facts facts;
    private final DirectoryVerifier directories;
    private final TaskWorkspaceVerifier workspaces;

    public QueryAuthorityResolver(Facts facts) { this(facts, QueryAuthorityResolver::canonicalDirectory); }

    public QueryAuthorityResolver(Facts facts, DirectoryVerifier directories) {
        this(facts, directories, ignored -> { throw denied("任务查询未配置物理现场归属核验"); });
    }

    public QueryAuthorityResolver(Facts facts, DirectoryVerifier directories, TaskWorkspaceVerifier workspaces) {
        this.facts = Objects.requireNonNull(facts); this.directories = Objects.requireNonNull(directories); this.workspaces = Objects.requireNonNull(workspaces);
    }

    public QuerySubject resolveProjectUser(String projectId) {
        inputId(projectId, "projectId");
        ProjectState before;
        synchronized (facts.monitor()) { before = projectState(projectId, ""); }
        String path = verifiedPath(QueryAuthorityJson.text(before.binding(), "path"));
        synchronized (facts.monitor()) {
            if (!before.equals(projectState(projectId, ""))) throw denied("查询项目授权在目录核验期间已变化");
        }
        return QuerySubject.resolvedProject(projectId, before.projectDigest(), QueryAuthorityJson.id(before.binding(), "id"),
            QueryAuthorityJson.version(before.binding(), "version"), QueryAuthorityJson.id(before.node(), "id"), QueryAuthorityJson.version(before.node(), "version"), path);
    }

    public QuerySubject resolveTaskUser(String taskId) {
        inputId(taskId, "taskId");
        TaskState before;
        synchronized (facts.monitor()) { before = taskState(taskId); }
        String source = verifiedPath(QueryAuthorityJson.text(before.project().binding(), "path"));
        equal(source, verifiedPath(QueryAuthorityJson.text(before.execution(), "sourcePath")), "任务源目录与仓库绑定不一致");
        Map<String, Object> identity = QueryAuthorityJson.freeze(workspaces.verify(new TaskWorkspace(taskId,
            QueryAuthorityJson.text(before.task(), "workspace"), source, before.task())));
        equal(taskId, QueryAuthorityJson.id(identity, "taskId"), "任务物理归属身份不一致");
        equal(source, QueryAuthorityJson.text(identity, "sourcePath"), "任务物理源目录不一致");
        String workspace = QueryAuthorityJson.text(identity, "path");
        equal(QueryAuthorityJson.text(before.task(), "workspace"), workspace, "任务现场解析目标已变化");
        synchronized (facts.monitor()) {
            if (!before.equals(taskState(taskId))) throw denied("任务查询授权在现场核验期间已变化");
        }
        return QuerySubject.resolvedTask(QueryAuthorityJson.id(before.task(), "projectId"), taskId, before.project().projectDigest(),
            QueryAuthorityJson.id(before.project().binding(), "id"), QueryAuthorityJson.version(before.project().binding(), "version"),
            QueryAuthorityJson.id(before.project().node(), "id"), QueryAuthorityJson.version(before.project().node(), "version"), workspace,
            QueryAuthorityJson.text(before.task(), "version"), QueryAuthorityJson.digest(identity), before.policy());
    }

    public QuerySubject resolveProjectGrant(String grantId, GrantFacts grants) {
        inputId(grantId, "grantId"); Objects.requireNonNull(grants);
        String projectId = grants.projectId(grantId);
        QuerySubject project = resolveProjectUser(inputId(projectId, "grant.projectId"));
        // Resolve the project to ensure the grant cannot outlive a removed/disabled project.
        if (!projectId.equals(grants.projectId(grantId))) throw denied("MCP 项目授权在核验期间已变化");
        return QuerySubject.resolvedGrant(grantId, project);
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
        Objects.requireNonNull(subject);
        return switch (subject.kind()) {
            case PROJECT_USER -> same(subject, resolveProjectUser(subject.projectId()));
            case TASK_USER -> same(subject, resolveTaskUser(subject.taskId()));
            case PROJECT_GRANT -> throw denied("MCP 项目主体必须重新验证授权");
            case LOCAL_OWNER -> subject;
        };
    }

    /**
     * 在宿主事实锁内复核持久授权事实，并在同一临界区执行只访问数据库的动作。
     * 物理目录核验须先由 requireCurrent 在锁外完成；本方法不读取文件系统。
     */
    public <T> T withCurrentFacts(QuerySubject subject, Supplier<T> action) {
        Objects.requireNonNull(subject); Objects.requireNonNull(action);
        synchronized (facts.monitor()) {
            requireCurrentFactsLocked(subject);
            return action.get();
        }
    }

    /**
     * 在宿主事实锁内复核项目限定 MCP 主体；令牌本身由调用方提供当前 grant 映射。
     * 该路径只读取数据库事实，不把 grant 主体升级为可直接读文件的本地主体。
     */
    public <T> T withCurrentGrantFacts(QuerySubject subject, GrantFacts grants, Supplier<T> action) {
        Objects.requireNonNull(subject); Objects.requireNonNull(grants); Objects.requireNonNull(action);
        synchronized (facts.monitor()) {
            requireCurrentGrantFactsLocked(subject, grants);
            return action.get();
        }
    }

    private void requireCurrentGrantFactsLocked(QuerySubject subject, GrantFacts grants) {
        if (subject.kind() != QuerySubject.Kind.PROJECT_GRANT) throw denied("当前查询主体不是项目授权");
        String projectId = grants.projectId(subject.grantId());
        if (!subject.projectId().equals(projectId)) throw denied("MCP 项目授权范围已变化");
        ProjectState current = projectState(projectId, "");
        QuerySubject expected = QuerySubject.resolvedGrant(subject.grantId(), QuerySubject.resolvedProject(projectId,
            current.projectDigest(), QueryAuthorityJson.id(current.binding(), "id"), QueryAuthorityJson.version(current.binding(), "version"),
            QueryAuthorityJson.id(current.node(), "id"), QueryAuthorityJson.version(current.node(), "version"), QueryAuthorityJson.text(current.binding(), "path")));
        same(subject, expected);
    }

    private void requireCurrentFactsLocked(QuerySubject subject) {
        if (subject.kind() == QuerySubject.Kind.TASK_USER) {
            TaskState current = taskState(subject.taskId());
            if (!samePath(QueryAuthorityJson.text(current.task(), "workspace"), subject.sourcePath())) {
                throw denied("任务查询现场绑定已变化");
            }
            QuerySubject expected = QuerySubject.resolvedTask(QueryAuthorityJson.id(current.task(), "projectId"),
                QueryAuthorityJson.id(current.task(), "id"), current.project().projectDigest(),
                QueryAuthorityJson.id(current.project().binding(), "id"), QueryAuthorityJson.version(current.project().binding(), "version"),
                QueryAuthorityJson.id(current.project().node(), "id"), QueryAuthorityJson.version(current.project().node(), "version"),
                subject.sourcePath(), QueryAuthorityJson.text(current.task(), "version"), subject.workspaceIdentityDigest(), current.policy());
            same(subject, expected);
            return;
        }
        if (subject.kind() != QuerySubject.Kind.PROJECT_USER) throw denied("当前查询主体不支持锁内授权复核");
        ProjectState current = projectState(subject.projectId(), "");
        if (!samePath(QueryAuthorityJson.text(current.binding(), "path"), subject.sourcePath())) throw denied("查询目录绑定已变化，请重新查询");
        same(subject, QuerySubject.resolvedProject(subject.projectId(), current.projectDigest(), QueryAuthorityJson.id(current.binding(), "id"),
            QueryAuthorityJson.version(current.binding(), "version"), QueryAuthorityJson.id(current.node(), "id"),
            QueryAuthorityJson.version(current.node(), "version"), subject.sourcePath()));
    }

    private static boolean samePath(String stored, String resolved) {
        try {
            Path expected = Path.of(stored);
            return expected.isAbsolute() && expected.normalize().equals(Path.of(resolved).normalize());
        } catch (java.nio.file.InvalidPathException exception) { return false; }
    }

    public QuerySubject requireCurrent(QuerySubject subject, GrantFacts grants) {
        Objects.requireNonNull(subject); Objects.requireNonNull(grants);
        return subject.kind() == QuerySubject.Kind.PROJECT_GRANT ? same(subject, resolveProjectGrant(subject.grantId(), grants)) : requireCurrent(subject);
    }

    private QuerySubject same(QuerySubject expected, QuerySubject actual) {
        if (!expected.equals(actual)) throw denied("查询授权版本已变化，请重新查询");
        return actual;
    }

    private TaskState taskState(String taskId) {
        Map<String, Object> stored = facts.task(taskId);
        if (stored == null || stored.isEmpty()) throw new ApiException(404, "查询授权记录不存在：task");
        Map<String, Object> selected = new LinkedHashMap<>();
        for (String field : java.util.List.of("id", "projectId", "workspace", "version", "baseline", "execution", "contract", "workspaceSelection", "workspaceOwnership", "policyVersion")) {
            if (stored.containsKey(field)) selected.put(field, stored.get(field));
        }
        Map<String, Object> task = QueryAuthorityJson.freeze(selected); equal(taskId, QueryAuthorityJson.id(task, "id"), "任务身份已变化");
        Map<String, Object> execution = QueryAuthorityJson.object(task.get("execution"), "execution");
        String bindingId = QueryAuthorityJson.id(execution, "repositoryBindingId");
        ProjectState project = projectState(QueryAuthorityJson.id(task, "projectId"), bindingId);
        equal(QueryAuthorityJson.id(execution, "executionNodeId"), QueryAuthorityJson.id(project.node(), "id"), "任务节点与绑定不一致");
        if (QueryAuthorityJson.version(execution, "bindingVersion") != QueryAuthorityJson.version(project.binding(), "version")
            || QueryAuthorityJson.version(execution, "nodeVersion") != QueryAuthorityJson.version(project.node(), "version")) throw denied("任务执行授权版本已变化，请重新确认");
        QueryAuthorityJson.text(task, "workspace"); QueryAuthorityJson.hash(QueryAuthorityJson.text(task, "version"), "task.version");
        Map<String, Object> contract = QueryAuthorityJson.object(task.get("contract"), "contract");
        TaskQueryPolicy policy = TaskQueryPolicy.resolve(contract, execution);
        return new TaskState(task, QueryAuthorityJson.freeze(execution), project, policy);
    }

    private ProjectState projectState(String projectId, String selectedBindingId) {
        Map<String, Object> project = required(facts.project(projectId), "project"); equal(projectId, QueryAuthorityJson.id(project, "id"), "项目身份已变化");
        if (project.containsKey("enabled")) enabled(project, "项目");
        String defaultBinding = QueryAuthorityJson.id(project, "repositoryBindingId");
        String bindingId = selectedBindingId.isEmpty() ? defaultBinding : selectedBindingId;
        Map<String, Object> binding = required(facts.binding(bindingId), "repositoryBinding"); equal(bindingId, QueryAuthorityJson.id(binding, "id"), "仓库绑定身份已变化");
        equal(projectId, QueryAuthorityJson.id(binding, "projectId"), "仓库绑定不属于项目"); enabled(binding, "仓库绑定");
        String nodeId = QueryAuthorityJson.id(binding, "executionNodeId");
        Map<String, Object> node = required(facts.node(nodeId), "executionNode"); equal(nodeId, QueryAuthorityJson.id(node, "id"), "执行节点身份已变化"); enabled(node, "执行节点");
        QueryAuthorityJson.version(binding, "version"); QueryAuthorityJson.version(node, "version");
        Map<String, Object> identity = obj("id", projectId, "path", QueryAuthorityJson.text(project, "path"), "repositoryBindingId", defaultBinding);
        for (String optional : java.util.List.of("executionNodeId", "createdAt", "authorityVersion", "version", "enabled")) if (project.containsKey(optional)) identity.put(optional, project.get(optional));
        // 正常心跳只更新 lastSeenAt，不改变查询授权；其余节点事实仍参与物理核验前后的比较。
        Map<String, Object> authorityNode = new LinkedHashMap<>(node); authorityNode.remove("lastSeenAt");
        return new ProjectState(QueryAuthorityJson.digest(identity), QueryAuthorityJson.freeze(binding), QueryAuthorityJson.freeze(authorityNode));
    }

    private String verifiedPath(String path) {
        if (path == null || path.isBlank() || !Path.of(path).isAbsolute()) throw denied("查询目录不是绝对路径");
        String result = directories.verify(path);
        if (result == null || result.isBlank() || !Path.of(result).isAbsolute()) throw denied("查询目录无法解析");
        if (!Path.of(path).normalize().equals(Path.of(result).normalize())) throw denied("查询目录解析目标已变化，请重新绑定");
        return result;
    }

    private static String canonicalDirectory(String path) {
        try {
            Path actual = Path.of(path).toRealPath();
            if (!Files.isDirectory(actual)) throw denied("查询工作目录不是目录");
            return actual.toString();
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw denied("查询工作目录无法解析"); }
    }

    private static Map<String, Object> required(Map<String, Object> value, String kind) {
        if (value == null || value.isEmpty()) throw new ApiException(404, "查询授权记录不存在：" + kind);
        return QueryAuthorityJson.freeze(value);
    }

    private static void enabled(Map<String, Object> value, String kind) { if (!Boolean.TRUE.equals(value.get("enabled"))) throw denied(kind + "已停用"); }
    private static void equal(String expected, String actual, String message) { if (!Objects.equals(expected, actual)) throw new ApiException(403, message); }
    private static String inputId(String value, String field) {
        try { return QueryAuthorityJson.id(value, field); }
        catch (ApiException exception) { throw new ApiException(400, field + " 无效"); }
    }

    private record ProjectState(String projectDigest, Map<String, Object> binding, Map<String, Object> node) { }
    private record TaskState(Map<String, Object> task, Map<String, Object> execution, ProjectState project, TaskQueryPolicy policy) {
        @Override public boolean equals(Object other) {
            return other instanceof TaskState value && task.equals(value.task) && execution.equals(value.execution) && project.equals(value.project)
                && policy.asMap().equals(value.policy.asMap());
        }
        @Override public int hashCode() { return Objects.hash(task, execution, project, policy.asMap()); }
    }
}
