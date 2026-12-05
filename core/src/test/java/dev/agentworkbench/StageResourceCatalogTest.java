package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.id;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StageResourceCatalogTest {
    private static final String RESOURCE_ID = "10000000-0000-4000-8000-000000000001";
    @TempDir Path directory;
    private ExecutionStore store;
    private StageResourceCatalog catalog;

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(new ObjectMapper(), directory.toString());
        catalog = new StageResourceCatalog(store);
        store.put("project", obj("id", "one"));
        store.put("project", obj("id", "two"));
    }

    @AfterEach
    void close() throws Exception { if (store != null) store.close(); }

    private Map<String, Object> input(String resourceId, String name) {
        return obj("id", resourceId, "name", name, "description", "Coordinates participating nodes in this core only",
            "capacity", 2, "projectIds", new ArrayList<>(List.of("two", "one")));
    }

    @Test
    void explicitClientIdentityAndImmutableVersionSurviveListAndReopen() throws Exception {
        Map<String, Object> source = input(RESOURCE_ID, " Local test environment ");
        Map<String, Object> created = catalog.create(source);
        assertEquals(RESOURCE_ID, created.get("id"));
        assertEquals("Local test environment", created.get("name"));
        assertEquals(List.of("one", "two"), created.get("projectIds"));
        assertEquals(StageResourceCatalog.SCOPE, created.get("scope"));
        assertTrue(bool(created, "enabled", false));
        source.put("name", "Changed after save");
        source.put("projectIds", List.of("two"));
        Map<String, Object> envelope = catalog.list("one");
        assertEquals(1, envelope.get("protocolVersion"));
        assertEquals(StageResourceCatalog.SCOPE, envelope.get("scope"));
        assertEquals(List.of(created), envelope.get("definitions"));
        assertEquals("declared:" + RESOURCE_ID, StageResourceCatalog.resourceKey(RESOURCE_ID));
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.create(input(RESOURCE_ID, "Duplicate original identity"))).status());
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.create(input(id(), "Local test environment"))).status());
        store.close(); store = null;
        try (ExecutionStore reopened = new ExecutionStore(new ObjectMapper(), directory.toString())) {
            StageResourceCatalog restored = new StageResourceCatalog(reopened);
            assertEquals(List.of(created), restored.list("").get("definitions"));
            assertEquals(2, restored.historicalBinding(RESOURCE_ID, 1, "one").get("capacity"));
            assertEquals(created, map(reopened.get("stageResourceVersion", RESOURCE_ID + ":v1"), "record"));
        }
    }

    @Test
    void malformedRegistryInputCannotWritePartialDefinitionsOrHistory() {
        for (Map<String, Object> mutation : List.of(obj("id", "1-1-1-1-1"), obj("name", " "), obj("description", 42),
                obj("capacity", "2"), obj("capacity", 0), obj("capacity", 65), obj("capacity", 1.5), obj("capacity", Long.MAX_VALUE),
                obj("projectIds", List.of()), obj("projectIds", List.of("one", "one")), obj("projectIds", List.of(42)),
                obj("projectIds", List.of("one", "../two")), obj("projectIds", null), obj("enabled", true), obj("externalCredentials", "not accepted"))) {
            Map<String, Object> malformed = input(RESOURCE_ID, "Malformed");
            malformed.putAll(mutation);
            assertEquals(400, assertThrows(ApiException.class, () -> catalog.create(malformed)).status());
        }
        Map<String, Object> missing = input(RESOURCE_ID, "Missing description");
        missing.remove("description");
        assertEquals(400, assertThrows(ApiException.class, () -> catalog.create(missing)).status());
        Map<String, Object> unknown = input(RESOURCE_ID, "Unknown project");
        unknown.put("projectIds", List.of("missing"));
        assertEquals(404, assertThrows(ApiException.class, () -> catalog.create(unknown)).status());
        assertTrue(store.list("stageResourceDefinition").isEmpty());
        assertTrue(store.list("stageResourceVersion").isEmpty());
        assertTrue(store.healthy());
    }

    @Test
    void projectFilteringAndGlobalTemplateResolutionDoNotWidenActualProjectMembership() {
        Map<String, Object> restricted = input(RESOURCE_ID, "Project one only");
        restricted.put("projectIds", List.of("one"));
        catalog.create(restricted);
        assertEquals(1, objects(catalog.list("one").get("definitions")).size());
        assertTrue(objects(catalog.list("two").get("definitions")).isEmpty());
        assertEquals(1, catalog.bindings(List.of(RESOURCE_ID), "").size());
        assertEquals(403, assertThrows(ApiException.class, () -> catalog.bindings(List.of(RESOURCE_ID), "two")).status());
        assertEquals(403, assertThrows(ApiException.class, () -> catalog.historicalBinding(RESOURCE_ID, 1, "two")).status());
        assertEquals(404, assertThrows(ApiException.class, () -> catalog.list("missing")).status());
        assertTrue(store.list("modelRequest").isEmpty());
        assertTrue(store.list("operation").isEmpty());
        assertTrue(store.list("workflowResourceLease").isEmpty());
    }

    @Test
    void casToggleRetainsHistoryAndPinnedBindingRequiresItsOriginalCurrentVersion() {
        Map<String, Object> created = catalog.create(input(RESOURCE_ID, "CAS resource"));
        List<Map<String, Object>> bindings = catalog.bindings(List.of(RESOURCE_ID), "one");
        assertFalse(bindings.getFirst().containsKey("enabled"));
        assertEquals(created, catalog.setEnabled(RESOURCE_ID, obj("expectedVersion", 1, "enabled", true)));
        assertEquals(1, store.list("stageResourceVersion").size());
        Map<String, Object> disabled = catalog.setEnabled(RESOURCE_ID, obj("expectedVersion", 1, "enabled", false));
        assertEquals(2, num(disabled, "version", 0));
        assertFalse(bool(disabled, "enabled", true));
        assertEquals(bindings.getFirst(), catalog.historicalBinding(RESOURCE_ID, 1, "one"));
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.requireCurrent(bindings, "one")).status());
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.bindings(List.of(RESOURCE_ID), "one")).status());
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.setEnabled(RESOURCE_ID, obj("expectedVersion", 1, "enabled", true))).status());
        catalog.setEnabled(RESOURCE_ID, obj("expectedVersion", 2, "enabled", true));
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.requireCurrent(bindings, "one")).status());
        assertDoesNotThrow(() -> catalog.requireCurrent(catalog.bindings(List.of(RESOURCE_ID), "one"), "one"));
        assertEquals(created, map(store.get("stageResourceVersion", RESOURCE_ID + ":v1"), "record"));
        Map<String, Object> altered = new LinkedHashMap<>(bindings.getFirst());
        altered.put("capacity", 64);
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.requireCurrent(List.of(altered), "one")).status());
        altered.put("capacity", 2); altered.put("enabled", true);
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.requireCurrent(List.of(altered), "one")).status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"WAITING", "HELD", "UNKNOWN"})
    void disablingCannotBypassAnyUnreleasedOriginalReservation(String state) {
        catalog.create(input(RESOURCE_ID, "Reserved resource"));
        Map<String, Object> record = obj("id", "original-attempt", "state", state, "bindings", catalog.bindings(List.of(RESOURCE_ID), "one"));
        store.put("workflowResourceLease", record);
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.setEnabled(RESOURCE_ID, obj("expectedVersion", 1, "enabled", false))).status());
        assertEquals(1, num(store.get("stageResourceDefinition", RESOURCE_ID), "version", 0));
        assertEquals(record, store.get("workflowResourceLease", "original-attempt"));
        record.put("state", "RELEASED"); store.put("workflowResourceLease", record);
        assertEquals(2, num(catalog.setEnabled(RESOURCE_ID, obj("expectedVersion", 1, "enabled", false)), "version", 0));
    }

    @Test
    void multipleCatalogInstancesShareOneVersionCasAndCreationLimit() throws Exception {
        catalog.create(input(RESOURCE_ID, "Concurrent CAS"));
        StageResourceCatalog other = new StageResourceCatalog(store);
        Callable<Integer> update = () -> {
            try { other.setEnabled(RESOURCE_ID, obj("expectedVersion", 1, "enabled", false)); return 200; }
            catch (ApiException exception) { return exception.status(); }
        };
        try (var executor = Executors.newFixedThreadPool(2)) {
            List<Integer> statuses = new ArrayList<>();
            for (var future : executor.invokeAll(List.of(update, update))) statuses.add(future.get());
            assertEquals(List.of(200, 409), statuses.stream().sorted().toList());
        }
        for (int number = 1; number < 64; number++) catalog.create(input(id(), "Capacity definition " + number));
        assertEquals(64, objects(catalog.list("").get("definitions")).size());
        assertEquals(409, assertThrows(ApiException.class, () -> other.create(input(id(), "Sixty fifth"))).status());
        assertEquals(65, store.list("stageResourceVersion").size());
    }

    @Test
    void failedCurrentWriteRollsBackBothRegistryRecordsAcrossReopen() throws Exception {
        catalog.create(input(RESOURCE_ID, "Atomic history"));
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("workbench.sqlite")); var sql = connection.createStatement()) {
            sql.execute("CREATE TRIGGER reject_resource_pointer BEFORE INSERT ON entities WHEN new.kind='stageResourceDefinition' AND json_extract(new.body,'$.version')=2 BEGIN SELECT RAISE(ABORT,'injected registry persistence failure'); END");
        }
        assertEquals(503, assertThrows(ApiException.class, () -> catalog.setEnabled(RESOURCE_ID, obj("expectedVersion", 1, "enabled", false))).status());
        assertFalse(store.healthy());
        store.close(); store = null;
        try (ExecutionStore reopened = new ExecutionStore(new ObjectMapper(), directory.toString())) {
            assertEquals(1, num(reopened.get("stageResourceDefinition", RESOURCE_ID), "version", 0));
            assertTrue(bool(reopened.get("stageResourceDefinition", RESOURCE_ID), "enabled", false));
            assertNotNull(reopened.find("stageResourceVersion", RESOURCE_ID + ":v1"));
            assertNull(reopened.find("stageResourceVersion", RESOURCE_ID + ":v2"));
        }
    }

    @Test
    void mutablePointerOrHistoricalCorruptionNeverRepairsOrRepinsOriginalBindings() {
        catalog.create(input(RESOURCE_ID, "Original registry"));
        Map<String, Object> original = store.get("stageResourceVersion", RESOURCE_ID + ":v1");
        Map<String, Object> corrupted = store.get("stageResourceDefinition", RESOURCE_ID);
        corrupted.put("capacity", 64); store.put("stageResourceDefinition", corrupted);
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.historicalBinding(RESOURCE_ID, 1, "one")).status());
        assertEquals(64, store.get("stageResourceDefinition", RESOURCE_ID).get("capacity"));
        store.put("stageResourceDefinition", map(original, "record"));
        original.put("definitionId", id()); store.put("stageResourceVersion", original);
        assertEquals(409, assertThrows(ApiException.class, () -> catalog.bindings(List.of(RESOURCE_ID), "one")).status());
    }
}
