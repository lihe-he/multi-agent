package dev.agentworkbench;

import dev.agentworkbench.runtime.WorkspaceContentSnapshot;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;

/**
 * 固定圆桌仅交接当前只读根运行实际读过的同版文件，回执缺失时保留原讨论结果。
 */
final class RoundtableFileReads {
    private static final Set<String> KINDS = Set.of("PROPOSAL", "CRITIQUE", "SYNTHESIS");
    private static final Pattern ID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final int MAX_REQUESTS = 100;
    private static final int MAX_PATHS = 12;

    private RoundtableFileReads() { }

    /**
     * 交接时只复核已登记的原件。同一路径后来读到相同内容，也不能补作原运行的回执。
     */
    static boolean originalsMatch(ExecutionStore store, WorkspaceRuntime runtime, String workspace,
                                  String inputVersion, List<Map<String, Object>> inputs) {
        Map<String, Map<String, Object>> entries = new HashMap<>();
        WorkspaceContentSnapshot snapshot = null;
        for (var item : inputs) {
            var reads = map(map(item, "roundtable"), "fileReads");
            if (reads.isEmpty()) continue;
            if (reads.size() > MAX_PATHS) return false;
            if (snapshot == null) {
                for (var entry : FileReadReceipts.confirmed(runtime, workspace)) {
                    if (entries.put(str(entry, "id"), entry) != null) return false;
                }
                if (entries.isEmpty()) return false;
                try { snapshot = runtime.contentSnapshot(workspace); }
                catch (IllegalArgumentException | IllegalStateException | ApiException unavailable) { return false; }
                if (!inputVersion.equals(snapshot.version())) return false;
            }
            var operation = store.find("operation", str(item, "operationId"));
            if (operation == null || !str(item, "agentRunId").equals(operation.get("agentRunId"))) return false;
            for (var read : reads.entrySet()) {
                var original = map(read.getValue());
                var entry = entries.get(str(original, "fileOperationId"));
                if (entry == null || !read.getKey().equals(entry.get("path"))) return false;
                var request = store.find("modelRequest", str(original, "modelRequestId"));
                var verified = FileReadReceipts.verified(operation, str(item, "stage"), request, entry, snapshot);
                if (verified.isEmpty() || !original.equals(verified)) return false;
            }
        }
        return true;
    }

    static Map<String, Object> verified(ExecutionStore store, WorkspaceRuntime runtime,
                                        Map<String, Object> operation, String inputVersion) {
        if (operation == null || !"MODEL".equals(operation.get("kind")) || !"DISPATCHED".equals(operation.get("state"))
                || inputVersion == null || inputVersion.isBlank()) return Map.of();
        String taskId = str(operation, "taskId"), runId = str(operation, "agentRunId"), workspace = str(operation, "target");
        var task = store.find("task", taskId);
        if (task == null || !CollaborationPolicy.fixedRoundtableHandoff(task) || workspace.isBlank()
                || !workspace.equals(task.get("workspace")) || !ExecutionNodes.samePath(workspace, str(operation, "workingDirectory"))) return Map.of();
        var run = store.find("agentRun", runId);
        if (!sameRun(operation, run, inputVersion)) return Map.of();
        var permissions = map(run, "permissions");
        if (!AgentPermissions.has(permissions, "read") || !(permissions.get("readScopeLayers") instanceof List<?> layers)
                || layers.isEmpty()) return Map.of();
        for (Object layer : layers) {
            if (!(layer instanceof List<?> patterns) || patterns.isEmpty()
                    || patterns.stream().anyMatch(value -> !(value instanceof String))) return Map.of();
        }

        // 按本运行取最近一页成功请求，避免装载同任务所有历史阶段的模型上下文。
        var page = store.modelRequestPage(taskId, runId, 0, MAX_REQUESTS, "SUCCEEDED", "");
        Map<String, Map<String, Object>> requests = new HashMap<>();
        for (var request : objects(page.get("requests"))) {
            if (ID.matcher(str(request, "id")).matches() && !objects(request.get("toolCallSources")).isEmpty()) {
                requests.put(str(request, "id"), request);
            }
        }
        if (requests.isEmpty()) return Map.of();
        var reads = new LinkedHashMap<String, Object>();
        WorkspaceContentSnapshot snapshot = null;
        for (var entry : FileReadReceipts.confirmed(runtime, workspace)) {
            var request = requests.get(str(entry, "modelRequestId"));
            if (request == null || !(entry.get("path") instanceof String path) || reads.containsKey(path)
                    || !ID.matcher(str(entry, "id")).matches() || !permitted(permissions, path)) continue;
            if (snapshot == null) {
                try { snapshot = runtime.contentSnapshot(workspace); }
                catch (IllegalArgumentException | IllegalStateException | ApiException unavailable) { return Map.of(); }
                if (!inputVersion.equals(snapshot.version())) return Map.of();
            }
            var file = snapshot.files().get(path);
            if (file == null || file.bytes() > 256_000) continue;
            var receipt = FileReadReceipts.verified(operation, str(run, "stage"), request, entry, snapshot);
            if (!receipt.isEmpty()) reads.put(path, receipt);
            if (reads.size() == MAX_PATHS) break;
        }
        return reads;
    }

    private static boolean sameRun(Map<String, Object> operation, Map<String, Object> run, String inputVersion) {
        if (run == null || !KINDS.contains(str(run, "kind")) || !"API".equals(run.get("engine"))
                || !"RUNNING".equals(run.get("state")) || !Boolean.TRUE.equals(run.get("readOnly"))
                || !str(run, "subtaskId").isBlank() || !str(run, "parentRunId").isBlank()
                || !str(operation, "taskId").equals(run.get("rootTaskId")) || !str(operation, "agentRunId").equals(run.get("id"))
                || !str(operation, "id").equals(run.get("operationId")) || !str(operation, "target").equals(run.get("workspace"))
                || !inputVersion.equals(run.get("inputVersion"))) return false;
        for (String field : List.of("taskId", "stage", "workerLeaseId", "workerId", "workerEpoch")) {
            if (str(operation, field).isBlank() || !operation.get(field).equals(run.get(field))) return false;
        }
        return true;
    }

    private static boolean permitted(Map<String, Object> permissions, String path) {
        if (path.isBlank() || path.length() > 300 || !path.equals(path.strip()) || path.indexOf('\\') >= 0
                || path.indexOf('*') >= 0 || path.indexOf('?') >= 0 || path.codePoints().anyMatch(Character::isISOControl)
                || SourceSnapshotCapture.sensitive(path)) return false;
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) return false;
        }
        try { return AgentPermissions.permits(permissions, "read", path); }
        catch (IllegalArgumentException malformed) { return false; }
    }
}
