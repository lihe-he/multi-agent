package dev.agentworkbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QueryCoordinator;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.agentworkbench.Json.*;
import static dev.agentworkbench.RetrievalLedger.digest;
import static dev.agentworkbench.RetrievalLedger.json;

/**
 * 捕获项目内有效记忆和会话消息，并按当前记录的归属、版本和摘要复核已发布候选。
 */
final class ProjectDatabaseSources {
    static final int MAX_ROWS = 1_000;
    static final int MAX_ROW_BYTES = 256 * 1024;
    static final int MAX_SOURCE_BYTES = 4 * 1024 * 1024;
    private static final int SOURCE_PREVIEW_CODE_POINTS = 256;
    private static final String CONSISTENCY = "TRANSACTIONAL_DB_CAPTURE";
    private static final ObjectMapper JSON = new ObjectMapper();

    private ProjectDatabaseSources() { }

    private enum Source {
        PROJECT_MEMORY("""
            FROM entities m
            WHERE m.kind='memory' AND json_extract(m.body,'$.projectId')=?1
                AND json_extract(m.body,'$.status')='ACTIVE' AND json_extract(m.body,'$.id')=m.id
            """, "length(CAST(m.body AS BLOB))", "m.id COLLATE BINARY", "",
            List.of("memoryId", "memoryVersion")),
        SESSION_MESSAGES("""
            FROM session_messages m JOIN entities s ON s.kind='session' AND s.id=m.session_id
            WHERE json_extract(s.body,'$.projectId')=?1 AND json_extract(m.body,'$.projectId')=?1
                AND json_extract(s.body,'$.id')=s.id AND json_extract(m.body,'$.id')=m.id
                AND json_extract(m.body,'$.sessionId')=s.id AND json_extract(m.body,'$.kind') IN ('NOTE','TASK_GOAL')
            """, "(length(CAST(m.body AS BLOB))+length(CAST(s.body AS BLOB)))", "m.sequence",
            ",s.rowid AS session_position,s.body AS session_body", List.of("messageId", "sessionId", "sequence"));

        private final String eligibleRows;
        private final String storageBytes;
        private final String order;
        private final String sessionColumns;
        private final List<String> identityFields;

        Source(String eligibleRows, String storageBytes, String order, String sessionColumns, List<String> identityFields) {
            this.eligibleRows = eligibleRows;
            this.storageBytes = storageBytes;
            this.order = order;
            this.sessionColumns = sessionColumns;
            this.identityFields = identityFields;
        }

        private String readSql(String key) {
            return "SELECT m.rowid AS position,m.body" + sessionColumns + " " + eligibleRows
                + " AND " + key + "=?2 AND " + storageBytes + "<=?3";
        }
    }

    /**
     * 两类来源共享调用方开启的 SQLite 读事务，各自拥有独立的有界 manifest 和覆盖信息。
     */
    static List<RetrievalSourceBatch> capture(Connection connection, String projectId, QueryCondition condition) throws Exception {
        if (connection.getAutoCommit()) throw new IllegalStateException("Database retrieval capture requires a read transaction");
        List<RetrievalSourceBatch> batches = new ArrayList<>();
        for (Source source : Source.values()) {
            if (condition.sourceKinds().contains(QueryCondition.SourceKind.valueOf(source.name()))) {
                batches.add(capture(connection, projectId, condition, source));
            }
        }
        return List.copyOf(batches);
    }

    private static RetrievalSourceBatch capture(Connection connection, String projectId, QueryCondition condition, Source source) throws Exception {
        List<SourceRow> captured = new ArrayList<>();
        List<Map<String, Object>> omissions = new ArrayList<>();
        Map<String, Integer> reasons = new LinkedHashMap<>();
        long readBytes = 0;
        long contentBytes = 0;
        int observed = 0;
        boolean enumerationComplete = true;
        // 先读取范围内的行位置和字节长度，正文只在该行和累计预算均允许时进入 Java。
        String sizes = "SELECT m.rowid," + source.storageBytes + " " + source.eligibleRows + " ORDER BY " + source.order + " LIMIT ?2";
        try (var listing = connection.prepareStatement(sizes); var lookup = connection.prepareStatement(source.readSql("m.rowid"))) {
            listing.setString(1, projectId);
            listing.setInt(2, MAX_ROWS + 1);
            lookup.setString(1, projectId);
            lookup.setInt(3, MAX_ROW_BYTES);
            try (var rows = listing.executeQuery()) {
                while (rows.next()) {
                    if (observed == MAX_ROWS) {
                        omit(omissions, reasons, "DB_ROW_LIMIT", 0);
                        enumerationComplete = false;
                        break;
                    }
                    observed++;
                    long size = rows.getLong(2);
                    if (size > MAX_ROW_BYTES) {
                        omit(omissions, reasons, "DB_ROW_BYTE_LIMIT", observed);
                        continue;
                    }
                    if (size > MAX_SOURCE_BYTES - readBytes) {
                        omit(omissions, reasons, "DB_SOURCE_BYTE_LIMIT", observed);
                        continue;
                    }
                    readBytes += size;
                    lookup.setLong(2, rows.getLong(1));
                    SourceRow row = read(lookup, projectId, source);
                    if (row == null) {
                        omit(omissions, reasons, "DB_ROW_INVALID", observed);
                        continue;
                    }
                    captured.add(row);
                    contentBytes += row.contentBytes();
                }
            }
        }

        boolean complete = reasons.isEmpty();
        String state = complete ? "PREPARED" : "PARTIAL";
        Map<String, Object> captureCoverage = obj("status", state, "enumerationComplete", enumerationComplete, "sourceSetComplete", complete,
            "candidateCount", observed, "capturedCount", captured.size(), "omittedCount", observed - captured.size(), "failedCount", 0,
            "capturedBytes", contentBytes, "readBytes", readBytes, "reasonCounts", reasons);
        String manifest = json(obj("schemaVersion", 1, "capturePolicy", "PROJECT_DATABASE_CAPTURE_V1", "projectId", projectId,
            "sourceKind", source.name(), "consistency", CONSISTENCY, "limits", obj("rows", MAX_ROWS, "rowBytes", MAX_ROW_BYTES, "sourceBytes", MAX_SOURCE_BYTES),
            "entries", captured.stream().map(SourceRow::manifestEntry).toList(), "omissions", omissions, "coverage", captureCoverage));
        String view = digest(manifest);
        Map<String, Object> snapshot = obj("state", state, "sourceKind", source.name(), "consistency", CONSISTENCY,
            "manifestDigest", view, "manifestJson", manifest, "coverage", captureCoverage);

        int matches = 0;
        List<Map<String, Object>> candidates = new ArrayList<>();
        Map<String, Object> attribution = attribution(projectId, source);
        for (SourceRow row : captured) {
            matches += QueryCoordinator.keywordLines(row.content(), condition.query(), condition.limit() - candidates.size(), match -> {
                Map<String, Object> location = new LinkedHashMap<>(row.location());
                location.putAll(obj("line", match.line(), "startCharacter", match.startCharacter(), "endCharacter", match.endCharacter(),
                    "startByte", match.startByte(), "endByte", match.endByte(), "matchedText", match.matchedText(),
                    "lineSha256", match.lineSha256(), "linePreviewTruncated", match.linePreviewTruncated()));
                String excerptDigest = digest(match.linePreview());
                candidates.add(obj("ordinal", candidates.size() + 1, "id", candidateId(view, row.version(), attribution, location, excerptDigest),
                    "sourceKind", source.name(), "sourceView", view, "contentVersion", row.version(), "contentDigest", row.contentDigest(),
                    "excerpt", match.linePreview(), "excerptDigest", excerptDigest, "location", location, "attribution", attribution));
            });
        }
        Map<String, Object> queryCoverage = obj("scanComplete", enumerationComplete, "sourceSetComplete", complete, "candidateCount", matches,
            "returnedCount", candidates.size(), "resultLimitTruncated", matches > candidates.size(), "reasonCounts", reasons);
        return new RetrievalSourceBatch(id(), snapshot, candidates, omissions, queryCoverage);
    }

    private static void omit(List<Map<String, Object>> omissions, Map<String, Integer> reasons, String reason, int sourceOrdinal) {
        Map<String, Object> omission = obj("state", "OMITTED", "reason", reason);
        if (sourceOrdinal > 0) omission.put("sourceOrdinal", sourceOrdinal);
        omissions.add(omission);
        reasons.merge(reason, 1, Integer::sum);
    }

    /**
     * 使用查询头的项目和快照的来源重新加载当前记录。失效候选仅保留定位编号和历史摘要。
     */
    static Map<String, Object> currentCandidate(Connection connection, String projectId, Map<String, Object> candidate) throws Exception {
        Source source = Source.valueOf(str(candidate, "sourceKind"));
        Map<String, Object> location = map(candidate, "location");
        Map<String, Object> attribution = attribution(projectId, source);
        String rowId = str(location, source.identityFields.getFirst());
        Map<String, Object> result = new LinkedHashMap<>(candidate);
        result.put("attribution", attribution);
        try (var lookup = connection.prepareStatement(source.readSql("m.id"))) {
            lookup.setString(1, projectId);
            lookup.setString(2, rowId);
            lookup.setInt(3, MAX_ROW_BYTES);
            SourceRow current = read(lookup, projectId, source);
            String excerptDigest = digest(str(candidate, "excerpt"));
            if (current != null && current.version().equals(str(candidate, "contentVersion"))
                    && current.contentDigest().equals(str(candidate, "contentDigest")) && excerptDigest.equals(str(candidate, "excerptDigest"))
                    && attribution.equals(map(candidate, "attribution"))
                    && candidateId(str(candidate, "sourceView"), current.version(), attribution, location, excerptDigest).equals(str(candidate, "id"))) {
                result.put("location", sourcePreview(location));
                result.put("freshness", "CURRENT");
                return result;
            }
        }
        result.put("location", fields(location, source.identityFields));
        result.put("excerpt", "");
        result.put("freshness", "STALE");
        return result;
    }

    private static Map<String, Object> attribution(String projectId, Source source) {
        return obj("projectId", projectId, "sourceKind", source.name(), "matchingPolicy", QueryCoordinator.MATCHING_POLICY);
    }

    private static String candidateId(String view, String version, Map<String, Object> attribution, Map<String, Object> location, String excerptDigest) {
        return digest(json(List.of("PROJECT_DATABASE_KEYWORD_V1", view, version, attribution, location, excerptDigest)));
    }

    /**
     * 行版本绑定原始正文、物理记录位置以及会话归属与修订，追加其他消息产生的会话更新时间不属于原消息版本。
     */
    private static SourceRow read(PreparedStatement lookup, String projectId, Source source) throws Exception {
        try (var rows = lookup.executeQuery()) {
            if (!rows.next()) return null;
            String storedBody = rows.getString("body");
            JsonNode body = JSON.readTree(storedBody);
            String rowId = body.path("id").textValue();
            String content = body.path("content").textValue();
            if (rowId == null || rowId.isBlank() || content == null || !projectId.equals(body.path("projectId").textValue())) return null;
            long position = rows.getLong("position");
            Map<String, Object> provenance = obj("sourceKind", source.name(), "projectId", projectId, "id", rowId,
                "position", position, "rowDigest", digest(storedBody));
            Map<String, Object> location;
            if (source == Source.PROJECT_MEMORY) {
                long version = positiveVersion(body);
                if (version < 1) return null;
                location = obj("memoryId", rowId, "memoryVersion", version, "kind", body.path("kind").asText(""), "source", body.path("source").asText(""));
            } else {
                JsonNode session = JSON.readTree(rows.getString("session_body"));
                long version = positiveVersion(session);
                if (version < 1 || !session.path("title").isTextual() || !projectId.equals(session.path("projectId").textValue())
                        || !body.path("sessionId").isTextual() || !body.path("sessionId").equals(session.path("id"))) return null;
                location = obj("messageId", rowId, "sessionId", session.path("id").textValue(), "sequence", position,
                    "sessionTitle", session.path("title").textValue(), "sessionVersion", version, "kind", body.path("kind").textValue(),
                    "taskId", body.path("taskId").asText(""));
                provenance.put("sessionPosition", rows.getLong("session_position"));
                provenance.put("sessionCreatedAt", session.path("createdAt").asText(""));
            }
            provenance.put("location", location);
            String version = digest(json(provenance));
            String contentDigest = digest(content);
            long bytes = content.getBytes(StandardCharsets.UTF_8).length;
            Map<String, Object> entry = fields(location, source.identityFields);
            if (source == Source.SESSION_MESSAGES) entry.put("sessionVersion", location.get("sessionVersion"));
            entry.putAll(obj("contentVersion", version, "contentDigest", contentDigest, "contentBytes", bytes));
            return new SourceRow(content, bytes, contentDigest, version, sourcePreview(location), entry);
        }
    }

    /**
     * 记忆来源可由用户自由填写。行版本绑定完整来源，每个命中的位置只携带有界预览。
     */
    private static Map<String, Object> sourcePreview(Map<String, Object> location) {
        String source = str(location, "source");
        if (source.codePointCount(0, source.length()) <= SOURCE_PREVIEW_CODE_POINTS) return location;
        Map<String, Object> preview = new LinkedHashMap<>(location);
        preview.put("source", source.substring(0, source.offsetByCodePoints(0, SOURCE_PREVIEW_CODE_POINTS)));
        preview.put("sourceTruncated", true);
        return preview;
    }

    private static long positiveVersion(JsonNode body) {
        JsonNode version = body.path("version");
        return version.isIntegralNumber() && version.canConvertToLong() ? version.longValue() : 0;
    }

    private static Map<String, Object> fields(Map<String, Object> value, List<String> keys) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String key : keys) if (value.containsKey(key)) result.put(key, value.get(key));
        return result;
    }

    private record SourceRow(String content, long contentBytes, String contentDigest, String version, Map<String, Object> location,
                             Map<String, Object> manifestEntry) { }
}
