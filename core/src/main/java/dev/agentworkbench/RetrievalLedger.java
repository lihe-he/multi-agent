package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static dev.agentworkbench.Json.*;

/**
 * 公共查询专表的事务内操作；宿主负责当前授权，数据库保存不可变发布结果。
 */
final class RetrievalLedger {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private RetrievalLedger() { }

    public static String json(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (Exception exception) { throw new ApiException(400, "查询记录无法编码"); }
    }

    public static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception exception) { throw new IllegalStateException(exception); }
    }

    static Map<String, Object> find(Connection connection, String scope, String requestId) throws Exception {
        try (var query = connection.prepareStatement("SELECT query_id FROM retrieval_queries WHERE idempotency_scope=? AND client_request_id=?")) {
            query.setString(1, scope); query.setString(2, requestId);
            try (var rows = query.executeQuery()) { return rows.next() ? query(connection, rows.getString(1)) : null; }
        }
    }

    static String idempotencyScope(QuerySubject subject) {
        return switch (subject.kind()) {
            case PROJECT_GRANT -> "PROJECT_GRANT:" + subject.projectId() + ":" + subject.grantId();
            case TASK_USER -> "TASK_USER:" + subject.projectId() + ":" + subject.taskId();
            case PROJECT_USER -> "PROJECT_USER:" + subject.projectId();
            default -> throw new ApiException(403, "检索主体不能创建持久查询");
        };
    }

    static List<Map<String, Object>> pending(Connection connection, int limit) throws Exception {
        List<String> ids = new java.util.ArrayList<>();
        try (var query = connection.prepareStatement("SELECT query_id FROM retrieval_queries WHERE status='QUEUED' ORDER BY created_at,query_id LIMIT ?")) {
            query.setInt(1, limit);
            try (var rows = query.executeQuery()) { while (rows.next()) ids.add(rows.getString(1)); }
        }
        List<Map<String, Object>> result = new java.util.ArrayList<>();
        for (String id : ids) result.add(query(connection, id));
        return List.copyOf(result);
    }

    static void create(Connection connection, String queryId, String requestId, QuerySubject subject, QueryCondition condition,
                       Map<String, Object> capabilities, String captureScopeDigest, String creationReason) throws Exception {
        String time = now(), authority = json(subject.asMap());
        String scope = idempotencyScope(subject);
        String taskId = subject.kind() == QuerySubject.Kind.TASK_USER ? subject.taskId() : null;
        try (var insert = connection.prepareStatement("INSERT INTO retrieval_queries(query_id,project_id,task_id,subject_kind,subject_json,idempotency_scope,client_request_id,condition_json,condition_digest,authority_digest,policy_digest,capabilities_json,status,revision,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,'QUEUED',0,?,?)")) {
            insert.setString(1, queryId); insert.setString(2, subject.projectId()); insert.setString(3, taskId);
            insert.setString(4, subject.kind().name()); insert.setString(5, authority); insert.setString(6, scope); insert.setString(7, requestId);
            insert.setString(8, json(condition.toMap())); insert.setString(9, condition.digest()); insert.setString(10, subject.authorityDigest());
            insert.setString(11, captureScopeDigest); insert.setString(12, json(capabilities)); insert.setString(13, time); insert.setString(14, time); insert.executeUpdate();
        }
        event(connection, queryId, "QUEUED", "QUEUED", 0, subject.authorityDigest(), creationReason);
    }

    static boolean transition(Connection connection, String queryId, long revision, String from, String authority,
                              String to, String reason) throws SQLException {
        try (var update = connection.prepareStatement("UPDATE retrieval_queries SET status=?,revision=revision+1,updated_at=? WHERE query_id=? AND revision=? AND status=? AND authority_digest=?")) {
            update.setString(1, to); update.setString(2, now()); update.setString(3, queryId); update.setLong(4, revision);
            update.setString(5, from); update.setString(6, authority);
            if (update.executeUpdate() != 1) return false;
        }
        event(connection, queryId, from, to, revision + 1, authority, reason); return true;
    }

    static boolean asynchronous(Connection connection, String queryId) throws SQLException {
        try (var query = connection.prepareStatement("SELECT reason FROM retrieval_query_events WHERE query_id=? ORDER BY sequence LIMIT 1")) {
            query.setString(1, queryId);
            try (var rows = query.executeQuery()) { return rows.next() && "ASYNC_QUERY_ENQUEUED".equals(rows.getString(1)); }
        }
    }

    /**
     * 在进入写事务前校验发布形状与 manifest 摘要；输入错误返回 400，不把存储标记为不可用。
     */
    static void validatePublication(Map<String, Object> snapshot, List<Map<String, Object>> candidates, List<Map<String, Object>> omissions,
                                    Map<String, Object> coverage, Map<String, Object> timing, Map<String, Object> result) {
        requireObject(snapshot.get("coverage"), "snapshot coverage");
        requireObject(coverage, "query coverage");
        requireObject(timing, "query timing");
        requireObject(result, "query result");
        String manifest = str(snapshot, "manifestJson");
        requireObjectJson(manifest, "snapshot manifest");
        String manifestDigest = str(snapshot, "manifestDigest");
        if (!manifestDigest.matches("[0-9a-f]{64}") || !manifestDigest.equals(digest(manifest))) {
            throw new ApiException(400, "查询快照 manifest 摘要不匹配");
        }
        for (Map<String, Object> candidate : candidates) {
            requireObject(candidate.get("location"), "candidate location");
            requireObject(candidate.get("attribution"), "candidate attribution");
            if (num(candidate, "ordinal", 0) < 1) throw new ApiException(400, "查询候选 ordinal 必须为正数");
        }
        for (Map<String, Object> omission : omissions) {
            if (str(omission, "reason").isBlank()) throw new ApiException(400, "查询遗漏必须提供原因代码");
        }
    }

    static void publish(Connection connection, String queryId, String snapshotId, Map<String, Object> snapshot,
                        List<Map<String, Object>> candidates, List<Map<String, Object>> omissions,
                        Map<String, Object> coverage, Map<String, Object> timing, Map<String, Object> result) throws Exception {
        String manifest = str(snapshot, "manifestJson");
        String manifestDigest = str(snapshot, "manifestDigest");
        String time = now();
        try (var insert = connection.prepareStatement("INSERT INTO retrieval_snapshots(snapshot_id,query_id,source_kind,state,manifest_digest,manifest_json,coverage_json,observed_workspace_version,consistency,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?, 'OBSERVED_STABLE_CAPTURE',?,?)")) {
            insert.setString(1, snapshotId); insert.setString(2, queryId); insert.setString(3, str(snapshot, "sourceKind"));
            insert.setString(4, str(snapshot, "state")); insert.setString(5, str(snapshot, "manifestDigest"));
            insert.setString(6, manifest); insert.setString(7, json(snapshot.get("coverage"))); insert.setString(8, manifestDigest);
            insert.setString(9, time); insert.setString(10, time); insert.executeUpdate();
        }
        try (var insert = connection.prepareStatement("INSERT INTO retrieval_candidates(query_id,ordinal,candidate_id,snapshot_id,source_view,content_version,content_digest,location_json,excerpt,excerpt_digest,attribution_json,observed_at,freshness) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,'CAPTURED_OBSERVATION')")) {
            for (Map<String, Object> candidate : candidates) {
                String excerpt = str(candidate, "excerpt");
                int ordinal = num(candidate, "ordinal", 0);
                insert.setString(1, queryId); insert.setInt(2, ordinal); insert.setString(3, str(candidate, "id")); insert.setString(4, snapshotId);
                insert.setString(5, str(snapshot, "manifestDigest")); insert.setString(6, str(candidate, "contentDigest")); insert.setString(7, str(candidate, "contentDigest"));
                insert.setString(8, json(candidate.get("location"))); insert.setString(9, excerpt); insert.setString(10, digest(excerpt));
                insert.setString(11, json(candidate.get("attribution"))); insert.setString(12, time); insert.addBatch();
            }
            insert.executeBatch();
        }
        try (var insert = connection.prepareStatement("INSERT INTO retrieval_omissions(query_id,ordinal,snapshot_id,source_view,reason_code,impact,diagnostic_json) VALUES(?,?,?,?,?,'SOURCE_COVERAGE_INCOMPLETE',?)")) {
            int ordinal = 0;
            for (Map<String, Object> omission : omissions) {
                String reason = str(omission, "reason");
                insert.setString(1, queryId); insert.setInt(2, ++ordinal); insert.setString(3, snapshotId); insert.setString(4, str(snapshot, "manifestDigest"));
                insert.setString(5, reason); insert.setString(6, json(omission)); insert.addBatch();
            }
            insert.executeBatch();
        }
        try (var update = connection.prepareStatement("UPDATE retrieval_queries SET coverage_json=?,timing_json=?,final_json=? WHERE query_id=?")) {
            update.setString(1, json(coverage)); update.setString(2, json(timing)); update.setString(3, json(result)); update.setString(4, queryId); update.executeUpdate();
        }
    }

    static Map<String, Object> query(Connection connection, String queryId) throws Exception {
        try (var query = connection.prepareStatement("SELECT query_id,project_id,task_id,subject_json,condition_json,condition_digest,authority_digest,policy_digest,status,revision,coverage_json,timing_json,final_json,created_at,updated_at,capabilities_json FROM retrieval_queries WHERE query_id=?")) {
            query.setString(1, queryId);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) return null;
                return obj("id", rows.getString(1), "projectId", rows.getString(2), "taskId", rows.getString(3), "subject", object(rows.getString(4)), "condition", object(rows.getString(5)),
                    "conditionDigest", rows.getString(6), "authorityDigest", rows.getString(7), "policyDigest", rows.getString(8), "status", rows.getString(9), "revision", rows.getLong(10),
                    "coverage", object(rows.getString(11)), "timing", object(rows.getString(12)), "result", object(rows.getString(13)), "createdAt", rows.getString(14), "updatedAt", rows.getString(15), "capabilities", object(rows.getString(16)));
            }
        }
    }

    static Map<String, Object> candidates(Connection connection, String queryId, long after, int limit) throws Exception {
        List<Map<String, Object>> values = new java.util.ArrayList<>();
        try (var query = connection.prepareStatement("SELECT ordinal,candidate_id,snapshot_id,content_digest,location_json,excerpt,excerpt_digest,attribution_json,observed_at,freshness FROM retrieval_candidates WHERE query_id=? AND ordinal>? ORDER BY ordinal LIMIT ?")) {
            query.setString(1, queryId); query.setLong(2, after); query.setInt(3, limit + 1);
            try (var rows = query.executeQuery()) {
                while (rows.next()) values.add(obj("ordinal", rows.getLong(1), "id", rows.getString(2), "snapshotId", rows.getString(3), "contentDigest", rows.getString(4),
                    "location", object(rows.getString(5)), "excerpt", rows.getString(6), "excerptDigest", rows.getString(7), "attribution", object(rows.getString(8)), "observedAt", rows.getString(9), "freshness", rows.getString(10)));
            }
        }
        boolean more = values.size() > limit; if (more) values.removeLast();
        return obj("queryId", queryId, "candidates", values, "cursor", values.isEmpty() ? after : values.getLast().get("ordinal"), "hasMore", more);
    }

    static void failure(Connection connection, String queryId, Map<String, Object> coverage, Map<String, Object> timing,
                        Map<String, Object> result) throws Exception {
        try (var update = connection.prepareStatement("UPDATE retrieval_queries SET coverage_json=?,timing_json=?,final_json=? WHERE query_id=?")) {
            update.setString(1, json(coverage)); update.setString(2, json(timing)); update.setString(3, json(result)); update.setString(4, queryId); update.executeUpdate();
        }
    }

    static void recover(Connection connection) throws SQLException {
        try (var query = connection.prepareStatement("SELECT query_id,status,revision,authority_digest FROM retrieval_queries WHERE status IN ('QUEUED','CAPTURING','RUNNING','CANCEL_REQUESTED')")) {
            try (var rows = query.executeQuery()) {
                List<Object[]> pending = new java.util.ArrayList<>();
                while (rows.next()) pending.add(new Object[]{rows.getString(1), rows.getString(2), rows.getLong(3), rows.getString(4)});
                for (Object[] value : pending) transition(connection, (String) value[0], (Long) value[2], (String) value[1], (String) value[3], "INTERRUPTED", "CORE_REOPENED_NO_REPLAY");
            }
        }
    }

    private static Map<String, Object> object(String value) throws Exception { return JSON.readValue(value, new TypeReference<Map<String, Object>>() { }); }

    private static void requireObject(Object value, String field) {
        if (!(value instanceof Map<?, ?>)) throw new ApiException(400, field + " 必须为 JSON object");
    }

    private static void requireObjectJson(String value, String field) {
        try {
            var node = value == null ? null : JSON.readTree(value);
            if (node == null || !node.isObject()) throw new ApiException(400, field + " 必须为 JSON object");
        } catch (JsonProcessingException exception) { throw new ApiException(400, field + " 不是完整 JSON object"); }
    }

    private static void event(Connection connection, String id, String from, String to, long revision, String authority, String reason) throws SQLException {
        try (var insert = connection.prepareStatement("INSERT INTO retrieval_query_events(query_id,sequence,from_status,to_status,revision,authority_digest,reason,observed_at) SELECT ?,COALESCE(MAX(sequence),0)+1,?,?,?,?,?,? FROM retrieval_query_events WHERE query_id=?")) {
            insert.setString(1, id); insert.setString(2, from); insert.setString(3, to); insert.setLong(4, revision); insert.setString(5, authority);
            insert.setString(6, reason); insert.setString(7, now()); insert.setString(8, id); insert.executeUpdate();
        }
    }
}
