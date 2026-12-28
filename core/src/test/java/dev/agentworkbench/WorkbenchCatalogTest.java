package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkbenchCatalogTest {
    @TempDir Path directory;

    @Test
    void duplicateGoalsKeepTheOriginalTaskAndAllowANewPlanAfterCancellationOrFailure() throws Exception {
        var mapper = new ObjectMapper();
        WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);
        Path source = Files.createDirectory(directory.resolve("task-project"));
        when(runtime.inspect(anyString())).thenReturn(obj("path", source.toString(), "head", "fixture-head", "branch", "main",
            "dirty", false, "fileCount", 1, "files", List.of("README.md"), "modules", List.of()));
        try (var store = new ExecutionStore(mapper, directory.resolve("task-store").toString())) {
            var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            catalog.defaults();
            var project = catalog.importProject(obj("name", "任务准入", "path", source.toString()));
            var route = catalog.saveRoute(obj("name", "route", "engine", "API", "model", "fixture", "provider", "fixture",
                "baseUrl", "http://127.0.0.1:18902/v1", "enabled", true));
            String goal = "核对 'case' 的 100% 边界\n保留原文";
            var request = obj("projectId", project.get("id"), "routeId", route.get("id"), "title", "首次计划", "goal", goal,
                "contract", obj("acceptance", List.of("检查边界"), "commands", List.of("npm test")));
            store.put("task", obj("id", "another-project", "projectId", "other", "goal", goal, "state", "COMPLETED"));
            var original = catalog.createTask(request);
            String id = str(original, "id");
            request.put("goal", " \t" + goal + "\n");
            request.put("title", "同一目标换个标题");
            long events = store.latestEvent();
            var duplicate = assertThrows(DuplicateTaskGoalException.class, () -> catalog.createTask(request));
            assertEquals(409, duplicate.status());
            assertEquals(id, duplicate.existingTaskId());
            assertTrue(duplicate.getMessage().contains(id));
            assertEquals(events, store.latestEvent());
            assertEquals(1, store.list("session").size());
            store.editTask(id, task -> task.put("state", "UNKNOWN"), "TEST_UNKNOWN", "核对原执行");
            var unknown = assertThrows(ApiException.class, () -> catalog.createTask(request));
            assertTrue(unknown.getMessage().contains("核对"));
            assertFalse(unknown.getMessage().contains("直接复用"));
            assertEquals("UNKNOWN", store.get("task", id).get("state"));
            store.editTask(id, task -> task.put("state", "FAILED"), "TEST_FAILED", "已确认失败");
            var second = catalog.createTask(request);
            store.editTask(str(second, "id"), task -> task.put("state", "CANCELLED"), "TEST_CANCELLED", "已取消");
            var third = catalog.createTask(request);
            store.editTask(str(third, "id"), task -> task.put("state", "COMPLETED"), "TEST_COMPLETED", "已完成");
            assertFalse(assertThrows(ApiException.class, () -> catalog.createTask(request)).getMessage().contains("已验收"));
            store.editTask(str(third, "id"), task -> task.put("acceptedAt", now()), "TEST_ACCEPTED", "已验收");
            var completed = assertThrows(ApiException.class, () -> catalog.createTask(request));
            assertTrue(completed.getMessage().contains(str(third, "id")));
            assertTrue(completed.getMessage().contains("已验收"));
            var scheduled = catalog.createScheduledTask(request, "occurrence-1", "12:00");
            assertEquals("occurrence-1", scheduled.get("scheduleOccurrenceId"));
            assertTrue(assertThrows(ApiException.class, () -> catalog.createTask(request)).getMessage().contains(str(scheduled, "id")));
            store.editTask(str(scheduled, "id"), task -> task.put("state", "FAILED"), "TEST_FAILED", "定时任务失败");
            assertTrue(assertThrows(ApiException.class, () -> catalog.createTask(request)).getMessage().contains(str(third, "id")));
            request.put("goal", goal + "，另验空输入");
            assertEquals("DRAFT", catalog.createTask(request).get("state"));
            assertEquals(5, store.list("session").size());
            assertEquals("FAILED", store.get("task", id).get("state"));
            assertEquals("CANCELLED", store.get("task", str(second, "id")).get("state"));
        }
    }

    @Test
    void taskCreationStoresOnlyValidApiReviewFiles() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);
        Path source = Files.createDirectories(directory.resolve("review-files-project"));
        when(runtime.inspect(anyString())).thenReturn(obj("path", source.toString(), "head", "fixture-head", "branch", "main", "dirty", false,
            "fileCount", 1, "files", List.of("README.md"), "modules", List.of()));

        try (var store = new ExecutionStore(mapper, directory.resolve("review-files-store").toString())) {
            WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            catalog.defaults();
            Map<String, Object> project = catalog.importProject(obj("name", "review files project", "path", source.toString()));
            Map<String, Object> route = catalog.saveRoute(obj("name", "review files route", "engine", "API", "model", "fixture",
                "provider", "fixture", "baseUrl", "http://127.0.0.1:18902/v1", "enabled", true));
            Map<String, Object> contract = obj("scope", List.of("src/service.java"), "acceptance", List.of("review evidence"), "commands", List.of("node verify.mjs"),
                "reviewFiles", List.of("docs/requirements.md", "src/service.java", "verify.mjs"));

            Map<String, Object> task = catalog.createTask(obj("projectId", project.get("id"), "routeId", route.get("id"), "title", "Review files task",
                "goal", "Read explicitly required review files", "mode", "LEAD", "contract", contract));
            assertEquals(List.of("docs/requirements.md", "src/service.java", "verify.mjs"), map(task, "contract").get("reviewFiles"));
            assertEquals(List.of("src/service.java"), map(task, "contract").get("scope"));

            Map<String, Object> emptyTask = catalog.createTask(obj("projectId", project.get("id"), "routeId", route.get("id"), "title", "No review files task",
                "goal", "Create a task without explicit review files", "mode", "LEAD", "contract",
                obj("acceptance", List.of("review evidence"), "commands", List.of("node verify.mjs"), "reviewFiles", List.of())));
            assertFalse(map(emptyTask, "contract").containsKey("reviewFiles"));
        }
    }

    @Test
    void orderedStepsNeedExactFilesMatchingPermissionsAndAReadBeforeEachWrite() {
        var api = obj("engine", "API");
        var scope = List.of("src/**");
        var read = obj("tool", "read_file", "path", "src/文件 1.java");
        var write = obj("tool", "write_file", "path", read.get("path"));
        var rules = obj("tool", "read_file", "path", "docs/rules.md");
        var steps = List.of(rules, read, write);
        assertEquals(steps, WorkbenchCatalog.editSteps(obj("editSteps", steps), api, scope));
        assertTrue(WorkbenchCatalog.editSteps(obj(), api, scope).isEmpty());
        assertTrue(WorkbenchCatalog.editSteps(obj("editSteps", List.of()), obj("engine", "CODEX"), scope).isEmpty());
        assertThrows(ApiException.class, () -> WorkbenchCatalog.editSteps(obj("editSteps", steps), obj("engine", "CLAUDE"), scope));
        assertThrows(ApiException.class, () -> WorkbenchCatalog.editSteps(obj("editSteps", null), api, scope));
        for (Object invalid : List.of("read_file", List.of("read"), List.of(write), List.of(read, read, write),
                List.of(read, write, write), List.of(read, write, rules), List.of(rules, write),
                List.of(rules, obj("tool", "write_file", "path", "docs/rules.md")),
                List.of(obj("tool", "read_file", "path", "src/.env"), read, write),
                List.of(obj("tool", "read_file", "path", "src/../file"), read, write),
                List.of(obj("tool", "read_file", "path", "docs/*"), read, write),
                List.of(read, obj("tool", "delete_file", "path", read.get("path")), write),
                List.of(read, obj("tool", "write_file", "path", read.get("path"), "content", "fixed")))) {
            assertEquals(400, assertThrows(ApiException.class,
                () -> WorkbenchCatalog.editSteps(obj("editSteps", invalid), api, scope), invalid.toString()).status());
        }
        var many = new ArrayList<Map<String, Object>>();
        IntStream.range(0, 22).forEach(i -> many.add(obj("tool", "read_file", "path", "docs/" + i)));
        many.addAll(List.of(read, write));
        assertEquals(many, WorkbenchCatalog.editSteps(obj("editSteps", many), api, scope));
        many.addFirst(rules);
        assertThrows(ApiException.class, () -> WorkbenchCatalog.editSteps(obj("editSteps", many), api, scope));
    }

    @Test
    void reviewFilesRejectsInvalidPathsAndNativeRoutes() {
        Map<String, Object> api = obj("engine", "API");
        assertEquals(List.of(), WorkbenchCatalog.reviewFiles(obj(), api));
        assertEquals(List.of(), WorkbenchCatalog.reviewFiles(obj("reviewFiles", List.of()), obj("engine", "CODEX")));
        for (Object value : List.of(1, "", "  rules.md", "rules.md  ", "rules\\guide.md", "C:/rules.md", "/rules.md",
                "rules//guide.md", "./rules.md", "rules/../guide.md", "rules/*", "rules?.md", "rules\n.md",
                ".git/config", "src/.ENV.local", "keys/private.pem")) {
            assertEquals(400, assertThrows(ApiException.class,
                () -> WorkbenchCatalog.reviewFiles(obj("reviewFiles", List.of(value)), api), String.valueOf(value)).status());
        }
        assertEquals(400, assertThrows(ApiException.class,
            () -> WorkbenchCatalog.reviewFiles(obj("reviewFiles", List.of("rules.md", "rules.md")), api)).status());
        List<String> tooMany = IntStream.range(0, 13).mapToObj(index -> "docs/rule-" + index + ".md").toList();
        assertEquals(tooMany.subList(0, 12), WorkbenchCatalog.reviewFiles(obj("reviewFiles", tooMany.subList(0, 12)), api));
        List<String> exact = List.of("r".repeat(300), "中文 文档/.env.example", "src/[id].ts");
        assertEquals(exact, WorkbenchCatalog.reviewFiles(obj("reviewFiles", exact), api));
        assertEquals(400, assertThrows(ApiException.class,
            () -> WorkbenchCatalog.reviewFiles(obj("reviewFiles", tooMany), api)).status());
        assertEquals(400, assertThrows(ApiException.class,
            () -> WorkbenchCatalog.reviewFiles(obj("reviewFiles", List.of("rules.md")), obj("engine", "CLAUDE"))).status());
        assertEquals(400, assertThrows(ApiException.class,
            () -> WorkbenchCatalog.reviewFiles(obj("reviewFiles", "rules.md"), api)).status());
        assertEquals(400, assertThrows(ApiException.class,
            () -> WorkbenchCatalog.reviewFiles(obj("reviewFiles", null), api)).status());
        assertEquals(400, assertThrows(ApiException.class,
            () -> WorkbenchCatalog.reviewFiles(obj("reviewFiles", List.of("r".repeat(301))), api)).status());
    }

    @Test
    void scheduledTasksKeepOccurrenceIdentityAndCreateIndependentSessions() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);
        Path source = Files.createDirectories(directory.resolve("scheduled-project"));
        when(runtime.inspect(anyString())).thenReturn(obj("path", source.toString(), "head", "fixture-head", "branch", "main", "dirty", false,
            "fileCount", 1, "files", List.of("README.md"), "modules", List.of()));

        try (var store = new ExecutionStore(mapper, directory.resolve("scheduled-store").toString())) {
            WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            catalog.defaults();
            Map<String, Object> project = catalog.importProject(obj("name", "scheduled project", "path", source.toString()));
            Map<String, Object> route = catalog.saveRoute(obj("name", "scheduled route", "engine", "API", "model", "fixture",
                "provider", "fixture", "baseUrl", "http://127.0.0.1:18901/v1", "enabled", true));
            Map<String, Object> template = obj("projectId", project.get("id"), "routeId", route.get("id"), "title", "Daily review", "goal", "Review current changes",
                "mode", "LEAD", "contract", obj("acceptance", List.of("review evidence"), "commands", List.of("node verify.mjs")),
                "budget", obj("maxCalls", 12, "reserveCalls", 4), "locks", obj());

            Map<String, Object> first = catalog.createScheduledTask(template, "occurrence-2026-06-03", "2026-06-03");
            Map<String, Object> second = catalog.createScheduledTask(template, "occurrence-2026-06-04", "2026-06-04");

            assertEquals("Daily review · 2026-06-03", str(first, "title"));
            assertEquals("Daily review · 2026-06-04", str(second, "title"));
            assertEquals("occurrence-2026-06-03", str(first, "scheduleOccurrenceId"));
            assertEquals("occurrence-2026-06-04", str(second, "scheduleOccurrenceId"));
            assertNotEquals(first.get("id"), second.get("id"));
            assertNotEquals(first.get("sessionId"), second.get("sessionId"));
            assertEquals(2, store.list("task").size());
            assertEquals(2, store.list("session").size());
        }
    }

    @Test
    void nativeSandboxRequestFieldsSurviveRouteParsingAndEdits() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (var store = new ExecutionStore(mapper, directory.resolve("sandbox-routes").toString())) {
            WorkbenchCatalog catalog = new WorkbenchCatalog(store, new WorkspaceRuntime(mapper, directory.resolve("sandbox-runtime").toString()), new PlanValidator());
            Map<String, Object> first = catalog.saveRoute(obj("name", "strict CLI", "engine", "CODEX", "requireOsSandbox", true, "osSandboxNetwork", "allow"));

            assertEquals(Boolean.TRUE, first.get("requireOsSandbox"));
            assertEquals("ALLOW", first.get("osSandboxNetwork"));
            Map<String, Object> edited = catalog.saveRoute(obj("id", first.get("id"), "name", "strict CLI renamed", "engine", "CODEX"));
            assertEquals(Boolean.TRUE, edited.get("requireOsSandbox"), "omitting a field during ordinary route editing preserves the strict request");
            assertEquals("ALLOW", edited.get("osSandboxNetwork"));
            assertEquals(Boolean.TRUE, store.get("route", str(first, "id")).get("requireOsSandbox"));
            assertThrows(ApiException.class, () -> catalog.saveRoute(obj("name", "invalid strict API", "engine", "API", "requireOsSandbox", true,
                "baseUrl", "http://127.0.0.1:19000/v1")));
            ApiException nullNetwork = assertThrows(ApiException.class, () -> catalog.saveRoute(obj("name", "null network", "engine", "CODEX", "osSandboxNetwork", null)));
            assertEquals(400, nullNetwork.status());
        }
    }

    @Test
    void lateProbeCannotReplaceConcurrentRouteEditOrRestoreItsPriorRevision() throws Exception {
        CountDownLatch probing = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger probes = new AtomicInteger();
        ObjectMapper mapper = new ObjectMapper();
        WorkspaceRuntime runtime = new WorkspaceRuntime(mapper, directory.resolve("runtime").toString()) {
            @Override
            public Map<String, Object> probe(Map<String, Object> route) {
                if (probes.incrementAndGet() == 1) {
                    probing.countDown();
                    try {
                        if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Probe fixture was not released");
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Probe fixture was interrupted", exception);
                    }
                }
                return obj("available", true, "version", "observed-route-" + num(route, "version", -1), "verified", false);
            }
        };
        try (var store = new ExecutionStore(mapper, directory.resolve("store").toString()); var executor = Executors.newFixedThreadPool(2)) {
            WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            Map<String, Object> first = catalog.saveRoute(obj("name", "Original", "engine", "API", "model", "original-model",
                "baseUrl", "http://127.0.0.1:19000/v1", "apiKey", "original-private-key"));
            String routeId = str(first, "id");
            var pending = executor.submit(() -> catalog.probe(routeId));
            try {
                assertTrue(probing.await(5, TimeUnit.SECONDS), "the old revision must have entered the probe before editing");
                var edit = executor.submit(() -> catalog.saveRoute(obj("id", routeId, "name", "Changed", "engine", "API", "model", "changed-model",
                    "baseUrl", "http://127.0.0.1:19001/v1", "apiKey", "changed-private-key", "enabled", false)));
                Map<String, Object> second = edit.get(5, TimeUnit.SECONDS);
                assertEquals(2, num(second, "version", -1));
                release.countDown();
                ExecutionException failure = assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
                assertInstanceOf(ApiException.class, failure.getCause());
                assertEquals(409, ((ApiException) failure.getCause()).status());
                Map<String, Object> current = store.get("route", routeId);
                assertEquals(2, num(current, "version", -1));
                assertEquals("Changed", str(current, "name"));
                assertEquals("changed-model", str(current, "model"));
                assertEquals("http://127.0.0.1:19001/v1", str(current, "baseUrl"));
                assertFalse(bool(current, "enabled", true));
                assertFalse(current.containsKey("probe"));
                assertFalse(current.containsKey("probedAt"));
                assertEquals("changed-private-key", catalog.credential(routeId, 2));
                assertEquals("original-private-key", catalog.credential(routeId, 1));
                assertEquals("observed-route-2", str(catalog.probe(routeId), "version"));
                assertEquals(2, num(store.get("route", routeId), "version", -1));
                assertEquals("observed-route-2", str(map(store.get("route", routeId), "probe"), "version"));
                assertTrue(store.list("operation").isEmpty());
                assertTrue(store.list("modelRequest").isEmpty());
            } finally { release.countDown(); }
        }
    }

}
