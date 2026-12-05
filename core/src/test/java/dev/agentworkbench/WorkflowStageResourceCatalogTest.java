package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowStageResourceCatalogTest {
    private static final String RESOURCE_ID = "10000000-0000-4000-8000-000000000001";
    private static final String OTHER_ID = "20000000-0000-4000-8000-000000000002";
    @TempDir Path directory;
    private ExecutionStore store;
    private WorkflowCatalog workflows;

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(new ObjectMapper(), directory.toString());
        workflows = new WorkflowCatalog(store);
        store.put("project", obj("id", "one"));
        store.put("project", obj("id", "two"));
        store.put("agentDefinition", obj("id", "agent", "version", 1, "projectId", "", "routeId", "", "name", "Resource researcher",
            "role", "researcher", "instructions", "Preserve original sources", "capabilities", List.of("read", "search"),
            "scope", List.of("src/**"), "maxCalls", 2, "enabled", true));
        store.put("route", obj("id", "route", "version", 1, "name", "Root", "engine", "API", "enabled", true,
            "baseUrl", "http://127.0.0.1:18999/v1", "model", "fixture"));
    }

    @AfterEach
    void close() throws Exception { if (store != null) store.close(); }

    private Map<String, Object> resource(String id, String name) {
        return workflows.stageResources().create(obj("id", id, "name", name, "description", "Local-core logical reservation only",
            "capacity", 1, "projectIds", List.of("one")));
    }

    private Map<String, Object> edit(String projectId, List<String> resources) {
        Map<String, Object> node = WorkflowDslTest.node("source", List.of());
        if (!resources.isEmpty()) node.put("resources", resources);
        return obj("name", "Resource workflow", "projectId", projectId, "dsl", WorkflowDslTest.graph(List.of(node)));
    }

    private Map<String, Object> task(String projectId) {
        return obj("id", "task", "projectId", projectId, "routeSnapshot", store.get("route", "route"), "locks", obj(),
            "contract", obj("permissions", List.of("read", "search"), "scope", List.of("src/**")),
            "collaboration", obj("enabled", false), "mcpAuthorization", obj("bindings", List.of()));
    }

    private Map<String, Object> selection(Map<String, Object> version) {
        return obj("definitionId", version.get("definitionId"), "version", version.get("version"), "digest", version.get("digest"));
    }

    @Test
    void positiveValidationAndSaveResolveEveryDeclaredNodeWithoutAllocatingAnything() {
        Map<String, Object> unknown = edit("one", List.of(RESOURCE_ID));
        assertFalse(Boolean.TRUE.equals(workflows.validate(map(unknown, "dsl")).get("valid")));
        assertFalse(Boolean.TRUE.equals(workflows.validateDefinition(obj("projectId", "one", "dsl", unknown.get("dsl"))).get("valid")));
        assertEquals(400, assertThrows(ApiException.class, () -> workflows.save(unknown)).status());
        assertTrue(store.list("workflowDefinition").isEmpty());
        resource(RESOURCE_ID, "Original local resource");
        assertTrue(Boolean.TRUE.equals(workflows.validateDefinition(obj("projectId", "one", "dsl", unknown.get("dsl"))).get("valid")));
        assertFalse(Boolean.TRUE.equals(workflows.validateDefinition(obj("projectId", "two", "dsl", unknown.get("dsl"))).get("valid")));
        assertEquals(403, assertThrows(ApiException.class, () -> workflows.save(edit("two", List.of(RESOURCE_ID)))).status());
        Map<String, Object> second = WorkflowDslTest.node("second", List.of());
        second.put("resources", List.of(OTHER_ID));
        Map<String, Object> multi = edit("one", List.of(RESOURCE_ID));
        objects(map(multi, "dsl").get("nodes")).add(second);
        assertEquals(400, assertThrows(ApiException.class, () -> workflows.save(multi)).status());
        assertTrue(store.list("workflowDefinition").isEmpty());
        assertTrue(store.list("workflowVersion").isEmpty());
        assertTrue(store.list("workflowResourceLease").isEmpty());
        assertTrue(store.list("modelRequest").isEmpty());
        assertTrue(store.list("operation").isEmpty());
    }

    @Test
    void globalDefinitionStillRequiresActualProjectMembershipAtReadinessAndSelection() {
        resource(RESOURCE_ID, "One project reservation");
        Map<String, Object> version = map(workflows.save(edit("", List.of(RESOURCE_ID))), "version");
        Map<String, Object> allowed = workflows.readiness(task("one"), selection(version));
        assertTrue(objects(allowed.get("nodes")).getFirst().containsKey("resources"));
        assertEquals(List.of(), allowed.get("blockers"));
        assertEquals("WORKFLOW_NODE_ATTEMPT", objects(allowed.get("nodes")).getFirst().get("resourceScope"));
        Map<String, Object> denied = workflows.readiness(task("two"), selection(version));
        assertFalse(((List<?>) denied.get("blockers")).isEmpty());
        assertEquals(List.of(), objects(denied.get("nodes")).getFirst().get("resources"));
        assertEquals(403, assertThrows(ApiException.class, () -> workflows.snapshot(task("two"), selection(version))).status());
        assertDoesNotThrow(() -> workflows.snapshot(task("one"), selection(version)));
        assertTrue(store.list("workflowResourceLease").isEmpty());
    }

    @Test
    void fixedTaskBindingRetainsOriginalVersionWhileNewSelectionUsesCurrentVersion() {
        resource(RESOURCE_ID, "Pinned reservation");
        Map<String, Object> version = map(workflows.save(edit("one", List.of(RESOURCE_ID))), "version");
        Map<String, Object> snapshot = workflows.snapshot(task("one"), selection(version));
        Map<String, Object> originalBinding = workflows.binding(snapshot, "source");
        List<Map<String, Object>> pinned = objects(originalBinding.get("resources"));
        assertEquals("one", snapshot.get("projectId"));
        assertEquals(1, pinned.getFirst().get("version"));
        assertFalse(pinned.getFirst().containsKey("enabled"));
        assertEquals(List.of("read", "search"), map(originalBinding, "permissions").get("capabilities"));
        workflows.stageResources().setEnabled(RESOURCE_ID, obj("expectedVersion", 1, "enabled", false));
        assertEquals(version, workflows.version(str(version, "definitionId"), 1));
        assertEquals(originalBinding, workflows.binding(snapshot, "source"));
        assertFalse(((List<?>) workflows.readiness(task("one"), selection(version)).get("blockers")).isEmpty());
        assertEquals(409, assertThrows(ApiException.class, () -> workflows.snapshot(task("one"), selection(version))).status());
        assertEquals(409, assertThrows(ApiException.class, () -> workflows.stageResources().requireCurrent(pinned, "one")).status());
        workflows.stageResources().setEnabled(RESOURCE_ID, obj("expectedVersion", 2, "enabled", true));
        Map<String, Object> updatedSnapshot = workflows.snapshot(task("one"), selection(version));
        assertEquals(3, objects(workflows.binding(updatedSnapshot, "source").get("resources")).getFirst().get("version"));
        assertNotEquals(snapshot.get("snapshotDigest"), updatedSnapshot.get("snapshotDigest"));
        assertEquals(1, objects(workflows.binding(snapshot, "source").get("resources")).getFirst().get("version"));
        assertEquals(409, assertThrows(ApiException.class, () -> workflows.stageResources().requireCurrent(pinned, "one")).status());
        assertTrue(store.list("workflowResourceLease").isEmpty());
    }

    @Test
    void recomputedDigestCannotHideMalformedMissingOrRepinnedHistoricalResources() {
        resource(RESOURCE_ID, "First reservation");
        resource(OTHER_ID, "Other reservation");
        Map<String, Object> version = map(workflows.save(edit("one", List.of(RESOURCE_ID))), "version");
        for (Object malformed : new Object[] { null, obj("id", RESOURCE_ID), List.of("not a binding"), List.of(),
                workflows.stageResources().bindings(List.of(OTHER_ID), "one") }) {
            Map<String, Object> snapshot = workflows.snapshot(task("one"), selection(version));
            objects(snapshot.get("bindings")).getFirst().put("resources", malformed);
            snapshot.put("snapshotDigest", workflows.snapshotDigest(snapshot));
            assertEquals(409, assertThrows(ApiException.class, () -> workflows.binding(snapshot, "source")).status());
        }
        Map<String, Object> snapshot = workflows.snapshot(task("one"), selection(version));
        objects(objects(snapshot.get("bindings")).getFirst().get("resources")).getFirst().put("capacity", 64);
        snapshot.put("snapshotDigest", workflows.snapshotDigest(snapshot));
        assertEquals(409, assertThrows(ApiException.class, () -> workflows.binding(snapshot, "source")).status());
        Map<String, Object> wrongProject = workflows.snapshot(task("one"), selection(version));
        wrongProject.put("projectId", "two");
        wrongProject.put("snapshotDigest", workflows.snapshotDigest(wrongProject));
        assertEquals(403, assertThrows(ApiException.class, () -> workflows.binding(wrongProject, "source")).status());
        Map<String, Object> missingProject = workflows.snapshot(task("one"), selection(version));
        missingProject.remove("projectId");
        missingProject.put("snapshotDigest", workflows.snapshotDigest(missingProject));
        assertEquals(409, assertThrows(ApiException.class, () -> workflows.binding(missingProject, "source")).status());
    }

    @Test
    void oldResourceFreeSnapshotUsesExactOriginalDigestInputsAndNeverGainsDefaultFields() {
        Map<String, Object> version = map(workflows.save(edit("one", List.of())), "version");
        Map<String, Object> snapshot = workflows.snapshot(task("one"), selection(version));
        String oldDigest = WorkflowDsl.digest(obj("definitionId", snapshot.get("definitionId"), "version", snapshot.get("version"), "digest", snapshot.get("digest"),
            "dsl", snapshot.get("dsl"), "agentDefinitions", snapshot.get("agentDefinitions"), "bindings", snapshot.get("bindings")), new ObjectMapper());
        assertEquals(oldDigest, snapshot.get("snapshotDigest"));
        assertFalse(snapshot.containsKey("projectId"));
        assertFalse(workflows.binding(snapshot, "source").containsKey("resources"));
        assertFalse(workflows.binding(snapshot, "source").containsKey("resourceScope"));
        assertFalse(objects(workflows.readiness(task("one"), selection(version)).get("nodes")).getFirst().containsKey("resources"));
        objects(snapshot.get("bindings")).getFirst().put("resources", List.of());
        snapshot.put("snapshotDigest", workflows.snapshotDigest(snapshot));
        assertEquals(409, assertThrows(ApiException.class, () -> workflows.binding(snapshot, "source")).status());
    }

    @Test
    void exportsImportsAndRollbackKeepCanonicalDeclarationsAndNeverInventResourceAuthorization() {
        resource(RESOURCE_ID, "Exported reservation");
        resource(OTHER_ID, "Second exported reservation");
        Map<String, Object> first = map(workflows.save(edit("one", List.of(OTHER_ID, RESOURCE_ID))), "version");
        String definitionId = str(first, "definitionId");
        Map<String, Object> second = edit("one", List.of());
        second.putAll(obj("id", definitionId, "expectedVersion", 1));
        workflows.save(second);
        Map<String, Object> rolled = map(workflows.rollback(definitionId, obj("expectedVersion", 2, "version", 1)), "version");
        assertEquals(first.get("dsl"), rolled.get("dsl"));
        Map<String, Object> bundle = workflows.exported(definitionId, 1);
        assertEquals(List.of(RESOURCE_ID, OTHER_ID), objects(map(bundle, "dsl").get("nodes")).getFirst().get("resources"));
        assertFalse(bundle.containsKey("bindings"));
        Map<String, Object> imported = map(workflows.imported(obj("projectId", "one", "bundle", bundle)), "version");
        assertEquals(first.get("digest"), imported.get("digest"));
        assertEquals(403, assertThrows(ApiException.class, () -> workflows.imported(obj("projectId", "two", "bundle", bundle))).status());
        workflows.stageResources().setEnabled(RESOURCE_ID, obj("expectedVersion", 1, "enabled", false));
        assertEquals(bundle, workflows.exported(definitionId, 1));
        assertEquals(409, assertThrows(ApiException.class, () -> workflows.rollback(definitionId, obj("expectedVersion", 3, "version", 1))).status());
        assertTrue(store.list("workflowResourceLease").isEmpty());
    }
}
