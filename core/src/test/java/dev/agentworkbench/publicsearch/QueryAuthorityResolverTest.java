package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ApiException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.*;

class QueryAuthorityResolverTest {
    private static final String SOURCE = Path.of("query-fixture").toAbsolutePath().normalize().toString();
    private static final String WORKSPACE = Path.of("task-fixture").toAbsolutePath().normalize().toString();

    @Test
    void resolvesProjectFromCurrentBindingAndNodeFacts() {
        Fixture fixture = new Fixture(); QuerySubject subject = fixture.resolver().resolveProjectUser("project-a");
        assertEquals(QuerySubject.Kind.PROJECT_USER, subject.kind()); assertEquals("project-a", subject.projectId());
        assertEquals("binding-a", subject.bindingId()); assertEquals("node-a", subject.nodeId()); assertEquals(SOURCE, subject.sourcePath());
    }

    @Test
    void taskSubjectRequiresCurrentExecutionVersionsAndScope() {
        Fixture fixture = new Fixture(); QuerySubject subject = fixture.resolver().resolveTaskUser("task-a");
        assertEquals(QuerySubject.Kind.TASK_USER, subject.kind()); assertEquals("task-a", subject.taskId());
        assertEquals(TaskQueryPolicy.resolve(fixture.contract, fixture.execution).scopeDigest(), subject.scopeDigest());
        fixture.execution.put("bindingVersion", 2); assert409(() -> fixture.resolver().resolveTaskUser("task-a"));
    }

    @Test
    void rejectsCrossProjectBindingDisabledNodeAndRootStage() {
        Fixture fixture = new Fixture(); fixture.binding.put("projectId", "project-b"); assert403(() -> fixture.resolver().resolveProjectUser("project-a"));
        fixture.binding.put("projectId", "project-a"); fixture.binding.put("enabled", false); assert409(() -> fixture.resolver().resolveProjectUser("project-a"));
        fixture.binding.put("enabled", true); fixture.node.put("enabled", false); assert409(() -> fixture.resolver().resolveProjectUser("project-a"));
        assert403(() -> fixture.resolver().resolve("ROOT_STAGE", "project-a", "", "", null));
    }

    @Test
    void mcpGrantResolvesOnlyProjectAndNeverTaskSubject() {
        Fixture fixture = new Fixture(); QuerySubject subject = fixture.resolver().resolveProjectGrant("grant-a", grant -> "grant-a".equals(grant) ? "project-a" : "");
        assertEquals(QuerySubject.Kind.PROJECT_GRANT, subject.kind()); assertEquals("project-a", subject.projectId());
        assertEquals(400, assertThrows(ApiException.class, () -> fixture.resolver().resolve("PROJECT_GRANT", "", "", "../grant", grant -> "project-a")).status());
        assert409(() -> fixture.resolver().requireCurrent(subject)); fixture.binding.put("version", 2);
        assert409(() -> fixture.resolver().requireCurrent(subject, grant -> "grant-a".equals(grant) ? "project-a" : ""));
        fixture.binding.put("version", 1); assertEquals(400, assertThrows(ApiException.class, () -> fixture.resolver().requireCurrent(subject, ignored -> "")).status());
    }

    @Test
    void requireCurrentDetectsChangedBindingVersion() {
        Fixture fixture = new Fixture(); QuerySubject original = fixture.resolver().resolveProjectUser("project-a");
        assertEquals(original, fixture.resolver().requireCurrent(original)); fixture.binding.put("version", 2); assert409(() -> fixture.resolver().requireCurrent(original));
    }

    @Test
    void projectUsesCurrentBindingAndIdentityDigestWithoutInventedVersion() {
        Fixture fixture = new Fixture(); QuerySubject subject = fixture.resolver().resolveProjectUser("project-a");
        assertEquals(QuerySubject.Kind.PROJECT_USER, subject.kind()); assertEquals(SOURCE, subject.sourcePath());
        assertFalse(subject.asMap().containsKey("projectVersion")); assertEquals(64, subject.projectIdentityDigest().length());
        assertEquals(subject, fixture.resolver().requireCurrent(subject)); fixture.project.put("path", SOURCE + "-changed"); assert409(() -> fixture.resolver().requireCurrent(subject));
    }

    @Test
    void projectAndGrantRejectDirectoryRedirectionBeforeIssuingAuthority() {
        Fixture fixture = new Fixture();
        String outside = Path.of("outside-query-fixture").toAbsolutePath().normalize().toString();
        QueryAuthorityResolver redirected = new QueryAuthorityResolver(fixture, ignored -> outside, fixture.physical);
        assert409(() -> redirected.resolveProjectUser("project-a"));
        assert409(() -> redirected.resolveProjectGrant("grant-a", ignored -> "project-a"));
        assert409(() -> redirected.resolveTaskUser("task-a"));
    }

    @Test
    void taskResolvesActualWorkspaceAndSeparatesVersions() {
        Fixture fixture = new Fixture(); QuerySubject subject = fixture.resolver().resolveTaskUser("task-a");
        assertEquals(QuerySubject.Kind.TASK_USER, subject.kind()); assertEquals(WORKSPACE, subject.sourcePath());
        assertEquals("a".repeat(64), subject.workspaceVersion()); assertEquals(2, subject.authorizationVersion()); assertEquals(1, subject.contractVersion());
        assertFalse(subject.asMap().containsKey("taskVersion")); assertTrue(subject.permits("src/main.java")); assertFalse(subject.permits("docs/readme.md"));
        assertEquals(subject, fixture.resolver().requireCurrent(subject));
        fixture.task.put("version", "b".repeat(64)); assert409(() -> fixture.resolver().requireCurrent(subject));
    }

    @Test
    void taskLockedRecheckRejectsChangedDatabaseFactsWithoutRepeatingFilesystemVerification() {
        Fixture fixture = new Fixture(); QueryAuthorityResolver resolver = fixture.resolver();
        QuerySubject subject = resolver.resolveTaskUser("task-a");
        assertEquals("current", resolver.withCurrentFacts(subject, () -> "current"));
        fixture.contract.put("scope", List.of("docs/**"));
        assert409(() -> resolver.withCurrentFacts(subject, () -> "stale"));
    }

    @Test
    void unrelatedTaskMcpNumbersDoNotAffectQueryAuthority() {
        Fixture fixture = new Fixture();
        fixture.task.put("mcpAuthorization", obj("bindings", List.of(obj("fixedArguments", obj("threshold", 0.5)))));
        QuerySubject subject = fixture.resolver().resolveTaskUser("task-a");
        fixture.task.put("mcpAuthorization", obj("bindings", List.of(obj("fixedArguments", obj("threshold", new java.math.BigDecimal("0.75"))))));
        assertEquals(subject, fixture.resolver().requireCurrent(subject));
        fixture.execution.put("version", 1.5); assert409(() -> fixture.resolver().resolveTaskUser("task-a"));
    }

    @Test
    void taskAllowsAnotherBindingWithinSameProject() {
        Fixture fixture = new Fixture(); fixture.execution.put("repositoryBindingId", "binding-b");
        QuerySubject subject = fixture.resolver().resolveTaskUser("task-a"); assertEquals("binding-b", subject.bindingId());
    }

    @Test
    void taskMissingPreparationPolicyOrPhysicalVerifierIsRejected() {
        Fixture fixture = new Fixture(); fixture.task.put("workspace", ""); assert409(() -> fixture.resolver().resolveTaskUser("task-a"));
        fixture.task.put("workspace", WORKSPACE); fixture.execution.remove("queryPermissions"); assert409(() -> fixture.resolver().resolveTaskUser("task-a"));
        fixture.execution.put("queryPermissions", TaskQueryPolicy.snapshot(fixture.contract, 2));
        assert409(() -> new QueryAuthorityResolver(fixture, path -> path).resolveTaskUser("task-a"));
    }

    @Test
    void staleVersionsPoliciesAndPhysicalOwnershipAreRejected() {
        List<Consumer<Fixture>> changes = List.of(
            value -> value.binding.put("version", 2), value -> value.node.put("version", 5),
            value -> value.execution.put("version", 3), value -> value.contract.put("scope", List.of("docs/**")),
            value -> value.contract.put("confirmed", false), value -> value.contract.put("version", 2),
            value -> value.task.put("version", 1), value -> value.execution.put("bindingVersion", 4_294_967_297L));
        for (Consumer<Fixture> change : changes) { Fixture fixture = new Fixture(); change.accept(fixture); assert409(() -> fixture.resolver().resolveTaskUser("task-a")); }
        Fixture fixture = new Fixture(); fixture.physical = ignored -> { throw new ApiException(409, "ownership revoked"); }; assert409(() -> fixture.resolver().resolveTaskUser("task-a"));
    }

    @Test
    void rejectsCrossProjectDisabledNodeAndRootStage() {
        Fixture fixture = new Fixture(); fixture.binding.put("projectId", "project-b"); assert403(() -> fixture.resolver().resolveTaskUser("task-a"));
        fixture.binding.put("projectId", "project-a"); fixture.node.put("enabled", false); assert409(() -> fixture.resolver().resolveTaskUser("task-a"));
        assert403(() -> fixture.resolver().resolve("ROOT_STAGE", "project-a", "", "", null));
    }

    @Test
    void verifiesOutsideStoreLockAndRereadsAfterPhysicalWork() {
        Fixture fixture = new Fixture(); AtomicInteger reads = new AtomicInteger();
        fixture.physical = supplied -> {
            assertFalse(Thread.holdsLock(fixture)); reads.incrementAndGet(); fixture.execution.put("version", 3);
            return obj("taskId", "task-a", "path", WORKSPACE, "sourcePath", SOURCE, "key", "directory-one");
        };
        assert409(() -> fixture.resolver().resolveTaskUser("task-a")); assertEquals(1, reads.get());
    }

    @Test
    void nodeHeartbeatDuringProjectDirectoryVerificationPreservesAuthority() {
        Fixture fixture = new Fixture(); fixture.node.put("lastSeenAt", "before");
        QuerySubject original = fixture.resolver().resolveProjectUser("project-a");
        AtomicInteger heartbeats = new AtomicInteger();
        QueryAuthorityResolver resolver = new QueryAuthorityResolver(fixture, path -> {
            assertFalse(Thread.holdsLock(fixture)); fixture.node.put("lastSeenAt", "heartbeat-" + heartbeats.incrementAndGet()); return path;
        }, fixture.physical);
        assertEquals(original, resolver.resolveProjectUser("project-a"));
        assertEquals(original, resolver.requireCurrent(original)); assertEquals(2, heartbeats.get());
        assertEquals("current", resolver.withCurrentFacts(original, () -> "current"));
    }

    @Test
    void nodeHeartbeatDuringTaskWorkspaceVerificationPreservesAuthority() {
        Fixture fixture = new Fixture(); fixture.node.put("lastSeenAt", "before");
        QuerySubject original = fixture.resolver().resolveTaskUser("task-a");
        QueryAuthorityResolver.TaskWorkspaceVerifier physical = fixture.physical;
        fixture.physical = supplied -> {
            fixture.node.put("lastSeenAt", "after"); return physical.verify(supplied);
        };
        assertEquals(original, fixture.resolver().resolveTaskUser("task-a"));
        assertEquals(original, fixture.resolver().requireCurrent(original));
        assertEquals("current", fixture.resolver().withCurrentFacts(original, () -> "current"));
    }

    @Test
    void authorityChangesDuringDirectoryOrWorkspaceVerificationRemainRejected() {
        List<Consumer<Fixture>> changes = List.of(
            value -> value.node.put("version", 5), value -> value.node.put("enabled", false),
            value -> value.node.put("unrecognizedAuthorityFact", "changed"), value -> value.binding.put("version", 2),
            value -> value.binding.put("enabled", false), value -> value.binding.put("path", SOURCE + "-changed"),
            value -> value.project.put("path", SOURCE + "-changed"), value -> value.project.put("authorityVersion", 2));
        for (Consumer<Fixture> change : changes) {
            Fixture projectFixture = new Fixture();
            QueryAuthorityResolver projectResolver = new QueryAuthorityResolver(projectFixture, path -> {
                change.accept(projectFixture); return path;
            }, projectFixture.physical);
            assert409(() -> projectResolver.resolveProjectUser("project-a"));
            Fixture taskFixture = new Fixture(); QueryAuthorityResolver.TaskWorkspaceVerifier physical = taskFixture.physical;
            taskFixture.physical = supplied -> { change.accept(taskFixture); return physical.verify(supplied); };
            assert409(() -> taskFixture.resolver().resolveTaskUser("task-a"));
        }
    }

    @Test
    void physicalIdentityChangeInvalidatesCachedSubject() {
        Fixture fixture = new Fixture(); QuerySubject subject = fixture.resolver().resolveTaskUser("task-a");
        fixture.physical = supplied -> obj("taskId", "task-a", "path", WORKSPACE, "sourcePath", SOURCE, "key", "different-directory");
        assert409(() -> fixture.resolver().requireCurrent(subject));
    }

    @Test
    void mcpGrantRequiresFreshGrantFactsAndCannotBorrowTask() {
        Fixture fixture = new Fixture(); QuerySubject subject = fixture.resolver().resolveProjectGrant("grant-a", ignored -> "project-a");
        assertEquals(QuerySubject.Kind.PROJECT_GRANT, subject.kind()); assertEquals("", subject.taskId()); assertFalse(subject.permits("src/main.java"));
        assert409(() -> fixture.resolver().requireCurrent(subject)); fixture.binding.put("version", 2);
        assert409(() -> fixture.resolver().requireCurrent(subject, ignored -> "project-a"));
    }

    private static final class Fixture implements QueryAuthorityResolver.Facts {
        final Map<String, Object> project = obj("id", "project-a", "path", SOURCE, "repositoryBindingId", "binding-a", "createdAt", "original");
        final Map<String, Object> binding = obj("id", "binding-a", "projectId", "project-a", "executionNodeId", "node-a", "version", 1, "path", SOURCE, "enabled", true);
        final Map<String, Object> alternative = obj("id", "binding-b", "projectId", "project-a", "executionNodeId", "node-a", "version", 1, "path", SOURCE, "enabled", true);
        final Map<String, Object> node = obj("id", "node-a", "version", 4, "enabled", true);
        final Map<String, Object> contract = TaskQueryPolicyTest.contract();
        final Map<String, Object> execution = obj("version", 2, "repositoryBindingId", "binding-a", "executionNodeId", "node-a", "bindingVersion", 1, "nodeVersion", 4, "sourcePath", SOURCE,
            "queryPermissions", TaskQueryPolicy.snapshot(contract, 2));
        final Map<String, Object> task = obj("id", "task-a", "projectId", "project-a", "version", "a".repeat(64), "workspace", WORKSPACE, "execution", execution, "contract", contract);
        QueryAuthorityResolver.TaskWorkspaceVerifier physical = supplied -> {
            assertFalse(Thread.holdsLock(this)); return obj("taskId", "task-a", "path", WORKSPACE, "sourcePath", SOURCE, "key", "directory-one");
        };

        QueryAuthorityResolver resolver() { return new QueryAuthorityResolver(this, path -> path, physical); }
        @Override public Map<String, Object> project(String id) { assertTrue(Thread.holdsLock(this)); return "project-a".equals(id) ? project : null; }
        @Override public Map<String, Object> task(String id) { assertTrue(Thread.holdsLock(this)); return "task-a".equals(id) ? task : null; }
        @Override public Map<String, Object> binding(String id) { assertTrue(Thread.holdsLock(this)); return "binding-a".equals(id) ? binding : "binding-b".equals(id) ? alternative : null; }
        @Override public Map<String, Object> node(String id) { assertTrue(Thread.holdsLock(this)); return "node-a".equals(id) ? node : null; }
    }

    private static void assert409(org.junit.jupiter.api.function.Executable action) { assertEquals(409, assertThrows(ApiException.class, action).status()); }
    private static void assert403(org.junit.jupiter.api.function.Executable action) { assertEquals(403, assertThrows(ApiException.class, action).status()); }
}
