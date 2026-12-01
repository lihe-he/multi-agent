package dev.agentworkbench;

import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QueryCapabilities;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QueryCoordinator;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
import dev.agentworkbench.runtime.WorkspaceRuntime;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.agentworkbench.Json.*;

/**
 * 同步执行项目用户的项目文件关键词查询；账本写入与结果读取都在当前授权复核的同一临界区内完成。
 */
public final class PublicQueryService {
    private final ExecutionStore store;
    private final QueryAuthorityResolver authorities;
    private final TextSnapshotCapture capture;
    private final QueryCoordinator coordinator = new QueryCoordinator();
    private final Map<String, Object> capabilities = obj("items", QueryCapabilities.keywordOnly().asList());

    public PublicQueryService(ExecutionStore store, WorkspaceRuntime runtime) {
        this(store, QueryAuthorities.host(store, runtime), new TextSnapshotCapture());
    }

    PublicQueryService(ExecutionStore store, QueryAuthorityResolver authorities, TextSnapshotCapture capture) {
        this.store = store; this.authorities = authorities; this.capture = capture;
    }

    public Map<String, Object> create(QuerySubject authenticatedSubject, String projectId, Map<String, Object> body) {
        if (authenticatedSubject == null || authenticatedSubject.kind() != QuerySubject.Kind.LOCAL_OWNER) throw new ApiException(403, "公共检索只接受本地桌面认证");
        if (body == null || !Set.of("requestId", "condition").equals(body.keySet())) throw new ApiException(400, "查询请求必须且只能包含 requestId 与 condition");
        if (!(body.get("requestId") instanceof String requestId) || !(body.get("condition") instanceof Map<?, ?> raw)) throw new ApiException(400, "查询 requestId 或 condition 类型无效");
        Map<String, Object> input = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw new ApiException(400, "查询条件字段无效");
            input.put(key, entry.getValue());
        }
        QueryCondition condition = QueryCondition.fromMap(input);
        if (!condition.sourceKinds().equals(Set.of(QueryCondition.SourceKind.PROJECT_FILES))) throw new ApiException(400, "当前公共查询切片只支持 PROJECT_FILES 来源");
        QuerySubject subject = authorities.resolveProjectUser(projectId);
        String queryId = UUID.randomUUID().toString();
        String authorityDigest = subject.authorityDigest();
        Optional<Map<String, Object>> replay = authorities.withCurrentFacts(subject, () -> {
            ExecutionStore.RetrievalStart start = store.beginRetrievalQuery(queryId, requestId, subject, condition, capabilities);
            if (!start.created()) return Optional.of(view(start.query(), 0, condition.limit()));
            if (!store.transitionRetrievalQuery(queryId, 0, "QUEUED", authorityDigest, "CAPTURING", "SYNCHRONOUS_CAPTURE_STARTED")) {
                throw new ApiException(409, "查询状态已变化，请重新读取");
            }
            return Optional.empty();
        });
        if (replay.isPresent()) return replay.get();

        long startedNanos = System.nanoTime();
        String startedAt = Instant.now().toString();
        TextSnapshotCapture.Snapshot snapshot;
        try {
            snapshot = capture.capture(java.nio.file.Path.of(subject.sourcePath()), subject.captureScope());
        } catch (RuntimeException exception) {
            return fail(subject, queryId, startedNanos, startedAt, condition.limit(), "CAPTURE_FAILED", exception.getClass().getSimpleName());
        }

        try {
            QuerySubject current = authorities.requireCurrent(subject);
            if (!subject.equals(current)) throw new ApiException(409, "查询授权在捕获期间已变化");
        } catch (RuntimeException exception) {
            throw interrupted(queryId, authorityDigest, startedNanos, startedAt, exception);
        }

        QueryCoordinator.QueryRecord result = coordinator.keyword(snapshot, condition.query(), condition.limit());
        List<Map<String, Object>> candidates = result.candidates().stream().map(candidate -> candidate(candidate, subject.projectId())).toList();
        List<Map<String, Object>> omissions = omissions(snapshot);
        Map<String, Object> coverage = coverage(snapshot, result);
        Map<String, Object> timing = timing(startedAt, startedNanos);
        String status = switch (result.status()) { case "PREPARED" -> "COMPLETED"; case "PARTIAL" -> "PARTIAL"; default -> "FAILED"; };
        Map<String, Object> summary = obj("matchingPolicy", result.matchingPolicy(), "candidateCount", result.coverage().candidateCount(),
            "returnedCount", result.coverage().returnedCount(), "resultLimitTruncated", result.coverage().resultLimitTruncated(),
            "scanComplete", result.coverage().scanComplete(), "sourceSetComplete", result.coverage().sourceSetComplete());
        Map<String, Object> snapshotRecord = obj("state", snapshot.status(), "manifestDigest", snapshot.manifestDigest(),
            "manifestJson", snapshot.manifestJson(), "coverage", captureCoverage(snapshot));
        AtomicBoolean authorityCurrent = new AtomicBoolean();
        try {
            return authorities.withCurrentFacts(subject, () -> {
                authorityCurrent.set(true);
                if (!store.publishRetrievalQuery(queryId, 1, authorityDigest, UUID.randomUUID().toString(), snapshotRecord,
                        candidates, omissions, coverage, timing, summary, status)) throw new ApiException(409, "查询结果未能按当前状态发布");
                return view(store.retrievalQuery(queryId), 0, condition.limit());
            });
        } catch (RuntimeException exception) {
            if (authorityCurrent.get()) throw exception;
            throw interrupted(queryId, authorityDigest, startedNanos, startedAt, exception);
        }
    }

    public Map<String, Object> get(QuerySubject authenticatedSubject, String projectId, String queryId) {
        QuerySubject subject = resolve(authenticatedSubject, projectId);
        return authorities.withCurrentFacts(subject, () -> {
            Map<String, Object> query = ownedQuery(subject, queryId);
            return view(query, 0, conditionLimit(query));
        });
    }

    public Map<String, Object> candidates(QuerySubject authenticatedSubject, String projectId, String queryId, long after, int limit) {
        QuerySubject subject = resolve(authenticatedSubject, projectId);
        return authorities.withCurrentFacts(subject, () -> {
            Map<String, Object> query = ownedQuery(subject, queryId);
            return obj("query", safeQuery(query), "page", store.retrievalCandidatePage(queryId, after, limit));
        });
    }

    private QuerySubject resolve(QuerySubject authenticatedSubject, String projectId) {
        if (authenticatedSubject == null || authenticatedSubject.kind() != QuerySubject.Kind.LOCAL_OWNER) throw new ApiException(403, "公共检索只接受本地桌面认证");
        return authorities.resolveProjectUser(projectId);
    }

    private Map<String, Object> ownedQuery(QuerySubject subject, String queryId) {
        Map<String, Object> query = store.retrievalQuery(queryId);
        if (query == null || !subject.projectId().equals(str(query, "projectId"))) throw new ApiException(404, "查询记录不存在");
        if (!subject.authorityDigest().equals(str(query, "authorityDigest"))) throw new ApiException(409, "查询授权版本已变化，拒绝读取旧结果");
        return query;
    }

    private Map<String, Object> fail(QuerySubject subject, String queryId, long startedNanos, String startedAt, int limit, String code, String detail) {
        Map<String, Object> coverage = obj("scanComplete", false, "sourceSetComplete", false, "candidateCount", 0,
            "returnedCount", 0, "resultLimitTruncated", false, "reasonCounts", obj(code, 1));
        Map<String, Object> timing = timing(startedAt, startedNanos);
        AtomicBoolean authorityCurrent = new AtomicBoolean();
        try {
            return authorities.withCurrentFacts(subject, () -> {
                authorityCurrent.set(true);
                if (!store.finishRetrievalQuery(queryId, 1, "CAPTURING", subject.authorityDigest(), "FAILED", code, coverage, timing, obj("errorCode", code, "errorType", detail))) {
                    throw new ApiException(409, "查询失败状态已变化");
                }
                return view(store.retrievalQuery(queryId), 0, limit);
            });
        } catch (RuntimeException exception) {
            if (authorityCurrent.get()) throw exception;
            throw interrupted(queryId, subject.authorityDigest(), startedNanos, startedAt, exception);
        }
    }

    /**
     * 授权在发布前失效时把查询收口为 INTERRUPTED；收口失败不覆盖原始拒绝原因。
     */
    private ApiException interrupted(String queryId, String authorityDigest, long startedNanos, String startedAt, RuntimeException cause) {
        try { finish(queryId, 1, "CAPTURING", authorityDigest, "INTERRUPTED", "AUTHORITY_CHANGED_BEFORE_PUBLICATION", startedNanos, startedAt); }
        catch (ApiException ignored) { }
        return cause instanceof ApiException apiException ? apiException : new ApiException(409, "查询授权在捕获期间无法复核");
    }

    private void finish(String queryId, long revision, String state, String authorityDigest, String finalStatus, String reason, long startedNanos, String startedAt) {
        Map<String, Object> coverage = obj("scanComplete", false, "sourceSetComplete", false, "candidateCount", 0,
            "returnedCount", 0, "resultLimitTruncated", false, "reasonCounts", obj(reason, 1));
        if (!store.finishRetrievalQuery(queryId, revision, state, authorityDigest, finalStatus, reason, coverage, timing(startedAt, startedNanos), obj("errorCode", reason))) {
            throw new ApiException(409, "查询状态已变化，请重新读取");
        }
    }

    private Map<String, Object> view(Map<String, Object> query, long after, int limit) {
        return obj("query", safeQuery(query), "page", store.retrievalCandidatePage(str(query, "id"), after, Math.min(limit, 100)));
    }

    private static Map<String, Object> safeQuery(Map<String, Object> query) {
        Map<String, Object> safe = new LinkedHashMap<>(query);
        Map<String, Object> subject = new LinkedHashMap<>(map(query, "subject")); subject.remove("sourcePath");
        safe.put("subject", subject);
        return safe;
    }

    private static int conditionLimit(Map<String, Object> query) {
        Object value = map(query, "condition").get("limit");
        return value instanceof Number number ? Math.min(100, Math.max(1, number.intValue())) : 100;
    }

    private static Map<String, Object> candidate(QueryCoordinator.Candidate candidate, String projectId) {
        String excerpt = candidate.linePreview();
        return obj("ordinal", candidate.ordinal(), "id", candidate.id(), "contentDigest", candidate.fileSha256(),
            "excerpt", excerpt, "location", obj("relativePath", candidate.relativePath(), "line", candidate.line(),
                "startCharacter", candidate.startCharacter(), "endCharacter", candidate.endCharacter(), "startByte", candidate.startByte(),
                "endByte", candidate.endByte(), "matchedText", candidate.matchedText(), "lineSha256", candidate.lineSha256(),
                "linePreviewTruncated", candidate.linePreviewTruncated()),
            "attribution", obj("projectId", projectId, "sourceKind", "PROJECT_FILES", "matchingPolicy", QueryCoordinator.MATCHING_POLICY));
    }

    private static List<Map<String, Object>> omissions(TextSnapshotCapture.Snapshot snapshot) {
        List<Map<String, Object>> omissions = new ArrayList<>();
        for (TextSnapshotCapture.Entry entry : snapshot.entries()) {
            if (!entry.captured()) omissions.add(obj("path", entry.relativePath(), "role", entry.role(), "state", entry.state().name(), "reason", entry.reason()));
        }
        for (String gap : snapshot.gaps()) omissions.add(obj("path", "", "role", "UNKNOWN", "state", "OMITTED", "reason", gap));
        return List.copyOf(omissions);
    }

    private static Map<String, Object> coverage(TextSnapshotCapture.Snapshot snapshot, QueryCoordinator.QueryRecord result) {
        return obj("capture", captureCoverage(snapshot), "query", obj("scanComplete", result.coverage().scanComplete(),
            "sourceSetComplete", result.coverage().sourceSetComplete(), "candidateCount", result.coverage().candidateCount(),
            "returnedCount", result.coverage().returnedCount(), "resultLimitTruncated", result.coverage().resultLimitTruncated(),
            "reasonCounts", result.coverage().reasonCounts()));
    }

    private static Map<String, Object> captureCoverage(TextSnapshotCapture.Snapshot snapshot) {
        TextSnapshotCapture.Coverage coverage = snapshot.coverage();
        return obj("status", coverage.status(), "enumerationComplete", coverage.enumerationComplete(), "sourceSetComplete", coverage.sourceSetComplete(),
            "candidateCount", coverage.candidateCount(), "capturedCount", coverage.capturedCount(), "omittedCount", coverage.omittedCount(),
            "failedCount", coverage.failedCount(), "capturedBytes", coverage.capturedBytes(), "reasonCounts", coverage.reasonCounts());
    }

    private static Map<String, Object> timing(String startedAt, long startedNanos) {
        return obj("startedAt", startedAt, "completedAt", Instant.now().toString(), "elapsedMillis", Math.max(0, (System.nanoTime() - startedNanos) / 1_000_000L));
    }
}
