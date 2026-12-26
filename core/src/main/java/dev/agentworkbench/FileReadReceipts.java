package dev.agentworkbench;

import dev.agentworkbench.runtime.WorkspaceContentSnapshot;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;

/**
 * 完整读取证据同时绑定本机工具清单、原模型调用和同版文件内容。
 */
final class FileReadReceipts {
    private FileReadReceipts() { }

    static List<Map<String, Object>> confirmed(WorkspaceRuntime runtime, String workspace) {
        Map<String, Object> journal;
        try { journal = runtime.fileToolJournal(workspace); }
        catch (IllegalArgumentException | IllegalStateException failure) { return List.of(); }
        if (!FileToolHistory.sameWorkspace(workspace, str(journal, "workspace")) || !Boolean.TRUE.equals(journal.get("journalPresent"))) return List.of();
        return objects(journal.get("operations")).stream()
            .filter(entry -> "read_file".equals(entry.get("tool")) && "CONFIRMED".equals(entry.get("state")))
            .sorted(Comparator.comparing(entry -> str(entry, "id"))).toList();
    }

    static boolean sameRequest(Map<String, Object> operation, String stage, Map<String, Object> request, String requestId) {
        return sameWorkerRequest(operation, stage, request, requestId) && "MODEL_RESPONSE".equals(request.get("requestKind"));
    }

    static boolean sameWorkerRequest(Map<String, Object> operation, String stage, Map<String, Object> request, String requestId) {
        if (request == null || requestId.isBlank() || !requestId.equals(request.get("id"))
                || !"SUCCEEDED".equals(request.get("state")) || !"API".equals(request.get("engine"))
                || !stage.equals(request.get("stage"))) return false;
        for (String field : List.of("taskId", "agentRunId", "workerLeaseId", "workerId", "workerEpoch")) {
            if (str(operation, field).isBlank() || !operation.get(field).equals(request.get(field))) return false;
        }
        return true;
    }

    static Map<String, Object> verified(Map<String, Object> operation, String stage, Map<String, Object> request,
                                        Map<String, Object> entry, WorkspaceContentSnapshot snapshot) {
        String path = str(entry, "path");
        if (!sameRequest(operation, stage, request, str(entry, "modelRequestId"))) return Map.of();
        if (!(request.get("toolCallSources") instanceof List<?> calls) || !(entry.get("toolOrdinal") instanceof Integer ordinal)
                || ordinal < 1 || ordinal > calls.size()) return Map.of();
        var call = map(calls.get(ordinal - 1));
        if (!"read_file".equals(call.get("toolName")) || str(call, "toolCallId").isBlank()
                || !call.get("toolCallId").equals(entry.get("toolCallId"))) return Map.of();

        WorkspaceContentSnapshot.File file = snapshot.files().get(path);
        Map<String, Object> receipt = map(entry, "fileReceipt");
        Map<String, Object> version = map(receipt, "fileVersion");
        if (file == null || !file.exists() || !path.equals(receipt.get("path"))
                || !str(entry, "id").equals(receipt.get("sourceOperationId")) || !Boolean.TRUE.equals(receipt.getOrDefault("contentRead", true))
                || !str(receipt, "readVersion").matches("file-read-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
                || !Boolean.TRUE.equals(version.get("exists")) || !file.sha256().equals(version.get("sha256"))
                || !(version.get("bytes") instanceof Integer size) || file.bytes() != size) return Map.of();
        try {
            if (!SourceRetrievalDiagnostics.canonicalDigest(obj("path", path)).equals(call.get("argumentsDigest"))) return Map.of();
            return obj("fileOperationId", entry.get("id"), "modelRequestId", entry.get("modelRequestId"),
                "sha256", file.sha256(), "receiptDigest", SourceRetrievalDiagnostics.canonicalDigest(entry));
        } catch (ApiException invalidReceipt) { return Map.of(); }
    }
}
