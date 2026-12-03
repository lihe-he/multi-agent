package dev.agentworkbench;

import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.runtime.WorkspaceRuntime;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;

import static dev.agentworkbench.Json.*;

/**
 * 桌面用户读取原检索观察并追加人工意见；反馈不修改候选、选材、权限或模型调用账本。
 */
final class RetrievalDiagnosticsService {
    private final ExecutionStore store;
    private final WorkbenchCatalog catalog;
    private final QueryAuthorityResolver authorities;

    RetrievalDiagnosticsService(ExecutionStore store, WorkbenchCatalog catalog, WorkspaceRuntime runtime) {
        this.store = store; this.catalog = catalog; this.authorities = QueryAuthorities.host(store, runtime);
    }

    Map<String, Object> diagnostics(QuerySubject actor, String taskId, long before, int limit) {
        Map<String, Object> task = store.get("task", taskId);
        return current(actor, str(task, "projectId"), taskId, List.of(), (project, visibility) -> diagnosticsPage(project, visibility, taskId, before, limit));
    }

    private Map<String, Object> diagnosticsPage(QuerySubject project, Visibility visibility, String taskId, long before, int limit) {
            Map<String, Object> actual = store.get("task", taskId);
            List<Map<String, Object>> requests = store.retrievalRequestHistory(taskId);
            List<Map<String, Object>> selections = new ArrayList<>();
            Map<String, List<Map<String, Object>>> grouped = new LinkedHashMap<>(); int ordinal = 0;
            for (Map<String, Object> selection : objects(actual.get("retrievalSelection"))) {
                Map<String, Object> item = new LinkedHashMap<>(selection); item.put("selectionOrdinal", ++ordinal);
                grouped.computeIfAbsent(str(selection, "queryId"), ignored -> new ArrayList<>()).add(item);
            }
            for (var group : grouped.entrySet()) {
                String queryId = group.getKey(); Map<String, Object> visible = obj("id", "query:" + queryId, "kind", "KEYWORD_SELECTION", "queryId", queryId,
                    "selections", group.getValue(), "status", "CAPTURED_OBSERVATION");
                boolean readable = true;
                try { visible.put("query", queryHeader(project, visibility, queryId)); }
                catch (ApiException exception) {
                    if (exception.status() >= 500) throw exception;
                    readable = false; visible.put("status", "SOURCE_UNAVAILABLE");
                    visible.put("selections", group.getValue().stream().map(item -> obj("queryId", item.get("queryId"), "candidateId", item.get("candidateId"),
                        "selectionOrdinal", item.get("selectionOrdinal"))).toList());
                }
                List<Map<String, Object>> consumed = new ArrayList<>();
                for (Map<String, Object> request : requests) {
                    if (objects(map(request, "retrievalContext").get("items")).stream().anyMatch(item -> queryId.equals(item.get("queryId")))) {
                        Map<String, Object> reference = requestReference(request);
                        if (readable && objects(map(request, "retrievalContext").get("items")).stream()
                                .allMatch(item -> visibility.readable(project, str(item, "queryId")))) reference.put("retrievalContext", request.get("retrievalContext"));
                        consumed.add(reference);
                    }
                }
                visible.put("consumptions", consumed); selections.add(visible);
            }
            Map<String, Object> page = store.retrievalHistoryPage("retrievalDiagnostic", taskId, before, limit);
            List<Map<String, Object>> diagnostics = new ArrayList<>();
            for (Map<String, Object> record : objects(page.get("records"))) {
                if (!str(actual, "projectId").equals(record.get("projectId"))) throw new ApiException(403, "检索观察不属于当前任务项目");
                diagnostics.add(sourceVisible(record, requests, project));
            }
            return obj("selections", selections, "diagnostics", diagnostics, "cursor", page.get("cursor"), "hasMore", page.get("hasMore"));
    }

    Map<String, Object> diagnostic(QuerySubject actor, String taskId, String diagnosticId) {
        if (diagnosticId.startsWith("query:")) {
            return objects(diagnostics(actor, taskId, 0, 1).get("selections")).stream().filter(item -> diagnosticId.equals(item.get("id")))
                .findFirst().orElseThrow(() -> new ApiException(404, "当前任务没有该选材查询"));
        }
        uuid(diagnosticId);
        Map<String, Object> task = store.get("task", taskId);
        return current(actor, str(task, "projectId"), taskId, List.of(), (project, visibility) -> {
            Map<String, Object> record = store.get("retrievalDiagnostic", diagnosticId);
            if (!taskId.equals(record.get("taskId")) || !project.projectId().equals(record.get("projectId"))) throw new ApiException(404, "当前任务没有该检索观察");
            return sourceVisible(record, store.retrievalRequestHistory(taskId), project);
        });
    }

    private Map<String, Object> sourceVisible(Map<String, Object> record, List<Map<String, Object>> requests, QuerySubject project) {
        if (!sourceReadable(record, project)) {
            Map<String, Object> unavailable = obj("query", Map.of(), "candidates", List.of(), "consumptions", List.of(),
                "visibility", "SOURCE_UNAVAILABLE", "freshness", "SOURCE_UNAVAILABLE");
            for (String field : List.of("id", "kind", "projectId", "taskId", "agentRunId", "modelRequestId", "toolCallId", "status", "createdAt", "endedAt")) {
                if (record.containsKey(field)) unavailable.put(field, record.get(field));
            }
            return redactRecord(unavailable);
        }
        Map<String, Object> visible = redactRecord(record); visible.put("freshness", "CAPTURED_OBSERVATION"); visible.put("visibility", "VISIBLE");
        List<Map<String, Object>> consumed = new ArrayList<>();
        for (Map<String, Object> request : requests) for (Map<String, Object> binding : objects(request.get("toolRetrievalContext"))) {
            if (str(record, "id").equals(binding.get("diagnosticId"))) {
                Map<String, Object> reference = requestReference(request); reference.putAll(binding); consumed.add(reference);
            }
        }
        visible.put("consumptions", consumed); return visible;
    }

    /**
     * 历史读取重算原 ROOT 阶段的当前只读能力；写入范围不冒充 SOURCE 读取范围。
     */
    private boolean sourceReadable(Map<String, Object> record, QuerySubject project) {
        Map<String, Object> task = store.find("task", str(record, "taskId")), run = store.find("agentRun", str(record, "agentRunId"));
        if (task == null || run == null || !project.projectId().equals(task.get("projectId"))
                || !str(record, "taskId").equals(run.get("taskId")) || !project.projectId().equals(run.get("projectId"))
                || !Boolean.TRUE.equals(map(task, "contract").get("confirmed"))) return false;
        for (String field : List.of("subtaskId", "parentRunId", "definitionId", "workflowRunId", "workflowNodeAttemptId")) if (!str(run, field).isBlank()) return false;
        Map<String, Object> authorization = map(record, "readAuthorization");
        if (!project.bindingId().equals(authorization.get("repositoryBindingId")) || project.bindingVersion() != num(authorization, "bindingVersion", 0)
                || !project.nodeId().equals(authorization.get("executionNodeId")) || project.nodeVersion() != num(authorization, "nodeVersion", 0)) return false;
        Map<String, Object> execution = map(task, "execution");
        if (!project.bindingId().equals(execution.get("repositoryBindingId")) || project.bindingVersion() != num(execution, "bindingVersion", 0)
                || !project.nodeId().equals(execution.get("executionNodeId")) || project.nodeVersion() != num(execution, "nodeVersion", 0)
                || !project.sourcePath().equals(execution.get("sourcePath"))) return false;
        List<Map<String, Object>> stages = objects(task.get("plan")).stream().filter(stage -> str(run, "stage").equals(stage.get("id"))).toList();
        Map<String, Object> stage;
        if (stages.size() == 1) stage = stages.getFirst();
        else if (stages.isEmpty() && "REPAIR".equals(run.get("kind")) && str(run, "stage").matches("repair-[1-9][0-9]*")) stage = obj("id", run.get("stage"), "kind", "REPAIR", "role", "developer", "readOnly", false);
        else return false;
        if (!str(run, "kind").equals(stage.get("kind")) || !str(run, "role").equals(stage.get("role"))) return false;
        try {
            Map<String, Object> policy = CollaborationPolicy.rootPermissions(task, stage), original = map(authorization, "scope");
            if (!AgentPermissions.has(policy, "read") || !AgentPermissions.has(policy, "search")
                    || !AgentPermissions.has(original, "read") || !AgentPermissions.has(original, "search")
                    || !policy.get("readScopeLayers").equals(original.get("readScopeLayers"))) return false;
            String queryPath = str(map(record, "query"), "path");
            if (!queryPath.isBlank() && !AgentPermissions.permits(policy, "read", queryPath)) return false;
            for (Map<String, Object> candidate : objects(record.get("candidates"))) {
                if ("PROJECT".equals(candidate.get("namespace")) && !AgentPermissions.permits(policy, "read", str(candidate, "path"))) return false;
            }
            return true;
        } catch (ApiException | IllegalArgumentException invalidPolicy) { return false; }
    }

    Map<String, Object> feedback(QuerySubject actor, String projectId, String taskId, long before, int limit) {
        return current(actor, projectId, taskId, feedbackQueryIds(projectId, taskId, before, limit, false),
            (project, visibility) -> feedbackPage(project, visibility, taskId, before, limit));
    }

    private Map<String, Object> feedbackPage(QuerySubject project, Visibility visibility, String taskId, long before, int limit) {
        Map<String, Object> page = store.retrievalHistoryPage("retrievalFeedback", scope(project.projectId(), taskId), before, limit);
        List<Map<String, Object>> rows = objects(page.get("records")).stream().map(store::feedbackState).map(record -> feedbackVisible(record, project, visibility)).toList();
        return obj("feedback", rows, "cursor", page.get("cursor"), "hasMore", page.get("hasMore"));
    }

    Map<String, Object> export(QuerySubject actor, String taskId) {
        Map<String, Object> task = store.get("task", taskId); String projectId = str(task, "projectId");
        if (actor == null || actor.kind() != QuerySubject.Kind.LOCAL_OWNER) throw new ApiException(403, "检索导出只供本地桌面用户使用");
        if (objects(task.get("retrievalSelection")).isEmpty()
                && objects(store.retrievalHistoryPage("retrievalDiagnostic", taskId, 0, 1).get("records")).isEmpty()
                && objects(store.retrievalHistoryPage("retrievalFeedback", scope(projectId, taskId), 0, 1).get("records")).isEmpty()) {
            return obj("schemaVersion", 1, "taskId", taskId, "selections", List.of(), "diagnostics", List.of(), "feedback", List.of(),
                "scope", "NO_RECORDED_RETRIEVAL_DIAGNOSTICS; HISTORICAL_CALLS_NOT_RECONSTRUCTED");
        }
        // 全部历史页共用当前授权与数据库锁，不能把撤权前后的投影混入同一导出。
        return current(actor, projectId, taskId, feedbackQueryIds(projectId, taskId, 0, 100, true), (project, visibility) -> {
            Map<String, Object> first = diagnosticsPage(project, visibility, taskId, 0, 100);
            List<Map<String, Object>> observations = new ArrayList<>(objects(first.get("diagnostics")));
            Map<String, Object> page = first;
            while (Boolean.TRUE.equals(page.get("hasMore"))) {
                if (observations.size() >= 1000) throw new ApiException(409, "检索诊断导出超过完整核对边界");
                page = diagnosticsPage(project, visibility, taskId, ((Number) page.get("cursor")).longValue(), 100); observations.addAll(objects(page.get("diagnostics")));
            }
            List<Map<String, Object>> opinions = new ArrayList<>(); page = feedbackPage(project, visibility, taskId, 0, 100); opinions.addAll(objects(page.get("feedback")));
            while (Boolean.TRUE.equals(page.get("hasMore"))) {
                if (opinions.size() >= 1000) throw new ApiException(409, "检索反馈导出超过完整核对边界");
                page = feedbackPage(project, visibility, taskId, ((Number) page.get("cursor")).longValue(), 100); opinions.addAll(objects(page.get("feedback")));
            }
            return obj("schemaVersion", 1, "taskId", taskId, "selections", first.get("selections"), "diagnostics", observations, "feedback", opinions,
                "scope", "LOCAL_OWNER_METADATA_OBSERVATIONS_AND_ANNOTATIONS; REQUEST_STATE_DOES_NOT_PROVE_MODEL_ADOPTION");
        });
    }

    Map<String, Object> annotate(QuerySubject actor, String projectId, String taskId, Map<String, Object> body) {
        if (body == null || !Set.of("requestId", "target", "kind", "comment", "supersedesId").containsAll(body.keySet())) throw new ApiException(400, "反馈只接受编号、目标、类型、说明及被更正编号");
        String requestId = text(body, "requestId", 128, false), kind = text(body, "kind", 40, false);
        if (!requestId.matches("[A-Za-z0-9._:-]{1,128}") || !Set.of("IRRELEVANT", "MISSING_REFERENCE", "WITHDRAWAL").contains(kind)) throw new ApiException(400, "反馈编号或类型无效");
        String comment = text(body, "comment", 2000, true), supersedes = text(body, "supersedesId", 160, true);
        if ("WITHDRAWAL".equals(kind) && supersedes.isBlank() || "MISSING_REFERENCE".equals(kind) && comment.isBlank()) throw new ApiException(400, "撤回需要原反馈编号，缺失参考需要说明");
        Map<String, Object> target;
        if (!body.containsKey("target") && "WITHDRAWAL".equals(kind)) target = null;
        else {
            if (!(body.get("target") instanceof Map<?, ?> raw)) throw new ApiException(400, "反馈缺少明确目标");
            target = new LinkedHashMap<>();
            for (var entry : raw.entrySet()) {
                if (!(entry.getKey() instanceof String key) || !Set.of("queryId", "diagnosticId", "candidateId").contains(key) || !(entry.getValue() instanceof String value)) throw new ApiException(400, "反馈目标不能声明来源、版本或正文");
                target.put(key, value);
            }
        }
        Map<String, Object> submitted = target;
        List<String> queryIds = new ArrayList<>(); addQueryId(queryIds, submitted);
        if (!supersedes.isBlank()) {
            Map<String, Object> previous = store.find("retrievalFeedback", supersedes);
            if (previous != null) addQueryId(queryIds, map(previous, "target"));
        }
        Map<String, Object> priorRequest = store.retrievalFeedbackForRequest(scope(projectId, taskId), requestId);
        if (priorRequest != null) addQueryId(queryIds, map(priorRequest, "target"));
        return current(actor, projectId, taskId, queryIds, (project, visibility) -> {
            Map<String, Object> actualTarget = submitted;
            Map<String, Object> previous = null;
            if (!supersedes.isBlank()) {
                previous = store.get("retrievalFeedback", supersedes);
                if (!scope(projectId, taskId).equals(previous.get("feedbackScope"))) throw new ApiException(404, "当前范围没有该反馈");
                if (actualTarget == null) actualTarget = map(previous, "target");
                if (!map(previous, "target").equals(actualTarget)) throw new ApiException(409, "反馈更正不能更换原目标");
            }
            if (actualTarget == null) throw new ApiException(400, "反馈缺少目标");
            boolean candidate = actualTarget.containsKey("candidateId");
            if ("IRRELEVANT".equals(kind) && !candidate || "MISSING_REFERENCE".equals(kind) && candidate) throw new ApiException(400, "无关意见需要候选，缺失意见应关联整次查询");
            String requestDigest = RetrievalLedger.digest(RetrievalLedger.json(obj("projectId", projectId, "taskId", taskId,
                "kind", kind, "target", actualTarget, "comment", comment, "supersedesId", supersedes)));
            Map<String, Object> replay = store.retrievalFeedbackForRequest(scope(projectId, taskId), requestId);
            if (replay != null) {
                if (!requestDigest.equals(replay.get("requestDigest"))) throw new ApiException(409, "同一反馈编号不能更改意见或目标");
                return feedbackVisible(store.feedbackState(replay), project, visibility);
            }
            // 更正和撤回沿用原捕获版本，来源失效后也不重新读取旧资料。
            Map<String, Object> version = previous == null ? targetVersion(project, visibility, taskId, actualTarget) : map(previous, "targetVersion");
            Map<String, Object> record = obj("id", id(), "schemaVersion", 1, "requestId", requestId, "feedbackScope", scope(projectId, taskId),
                "projectId", projectId, "taskId", taskId, "kind", kind, "target", actualTarget, "targetVersion", version,
                "comment", catalog.redact(comment), "authorSource", "LOCAL_OWNER_ANNOTATION", "createdAt", now());
            record.put("requestDigest", requestDigest);
            if (!supersedes.isBlank()) record.put("supersedesId", supersedes);
            return feedbackVisible(store.saveRetrievalFeedback(record), project, visibility);
        });
    }

    private Map<String, Object> targetVersion(QuerySubject project, Visibility visibility, String taskId, Map<String, Object> target) {
        String projectId = project.projectId();
        if (target.containsKey("queryId") == target.containsKey("diagnosticId") || target.isEmpty() || target.size() > 2) throw new ApiException(400, "反馈目标须为一次查询或一次检索观察");
        String candidateId = str(target, "candidateId");
        if (target.containsKey("candidateId") && !candidateId.matches("[0-9a-f]{64}")) throw new ApiException(400, "候选身份无效");
        String queryId = str(target, "queryId"), diagnosticId = str(target, "diagnosticId");
        if (diagnosticId.startsWith("query:")) queryId = diagnosticId.substring(6);
        if (!queryId.isBlank()) {
            uuid(queryId);
            String selectedQueryId = queryId;
            if (!taskId.isBlank() && objects(store.get("task", taskId).get("retrievalSelection")).stream().noneMatch(item -> selectedQueryId.equals(item.get("queryId")))) throw new ApiException(404, "当前任务没有选用该查询");
            Map<String, Object> query = queryHeader(project, visibility, queryId);
            if (!Set.of("COMPLETED", "PARTIAL").contains(str(query, "status"))) throw new ApiException(409, "查询尚无可反馈的已发布结果");
            if (candidateId.isBlank()) return obj("queryId", queryId, "conditionDigest", query.get("conditionDigest"), "coverage", query.get("coverage"));
            Map<String, Object> reference = store.retrievalCandidateReference(queryId, candidateId);
            if (!taskId.isBlank() && objects(store.get("task", taskId).get("retrievalSelection")).stream().noneMatch(item -> selectedQueryId.equals(item.get("queryId")) && candidateId.equals(item.get("candidateId")))) throw new ApiException(404, "当前任务没有选用该候选");
            return reference;
        }
        if (taskId.isBlank()) throw new ApiException(400, "SOURCE 观察的人工反馈须归属原任务");
        uuid(diagnosticId);
        Map<String, Object> diagnostic = store.get("retrievalDiagnostic", diagnosticId);
        if (!taskId.equals(diagnostic.get("taskId")) || !projectId.equals(diagnostic.get("projectId"))) throw new ApiException(404, "当前任务没有该检索观察");
        if (!sourceReadable(diagnostic, project)) throw new ApiException(409, "原 SOURCE 的读取授权或项目绑定已变化，不能新增来源意见");
        Map<String, Object> version = obj("diagnosticId", diagnosticId, "queryDigest", diagnostic.get("queryDigest"));
        for (String field : List.of("snapshotId", "analysisViewId", "generationId", "analysisRequestId")) if (diagnostic.containsKey(field)) version.put(field, diagnostic.get(field));
        if (!candidateId.isBlank()) {
            Map<String, Object> candidate = objects(diagnostic.get("candidates")).stream().filter(item -> candidateId.equals(item.get("candidateId"))).findFirst().orElseThrow(() -> new ApiException(404, "该检索观察中没有此候选"));
            version.put("candidate", candidate);
        }
        return version;
    }

    private Map<String, Object> feedbackVisible(Map<String, Object> record, QuerySubject project, Visibility visibility) {
        Map<String, Object> visible = new LinkedHashMap<>(record); String diagnosticId = str(map(record, "target"), "diagnosticId");
        String queryId = str(map(record, "target"), "queryId");
        if (diagnosticId.startsWith("query:")) queryId = diagnosticId.substring(6);
        if (!queryId.isBlank() && !visibility.readable(project, queryId)) visible.put("targetVersion", obj("visibility", "SOURCE_UNAVAILABLE"));
        if (!diagnosticId.isBlank() && !diagnosticId.startsWith("query:")) {
            Map<String, Object> diagnostic = store.find("retrievalDiagnostic", diagnosticId);
            if (diagnostic == null || !project.projectId().equals(diagnostic.get("projectId")) || !sourceReadable(diagnostic, project)) {
                visible.put("targetVersion", obj("visibility", "SOURCE_UNAVAILABLE"));
            }
        }
        return redactRecord(visible);
    }

    private Map<String, Object> queryHeader(QuerySubject project, Visibility visibility, String queryId) {
        Map<String, Object> header = PublicQueryService.ownedQuery(project, project, store.retrievalQuery(queryId));
        if (!"PROJECT_USER".equals(str(map(header, "subject"), "kind"))) throw new ApiException(404, "当前项目没有该桌面检索查询");
        if (!visibility.readable(project, queryId)) throw new ApiException(409, "PUBLIC_SYMBOL_SOURCE_UNAVAILABLE");
        Map<String, Object> visible = new LinkedHashMap<>(header); visible.remove("subject"); return redactRecord(visible);
    }

    private <T> T current(QuerySubject actor, String projectId, String taskId, List<String> explicitQueries, BiFunction<QuerySubject, Visibility, T> read) {
        if (actor == null || actor.kind() != QuerySubject.Kind.LOCAL_OWNER) throw new ApiException(403, "检索诊断与人工反馈只供本地桌面用户使用");
        QuerySubject project = authorities.resolveProjectUser(projectId); authorities.requireCurrent(project);
        Set<String> queryIds = new HashSet<>(explicitQueries);
        if (!taskId.isBlank()) {
            List<Map<String, Object>> selected = objects(store.get("task", taskId).get("retrievalSelection"));
            if (selected.size() > TaskRetrievalSelections.MAX_SELECTIONS) throw new ApiException(409, "检索选材超过核对边界");
            for (var item : selected) queryIds.add(str(item, "queryId"));
        }
        if (queryIds.size() > 1008) throw new ApiException(409, "检索投影超过完整核对边界");
        Visibility visibility = new Visibility(project, queryIds);
        synchronized (catalog) {
            return authorities.withCurrentFacts(project, () -> {
                if (!taskId.isBlank() && !projectId.equals(store.get("task", taskId).get("projectId"))) throw new ApiException(404, "当前项目没有该任务");
                return read.apply(project, visibility);
            });
        }
    }

    /**
     * 当前页及最多一千条导出反馈提供有限查询集合；不扫描其他项目或未引用的登记。
     */
    private List<String> feedbackQueryIds(String projectId, String taskId, long before, int limit, boolean all) {
        List<String> ids = new ArrayList<>(); int count = 0;
        do {
            var page = store.retrievalHistoryPage("retrievalFeedback", scope(projectId, taskId), before, limit);
            var records = objects(page.get("records")); count += records.size();
            if (count > 1000) throw new ApiException(409, "检索反馈导出超过完整核对边界");
            for (var record : records) addQueryId(ids, map(record, "target"));
            if (!all || !Boolean.TRUE.equals(page.get("hasMore"))) return ids;
            before = ((Number) page.get("cursor")).longValue();
        } while (true);
    }

    private static void addQueryId(List<String> ids, Map<String, Object> target) {
        if (target == null) return;
        String queryId = str(target, "queryId"), diagnosticId = str(target, "diagnosticId");
        if (diagnosticId.startsWith("query:")) queryId = diagnosticId.substring(6);
        if (!queryId.isBlank()) ids.add(queryId);
    }

    /**
     * 原检查在锁外捕获，投影时只比较同一查询与 proof；并发修改按不可见处理。
     */
    private final class Visibility {
        private final Map<String, PublicSymbolVisibility.Checked> checks = new LinkedHashMap<>();
        private final Map<String, String> queryFacts = new LinkedHashMap<>();
        private final Set<String> symbols = new HashSet<>();

        private Visibility(QuerySubject project, Set<String> queryIds) {
            for (String queryId : queryIds) {
                var query = store.retrievalQuery(queryId);
                if (query != null && dev.agentworkbench.publicsearch.QueryCondition.TYPESCRIPT_SYMBOL_V1.equals(str(map(query, "condition"), "kind"))
                        || store.find("publicSymbolAnalysis", queryId) != null) symbols.add(queryId);
                if (query == null) continue;
                try {
                    checks.put(queryId, PublicSymbolVisibility.inspect(store, authorities, project, query));
                    queryFacts.put(queryId, RetrievalLedger.json(query));
                } catch (ApiException rejected) { if (rejected.status() >= 500) throw rejected; }
            }
        }

        private boolean readable(QuerySubject project, String queryId) {
            Map<String, Object> current = store.retrievalQuery(queryId);
            if (!symbols.contains(queryId) && (current == null || !dev.agentworkbench.publicsearch.QueryCondition.TYPESCRIPT_SYMBOL_V1.equals(str(map(current, "condition"), "kind")))) return true;
            var checked = checks.get(queryId);
            if (checked == null || !queryFacts.get(queryId).equals(RetrievalLedger.json(current))) return false;
            try { checked.requireCurrentFacts(store, project); return true; }
            catch (ApiException rejected) { if (rejected.status() >= 500) throw rejected; return false; }
        }
    }

    private static Map<String, Object> requestReference(Map<String, Object> request) {
        Map<String, Object> result = obj("modelRequestId", request.get("id"));
        for (String field : List.of("agentRunId", "state", "requestKind", "sequence", "inputDigest", "inputBytes", "createdAt", "endedAt", "httpStatus", "remoteOutcome", "errorType")) if (request.containsKey(field)) result.put(field, request.get(field));
        return result;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> redactRecord(Map<String, Object> record) { return (Map<String, Object>) redactValue(record); }

    private Object redactValue(Object value) {
        if (value instanceof String text) return catalog.redact(text);
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>(); map.forEach((key, item) -> result.put(key.toString(), redactValue(item))); return result;
        }
        if (value instanceof List<?> list) return list.stream().map(this::redactValue).toList();
        return value;
    }

    private static String scope(String projectId, String taskId) { return taskId.isBlank() ? "PROJECT:" + projectId : "TASK:" + taskId; }

    private static String text(Map<String, Object> body, String field, int limit, boolean optional) {
        if (!body.containsKey(field) && optional) return "";
        if (!(body.get(field) instanceof String text) || text.length() > limit || !optional && text.isBlank()) throw new ApiException(400, "反馈字段无效：" + field);
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            if (Character.isHighSurrogate(character)) { if (++index >= text.length() || !Character.isLowSurrogate(text.charAt(index))) throw new ApiException(400, "反馈包含无效 Unicode"); }
            else if (Character.isLowSurrogate(character) || Character.isISOControl(character) && character != '\n' && character != '\t') throw new ApiException(400, "反馈包含无效字符");
        }
        return text;
    }

    private static void uuid(String value) {
        try { if (!UUID.fromString(value).toString().equals(value)) throw new IllegalArgumentException(); }
        catch (IllegalArgumentException exception) { throw new ApiException(400, "检索身份无效"); }
    }
}
