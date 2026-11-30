package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ApiException;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.nio.file.Path;

import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.*;

class QueryAuthorityResolverTest {
    private static final String SCOPE = "a".repeat(64);
    private static final String SOURCE = Path.of("query-fixture").toAbsolutePath().normalize().toString();

    @Test
    void resolvesProjectFromCurrentBindingAndNodeFacts() {
        Fixture fixture = new Fixture();
        QuerySubject subject = fixture.resolver().resolveProjectUser("project-a");
        assertEquals(QuerySubject.Kind.PROJECT_USER, subject.kind());
        assertEquals("project-a", subject.projectId());
        assertEquals("binding-a", subject.bindingId());
        assertEquals("node-a", subject.nodeId());
        assertEquals(SOURCE, subject.sourcePath());
    }

    @Test
    void taskSubjectRequiresCurrentExecutionVersionsAndScope() {
        Fixture fixture = new Fixture();
        QuerySubject subject = fixture.resolver().resolveTaskUser("task-a");
        assertEquals(QuerySubject.Kind.TASK_USER, subject.kind());
        assertEquals("task-a", subject.taskId());
        assertEquals(SCOPE, subject.scopeDigest());
        fixture.execution.put("bindingVersion", 2);
        assertEquals(409, assertThrows(ApiException.class, () -> fixture.resolver().resolveTaskUser("task-a")).status());
    }

    @Test
    void rejectsCrossProjectBindingDisabledNodeAndRootStage() {
        Fixture fixture = new Fixture();
        fixture.binding.put("projectId", "project-b");
        assertEquals(403, assertThrows(ApiException.class, () -> fixture.resolver().resolveProjectUser("project-a")).status());
        fixture.binding.put("projectId", "project-a"); fixture.binding.put("enabled", false);
        assertEquals(409, assertThrows(ApiException.class, () -> fixture.resolver().resolveProjectUser("project-a")).status());
        fixture.binding.put("enabled", true); fixture.node.put("enabled", false);
        assertEquals(409, assertThrows(ApiException.class, () -> fixture.resolver().resolveProjectUser("project-a")).status());
        assertEquals(403, assertThrows(ApiException.class, () -> fixture.resolver().resolve("ROOT_STAGE", "project-a", "", "", null)).status());
    }

    @Test
    void mcpGrantResolvesOnlyProjectAndNeverTaskSubject() {
        Fixture fixture = new Fixture();
        QuerySubject subject = fixture.resolver().resolveProjectGrant("grant-a", grant -> "grant-a".equals(grant) ? "project-a" : "");
        assertEquals(QuerySubject.Kind.PROJECT_GRANT, subject.kind());
        assertEquals("project-a", subject.projectId());
        assertEquals(400, assertThrows(ApiException.class, () -> fixture.resolver().resolve("PROJECT_GRANT", "", "", "../grant", grant -> "project-a")).status());
        assertEquals(409, assertThrows(ApiException.class, () -> fixture.resolver().requireCurrent(subject)).status());
        fixture.binding.put("version", 2);
        assertEquals(409, assertThrows(ApiException.class, () -> fixture.resolver().requireCurrent(subject, grant -> "grant-a".equals(grant) ? "project-a" : "")).status());
        fixture.binding.put("version", 1);
        assertEquals(400, assertThrows(ApiException.class, () -> fixture.resolver().requireCurrent(subject, ignored -> "")).status());
    }

    @Test
    void requireCurrentDetectsChangedBindingVersion() {
        Fixture fixture = new Fixture();
        QuerySubject original = fixture.resolver().resolveProjectUser("project-a");
        assertEquals(original, fixture.resolver().requireCurrent(original));
        fixture.binding.put("version", 2);
        assertEquals(409, assertThrows(ApiException.class, () -> fixture.resolver().requireCurrent(original)).status());
    }

    private static final class Fixture {
        final Map<String, Object> project = obj("id", "project-a", "version", 3, "repositoryBindingId", "binding-a");
        final Map<String, Object> binding = obj("id", "binding-a", "projectId", "project-a", "executionNodeId", "node-a", "version", 1, "path", SOURCE, "enabled", true);
        final Map<String, Object> node = obj("id", "node-a", "version", 4, "enabled", true);
        final Map<String, Object> execution = obj("repositoryBindingId", "binding-a", "executionNodeId", "node-a", "bindingVersion", 1, "nodeVersion", 4, "sourcePath", SOURCE, "scopeDigest", SCOPE);
        final Map<String, Object> task = obj("id", "task-a", "projectId", "project-a", "version", 2, "execution", execution);

        QueryAuthorityResolver resolver() {
            return new QueryAuthorityResolver(new QueryAuthorityResolver.Facts() {
                @Override public Map<String, Object> project(String id) { return "project-a".equals(id) ? project : null; }
                @Override public Map<String, Object> task(String id) { return "task-a".equals(id) ? task : null; }
                @Override public Map<String, Object> binding(String id) { return "binding-a".equals(id) ? binding : null; }
                @Override public Map<String, Object> node(String id) { return "node-a".equals(id) ? node : null; }
            }, path -> path);
        }
    }
}
