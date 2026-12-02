package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TaskQueryPolicy;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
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

    @Test
    void taskWorkspaceQueriesPublishOnlyAuthorizedFilesAndUseTaskScopedIdempotency() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String firstTask = fixture.prepareQueryTask();
            String firstWorkspace = str(fixture.store.get("task", firstTask), "workspace");
            try (PublicQueryService queries = new PublicQueryService(fixture.store, fixture.runtime)) {
                Map<String, Object> request = queryRequest("task-query-same-01", QueryCondition.SourceKind.TASK_WORKSPACE);
                Map<String, Object> created = queries.createTask(QuerySubject.localOwner(), firstTask, request);
                Map<String, Object> query = map(created, "query");
                String queryId = str(query, "id");
                assertEquals("COMPLETED", str(query, "status"));
                assertEquals(firstTask, str(query, "taskId"));
                assertEquals("TASK_USER", str(map(query, "subject"), "kind"));
                assertFalse(map(query, "subject").containsKey("sourcePath"));
                assertFalse(new ObjectMapper().writeValueAsString(created).contains(firstWorkspace));

                List<Map<String, Object>> candidates = objects(map(created, "page").get("candidates"));
                assertEquals(1, candidates.size());
                assertEquals("src/main.java", str(map(candidates.getFirst(), "location"), "relativePath"));
                assertEquals("TASK_WORKSPACE", str(map(candidates.getFirst(), "attribution"), "sourceKind"));
                assertEquals(1, scalar(fixture, "SELECT COUNT(*) FROM retrieval_snapshots WHERE query_id='" + queryId + "' AND source_kind='TASK_WORKSPACE'"));
                assertEquals(1, scalar(fixture, "SELECT COUNT(*) FROM retrieval_queries WHERE query_id='" + queryId + "' AND task_id='" + firstTask + "'"));
                String manifest = text(fixture, "SELECT manifest_json FROM retrieval_snapshots WHERE query_id='" + queryId + "'");
                assertTrue(manifest.contains("src/main.java")); assertFalse(manifest.contains("outside.txt"));

                Map<String, Object> replay = queries.createTask(QuerySubject.localOwner(), firstTask, request);
                assertEquals(queryId, str(map(replay, "query"), "id"));

                String secondTask = fixture.prepareQueryTask();
                Map<String, Object> second = queries.createTask(QuerySubject.localOwner(), secondTask, request);
                String secondId = str(map(second, "query"), "id");
                assertNotEquals(queryId, secondId);
                assertEquals(secondTask, str(map(second, "query"), "taskId"));
                assertEquals(404, assertThrows(ApiException.class,
                    () -> queries.getTask(QuerySubject.localOwner(), secondTask, queryId)).status());

                Map<String, Object> accepted = queries.enqueueTask(QuerySubject.localOwner(), firstTask,
                    queryRequest("task-query-async-01", QueryCondition.SourceKind.TASK_WORKSPACE));
                String asyncId = str(map(accepted, "query"), "id");
                Map<String, Object> completed = awaitQuery(fixture.store, asyncId, Set.of("COMPLETED", "PARTIAL", "FAILED", "INTERRUPTED", "CANCELLED"));
                assertEquals("COMPLETED", str(completed, "status"));
                assertEquals(firstTask, str(completed, "taskId"));
            }
        }
    }

    @Test
    void taskQueryIsInterruptedWhenContractOrWorkspaceReceiptChangesDuringCapture() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String taskId = fixture.prepareQueryTask();
            AtomicBoolean changed = new AtomicBoolean();
            TextSnapshotCapture capture = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
                @Override public void afterRead(String relativePath) {
                    if (changed.compareAndSet(false, true)) fixture.store.editTask(taskId,
                        task -> map(task, "execution").put("version", 2), null, "");
                }
            });
            try (PublicQueryService queries = new PublicQueryService(fixture.store, QueryAuthorities.host(fixture.store, fixture.runtime), capture)) {
                assertEquals(409, assertThrows(ApiException.class, () -> queries.createTask(QuerySubject.localOwner(), taskId,
                    queryRequest("task-query-contract-drift-01", QueryCondition.SourceKind.TASK_WORKSPACE))).status());
            }
            Map<String, Object> failed = queryByRequest(fixture, taskId, "task-query-contract-drift-01");
            assertEquals("INTERRUPTED", str(failed, "status"));
            assertEquals(0, scalar(fixture, "SELECT COUNT(*) FROM retrieval_snapshots WHERE query_id='" + str(failed, "id") + "'"));
            assertEquals(0, scalar(fixture, "SELECT COUNT(*) FROM retrieval_candidates WHERE query_id='" + str(failed, "id") + "'"));
        }

        try (Fixture fixture = new Fixture()) {
            String taskId = fixture.prepareQueryTask();
            Path receipt = Path.of(str(fixture.store.get("task", taskId), "workspace")).getParent().resolve("preparation.json");
            AtomicBoolean changed = new AtomicBoolean();
            TextSnapshotCapture capture = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
                @Override public void afterRead(String relativePath) throws java.io.IOException {
                    if (changed.compareAndSet(false, true)) Files.writeString(receipt, "{\"state\":\"REJECTED\"}");
                }
            });
            try (PublicQueryService queries = new PublicQueryService(fixture.store, QueryAuthorities.host(fixture.store, fixture.runtime), capture)) {
                assertEquals(409, assertThrows(ApiException.class, () -> queries.createTask(QuerySubject.localOwner(), taskId,
                    queryRequest("task-query-receipt-drift-01", QueryCondition.SourceKind.TASK_WORKSPACE))).status());
            }
            Map<String, Object> failed = queryByRequest(fixture, taskId, "task-query-receipt-drift-01");
            assertEquals("INTERRUPTED", str(failed, "status"));
            assertEquals(0, scalar(fixture, "SELECT COUNT(*) FROM retrieval_snapshots WHERE query_id='" + str(failed, "id") + "'"));
        }
    }

    private static Map<String, Object> queryRequest(String requestId, QueryCondition.SourceKind sourceKind) {
        return obj("requestId", requestId, "condition", QueryCondition.keyword("needle", Set.of(sourceKind), 10).toMap());
    }

    private static Map<String, Object> awaitQuery(ExecutionStore store, String queryId, Set<String> terminalStates) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Map<String, Object> current;
        do {
            current = store.retrievalQuery(queryId);
            if (terminalStates.contains(str(current, "status"))) return current;
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        fail("task query did not reach a terminal state: " + str(current, "status"));
        return current;
    }

    private static Map<String, Object> queryByRequest(Fixture fixture, String taskId, String requestId) throws Exception {
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite"));
             var statement = connection.prepareStatement("SELECT query_id FROM retrieval_queries WHERE task_id=? AND client_request_id=?")) {
            statement.setString(1, taskId); statement.setString(2, requestId);
            try (var rows = statement.executeQuery()) { assertTrue(rows.next()); return fixture.store.retrievalQuery(rows.getString(1)); }
        }
    }

    private static int scalar(Fixture fixture, String sql) throws Exception {
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite"));
             var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next()); return rows.getInt(1);
        }
    }

    private static String text(Fixture fixture, String sql) throws Exception {
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite"));
             var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next()); return rows.getString(1);
        }
    }

    private final class Fixture implements AutoCloseable {
        final Path source;
        final Path data;
        final ExecutionStore store;
        final WorkspaceRuntime runtime;
        final WorkbenchCatalog catalog;
        final Map<String, Object> project;
        final Map<String, Object> route;

        Fixture() throws Exception {
            Path root = Files.createDirectories(directory.resolve("fixture-" + java.util.UUID.randomUUID())).toRealPath();
            source = Files.createDirectories(root.resolve("source")).toRealPath();
            data = Files.createDirectories(root.resolve("data")).toRealPath();
            store = new ExecutionStore(JSON, data.toString());
            runtime = new WorkspaceRuntime(JSON, data.toString());
            catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            Files.createDirectories(source.resolve("src")); Files.writeString(source.resolve("src/main.java"), "needle in-scope\n");
            Files.writeString(source.resolve("outside.txt"), "needle outside the task scope\n");
            git(source, "init"); git(source, "config", "user.name", "task-user-query-fixture"); git(source, "config", "user.email", "task-user-query-fixture@localhost");
            git(source, "add", "."); git(source, "commit", "-m", "task user query fixture");
            catalog.defaults(); project = catalog.importProject(obj("path", source.toString(), "name", "query fixture"));
            route = catalog.saveRoute(obj("name", "fixture route", "engine", "API", "model", "fixture", "provider", "fixture", "baseUrl", "http://127.0.0.1:18901/v1", "enabled", true));
        }

        Map<String, Object> createTask() { return createTask(Map.of()); }

        String prepareQueryTask() throws Exception {
            String taskId = str(createTask(obj("title", "task user query " + java.util.UUID.randomUUID(),
                "goal", "freeze task user query authority " + java.util.UUID.randomUUID())), "id");
            Map<String, Object> prepared = runtime.prepare(source.toString(), taskId, false);
            store.editTask(taskId, task -> {
                task.putAll(prepared); map(task, "contract").put("confirmed", true); task.put("state", "PAUSED");
            }, null, "");
            return taskId;
        }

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
