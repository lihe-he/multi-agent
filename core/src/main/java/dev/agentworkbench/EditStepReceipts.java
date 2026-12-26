package dev.agentworkbench;

import dev.agentworkbench.runtime.WorkspaceContentSnapshot;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import static dev.agentworkbench.Json.*;

/**
 * 按原请求序号重建一次实施或修复的文件步骤。验收时用已保存的摘要核对原始日志。
 */
final class EditStepReceipts {
    private final ExecutionStore store;
    private final List<Map<String, Object>> steps;
    private final Map<String, Map<String, Object>> requests;
    private final List<Map<String, Object>> journal;

    EditStepReceipts(ExecutionStore store, WorkspaceRuntime runtime, Map<String, Object> task) {
        this.store = store;
        steps = objects(map(task, "contract").get("editSteps"));
        requests = store.modelRequestSources(str(task, "id"));
        String workspace = str(task, "workspace");
        var files = runtime.fileToolJournal(workspace);
        if (!FileToolHistory.sameWorkspace(workspace, str(files, "workspace")) || !Boolean.TRUE.equals(files.get("journalPresent"))) {
            throw new ApiException(409, "固定文件步骤缺少原工作目录的操作日志");
        }
        journal = objects(files.get("operations"));
    }

    List<Map<String, Object>> verify(Map<String, Object> operation, WorkspaceContentSnapshot before, WorkspaceContentSnapshot after) {
        String runId = str(operation, "agentRunId"), stage = str(operation, "stage");
        var run = store.get("agentRun", runId);
        var ordered = requests.values().stream().map(row -> map(row, "request"))
            .filter(request -> runId.equals(request.get("agentRunId")))
            .sorted(Comparator.comparingInt(request -> num(request, "sequence", 0))).toList();
        if (!Integer.valueOf(ordered.size()).equals(run.get("calls")) || ordered.size() < steps.size() + 1) return List.of();
        var entries = new HashMap<String, Map<String, Object>>();
        for (var entry : journal) {
            String requestId = str(entry, "modelRequestId");
            if (!runId.equals(map(requests.getOrDefault(requestId, Map.of()), "request").get("agentRunId"))) continue;
            if (entries.put(requestId, entry) != null) return List.of();
        }
        if (entries.size() != steps.size()) return List.of();
        var receipts = new ArrayList<Map<String, Object>>();
        var reads = new HashMap<String, Map<String, Object>>();
        var writes = new HashMap<String, Map<String, Object>>();
        for (int i = 0; i < ordered.size(); i++) {
            var request = ordered.get(i);
            String requestId = str(request, "id");
            if (!Integer.valueOf(i + 1).equals(request.get("sequence"))
                    || !FileReadReceipts.sameWorkerRequest(operation, stage, request, requestId)) return List.of();
            if ("CONTEXT_COMPACTION".equals(request.get("requestKind"))) {
                if (i == 0 || i == ordered.size() - 1 || !"APPLIED".equals(map(request, "contextCompaction").get("status"))
                        || request.containsKey("toolCallSources")) return List.of();
                continue;
            }
            if (!"MODEL_RESPONSE".equals(request.get("requestKind")) || !str(request, "assistantMessageDigest").matches("[0-9a-f]{64}")
                    || !(request.get("toolCallSources") instanceof List<?> calls)) return List.of();
            if (i == ordered.size() - 1) {
                if (!calls.isEmpty()) return List.of();
                break;
            }
            if (calls.size() != 1 || receipts.size() >= steps.size()) return List.of();
            var step = steps.get(receipts.size());
            var entry = entries.get(requestId);
            var call = map(calls.getFirst());
            if (!matches(step, entry, call)) return List.of();
            String path = str(step, "path");
            var receipt = map(entry, "fileReceipt");
            if ("read_file".equals(step.get("tool"))) {
                if (!SourceRetrievalDiagnostics.canonicalDigest(obj("path", path)).equals(call.get("argumentsDigest"))) return List.of();
                if (before != null && FileReadReceipts.verified(operation, stage, request, entry, before).isEmpty()) return List.of();
                reads.put(path, receipt);
            } else {
                if (!matchesWrite(path, reads.get(path), entry, call)) return List.of();
                writes.put(path, map(receipt, "fileVersion"));
            }
            receipts.add(obj("step", receipts.size() + 1, "tool", step.get("tool"), "path", path,
                "fileOperationId", entry.get("id"), "modelRequestId", requestId, "toolCallId", entry.get("toolCallId"),
                "modelRequestDigest", SourceRetrievalDiagnostics.canonicalDigest(obj("inputDigest", request.get("inputDigest"),
                    "assistantMessageDigest", request.get("assistantMessageDigest"), "sequence", request.get("sequence"), "call", call)),
                "receiptDigest", SourceRetrievalDiagnostics.canonicalDigest(entry)));
        }
        if (receipts.size() != steps.size() || before != null && !matchesOutput(before, after, writes)) return List.of();
        return List.copyOf(receipts);
    }

    private static boolean matches(Map<String, Object> step, Map<String, Object> entry, Map<String, Object> call) {
        if (entry == null || !"CONFIRMED".equals(entry.get("state")) || !Integer.valueOf(1).equals(entry.get("toolOrdinal"))
                || !Integer.valueOf(2).equals(entry.get("toolProtocolVersion")) || str(entry, "id").isBlank()) return false;
        var receipt = map(entry, "fileReceipt");
        return step.get("tool").equals(entry.get("tool")) && step.get("tool").equals(call.get("toolName"))
            && step.get("path").equals(entry.get("path")) && step.get("path").equals(receipt.get("path"))
            && !str(call, "toolCallId").isBlank() && call.get("toolCallId").equals(entry.get("toolCallId"))
            && str(call, "rawArgumentsSha256").matches("[0-9a-f]{64}") && call.get("rawArgumentsSha256").equals(entry.get("argumentDigest"))
            && str(entry, "id").equals(receipt.get("sourceOperationId")) && Boolean.TRUE.equals(map(receipt, "fileVersion").get("exists"));
    }

    private static boolean matchesWrite(String path, Map<String, Object> read, Map<String, Object> entry, Map<String, Object> call) {
        var receipt = map(entry, "fileReceipt");
        String digest = str(call, "contentSha256");
        return read != null && path.equals(receipt.get("written")) && Boolean.FALSE.equals(receipt.get("created"))
            && str(read, "sourceOperationId").equals(receipt.get("sourceReadOperationId"))
            && !str(read, "readVersion").isBlank() && read.get("readVersion").equals(receipt.get("expectedReadVersion"))
            && read.get("readVersion").equals(entry.get("expectedReadVersion")) && map(read, "fileVersion").equals(receipt.get("beforeVersion"))
            && digest.matches("[0-9a-f]{64}") && digest.equals(map(receipt, "fileVersion").get("sha256"))
            && !digest.equals(map(read, "fileVersion").get("sha256"));
    }

    /**
     * 验证阶段结束时的完整清单，拒绝额外改动和已经被覆盖的写入结果。
     */
    private static boolean matchesOutput(WorkspaceContentSnapshot before, WorkspaceContentSnapshot after,
                                         Map<String, Map<String, Object>> writes) {
        if (!before.files().keySet().equals(after.files().keySet())) return false;
        for (var file : before.files().values()) {
            var result = after.files().get(file.path());
            var expected = writes.get(file.path());
            if (expected == null) {
                if (!file.equals(result)) return false;
            } else if (!result.exists() || !file.indexMode().equals(result.indexMode()) || file.executable() != result.executable()
                    || !result.sha256().equals(expected.get("sha256")) || result.bytes() != num(expected, "bytes", -1)) return false;
        }
        return true;
    }
}
