package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.agentworkbench.Json.*;

/**
 * 公共查询专表的事务内操作；宿主负责当前授权，数据库保存不可变发布结果。
 */
final class RetrievalLedger {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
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

    static void create(Connection connection, String queryId, String requestId, QuerySubject subject, dev.agentworkbench.publicsearch.PublicQueryCondition condition,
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
        requireObject(coverage, "query coverage");
        requireObject(timing, "query timing");
        requireObject(result, "query result");
        validateSource(snapshot, candidates, omissions, new HashSet<>(), new HashSet<>());
    }

    static void validatePublication(List<RetrievalSourceBatch> batches, Map<String, Object> coverage,
                                    Map<String, Object> timing, Map<String, Object> result) {
        if (batches == null || batches.isEmpty()) throw new ApiException(400, "查询发布至少需要一个来源快照");
        requireObject(coverage, "query coverage");
        requireObject(timing, "query timing");
        requireObject(result, "query result");
        Set<String> snapshotIds = new HashSet<>(), sourceKinds = new HashSet<>(), candidateIds = new HashSet<>();
        Set<Integer> ordinals = new HashSet<>();
        for (RetrievalSourceBatch batch : batches) {
            if (batch == null || batch.snapshotId() == null || batch.snapshotId().isBlank() || batch.snapshotId().length() > 160
                    || !snapshotIds.add(batch.snapshotId())) throw new ApiException(400, "查询快照编号无效或重复");
            validateSource(batch.snapshot(), batch.candidates(), batch.omissions(), ordinals, candidateIds);
            if (!sourceKinds.add(str(batch.snapshot(), "sourceKind"))) throw new ApiException(400, "同一查询不能重复发布一个来源");
        }
    }

    private static void validateSource(Map<String, Object> snapshot, List<Map<String, Object>> candidates,
                                       List<Map<String, Object>> omissions, Set<Integer> ordinals, Set<String> candidateIds) {
        requireObject(snapshot, "snapshot");
        requireObject(snapshot.get("coverage"), "snapshot coverage");
        String manifest = str(snapshot, "manifestJson");
        requireObjectJson(manifest, "snapshot manifest");
        String manifestDigest = str(snapshot, "manifestDigest");
        if (!manifestDigest.matches("[0-9a-f]{64}") || !manifestDigest.equals(digest(manifest))) {
            throw new ApiException(400, "查询快照 manifest 摘要不匹配");
        }
        if (!Set.of("CAPTURING", "PREPARED", "PARTIAL", "FAILED", "INVALIDATED", "CORRUPT", "DELETED").contains(str(snapshot, "state"))) {
            throw new ApiException(400, "查询快照状态无效");
        }
        consistency(snapshot);
        if (candidates == null || omissions == null) throw new ApiException(400, "查询快照缺少候选或遗漏列表");
        for (Map<String, Object> candidate : candidates) {
            requireObject(candidate, "candidate");
            requireObject(candidate.get("location"), "candidate location");
            requireObject(candidate.get("attribution"), "candidate attribution");
            if (!(candidate.get("id") instanceof String id) || id.isBlank() || id.length() > 160) throw new ApiException(400, "查询候选编号无效");
            if (!ordinals.add(candidateOrdinal(candidate)) || !candidateIds.add(id)) throw new ApiException(400, "查询候选 ordinal 或编号重复");
            if (!str(candidate, "contentDigest").matches("[0-9a-f]{64}")) throw new ApiException(400, "查询候选内容摘要无效");
            if (databaseSource(str(snapshot, "sourceKind")) && str(candidate, "contentVersion").isBlank()) {
                throw new ApiException(400, "数据库候选缺少内容版本");
            }
        }
        for (Map<String, Object> omission : omissions) {
            requireObject(omission, "omission");
            if (str(omission, "reason").isBlank()) throw new ApiException(400, "查询遗漏必须提供原因代码");
        }
    }

    private static int candidateOrdinal(Map<String, Object> candidate) {
        if (candidate.get("ordinal") instanceof Number number) {
            try {
                int ordinal = new BigDecimal(number.toString()).intValueExact();
                if (ordinal > 0) return ordinal;
            } catch (ArithmeticException | NumberFormatException ignored) { }
        }
        throw new ApiException(400, "查询候选 ordinal 必须为正整数");
    }

    private static boolean databaseSource(String kind) {
        return "PROJECT_MEMORY".equals(kind) || "SESSION_MESSAGES".equals(kind);
    }

    private static String consistency(Map<String, Object> snapshot) {
        String kind = str(snapshot, "sourceKind");
        String value = str(snapshot, "consistency");
        if ("CAPTURE_NOT_ESTABLISHED".equals(value) && "FAILED".equals(str(snapshot, "state"))
                && Set.of("PROJECT_FILES", "TASK_WORKSPACE", "PROJECT_MEMORY", "SESSION_MESSAGES").contains(kind)) return value;
        if (databaseSource(kind) && "TRANSACTIONAL_DB_CAPTURE".equals(value)) return value;
        if (Set.of("PROJECT_FILES", "TASK_WORKSPACE").contains(kind) && (value.isEmpty() || "OBSERVED_STABLE_CAPTURE".equals(value))) {
            return "OBSERVED_STABLE_CAPTURE";
        }
        throw new ApiException(400, "查询快照来源与捕获一致性不匹配");
    }

    static void publish(Connection connection, String queryId, List<RetrievalSourceBatch> batches,
                        Map<String, Object> coverage, Map<String, Object> timing, Map<String, Object> result) throws Exception {
        String time = now();
        int omissionOrdinal = 0;
        for (RetrievalSourceBatch batch : batches) {
            publishSource(connection, queryId, batch, omissionOrdinal, time);
            omissionOrdinal += batch.omissions().size();
        }
        writeResult(connection, queryId, coverage, timing, result);
    }

    private static void publishSource(Connection connection, String queryId, RetrievalSourceBatch batch,
                                      int omissionOrdinal, String time) throws SQLException {
        Map<String, Object> snapshot = batch.snapshot();
        String manifestDigest = str(snapshot, "manifestDigest");
        try (var insert = connection.prepareStatement("INSERT INTO retrieval_snapshots(snapshot_id,query_id,source_kind,state,manifest_digest,manifest_json,coverage_json,observed_workspace_version,consistency,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)")) {
            insert.setString(1, batch.snapshotId()); insert.setString(2, queryId); insert.setString(3, str(snapshot, "sourceKind"));
            insert.setString(4, str(snapshot, "state")); insert.setString(5, manifestDigest);
            insert.setString(6, str(snapshot, "manifestJson")); insert.setString(7, json(snapshot.get("coverage"))); insert.setString(8, manifestDigest);
            insert.setString(9, consistency(snapshot)); insert.setString(10, time); insert.setString(11, time); insert.executeUpdate();
        }
        try (var insert = connection.prepareStatement("INSERT INTO retrieval_candidates(query_id,ordinal,candidate_id,snapshot_id,source_view,content_version,content_digest,location_json,excerpt,excerpt_digest,attribution_json,observed_at,freshness) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,'CAPTURED_OBSERVATION')")) {
            for (Map<String, Object> candidate : batch.candidates()) {
                String excerpt = str(candidate, "excerpt");
                String contentDigest = str(candidate, "contentDigest");
                String contentVersion = databaseSource(str(snapshot, "sourceKind")) ? str(candidate, "contentVersion") : contentDigest;
                insert.setString(1, queryId); insert.setInt(2, candidateOrdinal(candidate)); insert.setString(3, str(candidate, "id")); insert.setString(4, batch.snapshotId());
                insert.setString(5, manifestDigest); insert.setString(6, contentVersion); insert.setString(7, contentDigest);
                insert.setString(8, json(candidate.get("location"))); insert.setString(9, excerpt); insert.setString(10, digest(excerpt));
                insert.setString(11, json(candidate.get("attribution"))); insert.setString(12, time); insert.addBatch();
            }
            insert.executeBatch();
        }
        try (var insert = connection.prepareStatement("INSERT INTO retrieval_omissions(query_id,ordinal,snapshot_id,source_view,reason_code,impact,diagnostic_json) VALUES(?,?,?,?,?,'SOURCE_COVERAGE_INCOMPLETE',?)")) {
            for (Map<String, Object> omission : batch.omissions()) {
                String reason = str(omission, "reason");
                insert.setString(1, queryId); insert.setInt(2, ++omissionOrdinal); insert.setString(3, batch.snapshotId()); insert.setString(4, manifestDigest);
                insert.setString(5, reason); insert.setString(6, json(omission)); insert.addBatch();
            }
            insert.executeBatch();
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

    private static final String CANDIDATE_SELECT = """
        SELECT c.ordinal,c.candidate_id,c.snapshot_id,c.content_digest,c.location_json,c.excerpt,c.excerpt_digest,
               c.attribution_json,c.observed_at,c.freshness,s.source_kind,q.project_id,c.content_version,c.source_view,
               s.manifest_digest,s.state,s.consistency
        FROM retrieval_candidates c JOIN retrieval_queries q ON q.query_id=c.query_id
        JOIN retrieval_snapshots s ON s.query_id=c.query_id AND s.snapshot_id=c.snapshot_id
        """;

    private static Map<String, Object> candidate(Connection connection, java.sql.ResultSet rows, boolean selection) throws Exception {
        Map<String, Object> candidate = obj("ordinal", rows.getLong(1), "id", rows.getString(2), "snapshotId", rows.getString(3), "contentDigest", rows.getString(4),
            "location", object(rows.getString(5)), "excerpt", rows.getString(6), "excerptDigest", rows.getString(7), "attribution", object(rows.getString(8)), "observedAt", rows.getString(9), "freshness", rows.getString(10));
        String kind = rows.getString(11);
        if (selection || databaseSource(kind)) {
            candidate.put("sourceKind", kind);
            candidate.put("contentVersion", rows.getString(13));
            candidate.put("sourceView", rows.getString(14));
        }
        if (selection && (!rows.getString(14).equals(rows.getString(15)) || !Set.of("PREPARED", "PARTIAL").contains(rows.getString(16))
                || !(databaseSource(kind) ? "TRANSACTIONAL_DB_CAPTURE" : "OBSERVED_STABLE_CAPTURE").equals(rows.getString(17)))) {
            throw new ApiException(409, "所选候选的快照版本无法核对，请重新检索");
        }
        return databaseSource(kind) ? ProjectDatabaseSources.currentCandidate(connection, rows.getString(12), candidate) : candidate;
    }

    static Map<String, Object> candidates(Connection connection, String queryId, long after, int limit) throws Exception {
        List<Map<String, Object>> values = new java.util.ArrayList<>();
        long cursor = after;
        boolean more = false;
        try (var query = connection.prepareStatement(CANDIDATE_SELECT + " WHERE c.query_id=? AND c.ordinal>? ORDER BY c.ordinal LIMIT ?")) {
            query.setString(1, queryId); query.setLong(2, after); query.setInt(3, limit + 1);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    if (values.size() == limit) { more = true; break; }
                    cursor = rows.getLong(1);
                    values.add(candidate(connection, rows, false));
                }
            }
        }
        return obj("queryId", queryId, "candidates", values, "cursor", cursor, "hasMore", more);
    }

    static List<Map<String, Object>> snapshots(Connection connection, String queryId) throws Exception {
        List<Map<String, Object>> result = new java.util.ArrayList<>();
        try (var query = connection.prepareStatement("SELECT snapshot_id,source_kind,state,manifest_digest,manifest_json,coverage_json,consistency FROM retrieval_snapshots WHERE query_id=? ORDER BY source_kind,snapshot_id")) {
            query.setString(1, queryId);
            try (var rows = query.executeQuery()) {
                while (rows.next()) result.add(PublicSymbolResultProof.snapshot(rows.getString(1), obj("sourceKind", rows.getString(2), "state", rows.getString(3),
                    "manifestDigest", rows.getString(4), "manifestJson", rows.getString(5), "coverage", object(rows.getString(6)), "consistency", rows.getString(7))));
            }
        }
        return List.copyOf(result);
    }

    /**
     * 用当前桌面项目身份查验查询头后，才按查询与候选的联合键读取；整批选择共用一个读事务。
     */
    static List<Map<String, Object>> selected(Connection connection, QuerySubject project, List<TaskRetrievalSelections.Reference> refs) throws Exception {
        if (project.kind() != QuerySubject.Kind.PROJECT_USER) throw new ApiException(403, "只有桌面项目用户可选择检索候选");
        Map<String, Map<String, Object>> conditions = new java.util.HashMap<>();
        Map<String, String> conditionDigests = new java.util.HashMap<>();
        List<Map<String, Object>> selected = new java.util.ArrayList<>();
        try (var lookup = connection.prepareStatement(CANDIDATE_SELECT + " WHERE c.query_id=? AND c.candidate_id=?")) {
            for (var ref : refs) {
                Map<String, Object> condition = conditions.get(ref.queryId());
                if (condition == null) {
                    var header = PublicQueryService.ownedQuery(project, project, query(connection, ref.queryId()));
                    if (!project.asMap().equals(map(header, "subject")) || !Set.of("PARTIAL", "COMPLETED").contains(str(header, "status"))) {
                        throw new ApiException(409, "所选检索查询当前不可用");
                    }
                    condition = map(header, "condition"); conditions.put(ref.queryId(), condition); conditionDigests.put(ref.queryId(), str(header, "conditionDigest"));
                }
                lookup.setString(1, ref.queryId()); lookup.setString(2, ref.candidateId());
                try (var rows = lookup.executeQuery()) {
                    if (!rows.next()) throw new ApiException(404, "检索查询中没有所选候选");
                    var candidate = candidate(connection, rows, true);
                    if (!strings(condition.get("sourceKinds")).contains(str(candidate, "sourceKind"))) throw new ApiException(409, "所选候选来源与原查询不一致");
                    candidate.put("queryId", ref.queryId());
                    if (QueryCondition.KEYWORD_V1.equals(condition.get("kind"))) candidate.put("keyword", condition.get("query"));
                    else if (QueryCondition.TYPESCRIPT_SYMBOL_V1.equals(condition.get("kind"))) {
                        if (!"PROJECT_FILES".equals(candidate.get("sourceKind"))) throw new ApiException(409, "公共符号选材只接受原项目文件");
                        candidate.put("queryKind", condition.get("kind")); candidate.put("conditionDigest", conditionDigests.get(ref.queryId()));
                    } else throw new ApiException(409, "所选查询种类不支持任务资料");
                    selected.add(candidate);
                }
            }
        }
        return List.copyOf(selected);
    }

    /**
     * 人工反馈引用已发布候选的原版本；调用方先核对查询归属，不要求历史意见仍代表当前正文。
     */
    static Map<String, Object> reference(Connection connection, String queryId, String candidateId) throws Exception {
        try (var lookup = connection.prepareStatement(CANDIDATE_SELECT + " WHERE c.query_id=? AND c.candidate_id=?")) {
            lookup.setString(1, queryId); lookup.setString(2, candidateId);
            try (var rows = lookup.executeQuery()) {
                if (!rows.next()) throw new ApiException(404, "查询中没有该候选");
                Map<String, Object> value = candidate(connection, rows, false);
                value.put("sourceKind", rows.getString(11)); value.put("contentVersion", rows.getString(13)); value.put("sourceView", rows.getString(14));
                value.remove("excerpt"); value.remove("attribution"); value.remove("observedAt");
                Map<String, Object> location = new java.util.LinkedHashMap<>();
                for (String field : List.of("relativePath", "line", "memoryId", "memoryVersion", "sessionId", "messageId", "sequence", "sessionVersion")) {
                    if (map(value, "location").containsKey(field)) location.put(field, map(value, "location").get(field));
                }
                value.put("location", location); return value;
            }
        }
    }

    static void writeResult(Connection connection, String queryId, Map<String, Object> coverage, Map<String, Object> timing,
                            Map<String, Object> result) throws SQLException {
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
