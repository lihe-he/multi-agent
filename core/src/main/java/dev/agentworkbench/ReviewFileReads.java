package dev.agentworkbench;

import dev.agentworkbench.runtime.WorkspaceContentSnapshot;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static dev.agentworkbench.Json.*;

/**
 * 独立审查只采信本次只读运行在待审版本上完整读取文本的原始回执。
 */
final class ReviewFileReads {
    private final ExecutionStore store;
    private final WorkspaceRuntime runtime;
    private final List<String> required;
    private final WorkspaceContentSnapshot snapshot;
    private final Map<String, Object> operation;
    private boolean prompted;

    ReviewFileReads(ExecutionStore store, WorkspaceRuntime runtime, List<String> required,
                    WorkspaceContentSnapshot snapshot, Map<String, Object> operation) {
        this.store = store;
        this.runtime = runtime;
        this.required = required;
        this.snapshot = snapshot;
        this.operation = operation;
    }

    Map<String, Object> followup(String output) {
        if (prompted) return Map.of();
        List<String> missing = missing(verified());
        if (missing.isEmpty()) return Map.of();
        prompted = true;
        return obj("followupPrompt", "独立审查缺少以下文件的完整读取回执。请逐个调用 read_file，path 使用清单中的原路径："
            + RetrievalLedger.json(missing) + "。读取后重新核对本次差异和验证证据，再返回 approved 和 issues 的审查 JSON。");
    }

    List<String> missing(Map<String, Object> reads) {
        return required.stream().filter(path -> !reads.containsKey(path)).toList();
    }

    /**
     * 同一路径重复读取时固定选用同一份原件，验收时再按原始清单重建并比对。
     */
    Map<String, Object> verified() {
        String workspace = str(operation, "workingDirectory");
        if (!snapshot.version().equals(operation.get("version")) || !workspace.equals(operation.get("target"))) return Map.of();
        Map<String, Object> journal;
        try { journal = runtime.fileToolJournal(workspace); }
        catch (IllegalArgumentException | IllegalStateException failure) { return Map.of(); }
        if (!FileToolHistory.sameWorkspace(workspace, str(journal, "workspace")) || !Boolean.TRUE.equals(journal.get("journalPresent"))) return Map.of();
        Map<String, Map<String, Object>> sources = store.modelRequestSources(str(operation, "taskId"));
        Map<String, Object> reads = new LinkedHashMap<>();
        List<Map<String, Object>> entries = objects(journal.get("operations")).stream()
            .filter(entry -> "read_file".equals(entry.get("tool")) && "CONFIRMED".equals(entry.get("state")))
            .sorted(Comparator.comparing(entry -> str(entry, "id"))).toList();
        for (Map<String, Object> entry : entries) {
            String path = str(entry, "path");
            if (!required.contains(path) || reads.containsKey(path)) continue;
            Map<String, Object> source = sources.get(str(entry, "modelRequestId"));
            if (source == null || !matchesCall(entry, map(source, "request"), path)) continue;
            WorkspaceContentSnapshot.File file = snapshot.files().get(path);
            Map<String, Object> receipt = map(entry, "fileReceipt");
            Map<String, Object> version = map(receipt, "fileVersion");
            if (file == null || !file.exists() || !path.equals(receipt.get("path"))
                    || !str(entry, "id").equals(receipt.get("sourceOperationId")) || !Boolean.TRUE.equals(receipt.getOrDefault("contentRead", true))
                    || !str(receipt, "readVersion").matches("file-read-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                    || !Boolean.TRUE.equals(version.get("exists")) || !file.sha256().equals(version.get("sha256"))
                    || !(version.get("bytes") instanceof Integer size) || file.bytes() != size) continue;
            String digest;
            try { digest = SourceRetrievalDiagnostics.canonicalDigest(entry); }
            catch (ApiException invalidReceipt) { continue; }
            reads.put(path, obj("fileOperationId", entry.get("id"), "modelRequestId", entry.get("modelRequestId"),
                "sha256", file.sha256(), "receiptDigest", digest));
        }
        return reads;
    }

    private boolean matchesCall(Map<String, Object> entry, Map<String, Object> request, String path) {
        if (!"SUCCEEDED".equals(request.get("state")) || !"API".equals(request.get("engine"))
                || !"MODEL_RESPONSE".equals(request.get("requestKind")) || !"review".equals(request.get("stage"))) return false;
        for (String field : List.of("taskId", "agentRunId", "workerLeaseId", "workerId", "workerEpoch")) {
            if (str(operation, field).isBlank() || !operation.get(field).equals(request.get(field))) return false;
        }
        List<Map<String, Object>> calls = objects(request.get("toolCallSources"));
        if (!(entry.get("toolOrdinal") instanceof Integer ordinal) || ordinal < 1 || ordinal > calls.size()) return false;
        Map<String, Object> call = calls.get(ordinal - 1);
        return "read_file".equals(call.get("toolName")) && !str(call, "toolCallId").isBlank()
            && call.get("toolCallId").equals(entry.get("toolCallId"))
            && SourceRetrievalDiagnostics.canonicalDigest(obj("path", path)).equals(call.get("argumentsDigest"));
    }
}
