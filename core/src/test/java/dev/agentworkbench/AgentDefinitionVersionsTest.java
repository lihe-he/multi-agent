package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.now;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 使用真实 SQLite 检查职责版本归档、并发回退和任务快照的边界。
 */
class AgentDefinitionVersionsTest {
    private static final String DEFINITION_ID = "versioned-auditor";
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private ExecutionStore store;
    private WorkbenchCatalog catalog;
    private WorkspaceRuntime runtime;
    private Map<String, Object> first;

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(mapper, directory.toString());
        runtime = mock(WorkspaceRuntime.class);
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        store.put("project", obj("id", "one"));
        store.put("project", obj("id", "two"));
        store.put("route", route("route-one", true));
        store.put("route", route("route-two", false));
        first = catalog.saveAgentDefinition(obj("id", DEFINITION_ID, "projectId", "one", "routeId", "route-one",
            "name", "Original auditor", "role", "researcher", "instructions", "Inspect original evidence.",
            "capabilities", List.of("read", "search"), "scope", List.of("src/**"), "maxCalls", 2, "enabled", true));
        first.putAll(obj("builtin", true, "createdAt", "2026-12-03T10:00:00Z"));
        store.put("agentDefinition", first);
    }

    @AfterEach
    void close() throws Exception {
        if (store != null) store.close();
    }

    @Test
    void historyPagesContainOnlyActualVersionsAndCurrentDefinitionWithBoundedExclusiveCursors() {
        for (int version = 2; version <= 5; version++) edit(version - 1, "Version " + version);
        long event = store.latestEvent();
        List<Map<String, Object>> revisions = store.list("agentDefinitionRevision");
        Map<String, Object> page = store.agentDefinitionVersionPage(DEFINITION_ID, 0, 2);
        assertEquals(store.get("agentDefinition", DEFINITION_ID), map(page, "definition"));
        assertEquals(List.of(5, 4), numbers(page));
        assertEquals(4, num(page, "next", 0));
        assertTrue(bool(page, "hasMore", false));
        assertEquals(Boolean.TRUE, objects(page.get("versions")).getFirst().get("current"));
        assertFalse(objects(page.get("versions")).getFirst().containsKey("archivedAt"));
        assertEquals(Boolean.FALSE, objects(page.get("versions")).getLast().get("current"));
        assertFalse(str(objects(page.get("versions")).getLast(), "archivedAt").isBlank());
        assertEquals("EDIT", str(objects(page.get("versions")).getLast(), "source"));
        assertFalse(objects(page.get("versions")).getLast().containsKey("instructions"));
        page = store.agentDefinitionVersionPage(DEFINITION_ID, 4, 2);
        assertEquals(List.of(3, 2), numbers(page));
        assertEquals(2, num(page, "next", 0));
        assertTrue(bool(page, "hasMore", false));
        page = store.agentDefinitionVersionPage(DEFINITION_ID, 2, 2);
        assertEquals(List.of(1), numbers(page));
        assertFalse(bool(page, "hasMore", true));
        assertEquals(0, num(page, "next", -1));
        page = store.agentDefinitionVersionPage(DEFINITION_ID, 1, 2);
        assertTrue(numbers(page).isEmpty());
        assertEquals(0, num(page, "next", -1));
        assertFalse(bool(page, "hasMore", true));
        assertEquals(revisions, store.list("agentDefinitionRevision"));
        assertEquals(event, store.latestEvent());
        assertNoExecution();
    }

    @Test
    void historicalDetailsKeepCompleteOriginalRecordsAcrossReopenAndDetachedReads() throws Exception {
        Map<String, Object> second = edit(1, "Second auditor");
        assertEquals(first, store.agentDefinitionVersion(DEFINITION_ID, 1));
        Map<String, Object> detached = store.agentDefinitionVersion(DEFINITION_ID, 1);
        detached.put("instructions", "Detached caller mutation");
        assertEquals(first, store.agentDefinitionVersion(DEFINITION_ID, 1));
        store.close();
        store = null;
        try (var reopened = new ExecutionStore(mapper, directory.toString())) {
            assertEquals(first, reopened.agentDefinitionVersion(DEFINITION_ID, 1));
            assertEquals(second, reopened.agentDefinitionVersion(DEFINITION_ID, 2));
            assertEquals(List.of(2, 1), numbers(reopened.agentDefinitionVersionPage(DEFINITION_ID, 0, 15)));
            assertEquals(404, assertThrows(ApiException.class, () -> reopened.agentDefinitionVersion(DEFINITION_ID, 3)).status());
        }
    }

    @Test
    void rollbackRestoresOnlySixContentFieldsAndKeepsCurrentDisabledStateAndHostBindings() {
        Map<String, Object> request = new LinkedHashMap<>(first);
        request.putAll(obj("expectedVersion", 1, "name", "Current developer", "role", "developer", "instructions", "Changed evidence policy.",
            "capabilities", List.of("read", "write"), "scope", List.of("docs/**"), "maxCalls", 9,
            "projectId", "two", "routeId", "route-two", "enabled", false));
        Map<String, Object> second = catalog.saveAgentDefinition(request);
        Map<String, Object> rolled = catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", 2, "version", 1));
        for (String key : List.of("name", "role", "instructions", "capabilities", "scope", "maxCalls")) assertEquals(first.get(key), rolled.get(key), key);
        for (String key : List.of("id", "projectId", "routeId", "enabled", "createdAt", "builtin")) assertEquals(second.get(key), rolled.get(key), key);
        assertFalse(bool(rolled, "enabled", true));
        assertEquals("ROLLBACK", str(rolled, "source"));
        assertEquals(1, num(rolled, "sourceVersion", 0));
        assertEquals(3, num(rolled, "version", 0));
        assertEquals(first, store.agentDefinitionVersion(DEFINITION_ID, 1));
        assertEquals(second, store.agentDefinitionVersion(DEFINITION_ID, 2));
        Map<String, Object> summary = objects(store.agentDefinitionVersionPage(DEFINITION_ID, 0, 1).get("versions")).getFirst();
        assertEquals("ROLLBACK", str(summary, "source"));
        assertEquals(1, num(summary, "sourceVersion", 0));
        assertNoExecution();
    }

    @Test
    void normalEditAndMarkdownImportClearRollbackProvenanceAndCannotForgeHostMetadata() {
        edit(1, "Second auditor");
        Map<String, Object> rolled = catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", 2, "version", 1));
        Map<String, Object> request = new LinkedHashMap<>(rolled);
        request.putAll(obj("expectedVersion", 3, "source", "ROLLBACK", "sourceVersion", 2, "createdAt", "forged-created-at", "builtin", false));
        Map<String, Object> edited = catalog.saveAgentDefinition(request);
        assertEquals("EDIT", str(edited, "source"));
        assertFalse(edited.containsKey("sourceVersion"));
        assertEquals(first.get("createdAt"), edited.get("createdAt"));
        assertEquals(Boolean.TRUE, edited.get("builtin"));
        catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", 4, "version", 1));
        String markdown = str(catalog.exportAgentDefinitionMarkdown(DEFINITION_ID), "markdown");
        Map<String, Object> imported = catalog.importAgentDefinitionMarkdown(obj("markdown", markdown, "expectedVersion", 5));
        assertEquals(6, num(imported, "version", 0));
        assertEquals("EDIT", str(imported, "source"));
        assertFalse(imported.containsKey("sourceVersion"));
        assertEquals(first.get("createdAt"), imported.get("createdAt"));
        assertEquals(Boolean.TRUE, imported.get("builtin"));
        Map<String, Object> created = new LinkedHashMap<>(request);
        created.put("id", "untrusted-provenance");
        created.remove("expectedVersion");
        Map<String, Object> saved = catalog.saveAgentDefinition(created);
        assertEquals("EDIT", str(saved, "source"));
        assertFalse(saved.containsKey("sourceVersion"));
        assertFalse(saved.containsKey("builtin"));
        assertNotEquals("forged-created-at", str(saved, "createdAt"));
    }

    @Test
    void concurrentRollbacksUseOneCompareAndSwapAndArchiveOneActualCurrentVersion() throws Exception {
        Map<String, Object> second = edit(1, "Second auditor");
        CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int index = 0; index < 2; index++) futures.add(executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                try { return num(catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", 2, "version", 1)), "version", 0); }
                catch (ApiException exception) { return exception.status(); }
            }));
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            List<Integer> results = List.of(futures.getFirst().get(10, TimeUnit.SECONDS), futures.getLast().get(10, TimeUnit.SECONDS));
            assertTrue(results.containsAll(List.of(3, 409)), results.toString());
        }
        assertEquals(List.of(3, 2, 1), numbers(store.agentDefinitionVersionPage(DEFINITION_ID, 0, 15)));
        assertEquals(second, store.agentDefinitionVersion(DEFINITION_ID, 2));
        assertEquals(2, store.list("agentDefinitionRevision").size());
        assertNoExecution();
    }

    @Test
    void concurrentBrowsingNeverCombinesANewCurrentDefinitionWithAnOlderHistoryWindow() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<?> writer = executor.submit(() -> {
                assertTrue(start.await(10, TimeUnit.SECONDS));
                for (int previous = 1; previous < 15; previous++) edit(previous, "Concurrent version " + (previous + 1));
                return null;
            });
            Future<?> reader = executor.submit(() -> {
                assertTrue(start.await(10, TimeUnit.SECONDS));
                for (int iteration = 0; iteration < 40; iteration++) {
                    Map<String, Object> page = store.agentDefinitionVersionPage(DEFINITION_ID, 0, 30);
                    int current = num(map(page, "definition"), "version", 0);
                    assertEquals(current, objects(page.get("versions")).size());
                    assertEquals(current, numbers(page).getFirst());
                    assertEquals(1, numbers(page).getLast());
                }
                return null;
            });
            start.countDown();
            writer.get(15, TimeUnit.SECONDS);
            reader.get(15, TimeUnit.SECONDS);
        }
    }

    @Test
    void frozenTaskResponsibilitiesAndPermissionsDoNotFollowRollbackOrReopen() throws Exception {
        Map<String, Object> snapshot = CollaborationPolicy.snapshot(store, "one", store.get("route", "route-one"), obj(),
            obj("enabled", true, "definitionIds", List.of(DEFINITION_ID), "definitionVersions", obj(DEFINITION_ID, 1)));
        Map<String, Object> task = obj("id", "frozen-task", "projectId", "one", "collaboration", snapshot,
            "contract", obj("permissions", List.of("read", "search"), "scope", List.of("src/**")));
        store.put("task", task);
        Map<String, Object> changed = new LinkedHashMap<>(first);
        changed.putAll(obj("expectedVersion", 1, "instructions", "Changed live instructions.", "capabilities", List.of("read", "search", "write")));
        catalog.saveAgentDefinition(changed);
        catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", 2, "version", 1));
        assertEquals(task, store.get("task", "frozen-task"));
        Map<String, Object> actor = objects(snapshot.get("definitions")).getFirst();
        assertEquals(1, num(actor, "version", 0));
        assertEquals("Inspect original evidence.", str(actor, "instructions"));
        assertFalse(AgentPermissions.has(AgentPermissions.narrow(obj("capabilities", List.of("read", "search")), actor, obj()), "write"));
        store.close();
        store = null;
        try (var reopened = new ExecutionStore(mapper, directory.toString())) {
            assertEquals(task, reopened.get("task", "frozen-task"));
            assertEquals(3, num(reopened.get("agentDefinition", DEFINITION_ID), "version", 0));
        }
        verifyNoInteractions(runtime);
    }

    @Test
    void invalidArgumentsAndStaleRevisionsLeaveCurrentAndHistoryUntouched() {
        edit(1, "Second auditor");
        Map<String, Object> current = store.get("agentDefinition", DEFINITION_ID);
        List<Map<String, Object>> history = store.list("agentDefinitionRevision");
        for (Map<String, Object> input : List.of(obj(), obj("version", 1), obj("expectedVersion", 2),
                obj("expectedVersion", 2, "version", 1, "enabled", true), obj("expectedVersion", 2, "version", 1, "source", "EDIT"))) {
            assertEquals(400, assertThrows(ApiException.class, () -> catalog.rollbackAgentDefinition(DEFINITION_ID, input)).status());
        }
        for (Object invalid : new Object[] {null, "2", 2.0, 1.5, false, 0, -1, 2147483648L}) {
            assertEquals(400, assertThrows(ApiException.class, () -> catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", invalid, "version", 1))).status());
            assertEquals(400, assertThrows(ApiException.class, () -> catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", 2, "version", invalid))).status());
        }
        assertEquals(400, assertThrows(ApiException.class, () -> catalog.rollbackAgentDefinition(DEFINITION_ID, null)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", 1, "version", 1))).status());
        assertEquals(400, assertThrows(ApiException.class, () -> catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", 2, "version", 2))).status());
        assertEquals(400, assertThrows(ApiException.class, () -> catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", 2, "version", 9))).status());
        assertEquals(404, assertThrows(ApiException.class, () -> store.agentDefinitionVersion("missing", 1)).status());
        assertEquals(400, assertThrows(ApiException.class, () -> store.agentDefinitionVersion(DEFINITION_ID, 0)).status());
        for (int[] page : List.of(new int[] {-1, 15}, new int[] {0, 0}, new int[] {0, 31})) {
            assertEquals(400, assertThrows(ApiException.class, () -> store.agentDefinitionVersionPage(DEFINITION_ID, page[0], page[1])).status());
        }
        assertEquals(current, store.get("agentDefinition", DEFINITION_ID));
        assertEquals(history, store.list("agentDefinitionRevision"));
        assertNoExecution();
    }

    @Test
    void allSavePathsRejectIntegerVersionOverflowWithoutArchiving() {
        Map<String, Object> maximum = new LinkedHashMap<>(first);
        maximum.put("version", Integer.MAX_VALUE);
        store.put("agentDefinition", maximum);
        Map<String, Object> input = new LinkedHashMap<>(maximum);
        input.put("expectedVersion", Integer.MAX_VALUE);
        String markdown = str(catalog.exportAgentDefinitionMarkdown(DEFINITION_ID), "markdown");
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.saveAgentDefinition(input)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.importAgentDefinitionMarkdown(obj("markdown", markdown, "expectedVersion", Integer.MAX_VALUE))).status());
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", Integer.MAX_VALUE, "version", 1))).status());
        Map<String, Object> overflow = new LinkedHashMap<>(maximum);
        overflow.put("version", Integer.MIN_VALUE);
        assertEquals(409, assertThrows(ApiException.class, () -> store.saveAgentDefinition(overflow, maximum)).status());
        assertEquals(maximum, store.get("agentDefinition", DEFINITION_ID));
        assertTrue(store.list("agentDefinitionRevision").isEmpty());
        assertTrue(store.healthy());
    }

    @Test
    void missingHistoricalVersionsAreNeverFabricatedFromTheCurrentDefinition() {
        Map<String, Object> fifth = new LinkedHashMap<>(first);
        fifth.putAll(obj("version", 5, "name", "Only stored version"));
        store.put("agentDefinition", fifth);
        Map<String, Object> page = store.agentDefinitionVersionPage(DEFINITION_ID, 0, 15);
        assertEquals(List.of(5), numbers(page));
        assertFalse(bool(page, "hasMore", true));
        assertEquals(0, num(page, "next", -1));
        assertEquals(404, assertThrows(ApiException.class, () -> store.agentDefinitionVersion(DEFINITION_ID, 1)).status());
        assertEquals(404, assertThrows(ApiException.class, () -> catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", 5, "version", 1))).status());
        assertEquals(fifth, store.get("agentDefinition", DEFINITION_ID));
    }

    @Test
    void duplicateVersionsBlockBrowsingRollbackSavingAndWorkflowActorSelection() {
        edit(1, "Second auditor");
        Map<String, Object> duplicate = new LinkedHashMap<>(store.list("agentDefinitionRevision").getFirst());
        duplicate.put("id", "duplicate-archive");
        store.put("agentDefinitionRevision", duplicate);
        assertHistoryRejected();
        assertEquals(409, assertThrows(ApiException.class, () -> edit(2, "Cannot replace history")).status());
        assertEquals(409, assertThrows(ApiException.class, () -> new WorkflowCatalog(store).save(workflowInput())).status());
        assertEquals(2, store.list("agentDefinitionRevision").size());
        assertTrue(store.list("workflowDefinition").isEmpty());
        assertTrue(store.healthy());
        assertNoExecution();
    }

    @Test
    void damagedWrappersRecordsAndMetadataAreRejectedWithoutRepairingTheArchive() {
        edit(1, "Second auditor");
        Map<String, Object> original = store.list("agentDefinitionRevision").getFirst();
        List<Map<String, Object>> damaged = new ArrayList<>();
        for (Map<String, Object> fields : List.of(obj("definitionId", "other-definition"), obj("record", "not a record"), obj("createdAt", null))) {
            Map<String, Object> revision = new LinkedHashMap<>(original);
            revision.putAll(fields);
            damaged.add(revision);
        }
        for (Map<String, Object> fields : List.of(obj("id", "other-definition"), obj("version", "1"), obj("version", 1.5), obj("version", 2),
                obj("scope", List.of("../outside")), obj("capabilities", List.of("unknown")), obj("instructions", null),
                obj("builtin", "true"), obj("sourceVersion", 1), obj("source", "ROLLBACK"))) {
            Map<String, Object> record = new LinkedHashMap<>(first), revision = new LinkedHashMap<>(original);
            record.putAll(fields);
            revision.put("record", record);
            damaged.add(revision);
        }
        for (Map<String, Object> revision : damaged) {
            store.put("agentDefinitionRevision", revision);
            assertHistoryRejected();
            assertEquals(revision, store.get("agentDefinitionRevision", str(original, "id")));
            assertTrue(store.healthy());
        }
    }

    @Test
    void mismatchedStoredArchiveIdentityAndOwnedNullRecordsAreRejectedAsHistoryConflicts() throws Exception {
        edit(1, "Second auditor");
        Map<String, Object> revision = store.list("agentDefinitionRevision").getFirst();
        String storedId = str(revision, "id");
        revision.put("id", "different-body-identity");
        replaceArchiveBody(storedId, mapper.writeValueAsString(revision));
        assertHistoryRejected();
        replaceArchiveBody(storedId, mapper.writeValueAsString(obj("id", storedId, "definitionId", DEFINITION_ID, "record", null, "createdAt", now())));
        assertHistoryRejected();
        assertTrue(store.healthy());
    }

    @Test
    void unrelatedDamagedHistoryDoesNotBlockThisDefinitionsBrowsingOrPureDisable() throws Exception {
        edit(1, "Second auditor");
        Map<String, Object> unrelated = obj("id", "unrelated-damaged", "definitionId", "other-definition", "record", null, "createdAt", now());
        store.put("agentDefinitionRevision", unrelated);
        store.put("agentDefinitionRevision", obj("id", "unattributable-body"));
        replaceArchiveBody("unattributable-body", "null");
        assertEquals(List.of(2, 1), numbers(store.agentDefinitionVersionPage(DEFINITION_ID, 0, 15)));
        assertEquals(first, store.agentDefinitionVersion(DEFINITION_ID, 1));
        Map<String, Object> input = new LinkedHashMap<>(store.get("agentDefinition", DEFINITION_ID));
        input.putAll(obj("expectedVersion", 2, "enabled", false));
        assertFalse(bool(catalog.saveAgentDefinition(input), "enabled", true));
        assertEquals(unrelated, store.get("agentDefinitionRevision", "unrelated-damaged"));
        assertEquals(List.of(3, 2, 1), numbers(store.agentDefinitionVersionPage(DEFINITION_ID, 0, 15)));
        assertTrue(store.healthy());
    }

    @Test
    void damagedHistoryAllowsOnlyPureCurrentDisableAndStopsAnExistingSessionBeforeItsNextModelCall() {
        edit(1, "Second auditor");
        Map<String, Object> duplicate = new LinkedHashMap<>(store.list("agentDefinitionRevision").getFirst());
        duplicate.put("id", "duplicate-archive");
        store.put("agentDefinitionRevision", duplicate);
        Map<String, Object> current = store.get("agentDefinition", DEFINITION_ID);
        Map<String, Object> disable = new LinkedHashMap<>(current);
        disable.putAll(obj("expectedVersion", 2, "enabled", false, "source", "ROLLBACK", "sourceVersion", 1));
        for (Map<String, Object> changed : List.of(obj("name", "Other name"), obj("instructions", "Other instructions"), obj("role", "developer"),
                obj("capabilities", List.of("read", "search", "write")), obj("capabilities", List.of("read", "search", "delegate")), obj("scope", List.of("**")), obj("maxCalls", 100),
                obj("projectId", "two"), obj("routeId", "route-two"))) {
            Map<String, Object> request = new LinkedHashMap<>(disable);
            request.putAll(changed);
            assertEquals(409, assertThrows(ApiException.class, () -> catalog.saveAgentDefinition(request)).status());
        }
        store.put("task", obj("id", "running-task", "state", "RUNNING", "locks", obj()));
        Map<String, Object> frozenRun = obj("id", "running-agent", "taskId", "running-task", "state", "RUNNING", "kind", "SUBAGENT",
            "definitionId", DEFINITION_ID, "definitionVersion", 2, "permissions", obj("capabilities", List.of("read", "search")));
        store.put("agentRun", frozenRun);
        ExecutionWorker worker = mock(ExecutionWorker.class);
        when(worker.current("running-task")).thenReturn(true);
        ResourceManager resources = mock(ResourceManager.class);
        try (var workers = Executors.newSingleThreadExecutor()) {
            TeamCoordinator.Session session = new TeamCoordinator(store, catalog, runtime, resources, mapper, null, workers, worker)
                .session("running-task", "running-agent", "workspace", store.get("route", "route-one"), () -> false);
            assertDoesNotThrow(session::checkCurrent);
            Map<String, Object> disabled = catalog.saveAgentDefinition(disable);
            assertFalse(bool(disabled, "enabled", true));
            assertEquals(3, num(disabled, "version", 0));
            assertEquals("EDIT", str(disabled, "source"));
            assertFalse(disabled.containsKey("sourceVersion"));
            assertThrows(CancellationException.class, session::checkCurrent);
            assertThrows(CancellationException.class, session::acquireModel);
            verifyNoInteractions(resources);
        }
        assertEquals(frozenRun, store.get("agentRun", "running-agent"));
        assertEquals(3, store.list("agentDefinitionRevision").size());
        assertEquals(duplicate, store.get("agentDefinitionRevision", "duplicate-archive"));
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.saveAgentDefinition(disable)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> store.agentDefinitionVersionPage(DEFINITION_ID, 0, 15)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", 3, "version", 1))).status());
        assertTrue(store.list("modelRequest").isEmpty());
        assertTrue(store.list("operation").isEmpty());
        assertTrue(store.healthy());
    }

    @Test
    void damagedHistoryCannotBlockDisablingBuiltinVersionOneOrEquivalentLegacyPermissionFormatting() throws Exception {
        try (var builtinStore = new ExecutionStore(mapper, directory.resolve("builtin-fixture").toString())) {
            WorkbenchCatalog builtinCatalog = new WorkbenchCatalog(builtinStore, runtime, new PlanValidator());
            builtinCatalog.defaults();
            Map<String, Object> builtin = builtinStore.get("agentDefinition", "agent-research");
            assertEquals(List.of("read", "search", "delegate"), builtin.get("capabilities"));
            builtinStore.put("agentDefinitionRevision", obj("id", "damaged-builtin-archive", "definitionId", "agent-research", "record", null, "createdAt", now()));
            Map<String, Object> disable = new LinkedHashMap<>(builtin);
            disable.putAll(obj("expectedVersion", 1, "enabled", false));
            Map<String, Object> disabled = builtinCatalog.saveAgentDefinition(disable);
            assertEquals(2, num(disabled, "version", 0));
            assertFalse(bool(disabled, "enabled", true));
            for (String key : List.of("capabilities", "scope", "createdAt", "builtin")) assertEquals(builtin.get(key), disabled.get(key), key);
            assertEquals(409, assertThrows(ApiException.class, () -> builtinStore.agentDefinitionVersionPage("agent-research", 0, 15)).status());
            assertTrue(builtinStore.list("agentDefinitionRevision").stream().anyMatch(revision -> builtin.equals(map(revision, "record"))));
            Map<String, Object> legacy = builtinStore.get("agentDefinition", "agent-developer");
            legacy.put("scope", List.of("src\\**", "docs/**", "src\\**"));
            builtinStore.put("agentDefinition", legacy);
            builtinStore.put("agentDefinitionRevision", obj("id", "damaged-legacy-archive", "definitionId", "agent-developer", "record", null, "createdAt", now()));
            Map<String, Object> legacyDisable = new LinkedHashMap<>(legacy);
            legacyDisable.putAll(obj("expectedVersion", 1, "enabled", false, "scope", List.of("docs/**", "src/**")));
            Map<String, Object> legacyDisabled = builtinCatalog.saveAgentDefinition(legacyDisable);
            assertFalse(bool(legacyDisabled, "enabled", true));
            assertEquals(legacy.get("scope"), legacyDisabled.get("scope"));
            assertEquals(legacy.get("capabilities"), legacyDisabled.get("capabilities"));
            assertTrue(builtinStore.healthy());
        }
        verifyNoInteractions(runtime);
    }

    @Test
    void failedCurrentWriteRollsBackItsHistoryArchiveAndRetainsBothOriginalVersionsAcrossReopen() throws Exception {
        Map<String, Object> second = edit(1, "Second auditor");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("workbench.sqlite")); var sql = connection.createStatement()) {
            sql.execute("CREATE TRIGGER reject_agent_pointer BEFORE INSERT ON entities WHEN new.kind='agentDefinition' AND json_extract(new.body,'$.version')=3 BEGIN SELECT RAISE(ABORT,'injected responsibility persistence failure'); END");
        }
        assertEquals(503, assertThrows(ApiException.class, () -> catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", 2, "version", 1))).status());
        assertFalse(store.healthy());
        store.close();
        store = null;
        try (var reopened = new ExecutionStore(mapper, directory.toString())) {
            assertEquals(second, reopened.get("agentDefinition", DEFINITION_ID));
            assertEquals(first, reopened.agentDefinitionVersion(DEFINITION_ID, 1));
            assertEquals(List.of(2, 1), numbers(reopened.agentDefinitionVersionPage(DEFINITION_ID, 0, 15)));
            assertEquals(1, reopened.list("agentDefinitionRevision").size());
        }
    }

    @Test
    void legacyDefinitionsWithoutTimestampsStayReadableAndOnlyCurrentStoreBytesAreArchived() {
        Map<String, Object> legacy = new LinkedHashMap<>(first);
        for (String field : List.of("createdAt", "updatedAt", "source", "builtin")) legacy.remove(field);
        store.put("agentDefinition", legacy);
        Map<String, Object> forgedPrevious = new LinkedHashMap<>(legacy), second = new LinkedHashMap<>(legacy);
        forgedPrevious.put("instructions", "Forged archive contents");
        second.putAll(obj("version", 2, "instructions", "Actual second contents"));
        store.saveAgentDefinition(second, forgedPrevious);
        assertEquals(legacy, store.agentDefinitionVersion(DEFINITION_ID, 1));
        assertEquals(second, store.agentDefinitionVersion(DEFINITION_ID, 2));
        assertNull(store.agentDefinitionVersion(DEFINITION_ID, 1).get("createdAt"));
    }

    private Map<String, Object> edit(int previous, String name) {
        Map<String, Object> input = new LinkedHashMap<>(store.get("agentDefinition", DEFINITION_ID));
        input.putAll(obj("expectedVersion", previous, "name", name));
        return catalog.saveAgentDefinition(input);
    }

    private List<Integer> numbers(Map<String, Object> page) {
        return objects(page.get("versions")).stream().map(version -> num(version, "version", 0)).toList();
    }

    private Map<String, Object> route(String routeId, boolean enabled) {
        return obj("id", routeId, "version", 1, "name", routeId, "engine", "API", "model", "fixture", "provider", "fixture",
            "baseUrl", "http://127.0.0.1:19999/v1", "enabled", enabled);
    }

    private void assertHistoryRejected() {
        assertEquals(409, assertThrows(ApiException.class, () -> store.agentDefinitionVersionPage(DEFINITION_ID, 0, 15)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> store.agentDefinitionVersion(DEFINITION_ID, 1)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.rollbackAgentDefinition(DEFINITION_ID, obj("expectedVersion", 2, "version", 1))).status());
        assertEquals(2, num(store.get("agentDefinition", DEFINITION_ID), "version", 0));
    }

    private void replaceArchiveBody(String storedId, String body) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("workbench.sqlite"));
                var query = connection.prepareStatement("UPDATE entities AS revision SET body=? WHERE revision.kind='agentDefinitionRevision' AND revision.id=?")) {
            query.setString(1, body);
            query.setString(2, storedId);
            assertEquals(1, query.executeUpdate());
        }
    }

    private Map<String, Object> workflowInput() {
        Map<String, Object> node = obj("id", "source", "kind", "INVESTIGATE", "title", "Inspect evidence", "role", "researcher", "goal", "Inspect source",
            "definitionId", DEFINITION_ID, "definitionVersion", 1, "dependencies", List.of(), "inputs", List.of("goal"), "outputs", List.of("source:result"),
            "scope", List.of("src/**"), "permissions", List.of("read", "search"), "maxCalls", 2,
            "acceptance", List.of("Retain original evidence"), "termination", "Complete or cancel");
        return obj("name", "Historical actor selection", "projectId", "one", "dsl",
            obj("dslVersion", 1, "inputs", List.of("goal", "contract", "context", "baseline"), "maxParallel", 2, "nodes", List.of(node)));
    }

    private void assertNoExecution() {
        for (String kind : List.of("task", "operation", "agentRun", "modelRequest", "workflowRun", "workflowNodeAttempt", "workerLease")) assertTrue(store.list(kind).isEmpty(), kind);
        verifyNoInteractions(runtime);
    }
}
