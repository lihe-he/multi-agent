package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ExecutionStore;
import dev.agentworkbench.runtime.WorkspaceRuntime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/**
 * 查询宿主适配器共享原存储锁；物理核验不持有 SQLite 锁，也不派发 Worker 动作。
 */
public final class QueryAuthorities {
    private QueryAuthorities() { }

    public static QueryAuthorityResolver host(ExecutionStore store, WorkspaceRuntime runtime) {
        Objects.requireNonNull(store); Objects.requireNonNull(runtime);
        QueryAuthorityResolver.Facts facts = new QueryAuthorityResolver.Facts() {
            @Override public Map<String, Object> project(String id) { return store.find("project", id); }
            @Override public Map<String, Object> task(String id) { return store.find("task", id); }
            @Override public Map<String, Object> binding(String id) { return store.find("repositoryBinding", id); }
            @Override public Map<String, Object> node(String id) { return store.find("executionNode", id); }
            @Override public Object monitor() { return store; }
        };
        return new QueryAuthorityResolver(facts, path -> {
            try {
                Path actual = Path.of(path).toRealPath();
                if (!Files.isDirectory(actual)) throw QueryAuthorityJson.denied("查询目录不是目录");
                return actual.toString();
            } catch (java.io.IOException exception) { throw QueryAuthorityJson.denied("查询目录不可读取"); }
        }, new TaskQueryWorkspaceVerifier(store.directory(), runtime));
    }
}
