package dev.agentworkbench;

import dev.agentworkbench.runtime.WorkspaceContentSnapshot;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;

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
        var entries = FileReadReceipts.confirmed(runtime, workspace);
        if (entries.isEmpty()) return Map.of();
        Map<String, Map<String, Object>> sources = store.modelRequestSources(str(operation, "taskId"));
        Map<String, Object> reads = new LinkedHashMap<>();
        for (Map<String, Object> entry : entries) {
            String path = str(entry, "path");
            if (!required.contains(path) || reads.containsKey(path)) continue;
            Map<String, Object> source = sources.get(str(entry, "modelRequestId"));
            if (source == null) continue;
            var receipt = FileReadReceipts.verified(operation, "review", map(source, "request"), entry, snapshot);
            if (!receipt.isEmpty()) reads.put(path, receipt);
        }
        return reads;
    }
}
