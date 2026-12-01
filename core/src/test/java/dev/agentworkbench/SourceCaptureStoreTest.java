package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class SourceCaptureStoreTest {
    private static final String AUTHORITY = "a".repeat(64);
    private static final String CAPTURE_ID = "00000000-0000-0000-0000-000000000001";
    private static final String SNAPSHOT_ID = "00000000-0000-0000-0000-000000000002";
    private static final String TASK = "task-a";

    @TempDir Path directory;

    @Test
    void schemaThirteenMigrationAddsDedicatedTablesAndPreservesExistingData() throws Exception {
        try (var old = open()) { old.put("task", obj("id", "legacy", "goal", "preserved")); }
        sql("DROP TABLE source_analysis_views"); sql("DROP TABLE source_capture_authorities"); sql("DROP TABLE source_authorities"); sql("DROP TABLE source_snapshots"); sql("DROP TABLE source_captures"); sql("PRAGMA user_version=13");
        try (var migrated = open()) {
            assertEquals(ExecutionStore.SCHEMA_VERSION, scalar("PRAGMA user_version")); assertEquals("preserved", migrated.get("task", "legacy").get("goal"));
            assertEquals(2, scalar("SELECT COUNT(*) FROM sqlite_master WHERE name IN ('source_captures','source_snapshots') AND type='table'"));
            assertEquals(0, scalar("SELECT COUNT(*) FROM source_captures")); assertEquals(0, scalar("SELECT COUNT(*) FROM source_snapshots"));
            assertNull(migrated.sourceCapture(CAPTURE_ID)); assertNull(migrated.sourceSnapshot(SNAPSHOT_ID));
        }
    }

    @Test
    void initializationFailureRollsBackNewDdlAndSchemaVersionAndReleasesLock() throws Exception {
        sql("CREATE TABLE source_captures(capture_id TEXT PRIMARY KEY)"); sql("PRAGMA user_version=13");
        assertThrows(Exception.class, this::open);
        assertEquals(13, scalar("PRAGMA user_version"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM sqlite_master WHERE name IN ('source_snapshots','entities','events')"));
        sql("DROP TABLE source_captures");
        try (var restored = open()) { assertTrue(restored.healthy()); assertEquals(ExecutionStore.SCHEMA_VERSION, scalar("PRAGMA user_version")); }
    }

    @Test
    void intentReservesUniqueIdsAndHasNoConsumableSnapshot() throws Exception {
        try (var store = open()) {
            assertTrue(begin(store)); assertFalse(begin(store));
            assertFalse(store.beginSourceCapture(UUID.randomUUID().toString(), TASK, AUTHORITY, SNAPSHOT_ID));
            assertFalse(store.beginSourceCapture(CAPTURE_ID, "different-task", AUTHORITY, UUID.randomUUID().toString()));
            assertEquals("CAPTURING", store.sourceCapture(CAPTURE_ID).get("state"));
            assertNull(store.sourceSnapshot(SNAPSHOT_ID)); assertTrue(store.list("sourceCapture").isEmpty());
            assertTrue(store.list("sourceSnapshot").isEmpty()); assertEquals(0, events(store).size());
            assertFalse(store.sourceCapture(CAPTURE_ID).containsKey("manifestJson"));
        }
    }

    @Test
    void prepareRequiresMatchingTaskRevisionStateAuthorityAndReservedSnapshot() throws Exception {
        try (var store = open()) {
            assertTrue(begin(store));
            assertFalse(prepare(store, CAPTURE_ID, "foreign-task", AUTHORITY, SNAPSHOT_ID, 0, "CAPTURING"));
            assertFalse(prepare(store, CAPTURE_ID, TASK, "c".repeat(64), SNAPSHOT_ID, 0, "CAPTURING"));
            assertFalse(prepare(store, CAPTURE_ID, TASK, AUTHORITY, SNAPSHOT_ID, 1, "CAPTURING"));
            assertFalse(prepare(store, CAPTURE_ID, TASK, AUTHORITY, SNAPSHOT_ID, 0, "FAILED"));
            assertFalse(prepare(store, CAPTURE_ID, TASK, AUTHORITY, UUID.randomUUID().toString(), 0, "CAPTURING"));
            assertFalse(prepare(store, UUID.randomUUID().toString(), TASK, AUTHORITY, SNAPSHOT_ID, 0, "CAPTURING"));
            assertEquals("CAPTURING", store.sourceCapture(CAPTURE_ID).get("state"));
            assertEquals(0, scalar("SELECT COUNT(*) FROM source_snapshots")); assertEquals(0, events(store).size());
            assertTrue(prepare(store)); assertFalse(prepare(store));
            assertEquals("PREPARED", store.sourceCapture(CAPTURE_ID).get("state")); assertEquals(1, num(store.sourceCapture(CAPTURE_ID), "revision", -1));
            assertEquals("PREPARED", store.sourceSnapshot(SNAPSHOT_ID).get("state")); assertEquals(1, events(store).size());
            assertEquals("SOURCE_SNAPSHOT_PREPARED", str(events(store).getFirst(), "type"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"REJECTED", "FAILED", "UNKNOWN"})
    void captureTerminalStateIsACasAndCannotBePreparedLater(String terminal) throws Exception {
        try (var store = open()) {
            assertTrue(begin(store));
            assertFalse(store.transitionSourceCapture(CAPTURE_ID, "other", 0, "CAPTURING", AUTHORITY, terminal));
            assertFalse(store.transitionSourceCapture(CAPTURE_ID, TASK, 1, "CAPTURING", AUTHORITY, terminal));
            assertFalse(store.transitionSourceCapture(CAPTURE_ID, TASK, 0, "CAPTURING", "b".repeat(64), terminal));
            assertTrue(store.transitionSourceCapture(CAPTURE_ID, TASK, 0, "CAPTURING", AUTHORITY, terminal));
            assertFalse(store.transitionSourceCapture(CAPTURE_ID, TASK, 0, "CAPTURING", AUTHORITY, terminal));
            assertFalse(store.transitionSourceCapture(CAPTURE_ID, TASK, 1, terminal, AUTHORITY, "FAILED"));
            assertFalse(prepare(store)); assertEquals(terminal, store.sourceCapture(CAPTURE_ID).get("state"));
            assertEquals(1, num(store.sourceCapture(CAPTURE_ID), "revision", -1)); assertNull(store.sourceSnapshot(SNAPSHOT_ID));
        }
    }

    @Test
    void concurrentPreparationHasOneCasWinnerAndOneEvent() throws Exception {
        try (var store = open(); var pool = Executors.newFixedThreadPool(8)) {
            assertTrue(begin(store)); var ready = new CountDownLatch(8); var start = new CountDownLatch(1);
            List<java.util.concurrent.Future<Boolean>> results = new ArrayList<>();
            for (int index = 0; index < 8; index++) results.add(pool.submit(() -> {
                ready.countDown(); if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timed out");
                return prepare(store);
            }));
            assertTrue(ready.await(5, TimeUnit.SECONDS)); start.countDown();
            int winners = 0; for (var result : results) if (result.get(10, TimeUnit.SECONDS)) winners++;
            assertEquals(1, winners); assertEquals(1, scalar("SELECT COUNT(*) FROM source_snapshots")); assertEquals(1, events(store).size());
            assertTrue(store.healthy());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"snapshot", "event"})
    void failureAfterCaptureUpdateRollsBackEntirePreparationAndClosesStorage(String stage) throws Exception {
        try (var store = open()) {
            assertTrue(begin(store));
            if (stage.equals("snapshot")) sql("CREATE TRIGGER fail_source BEFORE INSERT ON source_snapshots BEGIN SELECT RAISE(ABORT,'snapshot fail'); END");
            else sql("CREATE TRIGGER fail_source BEFORE INSERT ON events WHEN NEW.type='SOURCE_SNAPSHOT_PREPARED' BEGIN SELECT RAISE(ABORT,'event fail'); END");
            ApiException rejected = assertThrows(ApiException.class, () -> prepare(store)); assertEquals(503, rejected.status());
            assertFalse(store.healthy()); assertEquals("CAPTURING", store.sourceCapture(CAPTURE_ID).get("state"));
            assertEquals(0, num(store.sourceCapture(CAPTURE_ID), "revision", -1)); assertNull(store.sourceSnapshot(SNAPSHOT_ID));
            assertEquals(0, scalar("SELECT COUNT(*) FROM source_snapshots")); assertEquals(0, events(store).size());
            assertEquals(503, assertThrows(ApiException.class, () -> store.beginSourceCapture(UUID.randomUUID().toString(), TASK, AUTHORITY, UUID.randomUUID().toString())).status());
        }
        sql("DROP TRIGGER fail_source");
        try (var reopened = open()) { assertTrue(prepare(reopened)); assertEquals(1, events(reopened).size()); }
    }

    @ParameterizedTest
    @ValueSource(strings = {"INVALIDATED", "CORRUPT", "DELETED"})
    void snapshotInvalidationIsAtomicAndIrreversible(String state) throws Exception {
        try (var store = open()) {
            assertTrue(begin(store)); assertTrue(prepare(store));
            assertFalse(store.transitionSourceSnapshot(SNAPSHOT_ID, "foreign", 0, AUTHORITY, state));
            assertFalse(store.transitionSourceSnapshot(SNAPSHOT_ID, TASK, 1, AUTHORITY, state));
            assertFalse(store.transitionSourceSnapshot(SNAPSHOT_ID, TASK, 0, "c".repeat(64), state));
            assertTrue(store.transitionSourceSnapshot(SNAPSHOT_ID, TASK, 0, AUTHORITY, state));
            assertFalse(store.transitionSourceSnapshot(SNAPSHOT_ID, TASK, 1, AUTHORITY, "DELETED"));
            assertEquals(state, store.sourceSnapshot(SNAPSHOT_ID).get("state")); assertEquals(1, num(store.sourceSnapshot(SNAPSHOT_ID), "revision", -1));
            assertEquals(2, events(store).size());
            assertEquals(400, assertThrows(ApiException.class, () -> store.transitionSourceSnapshot(SNAPSHOT_ID, TASK, 1, AUTHORITY, "PREPARED")).status());
        }
        try (var reopened = open()) { assertEquals(state, reopened.sourceSnapshot(SNAPSHOT_ID).get("state")); }
    }

    @Test
    void failedInvalidationEventRollsBackSnapshotState() throws Exception {
        try (var store = open()) {
            assertTrue(begin(store)); assertTrue(prepare(store));
            sql("CREATE TRIGGER fail_source BEFORE INSERT ON events WHEN NEW.type='SOURCE_SNAPSHOT_CORRUPT' BEGIN SELECT RAISE(ABORT,'event fail'); END");
            assertEquals(503, assertThrows(ApiException.class, () -> store.transitionSourceSnapshot(SNAPSHOT_ID, TASK, 0, AUTHORITY, "CORRUPT")).status());
            assertEquals("PREPARED", store.sourceSnapshot(SNAPSHOT_ID).get("state")); assertEquals(0, num(store.sourceSnapshot(SNAPSHOT_ID), "revision", -1));
            assertEquals(1, events(store).size()); assertFalse(store.healthy());
        }
    }

    @Test
    void canonicalMetadataSurvivesRestartAndIgnoresApplicationMapperPrettyPrinting() throws Exception {
        Metadata original = metadata(CAPTURE_ID, TASK, AUTHORITY, SNAPSHOT_ID);
        ObjectMapper applicationMapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        try (var store = new ExecutionStore(applicationMapper, directory.toString())) { assertTrue(begin(store)); assertTrue(prepare(store)); }
        try (var reopened = open()) {
            Map<String, Object> snapshot = reopened.sourceSnapshot(SNAPSHOT_ID);
            assertEquals(original.manifest(), snapshot.get("manifestJson")); assertEquals(original.coverage(), snapshot.get("coverageJson"));
            assertEquals(original.digest(), snapshot.get("manifestDigest")); assertEquals(SNAPSHOT_ID, reopened.sourceCapture(CAPTURE_ID).get("snapshotId"));
            assertEquals(1, events(reopened).size());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"manifest", "coverage", "whitespace"})
    void metadataReadRecordsCorruptionOnceAndNeverRepairsStoredBytes(String field) throws Exception {
        try (var store = open()) { assertTrue(begin(store)); assertTrue(prepare(store)); }
        if (field.equals("manifest")) sql("UPDATE source_snapshots SET manifest_digest='" + "f".repeat(64) + "'");
        else if (field.equals("coverage")) sql("UPDATE source_snapshots SET coverage_json='{}'");
        else sql("UPDATE source_snapshots SET manifest_json=' ' || manifest_json");
        try (var reopened = open()) {
            assertEquals(409, assertThrows(ApiException.class, () -> reopened.sourceSnapshot(SNAPSHOT_ID)).status()); assertTrue(reopened.healthy());
            assertEquals(1, scalar("SELECT COUNT(*) FROM source_snapshots WHERE state='CORRUPT' AND revision=1"));
            assertEquals(2, events(reopened).size()); assertEquals("SOURCE_SNAPSHOT_CORRUPT", str(events(reopened).getLast(), "type"));
            assertEquals(409, assertThrows(ApiException.class, () -> reopened.sourceSnapshot(SNAPSHOT_ID)).status()); assertEquals(2, events(reopened).size());
            assertFalse(reopened.transitionSourceSnapshot(SNAPSHOT_ID, TASK, 1, AUTHORITY, "INVALIDATED"));
        }
        try (var restarted = open()) { assertEquals(409, assertThrows(ApiException.class, () -> restarted.sourceSnapshot(SNAPSHOT_ID)).status()); assertEquals(2, events(restarted).size()); }
    }

    @Test
    void corruptionAuditFailureCannotPretendCorruptWasPersisted() throws Exception {
        try (var store = open()) { assertTrue(begin(store)); assertTrue(prepare(store)); }
        sql("UPDATE source_snapshots SET coverage_json='{}'");
        sql("CREATE TRIGGER fail_source BEFORE INSERT ON events WHEN NEW.type='SOURCE_SNAPSHOT_CORRUPT' BEGIN SELECT RAISE(ABORT,'event fail'); END");
        try (var reopened = open()) {
            assertEquals(503, assertThrows(ApiException.class, () -> reopened.sourceSnapshot(SNAPSHOT_ID)).status()); assertFalse(reopened.healthy());
            assertEquals(1, scalar("SELECT COUNT(*) FROM source_snapshots WHERE state='PREPARED' AND revision=0"));
            assertEquals(1, events(reopened).size());
        }
    }

    @Test
    void rejectedPayloadCannotReachAnyNewTableAndDoesNotPoisonHealthyStorage() throws Exception {
        try (var store = open()) {
            assertTrue(begin(store)); Metadata metadata = metadata(CAPTURE_ID, TASK, AUTHORITY, SNAPSHOT_ID);
            String payload = metadata.manifest().replace("\"files\":[]", "\"files\":[],\"content\":\"private source body\"");
            assertNotEquals(payload, metadata.manifest());
            assertEquals(400, assertThrows(ApiException.class, () -> store.prepareSourceSnapshot(CAPTURE_ID, TASK, 0, "CAPTURING", AUTHORITY, SNAPSHOT_ID,
                payload, metadata.coverage(), SourceSnapshotMetadata.digest(payload))).status());
            assertTrue(store.healthy()); assertNull(store.sourceSnapshot(SNAPSHOT_ID)); assertEquals(0, scalar("SELECT COUNT(*) FROM source_snapshots"));
            assertEquals(0, scalar("SELECT COUNT(*) FROM source_captures WHERE instr(task_id,'private source body')>0"));
            assertTrue(prepare(store));
        }
    }

    @Test
    void malformedCasArgumentsReturn400BeforeSqlAndKeepStorageHealthy() throws Exception {
        try (var store = open()) {
            assertTrue(begin(store));
            assertEquals(400, assertThrows(ApiException.class, () -> store.transitionSourceCapture(CAPTURE_ID, TASK, 0, null, AUTHORITY, "FAILED")).status());
            assertEquals(400, assertThrows(ApiException.class, () -> store.transitionSourceCapture(CAPTURE_ID, TASK, 0, "CAPTURING", AUTHORITY, null)).status());
            assertEquals(400, assertThrows(ApiException.class, () -> store.transitionSourceCapture(CAPTURE_ID, TASK, -1, "CAPTURING", AUTHORITY, "FAILED")).status());
            assertEquals(400, assertThrows(ApiException.class, () -> store.transitionSourceCapture(CAPTURE_ID, TASK, Long.MAX_VALUE, "CAPTURING", AUTHORITY, "FAILED")).status());
            assertEquals(400, assertThrows(ApiException.class, () -> store.beginSourceCapture("invalid", TASK, AUTHORITY, SNAPSHOT_ID)).status());
            assertEquals(400, assertThrows(ApiException.class, () -> store.beginSourceCapture(CAPTURE_ID, "task\nbody", AUTHORITY, SNAPSHOT_ID)).status());
            assertTrue(store.healthy());
        }
    }

    @Test
    void schemaFourteenMigrationPreservesLegacyMetadataWithoutInventingAuthority() throws Exception {
        Metadata original = metadata(CAPTURE_ID, TASK, AUTHORITY, SNAPSHOT_ID);
        try (var store = open()) { assertTrue(begin(store)); assertTrue(prepare(store)); }
        sql("DROP TABLE source_analysis_views"); sql("DROP TABLE source_capture_authorities"); sql("DROP TABLE source_authorities");
        sql("DROP INDEX source_snapshots_authority_reference"); sql("PRAGMA user_version=14");
        try (var migrated = open()) {
            assertEquals(ExecutionStore.SCHEMA_VERSION, scalar("PRAGMA user_version"));
            assertEquals(original.manifest(), migrated.sourceSnapshot(SNAPSHOT_ID).get("manifestJson"));
            assertEquals("PREPARED", migrated.sourceSnapshot(SNAPSHOT_ID).get("state"));
            assertNull(migrated.sourceSnapshotAuthority(SNAPSHOT_ID));
            assertEquals(3, scalar("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('source_authorities','source_capture_authorities','source_analysis_views')"));
            assertEquals(0, scalar("SELECT COUNT(*) FROM source_authorities")); assertEquals(0, scalar("SELECT COUNT(*) FROM source_capture_authorities"));
        }
    }

    private ExecutionStore open() throws Exception { return new ExecutionStore(new ObjectMapper(), directory.toString()); }
    private static boolean begin(ExecutionStore store) { return store.beginSourceCapture(CAPTURE_ID, TASK, AUTHORITY, SNAPSHOT_ID); }
    private static boolean prepare(ExecutionStore store) { return prepare(store, CAPTURE_ID, TASK, AUTHORITY, SNAPSHOT_ID, 0, "CAPTURING"); }
    private static boolean prepare(ExecutionStore store, String capture, String task, String authority, String snapshot, long revision, String state) {
        Metadata metadata = metadata(capture, task, authority, snapshot);
        return store.prepareSourceSnapshot(capture, task, revision, state, authority, snapshot, metadata.manifest(), metadata.coverage(), metadata.digest());
    }

    private record Metadata(String manifest, String coverage, String digest) { }

    private static Metadata metadata(String capture, String task, String authority, String snapshot) {
        try {
            var coverage = obj("schemaVersion", 1, "status", "COMPLETE", "universe", "EFFECTIVE_AUTHORIZED_SCOPE", "scopeDigest", "b".repeat(64),
                "candidateCount", 0, "capturedCount", 0, "omissionCount", 0, "enumerationComplete", true, "sourceSetComplete", true, "dependencyClosureComplete", true, "gaps", List.of());
            var manifest = obj("schemaVersion", 1, "captureId", capture, "snapshotId", snapshot, "taskId", task, "authorityDigest", authority,
                "workspace", obj("kind", "TASK_WORKSPACE", "selectionKind", "TASK_OWNED", "taskId", task, "identityDigest", "c".repeat(64)),
                "scopeDigest", "b".repeat(64), "view", obj("protocolVersion", 1, "engine", "typescript", "engineVersion", "5.7.2", "optionsDigest", "d".repeat(64), "libraryManifestDigest", "e".repeat(64)),
                "files", List.of(), "lookups", List.of(), "coverage", coverage);
            ObjectMapper mapper = new ObjectMapper();
            String json = SourceSnapshotMetadata.canonicalJson(mapper.writeValueAsString(manifest));
            return new Metadata(json, SourceSnapshotMetadata.canonicalJson(mapper.writeValueAsString(coverage)), SourceSnapshotMetadata.digest(json));
        } catch (Exception exception) { throw new IllegalStateException(exception); }
    }

    private static List<Map<String, Object>> events(ExecutionStore store) { return objects(store.events(TASK, 0, 100).get("events")); }
    private void sql(String sql) throws Exception { try (var db = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("workbench.sqlite")); var statement = db.createStatement()) { statement.execute(sql); } }
    private long scalar(String sql) throws Exception { try (var db = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("workbench.sqlite")); var statement = db.createStatement(); var rows = statement.executeQuery(sql)) { assertTrue(rows.next()); return rows.getLong(1); } }
}
