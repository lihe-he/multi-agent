package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TaskQueryPolicy;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class TaskQueryAuthorityIntegrationTest {
    @TempDir Path directory;
    private static final ObjectMapper JSON = new ObjectMapper();

    @BeforeEach
    void canonicalTemporaryRoot() throws Exception { directory = directory.toRealPath(); }

    @Test
    void catalogFreezesServerPolicyAndDefaultPreparedTaskCanResolveWithoutAgentRun() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Map<String, Object> created = fixture.createTask(); String taskId = str(created, "id");
            Map<String, Object> saved = map(map(created, "execution"), "queryPermissions");
            assertEquals("TASK_USER", saved.get("actorKind")); assertEquals(List.of(List.of("src/**")), saved.get("readScopeLayers"));
            assertEquals(TaskQueryPolicy.POLICY_VERSION, saved.get("policyVersion"));
            var authority = QueryAuthorities.host(fixture.store, fixture.runtime);
            assertEquals(409, assertThrows(ApiException.class, () -> authority.resolveTaskUser(taskId)).status());
            Map<String, Object> prepared = fixture.runtime.prepare(fixture.source.toString(), taskId, false);
            fixture.store.editTask(taskId, task -> { task.putAll(prepared); map(task, "contract").put("confirmed", true); task.put("state", "PAUSED"); }, null, "");
            QuerySubject subject = authority.resolveTaskUser(taskId);
            assertEquals(str(prepared, "workspace"), subject.sourcePath()); assertEquals(str(prepared, "version"), subject.workspaceVersion());
            assertTrue(subject.permits("src/main.java")); assertFalse(subject.permits("README.md")); assertEquals(1, subject.authorizationVersion());
            assertTrue(fixture.store.list("agentRun").isEmpty()); assertTrue(fixture.store.list("modelRequest").isEmpty());
        }
    }

    @Test
    void explicitExecutionReauthorizationRegeneratesPolicyAndInvalidatesOldSubject() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Map<String, Object> created = fixture.createTask(); String taskId = str(created, "id");
            Map<String, Object> prepared = fixture.runtime.prepare(fixture.source.toString(), taskId, false);
            fixture.store.editTask(taskId, task -> { task.putAll(prepared); map(task, "contract").put("confirmed", true); task.put("state", "PAUSED"); }, null, "");
            var authority = QueryAuthorities.host(fixture.store, fixture.runtime); QuerySubject prior = authority.resolveTaskUser(taskId);
            WorkbenchEngine engine = new WorkbenchEngine(fixture.store, fixture.catalog, fixture.runtime, new ResourceManager(), JSON, null,
                Executors.newVirtualThreadPerTaskExecutor(), ignored -> null);
            try {
                Map<String, Object> changed = engine.action(taskId, "execution-authorization", obj("expectedVersion", 1, "queryPermissions", obj("actorKind", "ROOT_STAGE")));
                assertEquals(2, num(map(changed, "execution"), "version", -1));
                assertEquals("TASK_USER", map(map(changed, "execution"), "queryPermissions").get("actorKind"));
                assertEquals(2, num(map(map(changed, "execution"), "queryPermissions"), "authorizationVersion", -1));
                assertEquals(409, assertThrows(ApiException.class, () -> authority.requireCurrent(prior)).status());
                assertEquals(2, authority.resolveTaskUser(taskId).authorizationVersion());
            } finally { engine.shutdown(); }
            assertTrue(fixture.store.list("modelRequest").isEmpty());
        }
    }

    @Test
    void catalogTaskWithValidNumericMcpArgumentsCanResolveQueryAuthority() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Map<String, Object> schema = obj("type", "object", "properties", obj("threshold", obj("type", "number", "minimum", 0.25, "maximum", 0.75)),
                "required", List.of("threshold"), "additionalProperties", false);
            fixture.store.put("mcpServer", obj("id", "numeric-mcp", "name", "numeric fixture", "identity", "numeric-fixture-identity", "version", 1,
                "enabled", true, "health", "AVAILABLE", "projectIds", List.of(fixture.project.get("id")), "allowedTools", List.of("threshold"),
                "discovery", obj("definitionVersion", "numeric-definition-v1", "tools", List.of(obj("name", "threshold", "inputSchema", schema)))));
            Map<String, Object> created = fixture.createTask(obj("mcpBindings", List.of(obj("serverId", "numeric-mcp", "name", "threshold",
                "configVersion", 1, "definitionVersion", "numeric-definition-v1", "fixedArguments", obj("threshold", 0.5)))));
            String taskId = str(created, "id");
            Map<String, Object> binding = objects(map(created, "mcpAuthorization").get("bindings")).getFirst();
            assertEquals(0.5, ((Number) map(binding, "fixedArguments").get("threshold")).doubleValue());
            Map<String, Object> prepared = fixture.runtime.prepare(fixture.source.toString(), taskId, false);
            fixture.store.editTask(taskId, task -> { task.putAll(prepared); map(task, "contract").put("confirmed", true); task.put("state", "PAUSED"); }, null, "");
            QuerySubject subject = QueryAuthorities.host(fixture.store, fixture.runtime).resolveTaskUser(taskId);
            assertTrue(subject.permits("src/main.java")); assertFalse(subject.permits("README.md"));
            assertTrue(fixture.store.list("modelRequest").isEmpty()); assertTrue(fixture.store.list("agentRun").isEmpty());
        }
    }

    private final class Fixture implements AutoCloseable {
        final Path source = Files.createDirectories(directory.resolve("source")).toRealPath();
        final Path data = Files.createDirectories(directory.resolve("data")).toRealPath();
        final ExecutionStore store = new ExecutionStore(JSON, data.toString());
        final WorkspaceRuntime runtime = new WorkspaceRuntime(JSON, data.toString());
        final WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        final Map<String, Object> project;
        final Map<String, Object> route;

        Fixture() throws Exception {
            Files.createDirectories(source.resolve("src")); Files.writeString(source.resolve("src/main.java"), "class Main {}\n");
            git(source, "init"); git(source, "config", "user.name", "task-user-query-fixture"); git(source, "config", "user.email", "task-user-query-fixture@localhost");
            git(source, "add", "."); git(source, "commit", "-m", "task user query fixture");
            catalog.defaults(); project = catalog.importProject(obj("path", source.toString(), "name", "query fixture"));
            route = catalog.saveRoute(obj("name", "fixture route", "engine", "API", "model", "fixture", "provider", "fixture", "baseUrl", "http://127.0.0.1:18901/v1", "enabled", true));
        }

        Map<String, Object> createTask() { return createTask(Map.of()); }

        Map<String, Object> createTask(Map<String, Object> extras) {
            Map<String, Object> request = obj("projectId", project.get("id"), "routeId", route.get("id"), "title", "task user query", "goal", "freeze task user query authority",
                "mode", "LEAD", "queryPermissions", obj("actorKind", "ROOT_STAGE", "readScopeLayers", List.of(List.of("**"))),
                "contract", obj("scope", List.of("src/**"), "acceptance", List.of("task source remains scoped"), "commands", List.of("git diff --exit-code")));
            request.putAll(extras); return catalog.createTask(request);
        }

        @Override public void close() throws Exception { store.close(); }
    }

    private static void git(Path cwd, String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of("git", "-c", "core.longpaths=true", "-c", "core.hooksPath=/dev/null")); command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true).start(); byte[] output = process.getInputStream().readAllBytes();
        assertTrue(process.waitFor(20, TimeUnit.SECONDS)); assertEquals(0, process.exitValue(), new String(output, StandardCharsets.UTF_8));
    }
}
