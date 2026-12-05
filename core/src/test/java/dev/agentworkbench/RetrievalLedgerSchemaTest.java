package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryCondition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 SQLite 存储约束与迁移；SQL 游标检查不代表公共分页或授权 API 已接入。
 */
class RetrievalLedgerSchemaTest {
    private static final String TIME = "2026-01-01T00:00:00Z";
    private static final String HASH = "a".repeat(64);
    private static final String CAPTURE = "00000000-0000-0000-0000-000000000001";
    private static final String SNAPSHOT = "00000000-0000-0000-0000-000000000002";
    private static final List<String> TABLES = List.of("retrieval_query_events", "retrieval_omissions", "retrieval_candidates", "retrieval_snapshots", "retrieval_queries");

    @TempDir
    Path directory;

    @Test
    void createsDedicatedRetrievalTablesAndConstraints() throws Exception {
        try (var store = open(); var database = database()) {
            assertEquals(ExecutionStore.SCHEMA_VERSION, scalar(database, "PRAGMA user_version"));
            assertEquals(5, retrievalTableCount(database));
            insert(database, "retrieval_queries", query("query-a", "request-a"));
            insert(database, "retrieval_snapshots", snapshot("snapshot-a", "query-a"));
            insert(database, "retrieval_candidates", candidate("query-a", 1, "candidate-a", "snapshot-a"));
            insert(database, "retrieval_omissions", omission("query-a", 1, "snapshot-a"));
            insert(database, "retrieval_query_events", event("query-a", 1));
            assertEquals(1, scalar(database, "SELECT COUNT(*) FROM retrieval_snapshots"));
            assertEquals(1, scalar(database, "SELECT COUNT(*) FROM retrieval_candidates"));
            assertEquals(1, scalar(database, "SELECT COUNT(*) FROM retrieval_omissions"));
            assertEquals(1, scalar(database, "SELECT COUNT(*) FROM retrieval_query_events"));
            assertEquals(1, scalar(database, "SELECT COUNT(*) FROM pragma_table_list WHERE name='retrieval_queries' AND strict=1"));
            assertTrue(store.healthy());
        }
    }

    @Test
    void publishesInterleavedSourcesWithGlobalOmissionsAndRechecksMemoryOnEachPage() throws Exception {
        try (var store = open(); var database = database()) {
            insert(database, "retrieval_queries", query("query-a", "request-a"));
            assertTrue(store.claimRetrievalQuery("query-a", 0, HASH));
            List<RetrievalSourceBatch> batches = publicationBatches(store);
            RetrievalSourceBatch memory = batches.get(1);
            RetrievalSourceBatch overlapping = new RetrievalSourceBatch(memory.snapshotId(), memory.snapshot(),
                List.of(changed(memory.candidates().getFirst(), "ordinal", 1)), memory.omissions(), memory.queryCoverage());
            ApiException badOrdinal = assertThrows(ApiException.class, () -> store.publishRetrievalQuery("query-a", 1, HASH,
                List.of(batches.getFirst(), overlapping), Map.of(), Map.of(), Map.of(), "PARTIAL"));
            assertEquals(400, badOrdinal.status());
            assertTrue(store.healthy());
            assertEquals("CAPTURING", store.retrievalQuery("query-a").get("status"));
            Map<String, Object> coverage = Map.of("candidateCount", 3);
            assertTrue(store.publishRetrievalQuery("query-a", 1, HASH, batches, coverage, Map.of(), Map.of("returnedCount", 3), "PARTIAL"));
            assertFalse(store.publishRetrievalQuery("query-a", 1, HASH, batches, coverage, Map.of(), Map.of(), "PARTIAL"));
            assertEquals(coverage, store.retrievalQuery("query-a").get("coverage"));
            assertEquals(List.of("CAPTURING", "RUNNING", "PARTIAL"), store.retrievalQueryEvents("query-a").stream().map(event -> event.get("toStatus")).toList());
            assertEquals("OBSERVED_STABLE_CAPTURE", text(database, "SELECT consistency FROM retrieval_snapshots WHERE source_kind='PROJECT_FILES'"));
            assertEquals(2, scalar(database, "SELECT count(*) FROM retrieval_snapshots WHERE consistency='TRANSACTIONAL_DB_CAPTURE'"));
            assertEquals(List.of("FILE_BYTE_LIMIT", "DB_ROW_INVALID"), rows(database, "SELECT reason_code FROM retrieval_omissions ORDER BY ordinal").stream().map(row -> row.get("reason_code")).toList());
            assertEquals(List.of(1, 2), ordinalPage(database, "retrieval_omissions", "query-a", 0, 5));

            Map<String, Object> first = store.retrievalCandidatePage("query-a", 0, 2);
            List<Map<String, Object>> candidates = Json.objects(first.get("candidates"));
            assertEquals(2L, first.get("cursor"));
            assertEquals(true, first.get("hasMore"));
            assertEquals(List.of(1L, 2L), candidates.stream().map(row -> row.get("ordinal")).toList());
            assertEquals("CAPTURED_OBSERVATION", candidates.getFirst().get("freshness"));
            assertEquals("CURRENT", candidates.get(1).get("freshness"));
            assertEquals("needle memory", candidates.get(1).get("excerpt"));
            assertEquals(memory.candidates().getFirst().get("contentVersion"), candidates.get(1).get("contentVersion"));
            Map<String, Object> last = store.retrievalCandidatePage("query-a", 2, 2);
            assertEquals(3L, last.get("cursor"));
            assertEquals(false, last.get("hasMore"));

            execute(database, "UPDATE retrieval_queries SET project_id='project-b' WHERE query_id='query-a'");
            Map<String, Object> otherProject = Json.objects(store.retrievalCandidatePage("query-a", 1, 1).get("candidates")).getFirst();
            assertEquals("STALE", otherProject.get("freshness"));
            assertEquals("", otherProject.get("excerpt"));
            assertEquals("project-b", Json.map(otherProject, "attribution").get("projectId"));
            execute(database, "UPDATE retrieval_queries SET project_id='project-a' WHERE query_id='query-a'");
            store.put("memory", changed(store.get("memory", "memory-a"), "status", "DISABLED"));
            Map<String, Object> stale = Json.objects(store.retrievalCandidatePage("query-a", 1, 1).get("candidates")).getFirst();
            assertEquals("STALE", stale.get("freshness"));
            assertEquals("", stale.get("excerpt"));
            assertFalse(Json.map(stale, "location").containsKey("matchedText"));
            assertEquals("needle memory", text(database, "SELECT excerpt FROM retrieval_candidates WHERE ordinal=2"));
            assertEquals(0, foreignKeyViolationCount(database));
        }
    }

    @Test
    void invalidConsistencyOrTrailingManifestIsRejectedBeforeStartingPublication() throws Exception {
        try (var store = open(); var database = database()) {
            insert(database, "retrieval_queries", query("query-a", "request-a"));
            assertTrue(store.claimRetrievalQuery("query-a", 0, HASH));
            List<RetrievalSourceBatch> batches = publicationBatches(store);
            RetrievalSourceBatch memory = batches.get(1);
            String trailing = memory.snapshot().get("manifestJson") + " {}";
            for (Map<String, Object> invalid : List.of(
                    changed(memory.snapshot(), "consistency", "OBSERVED_STABLE_CAPTURE"),
                    changed(memory.snapshot(), "manifestJson", trailing, "manifestDigest", RetrievalLedger.digest(trailing)))) {
                RetrievalSourceBatch badBatch = new RetrievalSourceBatch(memory.snapshotId(), invalid, memory.candidates(), memory.omissions(), memory.queryCoverage());
                ApiException rejected = assertThrows(ApiException.class, () -> store.publishRetrievalQuery("query-a", 1, HASH,
                    List.of(batches.getFirst(), badBatch), Map.of(), Map.of(), Map.of(), "PARTIAL"));
                assertEquals(400, rejected.status());
                assertTrue(store.healthy());
                assertEquals(0, scalar(database, "SELECT COUNT(*) FROM retrieval_snapshots"));
                assertEquals("CAPTURING", store.retrievalQuery("query-a").get("status"));
            }
        }
    }

    @Test
    void finalEventFailureRollsBackEveryPublishedSourceAndQuerySummary() throws Exception {
        try (var store = open(); var database = database()) {
            insert(database, "retrieval_queries", query("query-a", "request-a"));
            assertTrue(store.claimRetrievalQuery("query-a", 0, HASH));
            List<RetrievalSourceBatch> batches = publicationBatches(store);
            execute(database, """
                CREATE TRIGGER reject_final_result BEFORE INSERT ON retrieval_query_events
                WHEN NEW.to_status='PARTIAL' BEGIN SELECT RAISE(ABORT, 'injected final event failure'); END
                """);
            ApiException failure = assertThrows(ApiException.class, () -> store.publishRetrievalQuery("query-a", 1, HASH, batches,
                Map.of("candidateCount", 3), Map.of("finished", true), Map.of("returnedCount", 3), "PARTIAL"));
            assertEquals(503, failure.status());
            assertFalse(store.healthy());
            for (String table : List.of("retrieval_snapshots", "retrieval_candidates", "retrieval_omissions")) {
                assertEquals(0, scalar(database, "SELECT count(*) FROM " + table), table);
            }
            assertEquals(1, scalar(database, "SELECT count(*) FROM retrieval_query_events"));
            assertEquals(1, scalar(database, "SELECT count(*) FROM retrieval_queries WHERE status='CAPTURING' AND revision=1 AND coverage_json='{}' AND timing_json='{}' AND final_json='{}'"));
        }
    }

    @Test
    void projectGrantAndTaskSubjectsRequireTheirDeclaredTaskShape() throws Exception {
        try (var store = open(); var database = database()) {
            insert(database, "retrieval_queries", query("project-query", "project-request"));
            insert(database, "retrieval_queries", changed(query("grant-query", "grant-request"), "subject_kind", "PROJECT_GRANT", "subject_json", "{\"kind\":\"PROJECT_GRANT\",\"grantId\":\"grant-a\"}"));
            insert(database, "retrieval_queries", taskQuery("task-query", "task-request", "task-a"));
            insert(database, "retrieval_queries", changed(taskQuery("run-query", "run-request", "task-a"), "run_id", "run-a", "operation_id", "operation-a"));
            assertEquals(2, scalar(database, "SELECT COUNT(*) FROM retrieval_queries WHERE task_id IS NULL AND run_id IS NULL AND operation_id IS NULL"));
            assertRejected(database, "retrieval_queries", changed(query("project-task", "project-task"), "task_id", "task-a"), "CHECK");
            assertRejected(database, "retrieval_queries", changed(query("grant-task", "grant-task"), "subject_kind", "PROJECT_GRANT", "task_id", "task-a"), "CHECK");
            assertRejected(database, "retrieval_queries", changed(query("task-without-id", "task-without-id"), "subject_kind", "TASK_USER"), "CHECK");
            assertRejected(database, "retrieval_queries", changed(query("project-run", "project-run"), "run_id", "run-a"), "CHECK");
            assertRejected(database, "retrieval_queries", changed(query("project-operation", "project-operation"), "operation_id", "operation-a"), "CHECK");
            assertRejected(database, "retrieval_queries", changed(query("local-owner", "local-owner"), "subject_kind", "LOCAL_OWNER"), "CHECK");
            assertRejected(database, "retrieval_queries", taskQuery("empty-task", "empty-task", ""), "CHECK");
            assertTrue(store.healthy());
        }
    }

    @Test
    void idempotencyIsUniqueWithinScopeAndReusableInAnotherScope() throws Exception {
        try (var store = open(); var database = database()) {
            insert(database, "retrieval_queries", query("query-a", "same-request"));
            assertRejected(database, "retrieval_queries", query("query-b", "same-request"), "UNIQUE");
            assertRejected(database, "retrieval_queries", changed(query("query-c", "same-request"), "condition_json", "{\"keyword\":\"different\"}", "condition_digest", "b".repeat(64)), "UNIQUE");
            insert(database, "retrieval_queries", changed(query("query-d", "same-request"), "idempotency_scope", "PROJECT_USER:project-b", "project_id", "project-b"));
            assertEquals(2, scalar(database, "SELECT COUNT(*) FROM retrieval_queries"));
            assertTrue(store.healthy());
        }
    }

    @Test
    void snapshotOwnershipComesFromTheQueryHeader() throws Exception {
        try (var store = open(); var database = database()) {
            insert(database, "retrieval_queries", query("query-a", "request-a"));
            insert(database, "retrieval_queries", changed(taskQuery("query-b", "request-b", "task-b"), "project_id", "project-b"));
            insert(database, "retrieval_snapshots", snapshot("snapshot-a", "query-a"));
            insert(database, "retrieval_snapshots", snapshot("snapshot-b", "query-b"));
            assertEquals(0, scalar(database, "SELECT COUNT(*) FROM pragma_table_info('retrieval_snapshots') WHERE name IN ('project_id','task_id')"));
            try (var statement = database.prepareStatement("SELECT q.project_id,q.task_id FROM retrieval_snapshots s JOIN retrieval_queries q ON q.query_id=s.query_id WHERE s.snapshot_id=?")) {
                statement.setString(1, "snapshot-a");
                try (var rows = statement.executeQuery()) {
                    assertTrue(rows.next()); assertEquals("project-a", rows.getString(1)); assertNull(rows.getString(2)); assertFalse(rows.next());
                }
                statement.setString(1, "snapshot-b");
                try (var rows = statement.executeQuery()) {
                    assertTrue(rows.next()); assertEquals("project-b", rows.getString(1)); assertEquals("task-b", rows.getString(2)); assertFalse(rows.next());
                }
            }
            assertRejected(database, "retrieval_snapshots", snapshot("orphan-snapshot", "missing-query"), "FOREIGN KEY");
            assertTrue(store.healthy());
        }
    }

    @Test
    void candidatesAndOmissionsCannotReferToAnotherQuerySnapshot() throws Exception {
        try (var store = open(); var database = database()) {
            insert(database, "retrieval_queries", query("query-a", "request-a"));
            insert(database, "retrieval_queries", query("query-b", "request-b"));
            insert(database, "retrieval_snapshots", snapshot("snapshot-a", "query-a"));
            insert(database, "retrieval_candidates", candidate("query-a", 1, "candidate-a", "snapshot-a"));
            assertRejected(database, "retrieval_candidates", candidate("query-b", 1, "cross-query", "snapshot-a"), "FOREIGN KEY");
            assertRejected(database, "retrieval_candidates", candidate("query-a", 2, "missing-snapshot", "absent"), "FOREIGN KEY");
            assertRejected(database, "retrieval_candidates", candidate("absent", 1, "missing-query", "snapshot-a"), "FOREIGN KEY");
            assertRejected(database, "retrieval_candidates", changed(candidate("query-a", 2, "null-snapshot", "snapshot-a"), "snapshot_id", null), "NOT NULL");
            insert(database, "retrieval_omissions", omission("query-a", 1, null));
            insert(database, "retrieval_omissions", omission("query-a", 2, "snapshot-a"));
            assertRejected(database, "retrieval_omissions", omission("missing-query", 1, null), "FOREIGN KEY");
            assertRejected(database, "retrieval_omissions", omission("query-b", 1, "snapshot-a"), "FOREIGN KEY");
            assertRejected(database, "retrieval_omissions", omission("query-a", 3, "missing-snapshot"), "FOREIGN KEY");
            assertRejected(database, "retrieval_query_events", event("missing-query", 1), "FOREIGN KEY");
            assertEquals(1, scalar(database, "SELECT COUNT(*) FROM retrieval_candidates"));
            assertEquals(2, scalar(database, "SELECT COUNT(*) FROM retrieval_omissions"));
            assertTrue(store.healthy());
        }
    }

    @Test
    void candidateAndOmissionOrdinalsAndEventSequencesArePositiveIntegersAndUnique() throws Exception {
        try (var store = open(); var database = database()) {
            insert(database, "retrieval_queries", query("query-a", "request-a"));
            insert(database, "retrieval_queries", query("query-b", "request-b"));
            insert(database, "retrieval_snapshots", snapshot("snapshot-a", "query-a"));
            insert(database, "retrieval_snapshots", snapshot("snapshot-b", "query-b"));
            insert(database, "retrieval_candidates", candidate("query-a", 1, "candidate-a", "snapshot-a"));
            assertRejected(database, "retrieval_candidates", candidate("query-a", 1, "different-id", "snapshot-a"), "UNIQUE");
            assertRejected(database, "retrieval_candidates", candidate("query-a", 2, "candidate-a", "snapshot-a"), "UNIQUE");
            insert(database, "retrieval_candidates", candidate("query-b", 1, "candidate-a", "snapshot-b"));
            for (int ordinal : List.of(0, -1)) {
                assertRejected(database, "retrieval_candidates", candidate("query-a", ordinal, "candidate-" + ordinal, "snapshot-a"), "CHECK");
                assertRejected(database, "retrieval_omissions", omission("query-a", ordinal, null), "CHECK");
                assertRejected(database, "retrieval_query_events", event("query-a", ordinal), "CHECK");
            }
            assertRejected(database, "retrieval_candidates", changed(candidate("query-a", 2, "fractional", "snapshot-a"), "ordinal", 1.5), "REAL");
            assertRejected(database, "retrieval_omissions", changed(omission("query-a", 1, null), "ordinal", 1.5), "REAL");
            assertRejected(database, "retrieval_query_events", changed(event("query-a", 1), "sequence", 1.5), "REAL");
            insert(database, "retrieval_omissions", omission("query-a", 1, null));
            assertRejected(database, "retrieval_omissions", omission("query-a", 1, "snapshot-a"), "UNIQUE");
            insert(database, "retrieval_query_events", event("query-a", 1));
            assertRejected(database, "retrieval_query_events", event("query-a", 1), "UNIQUE");
            assertTrue(store.healthy());
        }
    }

    @Test
    void queryHeadersRejectInvalidJsonHexStatesAndRevisionValues() throws Exception {
        try (var store = open(); var database = database()) {
            int counter = 0;
            for (String column : List.of("subject_json", "condition_json", "capabilities_json", "coverage_json", "timing_json", "final_json")) {
                for (String invalid : List.of("[]", "null", "not-json")) {
                    String id = "invalid-json-" + ++counter;
                    assertRejected(database, "retrieval_queries", changed(query(id, id), column, invalid), "not-json".equals(invalid) ? "" : "CHECK");
                }
            }
            for (String column : List.of("condition_digest", "authority_digest", "policy_digest")) {
                for (String invalid : List.of("g".repeat(64), "A".repeat(64), "a".repeat(63))) {
                    String id = "invalid-hash-" + ++counter;
                    assertRejected(database, "retrieval_queries", changed(query(id, id), column, invalid), "CHECK");
                }
            }
            assertRejected(database, "retrieval_queries", changed(query("bad-state", "bad-state"), "status", "NOT_A_STATE"), "CHECK");
            assertRejected(database, "retrieval_queries", changed(query("negative-revision", "negative-revision"), "revision", -1), "CHECK");
            assertRejected(database, "retrieval_queries", changed(query("fractional-revision", "fractional-revision"), "revision", 0.5), "REAL");
            assertRejected(database, "retrieval_queries", changed(query("empty-project", "empty-project"), "project_id", ""), "CHECK");
            assertEquals(0, scalar(database, "SELECT COUNT(*) FROM retrieval_queries"));
            assertTrue(store.healthy());
        }
    }

    @Test
    void preparedSnapshotsRequireManifestAndEstablishedConsistency() throws Exception {
        try (var store = open(); var database = database()) {
            insert(database, "retrieval_queries", query("query-a", "request-a"));
            int counter = 0;
            for (Object[] invalid : List.<Object[]>of(
                    new Object[]{"source_kind", "PROJECT"}, new Object[]{"state", "UNKNOWN"},
                    new Object[]{"manifest_digest", "z".repeat(64)}, new Object[]{"manifest_json", "[]"},
                    new Object[]{"coverage_json", "[]"}, new Object[]{"manifest_digest", null},
                    new Object[]{"manifest_json", null}, new Object[]{"manifest_ref", "object:also-inline"},
                    new Object[]{"consistency", "CAPTURE_NOT_ESTABLISHED"}, new Object[]{"consistency", "TRANSACTIONAL_DB_CAPTURE"})) {
                assertRejected(database, "retrieval_snapshots", changed(snapshot("invalid-snapshot-" + ++counter, "query-a"), invalid), "CHECK");
            }
            insert(database, "retrieval_snapshots", changed(snapshot("failed-snapshot", "query-a"), "state", "FAILED", "manifest_json", null, "manifest_digest", null, "consistency", "CAPTURE_NOT_ESTABLISHED"));
            insert(database, "retrieval_snapshots", changed(snapshot("referenced-snapshot", "query-a"), "manifest_json", null, "manifest_ref", "object:manifest-a"));
            assertEquals(2, scalar(database, "SELECT COUNT(*) FROM retrieval_snapshots"));
            assertTrue(store.healthy());
        }
    }

    @Test
    void candidateOmissionAndEventPayloadsRejectMalformedData() throws Exception {
        try (var store = open(); var database = database()) {
            insert(database, "retrieval_queries", query("query-a", "request-a"));
            insert(database, "retrieval_snapshots", snapshot("snapshot-a", "query-a"));
            for (Object[] invalid : List.<Object[]>of(
                    new Object[]{"location_json", "[]"}, new Object[]{"attribution_json", "null"},
                    new Object[]{"content_digest", "g".repeat(64)}, new Object[]{"excerpt_digest", "a".repeat(63)},
                    new Object[]{"source_view", ""}, new Object[]{"content_version", ""}, new Object[]{"candidate_id", ""})) {
                assertRejected(database, "retrieval_candidates", changed(candidate("query-a", 1, "candidate-a", "snapshot-a"), invalid), "CHECK");
            }
            assertRejected(database, "retrieval_omissions", changed(omission("query-a", 1, null), "diagnostic_json", "[]"), "CHECK");
            assertRejected(database, "retrieval_omissions", changed(omission("query-a", 1, null), "reason_code", ""), "CHECK");
            for (Object[] invalid : List.<Object[]>of(
                    new Object[]{"from_status", "NOT_A_STATE"}, new Object[]{"to_status", "NOT_A_STATE"},
                    new Object[]{"authority_digest", "A".repeat(64)}, new Object[]{"revision", -1})) {
                assertRejected(database, "retrieval_query_events", changed(event("query-a", 1), invalid), "CHECK");
            }
            assertRejected(database, "retrieval_query_events", changed(event("query-a", 1), "revision", 1.5), "REAL");
            assertEquals(0, scalar(database, "SELECT COUNT(*) FROM retrieval_candidates"));
            assertEquals(0, scalar(database, "SELECT COUNT(*) FROM retrieval_omissions"));
            assertEquals(0, scalar(database, "SELECT COUNT(*) FROM retrieval_query_events"));
            assertTrue(store.healthy());
        }
    }

    @Test
    void schemaSupportsOrderedQueryLocalKeysetReadsWithLookahead() throws Exception {
        try (var store = open(); var database = database()) {
            insert(database, "retrieval_queries", query("query-a", "request-a"));
            insert(database, "retrieval_queries", query("query-b", "request-b"));
            insert(database, "retrieval_snapshots", snapshot("snapshot-a", "query-a"));
            insert(database, "retrieval_snapshots", snapshot("snapshot-b", "query-b"));
            for (int ordinal : List.of(5, 1, 9, 2, 7)) {
                insert(database, "retrieval_candidates", candidate("query-a", ordinal, "candidate-" + ordinal, "snapshot-a"));
                insert(database, "retrieval_omissions", omission("query-a", ordinal, null));
            }
            insert(database, "retrieval_candidates", candidate("query-b", 3, "foreign-candidate", "snapshot-b"));
            insert(database, "retrieval_omissions", omission("query-b", 3, null));
            for (String table : List.of("retrieval_candidates", "retrieval_omissions")) {
                assertEquals(List.of(1, 2, 5), ordinalPage(database, table, "query-a", 0, 2));
                assertEquals(List.of(5, 7, 9), ordinalPage(database, table, "query-a", 2, 2));
                assertEquals(List.of(9), ordinalPage(database, table, "query-a", 7, 2));
                assertTrue(ordinalPage(database, table, "query-a", 9, 2).isEmpty());
                assertEquals(List.of(3), ordinalPage(database, table, "query-b", 0, 2));
                assertTrue(ordinalPage(database, table, "missing-query", 0, 2).isEmpty());
            }
            assertTrue(store.healthy());
        }
    }

    @Test
    void schemaFifteenMigrationAddsRetrievalTablesAndPreservesEntities() throws Exception {
        Map<String, Object> originalCapture;
        try (var store = open()) {
            store.put("task", Json.obj("id", "legacy", "goal", "preserved"));
            assertTrue(store.beginSourceCapture(CAPTURE, "legacy", HASH, SNAPSHOT));
            originalCapture = store.sourceCapture(CAPTURE);
        }
        try (var database = database()) {
            dropRetrievalTables(database);
            execute(database, "PRAGMA user_version=15");
        }
        try (var migrated = open(); var database = database()) {
            assertEquals(ExecutionStore.SCHEMA_VERSION, scalar(database, "PRAGMA user_version"));
            assertEquals("preserved", migrated.get("task", "legacy").get("goal"));
            assertEquals(originalCapture, migrated.sourceCapture(CAPTURE));
            assertEquals(5, retrievalTableCount(database));
            for (String table : TABLES) assertEquals(0, scalar(database, "SELECT COUNT(*) FROM " + table), table);
        }
    }

    @Test
    void retrievalDdlFailureRollsBackAllNewTablesAndVersion() throws Exception {
        Map<String, Object> originalCapture;
        String originalEntity;
        try (var store = open()) {
            store.put("task", Json.obj("id", "legacy", "goal", "preserved"));
            assertTrue(store.beginSourceCapture(CAPTURE, "legacy", HASH, SNAPSHOT));
            originalCapture = store.sourceCapture(CAPTURE);
        }
        try (var database = database()) {
            originalEntity = text(database, "SELECT body FROM entities WHERE kind='task' AND id='legacy'");
            dropRetrievalTables(database);
            execute(database, "CREATE TABLE retrieval_query_events_query_order(marker TEXT)");
            execute(database, "PRAGMA user_version=15");
        }
        Exception failure = assertThrows(Exception.class, this::open);
        assertTrue(failure.getMessage().contains("retrieval_query_events_query_order"), failure.toString());
        try (var database = database()) {
            assertEquals(15, scalar(database, "PRAGMA user_version"));
            assertEquals(0, retrievalTableCount(database));
            assertEquals(0, scalar(database, "SELECT COUNT(*) FROM sqlite_master WHERE type='index' AND name LIKE 'retrieval_%'"));
            assertEquals(1, scalar(database, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='retrieval_query_events_query_order'"));
            assertEquals(originalEntity, text(database, "SELECT body FROM entities WHERE kind='task' AND id='legacy'"));
            assertEquals(1, scalar(database, "SELECT COUNT(*) FROM source_captures WHERE capture_id='" + CAPTURE + "' AND state='CAPTURING'"));
        }
        try (var database = database()) {
            execute(database, "DROP TABLE retrieval_query_events_query_order");
        }
        try (var restored = open(); var database = database()) {
            assertTrue(restored.healthy());
            assertEquals(ExecutionStore.SCHEMA_VERSION, scalar(database, "PRAGMA user_version"));
            assertEquals(5, retrievalTableCount(database));
            assertEquals(originalCapture, restored.sourceCapture(CAPTURE));
            assertEquals(originalEntity, text(database, "SELECT body FROM entities WHERE kind='task' AND id='legacy'"));
            for (String table : TABLES) assertEquals(0, scalar(database, "SELECT COUNT(*) FROM " + table), table);
        }
    }

    @Test
    void schemaSixteenMigrationPreservesSnapshotChildrenAndAllowsTaskWorkspace() throws Exception {
        Map<String, List<Map<String, Object>>> original = legacyV16Fixture(false);
        try (var migrated = open(); var database = database()) {
            assertEquals(ExecutionStore.SCHEMA_VERSION, scalar(database, "PRAGMA user_version"));
            assertEquals(original.get("retrieval_snapshots"), rows(database, "SELECT * FROM retrieval_snapshots ORDER BY snapshot_id"));
            assertEquals(original.get("retrieval_candidates"), rows(database, "SELECT * FROM retrieval_candidates ORDER BY query_id,ordinal"));
            assertEquals(original.get("retrieval_omissions"), rows(database, "SELECT * FROM retrieval_omissions ORDER BY query_id,ordinal"));
            assertEquals(original.get("retrieval_query_events"), rows(database, "SELECT * FROM retrieval_query_events ORDER BY query_id,sequence"));
            assertEquals(0, foreignKeyViolationCount(database));
            assertEquals(1, scalar(database, "SELECT COUNT(DISTINCT id) FROM pragma_foreign_key_list('retrieval_candidates') WHERE \"table\"='retrieval_snapshots'"));
            assertEquals(1, scalar(database, "SELECT COUNT(DISTINCT id) FROM pragma_foreign_key_list('retrieval_omissions') WHERE \"table\"='retrieval_snapshots'"));

            insert(database, "retrieval_snapshots", changed(snapshot("snapshot-workspace", "query-workspace"), "source_kind", "TASK_WORKSPACE"));
            assertRejected(database, "retrieval_snapshots", changed(snapshot("snapshot-invalid-kind", "query-workspace"), "source_kind", "UNKNOWN_SOURCE"), "CHECK");
            assertTrue(migrated.healthy());
        }
        try (var reopened = open(); var database = database()) {
            assertEquals(ExecutionStore.SCHEMA_VERSION, scalar(database, "PRAGMA user_version"));
            assertEquals(3, scalar(database, "SELECT COUNT(*) FROM retrieval_snapshots"));
            assertEquals(0, foreignKeyViolationCount(database));
            assertTrue(reopened.healthy());
        }
    }

    @Test
    void schemaSixteenMigrationFailureRollsBackAndCanBeRetried() throws Exception {
        Map<String, List<Map<String, Object>>> original = legacyV16Fixture(true);
        Exception failure = assertThrows(Exception.class, this::open);
        assertTrue(failure.getMessage().contains("retrieval_snapshots_query_order"), failure.toString());
        try (var database = database()) {
            assertEquals(16, scalar(database, "PRAGMA user_version"));
            assertFalse(text(database, "SELECT sql FROM sqlite_master WHERE type='table' AND name='retrieval_snapshots'").contains("TASK_WORKSPACE"));
            assertEquals(original.get("retrieval_snapshots"), rows(database, "SELECT * FROM retrieval_snapshots ORDER BY snapshot_id"));
            assertEquals(original.get("retrieval_candidates"), rows(database, "SELECT * FROM retrieval_candidates ORDER BY query_id,ordinal"));
            assertEquals(original.get("retrieval_omissions"), rows(database, "SELECT * FROM retrieval_omissions ORDER BY query_id,ordinal"));
            assertEquals(original.get("retrieval_query_events"), rows(database, "SELECT * FROM retrieval_query_events ORDER BY query_id,sequence"));
            assertEquals(0, foreignKeyViolationCount(database));
            assertEquals(1, scalar(database, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='retrieval_snapshots_query_order'"));
            assertEquals(0, scalar(database, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('retrieval_snapshots_v17','retrieval_candidates_v17','retrieval_omissions_v17')"));
            assertRejected(database, "retrieval_snapshots", changed(snapshot("snapshot-still-v16", "query-workspace"), "source_kind", "TASK_WORKSPACE"), "CHECK");
        }
        try (var database = database()) {
            execute(database, "DROP TABLE retrieval_snapshots_query_order");
        }
        try (var restored = open(); var database = database()) {
            assertEquals(ExecutionStore.SCHEMA_VERSION, scalar(database, "PRAGMA user_version"));
            assertEquals(original.get("retrieval_snapshots"), rows(database, "SELECT * FROM retrieval_snapshots ORDER BY snapshot_id"));
            assertEquals(original.get("retrieval_candidates"), rows(database, "SELECT * FROM retrieval_candidates ORDER BY query_id,ordinal"));
            assertEquals(original.get("retrieval_omissions"), rows(database, "SELECT * FROM retrieval_omissions ORDER BY query_id,ordinal"));
            assertEquals(original.get("retrieval_query_events"), rows(database, "SELECT * FROM retrieval_query_events ORDER BY query_id,sequence"));
            assertEquals(0, foreignKeyViolationCount(database));
            insert(database, "retrieval_snapshots", changed(snapshot("snapshot-workspace", "query-workspace"), "source_kind", "TASK_WORKSPACE"));
            assertTrue(restored.healthy());
        }
    }

    @Test
    void schemaSeventeenMigrationAddsWorkflowResourceIndexesAndPreservesExistingData() throws Exception {
        List<Map<String, Object>> originalEntities;
        Map<String, List<Map<String, Object>>> originalRetrieval = new LinkedHashMap<>();
        try (var store = open(); var database = database()) {
            store.put("task", Json.obj("id", "legacy-task", "goal", "preserved", "state", "UNKNOWN"));
            store.put("workflowRun", Json.obj("id", "legacy-run", "taskId", "legacy-task", "generation", 1, "state", "UNKNOWN"));
            store.put("workflowNodeAttempt", Json.obj("id", "legacy-attempt", "taskId", "legacy-task", "workflowRunId", "legacy-run",
                "nodeId", "source", "attempt", 1, "state", "UNKNOWN", "endedAt", TIME));
            store.put("operation", Json.obj("id", "legacy-operation", "taskId", "legacy-task", "workflowNodeAttemptId", "legacy-attempt",
                "state", "UNKNOWN", "dispatchCount", 1));
            insert(database, "retrieval_queries", changed(query("query-a", "request-a"), "status", "COMPLETED"));
            insert(database, "retrieval_snapshots", snapshot("snapshot-a", "query-a"));
            insert(database, "retrieval_candidates", candidate("query-a", 1, "candidate-a", "snapshot-a"));
            insert(database, "retrieval_omissions", omission("query-a", 1, "snapshot-a"));
            insert(database, "retrieval_query_events", event("query-a", 1));
            originalEntities = rows(database, "SELECT entity.* FROM entities AS entity ORDER BY entity.kind,entity.id");
            for (String table : TABLES) {
                originalRetrieval.put(table, rows(database, "SELECT ledger.* FROM " + table + " AS ledger ORDER BY ledger.query_id"));
            }
            execute(database, "DROP INDEX entities_workflow_resource_attempt");
            execute(database, "DROP INDEX entities_workflow_resource_task");
            execute(database, "PRAGMA user_version=17");
            assertEquals(0, scalar(database, "SELECT COUNT(*) FROM sqlite_master AS schema_entry WHERE schema_entry.type='index' AND schema_entry.name IN ('entities_workflow_resource_attempt','entities_workflow_resource_task')"));
        }
        try (var migrated = open(); var database = database()) {
            assertEquals(ExecutionStore.SCHEMA_VERSION, scalar(database, "PRAGMA user_version"));
            assertEquals(originalEntities, rows(database, "SELECT entity.* FROM entities AS entity ORDER BY entity.kind,entity.id"));
            for (String table : TABLES) {
                assertEquals(originalRetrieval.get(table), rows(database, "SELECT ledger.* FROM " + table + " AS ledger ORDER BY ledger.query_id"), table);
            }
            assertTrue(migrated.list("workflowResourceLease").isEmpty());
            assertEquals(1, scalar(database, "SELECT COUNT(*) FROM pragma_index_list('entities') AS entity_index WHERE entity_index.name='entities_workflow_resource_attempt' AND entity_index.\"unique\"=1 AND entity_index.partial=1"));
            assertEquals(1, scalar(database, "SELECT COUNT(*) FROM pragma_index_list('entities') AS entity_index WHERE entity_index.name='entities_workflow_resource_task' AND entity_index.\"unique\"=0 AND entity_index.partial=1"));

            Map<String, Object> reservation = Json.obj("id", "legacy-attempt", "workflowNodeAttemptId", "legacy-attempt", "taskId", "legacy-task", "state", "WAITING");
            migrated.put("workflowResourceLease", reservation);
            Map<String, Object> duplicate = changed(reservation, "id", "duplicate-attempt", "taskId", "other-task");
            assertRejected(database, "entities", Json.obj("kind", "workflowResourceLease", "id", duplicate.get("id"),
                "body", new ObjectMapper().writeValueAsString(duplicate)), "UNIQUE");
            migrated.put("workflowResourceLease", changed(reservation, "id", "other-attempt", "workflowNodeAttemptId", "other-attempt", "state", "RELEASED"));
            migrated.put("workflowResourceLease", changed(reservation, "id", "other-task-attempt", "workflowNodeAttemptId", "other-task-attempt", "taskId", "other-task"));
            assertEquals(List.of(Map.of("id", "legacy-attempt")), rows(database, """
                SELECT entity.id FROM entities AS entity INDEXED BY entities_workflow_resource_task
                WHERE entity.kind='workflowResourceLease' AND json_extract(entity.body,'$.taskId')='legacy-task'
                    AND json_extract(entity.body,'$.state')='WAITING'
                """));
            assertEquals(0, foreignKeyViolationCount(database));
            assertTrue(migrated.healthy());
        }
        try (var reopened = open(); var database = database()) {
            assertEquals(ExecutionStore.SCHEMA_VERSION, scalar(database, "PRAGMA user_version"));
            assertEquals(originalEntities, rows(database, "SELECT entity.* FROM entities AS entity WHERE entity.kind<>'workflowResourceLease' ORDER BY entity.kind,entity.id"));
            assertEquals(3, reopened.list("workflowResourceLease").size());
            assertEquals(2, scalar(database, "SELECT COUNT(*) FROM sqlite_master AS schema_entry WHERE schema_entry.type='index' AND schema_entry.name IN ('entities_workflow_resource_attempt','entities_workflow_resource_task')"));
            assertEquals(0, foreignKeyViolationCount(database));
            assertTrue(reopened.healthy());
        }
    }

    private Map<String, List<Map<String, Object>>> legacyV16Fixture(boolean blockSnapshotIndex) throws Exception {
        try (var store = open(); var database = database()) {
            insert(database, "retrieval_queries", changed(query("query-a", "request-a"), "status", "COMPLETED"));
            insert(database, "retrieval_queries", changed(taskQuery("query-workspace", "request-workspace", "task-a"), "status", "COMPLETED"));
            insert(database, "retrieval_snapshots", snapshot("snapshot-a", "query-a"));
            insert(database, "retrieval_snapshots", snapshot("snapshot-workspace-source", "query-workspace"));
            insert(database, "retrieval_candidates", candidate("query-a", 1, "candidate-a", "snapshot-a"));
            insert(database, "retrieval_omissions", omission("query-a", 1, "snapshot-a"));
            insert(database, "retrieval_query_events", event("query-a", 1));
            assertTrue(store.healthy());
        }
        Map<String, List<Map<String, Object>>> original = new LinkedHashMap<>();
        try (var database = database()) {
            original.put("retrieval_snapshots", rows(database, "SELECT * FROM retrieval_snapshots ORDER BY snapshot_id"));
            original.put("retrieval_candidates", rows(database, "SELECT * FROM retrieval_candidates ORDER BY query_id,ordinal"));
            original.put("retrieval_omissions", rows(database, "SELECT * FROM retrieval_omissions ORDER BY query_id,ordinal"));
            original.put("retrieval_query_events", rows(database, "SELECT * FROM retrieval_query_events ORDER BY query_id,sequence"));
            execute(database, "PRAGMA foreign_keys=OFF");
            execute(database, legacyV16SnapshotsTableDdl());
            execute(database, "INSERT INTO retrieval_snapshots_v16 SELECT * FROM retrieval_snapshots");
            execute(database, "DROP TABLE retrieval_snapshots");
            execute(database, "ALTER TABLE retrieval_snapshots_v16 RENAME TO retrieval_snapshots");
            if (blockSnapshotIndex) execute(database, "CREATE TABLE retrieval_snapshots_query_order(marker TEXT)");
            execute(database, "PRAGMA user_version=16");
            execute(database, "PRAGMA foreign_keys=ON");
            assertEquals(0, foreignKeyViolationCount(database));
        }
        return original;
    }

    private static String legacyV16SnapshotsTableDdl() {
        return """
            CREATE TABLE retrieval_snapshots_v16(
                snapshot_id TEXT NOT NULL PRIMARY KEY CHECK(length(snapshot_id) BETWEEN 1 AND 160),
                query_id TEXT NOT NULL,
                source_kind TEXT NOT NULL CHECK(source_kind IN ('PROJECT_FILES','PROJECT_MEMORY','SESSION_MESSAGES')),
                state TEXT NOT NULL CHECK(state IN ('CAPTURING','PREPARED','PARTIAL','FAILED','INVALIDATED','CORRUPT','DELETED')),
                manifest_digest TEXT CHECK(manifest_digest IS NULL OR (length(manifest_digest)=64 AND manifest_digest NOT GLOB '*[^0-9a-f]*')),
                manifest_json TEXT CHECK(manifest_json IS NULL OR (json_valid(manifest_json) AND json_type(manifest_json)='object')),
                manifest_ref TEXT CHECK(manifest_ref IS NULL OR length(manifest_ref)>0),
                coverage_json TEXT NOT NULL CHECK(json_valid(coverage_json) AND json_type(coverage_json)='object'),
                observed_workspace_version TEXT NOT NULL,
                consistency TEXT NOT NULL CHECK(consistency IN ('OBSERVED_STABLE_CAPTURE','TRANSACTIONAL_DB_CAPTURE','CAPTURE_NOT_ESTABLISHED')),
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                CHECK(manifest_json IS NULL OR manifest_ref IS NULL),
                CHECK(source_kind<>'PROJECT_FILES' OR consistency<>'TRANSACTIONAL_DB_CAPTURE'),
                CHECK(state NOT IN ('PREPARED','PARTIAL') OR (manifest_digest IS NOT NULL AND (manifest_json IS NOT NULL OR manifest_ref IS NOT NULL) AND consistency<>'CAPTURE_NOT_ESTABLISHED')),
                FOREIGN KEY(query_id) REFERENCES retrieval_queries(query_id),
                UNIQUE(query_id,snapshot_id)
            ) STRICT
            """;
    }

    private ExecutionStore open() throws Exception {
        return new ExecutionStore(new ObjectMapper(), directory.toString());
    }

    private static List<RetrievalSourceBatch> publicationBatches(ExecutionStore store) {
        Map<String, Object> live = Json.obj("id", "memory-a", "version", 1, "projectId", "project-a", "status", "ACTIVE",
            "kind", "FACT", "source", "test", "content", "needle memory");
        store.put("memory", live);
        store.put("memory", changed(live, "id", "invalid-memory", "version", 0));
        List<RetrievalSourceBatch> captured = store.captureDatabaseSources("project-a", QueryCondition.keyword("needle",
            Set.of(QueryCondition.SourceKind.PROJECT_MEMORY, QueryCondition.SourceKind.SESSION_MESSAGES), 3));
        RetrievalSourceBatch memory = captured.stream().filter(batch -> "PROJECT_MEMORY".equals(batch.snapshot().get("sourceKind"))).findFirst().orElseThrow();
        RetrievalSourceBatch session = captured.stream().filter(batch -> "SESSION_MESSAGES".equals(batch.snapshot().get("sourceKind"))).findFirst().orElseThrow();
        Map<String, Object> fileCandidate = Json.obj("ordinal", 1, "id", "file-1", "contentDigest", HASH, "location", Map.of(),
            "attribution", Map.of("projectId", "project-a", "sourceKind", "PROJECT_FILES"), "excerpt", "needle file");
        RetrievalSourceBatch file = new RetrievalSourceBatch("file-snapshot", Json.obj("sourceKind", "PROJECT_FILES", "state", "PARTIAL",
            "manifestJson", "{}", "manifestDigest", RetrievalLedger.digest("{}"), "coverage", Map.of()),
            List.of(fileCandidate, changed(fileCandidate, "ordinal", 3, "id", "file-3")), List.of(Map.of("reason", "FILE_BYTE_LIMIT")), Map.of());
        return List.of(file, new RetrievalSourceBatch(memory.snapshotId(), memory.snapshot(),
            List.of(changed(memory.candidates().getFirst(), "ordinal", 2)), memory.omissions(), memory.queryCoverage()), session);
    }

    private Connection database() throws Exception {
        var database = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("workbench.sqlite"));
        try (var statement = database.createStatement()) {
            statement.execute("PRAGMA foreign_keys=ON");
        }
        return database;
    }

    private static Map<String, Object> query(String queryId, String requestId) {
        return Json.obj("query_id", queryId, "project_id", "project-a", "task_id", null, "run_id", null, "operation_id", null,
            "subject_kind", "PROJECT_USER", "subject_json", "{\"kind\":\"PROJECT_USER\",\"projectId\":\"project-a\"}",
            "idempotency_scope", "PROJECT_USER:project-a", "client_request_id", requestId,
            "condition_json", "{\"keyword\":\"fixture\"}", "condition_digest", HASH, "authority_digest", HASH, "policy_digest", HASH,
            "capabilities_json", "{}", "status", "QUEUED", "revision", 0, "created_at", TIME, "updated_at", TIME);
    }

    private static Map<String, Object> taskQuery(String queryId, String requestId, String taskId) {
        return changed(query(queryId, requestId), "subject_kind", "TASK_USER", "task_id", taskId,
            "subject_json", "{\"kind\":\"TASK_USER\",\"projectId\":\"project-a\",\"taskId\":\"" + taskId + "\"}", "idempotency_scope", "TASK_USER:" + taskId);
    }

    private static Map<String, Object> snapshot(String snapshotId, String queryId) {
        return Json.obj("snapshot_id", snapshotId, "query_id", queryId, "source_kind", "PROJECT_FILES", "state", "PREPARED",
            "manifest_digest", HASH, "manifest_json", "{\"files\":[]}", "manifest_ref", null, "coverage_json", "{}",
            "observed_workspace_version", "fixture-version", "consistency", "OBSERVED_STABLE_CAPTURE", "created_at", TIME, "updated_at", TIME);
    }

    private static Map<String, Object> candidate(String queryId, int ordinal, String candidateId, String snapshotId) {
        return Json.obj("query_id", queryId, "ordinal", ordinal, "candidate_id", candidateId, "snapshot_id", snapshotId,
            "source_view", "PROJECT_FILES:source-a", "content_version", "sha256:" + HASH, "content_digest", HASH,
            "location_json", "{\"line\":1}", "excerpt", "fixture", "excerpt_digest", HASH, "attribution_json", "{}", "observed_at", TIME, "freshness", "CAPTURED");
    }

    private static Map<String, Object> omission(String queryId, int ordinal, String snapshotId) {
        return Json.obj("query_id", queryId, "ordinal", ordinal, "snapshot_id", snapshotId, "reason_code", "UNREADABLE", "impact", "SOURCE_SET", "diagnostic_json", "{}");
    }

    private static Map<String, Object> event(String queryId, int sequence) {
        return Json.obj("query_id", queryId, "sequence", sequence, "from_status", "QUEUED", "to_status", "CAPTURING", "revision", 1,
            "authority_digest", HASH, "reason", "fixture", "observed_at", TIME);
    }

    private static Map<String, Object> changed(Map<String, Object> original, Object... changes) {
        Map<String, Object> result = new LinkedHashMap<>(original);
        result.putAll(Json.obj(changes));
        return result;
    }

    private static void insert(Connection database, String table, Map<String, Object> row) throws SQLException {
        String columns = String.join(",", row.keySet());
        String placeholders = String.join(",", java.util.Collections.nCopies(row.size(), "?"));
        try (var statement = database.prepareStatement("INSERT INTO " + table + "(" + columns + ") VALUES(" + placeholders + ")")) {
            int index = 1;
            for (Object value : row.values()) statement.setObject(index++, value);
            statement.executeUpdate();
        }
    }

    private static void assertRejected(Connection database, String table, Map<String, Object> row, String reason) {
        SQLException failure = assertThrows(SQLException.class, () -> insert(database, table, row), table + " " + row);
        if (!reason.isBlank()) assertTrue(failure.getMessage().contains(reason), failure.toString());
    }

    private static List<Integer> ordinalPage(Connection database, String table, String queryId, int after, int limit) throws SQLException {
        try (var statement = database.prepareStatement("SELECT ordinal FROM " + table + " WHERE query_id=? AND ordinal>? ORDER BY ordinal LIMIT ?")) {
            statement.setString(1, queryId); statement.setInt(2, after); statement.setInt(3, limit + 1);
            try (var rows = statement.executeQuery()) {
                List<Integer> result = new ArrayList<>();
                while (rows.next()) result.add(rows.getInt(1));
                return result;
            }
        }
    }

    private static long retrievalTableCount(Connection database) throws Exception {
        return scalar(database, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('retrieval_queries','retrieval_snapshots','retrieval_candidates','retrieval_omissions','retrieval_query_events')");
    }

    private static void dropRetrievalTables(Connection database) throws Exception {
        for (String table : TABLES) execute(database, "DROP TABLE IF EXISTS " + table);
    }

    private static void execute(Connection database, String sql) throws Exception {
        try (var statement = database.createStatement()) { statement.execute(sql); }
    }

    private static long scalar(Connection database, String sql) throws Exception {
        try (var statement = database.createStatement(); var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }

    private static String text(Connection database, String sql) throws Exception {
        try (var statement = database.createStatement(); var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getString(1);
        }
    }

    private static List<Map<String, Object>> rows(Connection database, String sql) throws Exception {
        try (var statement = database.createStatement(); var result = statement.executeQuery(sql)) {
            var metadata = result.getMetaData();
            List<Map<String, Object>> values = new ArrayList<>();
            while (result.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int index = 1; index <= metadata.getColumnCount(); index++) row.put(metadata.getColumnName(index), result.getObject(index));
                values.add(row);
            }
            return values;
        }
    }

    private static long foreignKeyViolationCount(Connection database) throws Exception {
        try (var statement = database.createStatement(); var result = statement.executeQuery("PRAGMA foreign_key_check")) {
            long count = 0;
            while (result.next()) count++;
            return count;
        }
    }
}
