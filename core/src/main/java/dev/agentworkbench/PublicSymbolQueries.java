package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QueryCapabilities;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.PublicQueryCondition;
import dev.agentworkbench.publicsearch.SymbolFollowupCondition;
import dev.agentworkbench.publicsearch.PublicQueryConditions;
import dev.agentworkbench.runtime.SourceObjectStore;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import static dev.agentworkbench.Json.*;
import static dev.agentworkbench.RetrievalLedger.digest;

/**
 * 将公共名称查询接到固定 v2 引擎与真实进程监管；失败及未知结果不发布空成功。
 */
final class PublicSymbolQueries {
    private final ExecutionStore store;
    private final QueryAuthorityResolver authorities;
    private final LanguageAnalysisSupervisor supervisor;
    private final TypeScriptAnalysisLauncher launcher;
    private final TypeScriptAnalysisLauncher.Configuration configuration;
    private final SourceObjectStore objects;
    private final PublicSymbolRegistry registry;
    private final ObjectMapper mapper = new ObjectMapper();
    private final LanguageAnalysisSupervisor.Limits limits = LanguageAnalysisSupervisor.Limits.defaults();
    private volatile SourceSnapshotCapture capture;

    PublicSymbolQueries(ExecutionStore store, QueryAuthorityResolver authorities, LanguageAnalysisSupervisor supervisor,
                        TypeScriptAnalysisLauncher.Configuration configuration) {
        this.store = store; this.authorities = authorities; this.supervisor = supervisor; this.configuration = configuration;
        launcher = new TypeScriptAnalysisLauncher(mapper, configuration);
        try { objects = new SourceObjectStore(store.directory().toRealPath()); }
        catch (Exception failure) { throw new ApiException(503, "PUBLIC_SYMBOL_OBJECT_STORE_UNAVAILABLE"); }
        registry = new PublicSymbolRegistry(store, authorities, objects, launcher);
    }

    QueryCapabilities.Capability capability(QuerySubject subject) {
        if (subject.kind() == QuerySubject.Kind.PROJECT_GRANT) return new QueryCapabilities.Capability(QueryCapabilities.State.ACTOR_UNSUPPORTED, "MCP 项目授权不支持公共符号分析");
        return configured() ? new QueryCapabilities.Capability(QueryCapabilities.State.AVAILABLE, "固定 TypeScript 5.7.2 捕获视图上的名称查询")
            : new QueryCapabilities.Capability(QueryCapabilities.State.NOT_CONFIGURED, "未显式配置固定 TypeScript 分析运行时");
    }

    private boolean configured() {
        return supervisor != null && configuration != null && configuration.node() != null && configuration.worker() != null
            && configuration.compiler() != null && configuration.libraryDirectory() != null
            && nonblank(configuration.nodeSha256()) && nonblank(configuration.workerSha256()) && nonblank(configuration.compilerSha256()) && nonblank(configuration.libraryManifestSha256());
    }

    Map<String, Object> execute(QuerySubject subject, String queryId, PublicQueryCondition condition, long revision, BooleanSupplier cancelled) {
        long started = System.nanoTime(); String startedAt = Instant.now().toString();
        LanguageAnalysisSupervisor.Result result = null;
        try {
            if (!configured()) return finish(subject, queryId, revision, "FAILED", "SYMBOL_RUNTIME_NOT_CONFIGURED", started, startedAt, null);
            authorities.requireCurrent(subject);
            if (cancelled.getAsBoolean()) return finish(subject, queryId, revision, "CANCELLED", "SYMBOL_QUERY_CANCELLED", started, startedAt, null);
            PublicSymbolRegistry.Prepared prepared;
            if (condition instanceof SymbolFollowupCondition followup) prepared = registry.registerFollowup(subject, queryId, followup, revision);
            else {
                SourceSnapshotCapture.Captured captured = capture().capturePublic(subject, queryId, id(), id());
                if (cancelled.getAsBoolean()) return finish(subject, queryId, revision, "CANCELLED", "SYMBOL_QUERY_CANCELLED", started, startedAt, null);
                prepared = registry.registerNewRoot(subject, queryId, (QueryCondition) condition, revision, captured);
            }
            var request = prepared.request(id(), id(), Math.toIntExact(limits.timeoutMillis()));
            var run = supervisor.submitQuery(prepared.owner(), request, launcher, limits);
            while (result == null) {
                if (cancelled.getAsBoolean()) supervisor.requestQueryStop(queryId);
                try { result = run.result().get(100, TimeUnit.MILLISECONDS); }
                catch (TimeoutException waiting) { }
            }
            if ("STOP_UNKNOWN".equals(result.cleanup()) || Boolean.TRUE.equals(result.receipt().get("persistenceFailed"))) {
                return terminal(queryId, subject.authorityDigest(), "UNKNOWN", "SYMBOL_PROCESS_OUTCOME_UNKNOWN", startedAt, started, result);
            }
            if (cancelled.getAsBoolean() || "CANCELLED".equals(result.outcome())) return finish(subject, queryId, revision, "CANCELLED", "SYMBOL_QUERY_CANCELLED", started, startedAt, result);
            prepared.requireCurrent();
            Map<String, Object> analysis = result.response();
            if (!"RESPONSE_RECEIVED".equals(result.outcome()) || !Set.of("OK", "PARTIAL").contains(str(analysis, "status"))) {
                return finish(subject, queryId, revision, "FAILED", "SYMBOL_ANALYSIS_" + ("RESPONSE_RECEIVED".equals(result.outcome()) ? str(analysis, "status") : result.outcome()), started, startedAt, result);
            }
            var publication = publication(subject, queryId, condition, prepared, analysis, result);
            prepared.requireCurrent();
            return authorities.withCurrentFacts(subject, () -> {
                prepared.requireFacts();
                if (!store.publishPublicSymbolResult(prepared.record(), revision, subject.authorityDigest(), publication, timing(startedAt, started))) throw new ApiException(409, "公共符号查询发布状态已变化");
                return store.retrievalQuery(queryId);
            });
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); if (supervisor != null) supervisor.requestQueryStop(queryId);
            return terminal(queryId, subject.authorityDigest(), "UNKNOWN", "SYMBOL_WAIT_INTERRUPTED", startedAt, started, result);
        } catch (ExecutionException failure) {
            return terminal(queryId, subject.authorityDigest(), "UNKNOWN", "SYMBOL_ANALYSIS_OUTCOME_UNKNOWN", startedAt, started, result);
        } catch (RuntimeException failure) {
            if (!store.healthy()) throw failure;
            if (cancelled.getAsBoolean()) return finish(subject, queryId, revision, "CANCELLED", "SYMBOL_QUERY_CANCELLED", started, startedAt, result);
            try { authorities.requireCurrent(subject); }
            catch (RuntimeException rejected) {
                terminal(queryId, subject.authorityDigest(), "INTERRUPTED", "SYMBOL_AUTHORITY_CHANGED", startedAt, started, result);
                throw rejected;
            }
            String code = failure instanceof ApiException api && api.status() == 503 ? "SYMBOL_RUNTIME_UNAVAILABLE" : "SYMBOL_QUERY_REJECTED";
            return finish(subject, queryId, revision, "FAILED", code, started, startedAt, result);
        }
    }

    void stop(String queryId) { if (supervisor != null) supervisor.requestQueryStop(queryId); }

    /**
     * 历史页与幂等重放仍核对原物理目录身份；登记视图不代表当前实时源码。
     */
    void requireReadable(QuerySubject subject, Map<String, Object> query) {
        if (!PublicQueryConditions.isTypeScriptKind(str(map(query, "condition"), "kind"))) return;
        var checked = inspectReadable(subject, query);
        authorities.withCurrentFacts(subject, () -> {
            checked.requireCurrentFacts(store, subject);
            return null;
        });
    }

    PublicSymbolVisibility.Checked inspectReadable(QuerySubject subject, Map<String, Object> query) {
        return PublicSymbolVisibility.inspect(store, authorities, subject, query);
    }

    private synchronized SourceSnapshotCapture capture() {
        if (capture == null) {
            if (!configuration.node().isAbsolute() || !configuration.worker().isAbsolute() || !configuration.compiler().isAbsolute() || !configuration.libraryDirectory().isAbsolute()
                    || !configuration.nodeSha256().matches("[0-9a-f]{64}") || !TypeScriptAnalysisLauncher.WORKER_SHA256.equals(configuration.workerSha256())
                    || !TypeScriptAnalysisLauncher.COMPILER_SHA256.equals(configuration.compilerSha256()) || !TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256.equals(configuration.libraryManifestSha256())) throw new ApiException(503, "SYMBOL_UNTRUSTED_CONFIGURATION");
            capture = new SourceSnapshotCapture(store, objects, SourceSnapshotCapture.TrustedLibraries.load(configuration.libraryDirectory()));
        }
        return capture;
    }

    private RetrievalPublication publication(QuerySubject subject, String queryId, PublicQueryCondition condition, PublicSymbolRegistry.Prepared prepared,
                                              Map<String, Object> analysis, LanguageAnalysisSupervisor.Result process) {
        var record = prepared.record(); String view = str(record, "analysisViewId");
        Map<String, SourceSnapshotRegistry.CapturedFile> files = new LinkedHashMap<>(); prepared.files().forEach(file -> files.put(file.sourceId(), file));
        String sourceKind = subject.taskId().isEmpty() ? "PROJECT_FILES" : "TASK_WORKSPACE";
        List<Map<String, Object>> candidates = new ArrayList<>();
        List<Map<String, Object>> libraryLocations = new ArrayList<>();
        boolean followup = condition instanceof SymbolFollowupCondition;
        for (var group : objects(analysis.get("groups"))) {
            var definition = map(group, "definition");
            List<Map<String, Object>> hits = condition instanceof SymbolFollowupCondition.References ? objects(group.get("references"))
                : List.of(obj("location", definition.get("location"), "role", "DEFINITION"));
            for (var hit : hits) {
            var at = map(hit, "location"); var file = files.get(str(at, "sourceId"));
            if (followup && file != null && "LIB".equals(file.namespace()) && "LIB".equals(file.role())) {
                libraryLocations.add(obj("groupId", group.get("groupId"), "symbolId", group.get("symbolId"), "role", hit.get("role"),
                    "location", at, "libraryManifestSha256", TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256));
                continue;
            }
            if (file == null || !"PROJECT".equals(file.namespace()) || !"SOURCE".equals(file.role()) || !subject.permits(file.path())) throw new ApiException(409, "SYMBOL_CANDIDATE_NOT_IN_CAPTURE");
            int start = num(at, "start", -1), length = num(at, "length", -1); String text = file.text();
            if (start < 0 || length < 1 || (long) start + length > text.length()) throw new ApiException(409, "SYMBOL_CANDIDATE_RANGE_CHANGED");
            int lineStart = start; while (lineStart > 0 && "\r\n\u2028\u2029".indexOf(text.charAt(lineStart - 1)) < 0) lineStart--;
            int lineEnd = start; while (lineEnd < text.length() && "\r\n\u2028\u2029".indexOf(text.charAt(lineEnd)) < 0) lineEnd++;
            String line = text.substring(lineStart, lineEnd), excerpt = line.length() <= 512 ? line : line.substring(0, safeEnd(line, 512));
            var location = obj("relativePath", file.path(), "line", num(map(map(at, "range"), "start"), "line", -1) + 1,
                "startCharacter", start, "endCharacter", start + length, "startByte", text.substring(0, start).getBytes(StandardCharsets.UTF_8).length,
                "endByte", text.substring(0, start + length).getBytes(StandardCharsets.UTF_8).length, "matchedText", text.substring(start, start + length),
                "lineSha256", digest(line), "linePreviewTruncated", line.length() > 512, "symbolId", group.get("symbolId"), "groupId", group.get("groupId"),
                "sourceId", file.sourceId(), "range", at.get("range"), "start", start, "length", length);
            String candidateId = digest(queryId + "\n" + view + "\n" + str(group, "symbolId"));
            if (followup) {
                String hitId = "tsh:" + digest(RetrievalLedger.json(obj("queryId", queryId, "analysisViewId", view, "generationId", analysis.get("generationId"),
                    "groupId", group.get("groupId"), "symbolId", group.get("symbolId"), "entry", hit)));
                location.put("hitId", hitId); location.put("entryRole", hit.get("role")); location.put("namespace", file.namespace());
                location.put("groupDefinition", definition); location.put("referenceFlags", hit);
                candidateId = digest(queryId + "\n" + hitId);
            }
            candidates.add(obj("ordinal", candidates.size() + 1, "id", candidateId, "contentDigest", file.sha256(),
                "excerpt", excerpt, "location", location, "attribution", obj("projectId", subject.projectId(), "sourceKind", sourceKind, "queryKind", QueryCondition.TYPESCRIPT_SYMBOL_V1,
                    "analysisViewId", view, "queryDigest", record.get("queryDigest"), "generationId", analysis.get("generationId"), "containerName", definition.get("containerName"),
                    "symbolName", definition.get("name"), "symbolKind", definition.get("kind"), "semanticLevel", analysis.get("semanticLevel"))));
            map(candidates.getLast(), "attribution").put("queryKind", condition.kind());
            }
        }
        Map<String, Object> manifest = object(str(record, "manifestJson")), rawCapture = map(analysis, "captureCoverage"), merged = map(analysis, "coverage");
        Map<String, Integer> reasons = new LinkedHashMap<>(); for (String reason : strings(analysis.get("reasons"))) reasons.merge(reason, 1, Integer::sum);
        List<Map<String, Object>> omissions = new ArrayList<>();
        for (var file : objects(manifest.get("files"))) if (!"CAPTURED".equals(file.get("state"))) omissions.add(obj("path", file.get("path"), "role", file.get("role"), "state", file.get("state"), "reason", file.get("reason")));
        omissions.addAll(objects(rawCapture.get("gaps")));
        var captureSummary = new LinkedHashMap<>(rawCapture); captureSummary.put("reasonCounts", reasons);
        int engineCount = num(analysis, "resultCount", -1);
        if (engineCount != candidates.size() + libraryLocations.size()) throw new ApiException(409, "SYMBOL_PROJECTION_COUNT_MISMATCH");
        boolean bounded = engineCount == condition.limit();
        var queryCoverage = obj("scanComplete", "OK".equals(analysis.get("status")), "sourceSetComplete", bool(merged, "sourceSetComplete", false),
            "candidateCount", candidates.size(), "returnedCount", candidates.size(), "resultLimitTruncated", false, "resultLimitReached", bounded,
            "totalCountKnown", !bounded && "OK".equals(analysis.get("status")), "reasonCounts", reasons);
        var snapshot = obj("state", "PARTIAL".equals(analysis.get("status")) ? "PARTIAL" : "PREPARED", "sourceKind", sourceKind,
            "manifestDigest", record.get("manifestDigest"), "manifestJson", record.get("manifestJson"), "coverage", captureSummary, "consistency", "OBSERVED_STABLE_CAPTURE");
        String publicationId = str(record, "publicationSnapshotId");
        if (followup) {
            String mapping = RetrievalLedger.json(obj("schemaVersion", 1, "kind", "PUBLIC_SYMBOL_PUBLICATION_MAPPING_V1", "queryId", queryId,
                "publicationSnapshotId", publicationId, "captureSnapshotId", record.get("snapshotId"), "captureManifestDigest", record.get("manifestDigest"),
                "analysisViewId", view, "rootQueryId", record.get("rootQueryId"), "conditionDigest", condition.digest()));
            snapshot.put("manifestJson", mapping); snapshot.put("manifestDigest", digest(mapping));
        }
        var result = obj("kind", "SYMBOL", "analysisViewId", view, "engine", analysis.get("engine"), "semanticLevel", analysis.get("semanticLevel"),
            "emptyMeaning", analysis.get("emptyMeaning"), "queryStatus", analysis.get("status"), "captureCoverage", rawCapture, "analyzerCoverage", analysis.get("analyzerCoverage"),
            "coverage", merged, "supervisor", process(process), "resultLimitReached", bounded, "totalCountKnown", !bounded && "OK".equals(analysis.get("status")),
            "selectionOrder", "ENGINE_RESULT_ORDER", "candidateCount", candidates.size(), "returnedCount", candidates.size(), "resultLimitTruncated", false,
            "operation", map(record, "wireQuery").get("operation"), "analysisResponseDigest", digest(RetrievalLedger.json(analysis)),
            "analysisRequestId", analysis.get("requestId"), "generationId", analysis.get("generationId"),
            "captureSnapshotId", record.get("snapshotId"), "publicationSnapshotId", publicationId,
            "rootQueryId", record.getOrDefault("rootQueryId", queryId), "parentQueryId", str(record, "parentQueryId"), "groups", analysis.get("groups"),
            "libraryLocations", libraryLocations, "engineResultCount", engineCount, "projectHitCount", candidates.size(), "projectedCandidateCount", candidates.size(),
            "libraryLocationCount", libraryLocations.size(), "groupCount", objects(analysis.get("groups")).size(),
            "libraryDefinitionCount", objects(analysis.get("groups")).stream().filter(group -> "LIB".equals(map(map(group, "definition"), "location").get("namespace"))).count(),
            "navigation", obj("proofVersion", 1, "available", true, "operations", List.of("definition", "references")));
        return new RetrievalPublication(List.of(new RetrievalSourceBatch(publicationId, snapshot, candidates, omissions, queryCoverage)),
            obj("capture", captureSummary, "query", queryCoverage, "sources", obj(sourceKind, obj("snapshotId", publicationId, "manifestDigest", snapshot.get("manifestDigest"),
                "consistency", "OBSERVED_STABLE_CAPTURE", "capture", captureSummary, "query", queryCoverage))), result, "OK".equals(analysis.get("status")) ? "COMPLETED" : "PARTIAL");
    }

    private Map<String, Object> finish(QuerySubject subject, String queryId, long revision, String status, String reason,
                                       long started, String startedAt, LanguageAnalysisSupervisor.Result process) {
        authorities.requireCurrent(subject);
        return authorities.withCurrentFacts(subject, () -> terminal(queryId, subject.authorityDigest(), status, reason, startedAt, started, process));
    }

    private Map<String, Object> terminal(String queryId, String authority, String status, String reason, String startedAt, long started, LanguageAnalysisSupervisor.Result process) {
        synchronized (store) { return terminalLocked(queryId, authority, status, reason, startedAt, started, process); }
    }

    private Map<String, Object> terminalLocked(String queryId, String authority, String status, String reason, String startedAt, long started, LanguageAnalysisSupervisor.Result process) {
        var current = store.retrievalQuery(queryId);
        if (current == null || !authority.equals(current.get("authorityDigest"))) throw new ApiException(409, "公共符号查询身份已变化");
        String state = str(current, "status");
        if (Set.of("CAPTURING", "RUNNING", "CANCEL_REQUESTED").contains(state)) {
            var result = obj("kind", "SYMBOL", "errorCode", reason, "queryStatus", status, "semanticLevel", "NONE", "emptyMeaning", "NOT_EVALUATED", "supervisor", process == null ? Map.of() : process(process));
            if (process != null) {
                result.put("analysisStatus", process.response().get("status")); result.put("reasons", process.response().getOrDefault("reasons", List.of()));
                result.put("analysisViewId", process.receipt().get("analysisViewId"));
            }
            if (!store.finishRetrievalQuery(queryId, ((Number) current.get("revision")).longValue(), state, authority, status, reason,
                    obj("scanComplete", false, "sourceSetComplete", false, "candidateCount", 0, "returnedCount", 0, "resultLimitTruncated", false, "reasonCounts", obj(reason, 1)), timing(startedAt, started), result)) throw new ApiException(409, "公共符号查询终态已变化");
        }
        return store.retrievalQuery(queryId);
    }

    private static Map<String, Object> process(LanguageAnalysisSupervisor.Result result) { return obj("outcome", result.outcome(), "cleanup", result.cleanup(), "receipt", result.receipt()); }
    private static Map<String, Object> timing(String at, long start) { return obj("startedAt", at, "completedAt", now(), "elapsedMillis", Math.max(0, (System.nanoTime() - start) / 1_000_000)); }
    private static boolean nonblank(String value) { return value != null && !value.isBlank(); }
    private static int safeEnd(String text, int end) { return end > 0 && end < text.length() && Character.isHighSurrogate(text.charAt(end - 1)) && Character.isLowSurrogate(text.charAt(end)) ? end - 1 : end; }
    private Map<String, Object> object(String encoded) {
        try { return mapper.readValue(encoded, new TypeReference<>() { }); }
        catch (Exception failure) { throw new ApiException(409, "PUBLIC_SYMBOL_MANIFEST_CORRUPT"); }
    }
}
