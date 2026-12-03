package dev.agentworkbench;

import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QueryCoordinator;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TaskQueryPolicy;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
import dev.agentworkbench.runtime.WorkspaceRuntime;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static dev.agentworkbench.Json.*;
import static dev.agentworkbench.RetrievalLedger.digest;
import static dev.agentworkbench.RetrievalLedger.json;

/**
 * 显式选中的项目查询候选只在任务内保存版本引用；实际使用时从当前授权的来源重新核对摘录。
 */
final class TaskRetrievalSelections {
    static final int MAX_SELECTIONS = 8;
    private final ExecutionStore store;
    private final QueryAuthorityResolver authorities;
    private final TextSnapshotCapture capture;

    TaskRetrievalSelections(ExecutionStore store, WorkspaceRuntime runtime) {
        this(store, QueryAuthorities.host(store, runtime), new TextSnapshotCapture());
    }

    TaskRetrievalSelections(ExecutionStore store, QueryAuthorityResolver authorities, TextSnapshotCapture capture) {
        this.store = store; this.authorities = authorities; this.capture = capture;
    }

    record Reference(String queryId, String candidateId) { }

    /**
     * 草稿阶段还没有任务现场，检查原项目、执行绑定和完成约定；持久元数据不包含正文或查询词。
     */
    List<Map<String, Object>> freeze(String projectId, Map<String, Object> draftContract, Map<String, Object> execution, Object refs) {
        List<Reference> parsed = references(refs, false);
        if (parsed.isEmpty()) return List.of();
        QuerySubject project = authorities.resolveProjectUser(projectId);
        requireBinding(project, execution);
        var policy = TaskQueryPolicy.snapshot(draftContract, num(execution, "version", 0));
        requireReadSearch(policy);
        return resolve(project, null, parsed, null, path -> allowed(policy, path), null, null, Function.identity());
    }

    /**
     * 每次请求重新读取冻结引用，在确认的 READY 工作区与本阶段权限交集中核验；整组选取同成同败。
     */
    List<Map<String, Object>> materialize(String taskId, Map<String, Object> stagePermissions) {
        return materializeAndApply(taskId, stagePermissions, null, Function.identity());
    }

    /**
     * 最后一次数据库核验与本机消费共用存储监视器，文件检查和网络发送在此边界外执行。
     */
    <T> T materializeAndApply(String taskId, Map<String, Object> stagePermissions, Object credentialMonitor, Function<List<Map<String, Object>>, T> consume) {
        Map<String, Object> task = store.get("task", taskId);
        Object frozen = task.getOrDefault("retrievalSelection", List.of());
        List<Reference> refs = references(frozen, true);
        if (refs.isEmpty()) return consume.apply(List.of());
        requireReadSearch(stagePermissions);
        QuerySubject project = authorities.resolveProjectUser(str(task, "projectId"));
        QuerySubject workspace = authorities.resolveTaskUser(taskId);
        requireBinding(project, map(task, "execution"));
        if (!project.projectId().equals(workspace.projectId()) || !project.projectIdentityDigest().equals(workspace.projectIdentityDigest())
                || !project.bindingId().equals(workspace.bindingId()) || project.bindingVersion() != workspace.bindingVersion()
                || !project.nodeId().equals(workspace.nodeId()) || project.nodeVersion() != workspace.nodeVersion()) throw stale();
        return resolve(project, workspace, refs, frozen, path -> workspace.permits(path) && allowed(stagePermissions, path),
            () -> store.get("task", taskId).get("retrievalSelection"), credentialMonitor, consume);
    }

    private <T> T resolve(QuerySubject project, QuerySubject workspace, List<Reference> refs, Object frozen,
                          Predicate<String> permits, Supplier<Object> currentSelection, Object credentialMonitor, Function<List<Map<String, Object>>, T> consume) {
        var initial = current(project, workspace, () -> store.selectedRetrievalCandidates(project, refs));
        var metadata = initial.stream().map(row -> metadata(project.projectId(), row)).toList();
        if (frozen != null && !json(metadata).equals(json(frozen))) throw stale();
        List<Map<String, Object>> files = initial.stream().filter(row -> "PROJECT_FILES".equals(row.get("sourceKind"))).toList();
        List<SymbolSelectionView> symbolViews = current(project, workspace, () -> symbolViews(project, files));
        if (!files.isEmpty()) {
            for (var row : files) if (!permits.test(str(map(row, "location"), "relativePath"))) throw denied();
            for (var view : symbolViews) view.requireScope(permits);
            List<Map<String, Object>> keywords = files.stream().filter(row -> !SymbolSelectionView.isSymbol(row)).toList();
            if (!keywords.isEmpty()) { verifyFiles(project, keywords); if (workspace != null) verifyFiles(workspace, keywords); }
            for (var view : symbolViews) { view.verifyFiles(project, capture); if (workspace != null) view.verifyFiles(workspace, capture); }
        }
        authorities.requireCurrent(project);
        if (workspace != null) authorities.requireCurrent(workspace);
        // 文件 I/O 后重取同一读事务中的数据库候选，避免中途撤回的记忆或换属的消息进入正文。
        Supplier<T> finish = () -> current(project, workspace, () -> {
            if (currentSelection != null && !json(frozen).equals(json(currentSelection.get()))) throw stale();
            for (var view : symbolViews) view.requireOriginal(store);
            var latest = store.selectedRetrievalCandidates(project, refs);
            List<Map<String, Object>> result = new ArrayList<>();
            for (int i = 0; i < latest.size(); i++) {
                var row = latest.get(i);
                var fields = metadata(project.projectId(), row);
                if (!fields.equals(metadata.get(i))) throw stale();
                if (workspace != null) fields.put("excerpt", row.get("excerpt"));
                result.add(fields);
            }
            return consume.apply(List.copyOf(result));
        });
        if (credentialMonitor == null) return finish.get();
        // 与修改凭据的顺序一致：先锁目录，再锁存储。上面的文件检查不占用这两把锁。
        synchronized (credentialMonitor) { return finish.get(); }
    }

    private List<SymbolSelectionView> symbolViews(QuerySubject project, List<Map<String, Object>> files) {
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (var file : files) if (SymbolSelectionView.isSymbol(file)) groups.computeIfAbsent(str(file, "queryId"), ignored -> new ArrayList<>()).add(file);
        return groups.entrySet().stream().map(entry -> SymbolSelectionView.load(store, project, entry.getKey(), entry.getValue())).toList();
    }

    private <T> T current(QuerySubject project, QuerySubject workspace, Supplier<T> read) {
        return authorities.withCurrentFacts(project, () -> workspace == null ? read.get() : authorities.withCurrentFacts(workspace, read));
    }

    private static void requireBinding(QuerySubject project, Map<String, Object> execution) {
        if (!project.bindingId().equals(execution.get("repositoryBindingId")) || project.bindingVersion() != num(execution, "bindingVersion", 0)
                || !project.nodeId().equals(execution.get("executionNodeId")) || project.nodeVersion() != num(execution, "nodeVersion", 0)
                || !project.sourcePath().equals(execution.get("sourcePath"))) throw new ApiException(409, "任务执行绑定与所选检索结果不一致");
    }

    private static void requireReadSearch(Map<String, Object> policy) {
        if (policy == null || !AgentPermissions.has(policy, "read") || !AgentPermissions.has(policy, "search")) throw denied();
        requireLayers(policy.get("readScopeLayers"));
        if (policy.containsKey("searchScopeLayers")) requireLayers(policy.get("searchScopeLayers"));
    }

    private static void requireLayers(Object value) {
        if (!(value instanceof List<?> layers) || layers.isEmpty()) throw denied();
        for (Object layer : layers) {
            if (!(layer instanceof List<?> list) || list.isEmpty()) throw denied();
            try { AgentPermissions.scope(list); } catch (RuntimeException error) { throw denied(); }
        }
    }

    private static boolean allowed(Map<String, Object> policy, String path) {
        return AgentPermissions.permits(policy, "read", path) && (!policy.containsKey("searchScopeLayers") || AgentPermissions.permits(policy, "search", path));
    }

    private static List<Reference> references(Object value, boolean stored) {
        if (!(value instanceof List<?> rows) || rows.size() > MAX_SELECTIONS) throw invalid(stored);
        var unique = new HashSet<Reference>();
        List<Reference> refs = new ArrayList<>();
        for (Object item : rows) {
            if (!(item instanceof Map<?, ?> row) || (!stored && !row.keySet().equals(Set.of("queryId", "candidateId")))
                    || !(row.get("queryId") instanceof String query) || !(row.get("candidateId") instanceof String candidate)
                    || query.length() != 36 || !candidate.matches("[0-9a-f]{64}")) throw invalid(stored);
            try { if (!UUID.fromString(query).toString().equals(query)) throw invalid(stored); }
            catch (IllegalArgumentException exception) { throw invalid(stored); }
            var ref = new Reference(query, candidate);
            if (!unique.add(ref)) throw invalid(stored);
            refs.add(ref);
        }
        return List.copyOf(refs);
    }

    private static Map<String, Object> metadata(String projectId, Map<String, Object> row) {
        String source = str(row, "sourceKind");
        var attribution = map(row, "attribution");
        if (!projectId.equals(attribution.get("projectId")) || !source.equals(attribution.get("sourceKind"))
                || !(row.get("excerpt") instanceof String text) || !digest(text).equals(row.get("excerptDigest"))) throw stale();
        List<String> publicKeys = switch (source) {
            case "PROJECT_FILES" -> List.of("relativePath", "line");
            case "PROJECT_MEMORY" -> List.of("memoryId", "memoryVersion", "line");
            case "SESSION_MESSAGES" -> List.of("sessionId", "messageId", "sequence", "sessionVersion", "line");
            default -> throw stale();
        };
        if (!(source.equals("PROJECT_FILES") ? "CAPTURED_OBSERVATION" : "CURRENT").equals(row.get("freshness"))) throw stale();
        if (SymbolSelectionView.isSymbol(row)) publicKeys = List.of("relativePath", "line", "sourceId", "symbolId", "groupId", "range", "start", "length", "startCharacter", "endCharacter", "startByte", "endByte", "lineSha256", "linePreviewTruncated");
        Map<String, Object> location = map(row, "location"), selected = new LinkedHashMap<>();
        for (String key : publicKeys) {
            if (location.get(key) == null) throw stale();
            selected.put(key, location.get(key));
        }
        Map<String, Object> result = obj("projectId", projectId, "queryId", row.get("queryId"), "candidateId", row.get("id"), "sourceKind", source,
            "snapshotId", row.get("snapshotId"), "sourceView", row.get("sourceView"), "contentVersion", row.get("contentVersion"),
            "contentDigest", row.get("contentDigest"), "excerptDigest", row.get("excerptDigest"), "location", selected, "selectionReason", "USER_SELECTED");
        if (SymbolSelectionView.isSymbol(row)) result.putAll(obj("queryKind", row.get("queryKind"), "conditionDigest", row.get("conditionDigest"),
            "analysisViewId", attribution.get("analysisViewId"), "queryDigest", attribution.get("queryDigest"), "symbolName", attribution.get("symbolName"),
            "symbolKind", attribution.get("symbolKind"), "generationId", attribution.get("generationId"), "containerName", attribution.get("containerName"),
            "semanticLevel", attribution.get("semanticLevel"), "observationScope", "CAPTURED_SYMBOL_VIEW_WITH_UNPROVEN_DEPENDENCY_CLOSURE"));
        return result;
    }

    private void verifyFiles(QuerySubject subject, List<Map<String, Object>> rows) {
        Set<String> paths = new HashSet<>();
        for (var row : rows) paths.add(str(map(row, "location"), "relativePath"));
        var exact = new TextSnapshotCapture.Scope() {
            @Override public boolean permits(String path) { return paths.contains(path) && subject.permits(path); }
            @Override public boolean mayDescend(String directory) {
                return subject.mayDescend(directory) && (directory.isEmpty() || paths.stream().anyMatch(path -> path.startsWith(directory + "/")));
            }
            @Override public String digest() { return RetrievalLedger.digest(json(paths.stream().sorted().toList())); }
        };
        TextSnapshotCapture.Snapshot snapshot;
        try { snapshot = capture.capture(Path.of(subject.sourcePath()), exact); }
        catch (RuntimeException error) { throw stale(); }
        if (!"PREPARED".equals(snapshot.status())) throw stale();
        Map<String, TextSnapshotCapture.Entry> entries = new HashMap<>();
        for (var entry : snapshot.capturedEntries()) entries.put(entry.relativePath(), entry);
        for (var row : rows) {
            var location = map(row, "location"); String path = str(location, "relativePath");
            var entry = entries.get(path);
            if (entry == null || !entry.contentSha256().equals(row.get("contentDigest")) || !entry.contentSha256().equals(row.get("contentVersion"))) throw stale();
            String query = str(row, "keyword"), sourceView = str(row, "sourceView");
            boolean[] matched = {false};
            QueryCoordinator.keywordLines(new String(entry.content(), StandardCharsets.UTF_8), query, QueryCoordinator.MAX_LIMIT, hit -> {
                if (hit.line() != num(location, "line", -1)) return;
                matched[0] = QueryCoordinator.candidateId(sourceView, query, path, hit, entry.contentSha256()).equals(row.get("id"))
                    && hit.linePreview().equals(row.get("excerpt")) && hit.lineSha256().equals(location.get("lineSha256"));
            });
            if (!matched[0]) throw stale();
        }
    }

    private static ApiException invalid(boolean stored) { return stored ? stale() : new ApiException(400, "检索选择最多八项，每项仅含有效且不重复的 queryId 和 candidateId"); }
    private static ApiException stale() { return new ApiException(409, "所选检索结果的来源、版本或任务现场已变化，请重新检索"); }
    private static ApiException denied() { return new ApiException(403, "检索选择不在任务或当前阶段的 read/search 权限范围内"); }
}
