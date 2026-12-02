package dev.agentworkbench;

import java.sql.SQLException;
import java.sql.Statement;

/**
 * 检索专表沿用调用方的开库事务；项目查询不伪造任务或 SOURCE 根阶段归属。
 */
final class RetrievalLedgerSchema {
    private RetrievalLedgerSchema() { }

    static void initialize(Statement statement, int schemaVersion) throws SQLException {
        statement.execute("""
            CREATE TABLE IF NOT EXISTS retrieval_queries(
                query_id TEXT NOT NULL PRIMARY KEY CHECK(length(query_id) BETWEEN 1 AND 160),
                project_id TEXT NOT NULL CHECK(length(project_id) BETWEEN 1 AND 160),
                task_id TEXT CHECK(task_id IS NULL OR length(task_id) BETWEEN 1 AND 160),
                run_id TEXT CHECK(run_id IS NULL OR length(run_id) BETWEEN 1 AND 160),
                operation_id TEXT CHECK(operation_id IS NULL OR length(operation_id) BETWEEN 1 AND 160),
                subject_kind TEXT NOT NULL CHECK(subject_kind IN ('PROJECT_USER','TASK_USER','PROJECT_GRANT')),
                subject_json TEXT NOT NULL CHECK(json_valid(subject_json) AND json_type(subject_json)='object'),
                idempotency_scope TEXT NOT NULL CHECK(length(idempotency_scope) BETWEEN 1 AND 512),
                client_request_id TEXT NOT NULL CHECK(length(client_request_id) BETWEEN 1 AND 160),
                condition_json TEXT NOT NULL CHECK(json_valid(condition_json) AND json_type(condition_json)='object'),
                condition_digest TEXT NOT NULL CHECK(length(condition_digest)=64 AND condition_digest NOT GLOB '*[^0-9a-f]*'),
                authority_digest TEXT NOT NULL CHECK(length(authority_digest)=64 AND authority_digest NOT GLOB '*[^0-9a-f]*'),
                policy_digest TEXT NOT NULL CHECK(length(policy_digest)=64 AND policy_digest NOT GLOB '*[^0-9a-f]*'),
                capabilities_json TEXT NOT NULL CHECK(json_valid(capabilities_json) AND json_type(capabilities_json)='object'),
                status TEXT NOT NULL CHECK(status IN ('QUEUED','CAPTURING','RUNNING','COMPLETED','PARTIAL','FAILED','CANCEL_REQUESTED','CANCELLED','UNKNOWN','INTERRUPTED')),
                revision INTEGER NOT NULL CHECK(revision>=0),
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                coverage_json TEXT NOT NULL DEFAULT '{}' CHECK(json_valid(coverage_json) AND json_type(coverage_json)='object'),
                timing_json TEXT NOT NULL DEFAULT '{}' CHECK(json_valid(timing_json) AND json_type(timing_json)='object'),
                final_json TEXT NOT NULL DEFAULT '{}' CHECK(json_valid(final_json) AND json_type(final_json)='object'),
                CHECK((subject_kind='TASK_USER' AND task_id IS NOT NULL) OR (subject_kind<>'TASK_USER' AND task_id IS NULL)),
                CHECK(task_id IS NOT NULL OR (run_id IS NULL AND operation_id IS NULL)),
                UNIQUE(idempotency_scope,client_request_id)
            ) STRICT
            """);
        statement.execute("CREATE INDEX IF NOT EXISTS retrieval_queries_project_status ON retrieval_queries(project_id,status,created_at,query_id)");
        statement.execute("CREATE INDEX IF NOT EXISTS retrieval_queries_task_status ON retrieval_queries(task_id,status,created_at,query_id)");
        if (schemaVersion == 16) migrateTaskWorkspaceSourceKind(statement);
        statement.execute(snapshotTable("retrieval_snapshots", true));
        statement.execute("CREATE INDEX IF NOT EXISTS retrieval_snapshots_query_order ON retrieval_snapshots(query_id,created_at,snapshot_id)");
        statement.execute(candidateTable("retrieval_candidates", "retrieval_snapshots", true));
        statement.execute(omissionTable("retrieval_omissions", "retrieval_snapshots", true));
        statement.execute("""
            CREATE TABLE IF NOT EXISTS retrieval_query_events(
                query_id TEXT NOT NULL,
                sequence INTEGER NOT NULL CHECK(sequence>=1),
                from_status TEXT NOT NULL CHECK(from_status IN ('QUEUED','CAPTURING','RUNNING','COMPLETED','PARTIAL','FAILED','CANCEL_REQUESTED','CANCELLED','UNKNOWN','INTERRUPTED')),
                to_status TEXT NOT NULL CHECK(to_status IN ('QUEUED','CAPTURING','RUNNING','COMPLETED','PARTIAL','FAILED','CANCEL_REQUESTED','CANCELLED','UNKNOWN','INTERRUPTED')),
                revision INTEGER NOT NULL CHECK(revision>=0),
                authority_digest TEXT NOT NULL CHECK(length(authority_digest)=64 AND authority_digest NOT GLOB '*[^0-9a-f]*'),
                reason TEXT NOT NULL,
                observed_at TEXT NOT NULL,
                PRIMARY KEY(query_id,sequence),
                FOREIGN KEY(query_id) REFERENCES retrieval_queries(query_id)
            ) STRICT
            """);
        statement.execute("CREATE INDEX IF NOT EXISTS retrieval_query_events_query_order ON retrieval_query_events(query_id,sequence)");
    }

    private static void migrateTaskWorkspaceSourceKind(Statement statement) throws SQLException {
        String existingSchema = null;
        try (var query = statement.executeQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='retrieval_snapshots'")) {
            if (query.next()) existingSchema = query.getString(1);
        }
        if (existingSchema == null || existingSchema.contains("TASK_WORKSPACE")) return;

        statement.execute(snapshotTable("retrieval_snapshots_v17", false));
        statement.execute("""
            INSERT INTO retrieval_snapshots_v17(
                snapshot_id,query_id,source_kind,state,manifest_digest,manifest_json,manifest_ref,coverage_json,
                observed_workspace_version,consistency,created_at,updated_at
            )
            SELECT snapshot_id,query_id,source_kind,state,manifest_digest,manifest_json,manifest_ref,coverage_json,
                   observed_workspace_version,consistency,created_at,updated_at
            FROM retrieval_snapshots
            """);
        statement.execute(candidateTable("retrieval_candidates_v17", "retrieval_snapshots_v17", false));
        statement.execute("INSERT INTO retrieval_candidates_v17 SELECT * FROM retrieval_candidates");
        statement.execute(omissionTable("retrieval_omissions_v17", "retrieval_snapshots_v17", false));
        statement.execute("INSERT INTO retrieval_omissions_v17 SELECT * FROM retrieval_omissions");

        statement.execute("DROP TABLE retrieval_candidates");
        statement.execute("DROP TABLE retrieval_omissions");
        statement.execute("DROP TABLE retrieval_snapshots");
        statement.execute("ALTER TABLE retrieval_snapshots_v17 RENAME TO retrieval_snapshots");
        statement.execute("ALTER TABLE retrieval_candidates_v17 RENAME TO retrieval_candidates");
        statement.execute("ALTER TABLE retrieval_omissions_v17 RENAME TO retrieval_omissions");
        statement.execute("CREATE INDEX retrieval_snapshots_query_order ON retrieval_snapshots(query_id,created_at,snapshot_id)");

        try (var violations = statement.executeQuery("PRAGMA foreign_key_check")) {
            if (violations.next()) {
                throw new SQLException("retrieval source-kind migration would leave a foreign-key violation in " + violations.getString(1));
            }
        }
    }

    private static String snapshotTable(String tableName, boolean ifNotExists) {
        return """
            CREATE TABLE %s%s(
                snapshot_id TEXT NOT NULL PRIMARY KEY CHECK(length(snapshot_id) BETWEEN 1 AND 160),
                query_id TEXT NOT NULL,
                source_kind TEXT NOT NULL CHECK(source_kind IN ('PROJECT_FILES','PROJECT_MEMORY','SESSION_MESSAGES','TASK_WORKSPACE')),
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
            """.formatted(ifNotExists ? "IF NOT EXISTS " : "", tableName);
    }

    private static String candidateTable(String tableName, String snapshotTable, boolean ifNotExists) {
        return """
            CREATE TABLE %s%s(
                query_id TEXT NOT NULL,
                ordinal INTEGER NOT NULL CHECK(ordinal>=1),
                candidate_id TEXT NOT NULL CHECK(length(candidate_id) BETWEEN 1 AND 160),
                snapshot_id TEXT NOT NULL,
                source_view TEXT NOT NULL CHECK(length(source_view)>0),
                content_version TEXT NOT NULL CHECK(length(content_version)>0),
                content_digest TEXT NOT NULL CHECK(length(content_digest)=64 AND content_digest NOT GLOB '*[^0-9a-f]*'),
                location_json TEXT NOT NULL CHECK(json_valid(location_json) AND json_type(location_json)='object'),
                excerpt TEXT NOT NULL,
                excerpt_digest TEXT NOT NULL CHECK(length(excerpt_digest)=64 AND excerpt_digest NOT GLOB '*[^0-9a-f]*'),
                attribution_json TEXT NOT NULL CHECK(json_valid(attribution_json) AND json_type(attribution_json)='object'),
                observed_at TEXT NOT NULL,
                freshness TEXT NOT NULL,
                PRIMARY KEY(query_id,ordinal),
                UNIQUE(query_id,candidate_id),
                FOREIGN KEY(query_id,snapshot_id) REFERENCES %s(query_id,snapshot_id)
            ) STRICT
            """.formatted(ifNotExists ? "IF NOT EXISTS " : "", tableName, snapshotTable);
    }

    private static String omissionTable(String tableName, String snapshotTable, boolean ifNotExists) {
        return """
            CREATE TABLE %s%s(
                query_id TEXT NOT NULL,
                ordinal INTEGER NOT NULL CHECK(ordinal>=1),
                snapshot_id TEXT,
                source_view TEXT NOT NULL DEFAULT '',
                reason_code TEXT NOT NULL CHECK(length(reason_code)>0),
                impact TEXT NOT NULL,
                diagnostic_json TEXT NOT NULL CHECK(json_valid(diagnostic_json) AND json_type(diagnostic_json)='object'),
                PRIMARY KEY(query_id,ordinal),
                FOREIGN KEY(query_id) REFERENCES retrieval_queries(query_id),
                FOREIGN KEY(query_id,snapshot_id) REFERENCES %s(query_id,snapshot_id)
            ) STRICT
            """.formatted(ifNotExists ? "IF NOT EXISTS " : "", tableName, snapshotTable);
    }
}
