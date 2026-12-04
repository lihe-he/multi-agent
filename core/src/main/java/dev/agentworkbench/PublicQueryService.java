package dev.agentworkbench;

import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QueryCapabilities;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QueryCoordinator;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.PublicQueryCondition;
import dev.agentworkbench.publicsearch.PublicQueryConditions;
import dev.agentworkbench.publicsearch.FollowupRequest;
import dev.agentworkbench.publicsearch.SymbolFollowupCondition;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import dev.agentworkbench.mcp.McpAccessRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import jakarta.annotation.PreDestroy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static dev.agentworkbench.Json.*;
import static dev.agentworkbench.publicsearch.QueryCondition.SourceKind.*;

/**
 * 同步执行项目用户的项目文件关键词查询；账本写入与结果读取都在当前授权复核的同一临界区内完成。
 */
@Component
public final class PublicQueryService implements AutoCloseable {
    private static final Set<QueryCondition.SourceKind> PROJECT_SOURCES = Set.of(PROJECT_FILES, PROJECT_MEMORY, SESSION_MESSAGES);
    private final ExecutionStore store;
    private final QueryAuthorityResolver authorities;
    private final TextSnapshotCapture capture;
    private final QueryAuthorityResolver.GrantFacts grantFacts;
    private final RetrievalQueryQueue queue;
    private final PublicSymbolQueries symbols;
    private final QueryCoordinator coordinator = new QueryCoordinator();

    public PublicQueryService(ExecutionStore store, WorkspaceRuntime runtime) {
        this(store, QueryAuthorities.host(store, runtime), new TextSnapshotCapture(), null);
    }

    PublicQueryService(ExecutionStore store, QueryAuthorityResolver authorities, TextSnapshotCapture capture) {
        this(store, authorities, capture, null);
    }

    public PublicQueryService(ExecutionStore store, WorkspaceRuntime runtime, QueryAuthorityResolver.GrantFacts grantFacts) {
        this(store, QueryAuthorities.host(store, runtime), new TextSnapshotCapture(), grantFacts);
    }

    public PublicQueryService(ExecutionStore store, WorkspaceRuntime runtime, McpAccessRegistry grants) {
        this(store, QueryAuthorities.host(store, runtime), new TextSnapshotCapture(), grants);
    }

    @Autowired
    public PublicQueryService(ExecutionStore store, WorkspaceRuntime runtime, McpAccessRegistry grants, WorkbenchEngine engine) {
        this(store, QueryAuthorities.host(store, runtime), new TextSnapshotCapture(), grants, engine.languageAnalysis(), TypeScriptAnalysisLauncher.Configuration.fromSystem());
    }

    PublicQueryService(ExecutionStore store, QueryAuthorityResolver authorities, TextSnapshotCapture capture,
                       QueryAuthorityResolver.GrantFacts grantFacts) {
        this(store, authorities, capture, grantFacts, null, null);
    }

    PublicQueryService(ExecutionStore store, QueryAuthorityResolver authorities, TextSnapshotCapture capture,
                       QueryAuthorityResolver.GrantFacts grantFacts, LanguageAnalysisSupervisor supervisor,
                       TypeScriptAnalysisLauncher.Configuration configuration) {
        this.store = store; this.authorities = authorities; this.capture = capture; this.grantFacts = grantFacts;
        symbols = new PublicSymbolQueries(store, authorities, supervisor, configuration);
        this.queue = new RetrievalQueryQueue(store, new RetrievalQueryQueue.Handler() {
            @Override public RetrievalQueryQueue.ClaimResult claim(Map<String, Object> queued) {
                return claimQueued(queued);
            }

            @Override public void execute(Map<String, Object> claimed, BooleanSupplier cancellationRequested) {
                executeQueued(claimed, cancellationRequested);
            }
        });
    }

    public Map<String, Object> create(QuerySubject authenticatedSubject, String projectId, Map<String, Object> body) {
        return create(resolve(authenticatedSubject, projectId), body);
    }

    public Map<String, Object> createTask(QuerySubject authenticatedSubject, String taskId, Map<String, Object> body) {
        return create(resolveTask(authenticatedSubject, taskId), body);
    }

    private Map<String, Object> create(Authorities resolved, Map<String, Object> body) {
        QueryCondition condition = condition(body, resolved.ledger());
        String requestId = str(body, "requestId");
        QuerySubject subject = resolved.ledger();
        QuerySubject captureSubject = resolved.capture();
        String queryId = UUID.randomUUID().toString();
        String authorityDigest = subject.authorityDigest();
        String captureScopeDigest = capturePolicyDigest(captureSubject);
        Optional<Map<String, Object>> replay = withCurrent(resolved, () -> {
            ExecutionStore.RetrievalStart start = store.beginRetrievalQuery(queryId, requestId, subject, condition, capabilities(subject),
                captureScopeDigest, "SYNCHRONOUS_QUERY_CREATED");
            if (!start.created()) return Optional.of(view(start.query(), 0, condition.limit()));
            if (!store.transitionRetrievalQuery(queryId, 0, "QUEUED", authorityDigest, "CAPTURING", "SYNCHRONOUS_CAPTURE_STARTED")) {
                throw new ApiException(409, "查询状态已变化，请重新读取");
            }
            return Optional.empty();
        });
        if (replay.isPresent()) {
            String replayId = str(map(replay.get(), "query"), "id");
            return withReadableCurrent(resolved, replayId, () -> view(ownedQuery(resolved, replayId), 0, condition.limit()));
        }

        return execute(resolved, queryId, condition, 1, () -> false);
    }

    public Map<String, Object> enqueue(QuerySubject authenticatedSubject, String projectId, Map<String, Object> body) {
        return enqueue(resolve(authenticatedSubject, projectId), body);
    }

    public Map<String, Object> enqueueTask(QuerySubject authenticatedSubject, String taskId, Map<String, Object> body) {
        return enqueue(resolveTask(authenticatedSubject, taskId), body);
    }

    private Map<String, Object> enqueue(Authorities resolved, Map<String, Object> body) {
        QueryCondition condition = condition(body, resolved.ledger());
        QuerySubject subject = resolved.ledger();
        String queryId = UUID.randomUUID().toString();
        String captureScopeDigest = capturePolicyDigest(resolved.capture());
        String queuedId = withCurrent(resolved, () -> {
            ExecutionStore.RetrievalStart start = store.beginRetrievalQuery(queryId, str(body, "requestId"), subject,
                condition, capabilities(subject), captureScopeDigest, "ASYNC_QUERY_ENQUEUED");
            return str(start.query(), "id");
        });
        Map<String, Object> queued = withReadableCurrent(resolved, queuedId, () -> view(ownedQuery(resolved, queuedId), 0, condition.limit()));
        queue.start();
        queue.signal();
        return queued;
    }

    public Map<String, Object> followup(QuerySubject authenticatedSubject, String projectId, String parentQueryId, Map<String, Object> body, boolean asynchronous) {
        return followup(resolve(authenticatedSubject, projectId), parentQueryId, body, asynchronous);
    }

    public Map<String, Object> followupTask(QuerySubject authenticatedSubject, String taskId, String parentQueryId, Map<String, Object> body, boolean asynchronous) {
        return followup(resolveTask(authenticatedSubject, taskId), parentQueryId, body, asynchronous);
    }

    private Map<String, Object> followup(Authorities resolved, String parentQueryId, Map<String, Object> body, boolean asynchronous) {
        QuerySubject subject = resolved.ledger();
        if (subject.kind() != QuerySubject.Kind.PROJECT_USER && subject.kind() != QuerySubject.Kind.TASK_USER) throw new ApiException(403, "当前主体不支持公共符号续查");
        FollowupRequest request = FollowupRequest.fromMap(body);
        var start = withReadableCurrent(resolved, parentQueryId, () -> {
            var parent = ownedQuery(resolved, parentQueryId);
            var parentCondition = PublicQueryConditions.fromMap(map(parent, "condition"));
            if (!PublicQueryConditions.isTypeScriptKind(parentCondition.kind()) || !Set.of("COMPLETED", "PARTIAL").contains(str(parent, "status"))) throw new ApiException(409, "续查需要已发布的符号父查询");
            var input = store.find("publicSymbolAnalysis", parentQueryId);
            if (input == null || !bool(input, "resultProofRequired", false)) throw new ApiException(409, "REQUIRES_NAME_RERUN");
            PublicSymbolResultProof.require(store, parent, input);
            PublicSymbolLineage.anchor(store, parentQueryId, request.candidateId());
            String rootId = parentCondition instanceof SymbolFollowupCondition followup ? followup.rootQueryId() : parentQueryId;
            var condition = request.bind(parentQueryId, rootId, subject.kind() == QuerySubject.Kind.TASK_USER ? TASK_WORKSPACE : PROJECT_FILES);
            requireSources(subject, condition);
            var created = store.beginRetrievalQuery(id(), request.requestId(), subject, condition, capabilities(subject), capturePolicyDigest(resolved.capture()),
                asynchronous ? "ASYNC_QUERY_ENQUEUED" : "SYNCHRONOUS_QUERY_CREATED");
            if (created.created() && !asynchronous && !store.transitionRetrievalQuery(str(created.query(), "id"), 0, "QUEUED", subject.authorityDigest(), "CAPTURING", "SYNCHRONOUS_CAPTURE_STARTED")) throw new ApiException(409, "续查领取状态已变化");
            return created;
        });
        String queryId = str(start.query(), "id");
        if (!start.created()) return withReadableCurrent(resolved, queryId, () -> view(ownedQuery(resolved, queryId), 0, 100));
        if (!asynchronous) return execute(resolved, queryId, PublicQueryConditions.fromMap(map(start.query(), "condition")), 1, () -> false);
        var response = withReadableCurrent(resolved, queryId, () -> view(ownedQuery(resolved, queryId), 0, 100));
        queue.start(); queue.signal(); return response;
    }

    public Map<String, Object> cancel(QuerySubject authenticatedSubject, String projectId, String queryId, long expectedRevision) {
        return cancel(resolve(authenticatedSubject, projectId), queryId, expectedRevision);
    }

    public Map<String, Object> cancelTask(QuerySubject authenticatedSubject, String taskId, String queryId, long expectedRevision) {
        return cancel(resolveTask(authenticatedSubject, taskId), queryId, expectedRevision);
    }

    private Map<String, Object> cancel(Authorities resolved, String queryId, long expectedRevision) {
        boolean changed = withCurrent(resolved, () -> {
            Map<String, Object> query = ownedQuery(resolved, queryId);
            long revision = ((Number) query.get("revision")).longValue();
            if (expectedRevision != revision) throw new ApiException(409, "查询状态已变化，请重新读取后取消");
            boolean requested = store.requestRetrievalCancellation(queryId, revision, str(query, "authorityDigest"));
            if (requested && PublicQueryConditions.isTypeScriptKind(str(map(query, "condition"), "kind"))) symbols.stop(queryId);
            return requested;
        });
        return withReadableCurrent(resolved, queryId, () -> obj("query", safeQuery(ownedQuery(resolved, queryId)), "cancellationRequested", changed));
    }

    private QueryCondition condition(Map<String, Object> body, QuerySubject subject) {
        if (body == null || !Set.of("requestId", "condition").equals(body.keySet())) throw new ApiException(400, "查询请求必须且只能包含 requestId 与 condition");
        if (!(body.get("requestId") instanceof String) || !(body.get("condition") instanceof Map<?, ?> raw)) throw new ApiException(400, "查询 requestId 或 condition 类型无效");
        Map<String, Object> input = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw new ApiException(400, "查询条件字段无效");
            input.put(key, entry.getValue());
        }
        QueryCondition condition = QueryCondition.fromMap(input);
        requireSources(subject, condition);
        return condition;
    }

    private static void requireSources(QuerySubject subject, PublicQueryCondition condition) {
        Set<QueryCondition.SourceKind> allowed = switch (subject.kind()) {
            case PROJECT_USER -> PROJECT_SOURCES;
            case PROJECT_GRANT -> Set.of(PROJECT_FILES);
            case TASK_USER -> Set.of(TASK_WORKSPACE);
            default -> throw new ApiException(403, "未解析查询主体");
        };
        if (!allowed.containsAll(condition.sourceKinds())) throw new ApiException(400, "查询来源与当前入口不一致");
        if (PublicQueryConditions.isTypeScriptKind(condition.kind())) {
            if (subject.kind() == QuerySubject.Kind.PROJECT_GRANT) throw new ApiException(403, "MCP 项目授权不支持公共符号查询");
            Set<QueryCondition.SourceKind> exact = subject.kind() == QuerySubject.Kind.TASK_USER ? Set.of(TASK_WORKSPACE) : Set.of(PROJECT_FILES);
            if (!exact.equals(condition.sourceKinds())) throw new ApiException(400, "符号查询只接受当前入口的文件来源");
        }
    }

    private RetrievalQueryQueue.ClaimResult claimQueued(Map<String, Object> queued) {
        try {
            Authorities resolved = resolveQueued(queued);
            return withCurrent(resolved, () -> {
                ownedQuery(resolved, str(queued, "id"));
                boolean claimed = store.claimRetrievalQuery(str(queued, "id"), num(queued, "revision", -1), str(queued, "authorityDigest"));
                return claimed ? RetrievalQueryQueue.ClaimResult.CLAIMED : RetrievalQueryQueue.ClaimResult.LOST_RACE;
            });
        } catch (ApiException exception) {
            if (exception.status() == 409 || exception.status() == 403 || exception.status() == 404) return RetrievalQueryQueue.ClaimResult.AUTHORITY_REJECTED;
            throw exception;
        }
    }

    private Authorities resolveQueued(Map<String, Object> queued) {
        Map<String, Object> saved = map(queued, "subject");
        String projectId = str(queued, "projectId");
        QuerySubject authenticated;
        if ("PROJECT_USER".equals(str(saved, "kind"))) authenticated = QuerySubject.localOwner();
        else if ("PROJECT_GRANT".equals(str(saved, "kind"))) authenticated = QuerySubject.projectGrant(projectId, str(saved, "grantId"));
        else if ("TASK_USER".equals(str(saved, "kind"))) {
            Authorities resolved = resolveTask(QuerySubject.localOwner(), str(saved, "taskId"));
            if (!projectId.equals(resolved.ledger().projectId())) throw new ApiException(409, "排队查询项目归属已变化");
            if (!resolved.ledger().asMap().equals(saved)
                    || !resolved.ledger().authorityDigest().equals(str(queued, "authorityDigest"))) {
                throw new ApiException(409, "排队查询授权已变化");
            }
            return resolved;
        }
        else throw new ApiException(409, "排队查询主体不受支持");
        Authorities resolved = resolve(authenticated, projectId);
        if (!resolved.ledger().asMap().equals(saved)
                || !resolved.ledger().authorityDigest().equals(str(queued, "authorityDigest"))) {
            throw new ApiException(409, "排队查询授权已变化");
        }
        return resolved;
    }

    private void executeQueued(Map<String, Object> claimed, BooleanSupplier cancellationRequested) {
        Authorities resolved = resolveQueued(claimed);
        PublicQueryCondition condition = PublicQueryConditions.fromMap(map(claimed, "condition"));
        execute(resolved, str(claimed, "id"), condition, num(claimed, "revision", -1), cancellationRequested);
    }

    private Map<String, Object> execute(Authorities resolved, String queryId, PublicQueryCondition condition,
                                        long claimRevision, BooleanSupplier cancellationRequested) {
        QuerySubject subject = resolved.ledger();
        QuerySubject captureSubject = resolved.capture();
        String authorityDigest = subject.authorityDigest();
        requireSources(subject, condition);

        if (PublicQueryConditions.isTypeScriptKind(condition.kind())) {
            symbols.execute(subject, queryId, condition, claimRevision, cancellationRequested);
            return withReadableCurrent(resolved, queryId, () -> view(ownedQuery(resolved, queryId), 0, condition.limit()));
        }

        QueryCondition textCondition = (QueryCondition) condition;
        long startedNanos = System.nanoTime();
        String startedAt = Instant.now().toString();
        List<RetrievalSourceBatch> batches = new ArrayList<>();
        try {
            if (condition.sourceKinds().contains(PROJECT_FILES) || condition.sourceKinds().contains(TASK_WORKSPACE)) {
                var fileKind = subject.kind() == QuerySubject.Kind.TASK_USER ? TASK_WORKSPACE : PROJECT_FILES;
                var snapshot = capture.capture(java.nio.file.Path.of(captureSubject.sourcePath()), captureSubject.captureScope());
                batches.add(fileBatch(snapshot, subject.projectId(), fileKind, textCondition));
            }
            if (cancellationRequested.getAsBoolean()) return store.retrievalQuery(queryId);
            if (condition.sourceKinds().contains(PROJECT_MEMORY) || condition.sourceKinds().contains(SESSION_MESSAGES)) {
                batches.addAll(withCurrent(resolved, () -> store.captureDatabaseSources(subject.projectId(), textCondition)));
            }
        } catch (RuntimeException exception) {
            return fail(resolved, queryId, startedNanos, startedAt, condition.limit(), "CAPTURE_FAILED", exception.getClass().getSimpleName());
        }

        if (cancellationRequested.getAsBoolean()) return store.retrievalQuery(queryId);

        try {
            QuerySubject currentCapture = authorities.requireCurrent(captureSubject);
            if (!captureSubject.equals(currentCapture)) throw new ApiException(409, "查询授权在捕获期间已变化");
            if (subject.kind() == QuerySubject.Kind.PROJECT_GRANT) {
                QuerySubject currentGrant = authorities.requireCurrent(subject, grantFacts);
                if (!subject.equals(currentGrant)) throw new ApiException(409, "MCP 项目授权在捕获期间已变化");
            }
        } catch (RuntimeException exception) {
            throw interrupted(queryId, authorityDigest, startedNanos, startedAt, exception);
        }

        RetrievalPublication publication = RetrievalPublication.combine(batches, textCondition);
        Map<String, Object> timing = timing(startedAt, startedNanos);
        AtomicBoolean authorityCurrent = new AtomicBoolean();
        try {
            return withCurrent(resolved, () -> {
                authorityCurrent.set(true);
                if (!store.publishRetrievalQuery(queryId, claimRevision, authorityDigest, publication.batches(),
                        publication.coverage(), timing, publication.result(), publication.status())) throw new ApiException(409, "查询结果未能按当前状态发布");
                return view(store.retrievalQuery(queryId), 0, condition.limit());
            });
        } catch (RuntimeException exception) {
            if (authorityCurrent.get()) throw exception;
            throw interrupted(queryId, authorityDigest, startedNanos, startedAt, exception);
        }
    }

    public Map<String, Object> get(QuerySubject authenticatedSubject, String projectId, String queryId) {
        return get(resolve(authenticatedSubject, projectId), queryId);
    }

    public Map<String, Object> getTask(QuerySubject authenticatedSubject, String taskId, String queryId) {
        return get(resolveTask(authenticatedSubject, taskId), queryId);
    }

    private Map<String, Object> get(Authorities resolved, String queryId) {
        return withReadableCurrent(resolved, queryId, () -> {
            Map<String, Object> query = ownedQuery(resolved, queryId);
            return view(query, 0, conditionLimit(query));
        });
    }

    public Map<String, Object> candidates(QuerySubject authenticatedSubject, String projectId, String queryId, long after, int limit) {
        return candidates(resolve(authenticatedSubject, projectId), queryId, after, limit);
    }

    public Map<String, Object> candidatesTask(QuerySubject authenticatedSubject, String taskId, String queryId, long after, int limit) {
        return candidates(resolveTask(authenticatedSubject, taskId), queryId, after, limit);
    }

    private Map<String, Object> candidates(Authorities resolved, String queryId, long after, int limit) {
        return withReadableCurrent(resolved, queryId, () -> {
            Map<String, Object> query = ownedQuery(resolved, queryId);
            return obj("query", safeQuery(query), "page", store.retrievalCandidatePage(queryId, after, limit));
        });
    }

    private Authorities resolve(QuerySubject authenticatedSubject, String projectId) {
        if (authenticatedSubject == null) throw new ApiException(403, "公共检索缺少认证主体");
        if (authenticatedSubject.kind() == QuerySubject.Kind.LOCAL_OWNER) {
            QuerySubject captureSubject = authorities.resolveProjectUser(projectId);
            return new Authorities(captureSubject, captureSubject);
        }
        if (authenticatedSubject.kind() != QuerySubject.Kind.PROJECT_GRANT || grantFacts == null) {
            throw new ApiException(403, "公共检索只接受本地桌面或当前项目 MCP 授权");
        }
        if (!projectId.equals(authenticatedSubject.projectId())) throw new ApiException(403, "MCP 项目授权与请求项目不一致");
        QuerySubject ledgerSubject = authorities.resolveProjectGrant(authenticatedSubject.grantId(), grantFacts);
        QuerySubject captureSubject = authorities.resolveProjectUser(projectId);
        if (!ledgerSubject.projectId().equals(captureSubject.projectId())
            || !ledgerSubject.projectIdentityDigest().equals(captureSubject.projectIdentityDigest())
            || !ledgerSubject.bindingId().equals(captureSubject.bindingId())
            || ledgerSubject.bindingVersion() != captureSubject.bindingVersion()
            || !ledgerSubject.nodeId().equals(captureSubject.nodeId())
            || ledgerSubject.nodeVersion() != captureSubject.nodeVersion()) {
            throw new ApiException(409, "MCP 项目授权与当前项目绑定不一致");
        }
        return new Authorities(ledgerSubject, captureSubject);
    }

    private Authorities resolveTask(QuerySubject authenticatedSubject, String taskId) {
        if (authenticatedSubject == null || authenticatedSubject.kind() != QuerySubject.Kind.LOCAL_OWNER) {
            throw new ApiException(403, "任务工作区查询仅接受本地桌面主体");
        }
        QuerySubject subject = authorities.resolveTaskUser(taskId);
        if (subject.kind() != QuerySubject.Kind.TASK_USER || subject.taskId().isBlank() || subject.sourcePath().isBlank()) {
            throw new ApiException(409, "任务查询授权解析结果无效");
        }
        return new Authorities(subject, subject);
    }

    private <T> T withCurrent(Authorities resolved, java.util.function.Supplier<T> action) {
        if (resolved.ledger().kind() == QuerySubject.Kind.TASK_USER) {
            QuerySubject current = authorities.requireCurrent(resolved.capture());
            if (!resolved.capture().equals(current) || !resolved.ledger().equals(current)) throw new ApiException(409, "任务查询授权已变化");
            return authorities.withCurrentFacts(resolved.ledger(), action);
        }
        if (resolved.ledger().kind() == QuerySubject.Kind.PROJECT_GRANT) {
            return authorities.withCurrentGrantFacts(resolved.ledger(), grantFacts,
                () -> authorities.withCurrentFacts(resolved.capture(), action));
        }
        return authorities.withCurrentFacts(resolved.capture(), action);
    }

    /**
     * 锁外核对符号历史物理身份，并在最终读取的同一事实锁内复核原查询及证明版本。
     */
    private <T> T withReadableCurrent(Authorities resolved, String queryId, java.util.function.Supplier<T> action) {
        for (int attempt = 0; attempt < 8; attempt++) {
            var checked = symbols.inspectReadable(resolved.ledger(), ownedQuery(resolved, queryId));
            var read = withCurrent(resolved, () -> checked.matchesCurrentFacts(store, resolved.ledger())
                ? new ReadAttempt<>(true, action.get()) : new ReadAttempt<T>(false, null));
            if (read.current()) return read.value();
        }
        throw new ApiException(409, "PUBLIC_SYMBOL_READ_BUSY");
    }

    private record ReadAttempt<T>(boolean current, T value) { }

    private Map<String, Object> capabilities(QuerySubject subject) {
        return obj("items", new QueryCapabilities(Map.of("KEYWORD", new QueryCapabilities.Capability(QueryCapabilities.State.AVAILABLE, "固定快照上的字面关键词查询"),
            "SYMBOL", symbols.capability(subject), "SEMANTIC", new QueryCapabilities.Capability(QueryCapabilities.State.NOT_CONFIGURED, "未配置语义检索服务"))).asList());
    }

    private Map<String, Object> ownedQuery(Authorities resolved, String queryId) {
        return ownedQuery(resolved.ledger(), resolved.capture(), store.retrievalQuery(queryId));
    }

    static Map<String, Object> ownedQuery(QuerySubject subject, QuerySubject captureSubject, Map<String, Object> query) {
        if (query == null || !subject.projectId().equals(str(query, "projectId"))) throw new ApiException(404, "查询记录不存在");
        if (!subject.taskId().equals(str(query, "taskId"))) throw new ApiException(404, "查询记录不存在");
        if (!subject.authorityDigest().equals(str(query, "authorityDigest"))) throw new ApiException(409, "查询授权版本已变化，拒绝读取旧结果");
        String policyDigest = str(query, "policyDigest");
        boolean policyMatches = capturePolicyDigest(captureSubject).equals(policyDigest);
        boolean legacyProjectPolicy = "PROJECT_USER".equals(str(map(query, "subject"), "kind"))
            && captureSubject.sourcePath().equals(str(map(query, "subject"), "sourcePath"))
            && captureSubject.captureScope().digest().equals(policyDigest);
        if (!policyMatches && !legacyProjectPolicy) throw new ApiException(409, "查询捕获目录或范围已变化，拒绝读取旧结果");
        return query;
    }

    private static String capturePolicyDigest(QuerySubject captureSubject) {
        return RetrievalLedger.digest(captureSubject.sourcePath() + "\n" + captureSubject.captureScope().digest());
    }

    private Map<String, Object> fail(Authorities resolved, String queryId, long startedNanos, String startedAt, int limit, String code, String detail) {
        QuerySubject subject = resolved.ledger();
        Map<String, Object> coverage = obj("scanComplete", false, "sourceSetComplete", false, "candidateCount", 0,
            "returnedCount", 0, "resultLimitTruncated", false, "reasonCounts", obj(code, 1));
        Map<String, Object> timing = timing(startedAt, startedNanos);
        AtomicBoolean authorityCurrent = new AtomicBoolean();
        try {
            return withCurrent(resolved, () -> {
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

    private static Map<String, Object> candidate(QueryCoordinator.Candidate candidate, String projectId, String sourceKind) {
        String excerpt = candidate.linePreview();
        return obj("ordinal", candidate.ordinal(), "id", candidate.id(), "contentDigest", candidate.fileSha256(),
            "excerpt", excerpt, "location", obj("relativePath", candidate.relativePath(), "line", candidate.line(),
                "startCharacter", candidate.startCharacter(), "endCharacter", candidate.endCharacter(), "startByte", candidate.startByte(),
                "endByte", candidate.endByte(), "matchedText", candidate.matchedText(), "lineSha256", candidate.lineSha256(),
                "linePreviewTruncated", candidate.linePreviewTruncated()),
            "attribution", obj("projectId", projectId, "sourceKind", sourceKind, "matchingPolicy", QueryCoordinator.MATCHING_POLICY));
    }

    private static List<Map<String, Object>> omissions(TextSnapshotCapture.Snapshot snapshot) {
        List<Map<String, Object>> omissions = new ArrayList<>();
        for (TextSnapshotCapture.Entry entry : snapshot.entries()) {
            if (!entry.captured()) omissions.add(obj("path", entry.relativePath(), "role", entry.role(), "state", entry.state().name(), "reason", entry.reason()));
        }
        for (String gap : snapshot.gaps()) omissions.add(obj("path", "", "role", "UNKNOWN", "state", "OMITTED", "reason", gap));
        return List.copyOf(omissions);
    }

    private RetrievalSourceBatch fileBatch(TextSnapshotCapture.Snapshot snapshot, String projectId,
                                           QueryCondition.SourceKind sourceKind, QueryCondition condition) {
        QueryCoordinator.QueryRecord result = coordinator.keyword(snapshot, condition.query(), condition.limit());
        Map<String, Object> queryCoverage = obj("scanComplete", result.coverage().scanComplete(),
            "sourceSetComplete", result.coverage().sourceSetComplete(), "candidateCount", result.coverage().candidateCount(),
            "returnedCount", result.coverage().returnedCount(), "resultLimitTruncated", result.coverage().resultLimitTruncated(),
            "reasonCounts", result.coverage().reasonCounts());
        String consistency = "FAILED".equals(snapshot.status()) ? "CAPTURE_NOT_ESTABLISHED" : "OBSERVED_STABLE_CAPTURE";
        Map<String, Object> record = obj("state", snapshot.status(), "sourceKind", sourceKind.name(), "manifestDigest", snapshot.manifestDigest(),
            "manifestJson", snapshot.manifestJson(), "coverage", captureCoverage(snapshot), "consistency", consistency);
        var candidates = result.candidates().stream().map(item -> candidate(item, projectId, sourceKind.name())).toList();
        return new RetrievalSourceBatch(id(), record, candidates, omissions(snapshot), queryCoverage);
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

    private record Authorities(QuerySubject ledger, QuerySubject capture) { }

    @PreDestroy
    @Override public void close() { queue.close(); }
}
