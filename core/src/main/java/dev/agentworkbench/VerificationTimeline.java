package dev.agentworkbench;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static dev.agentworkbench.Json.*;

/**
 * 按任务证据追加顺序和原操作时间核对平台检查，保留每次执行的结果。
 */
final class VerificationTimeline {
    private record Entry(Map<String, Object> item, int position, String state, Instant recorded, Instant acknowledged) { }

    private final String taskId;
    private final Set<String> withdrawn;
    private final Set<String> duplicates = new HashSet<>();
    private final List<Entry> reports = new ArrayList<>();
    private final List<Entry> checks = new ArrayList<>();

    VerificationTimeline(Map<String, Object> task) {
        taskId = str(task, "id");
        withdrawn = new HashSet<>(strings(task.get("invalidatedEvidence")));
        Set<String> seen = new HashSet<>();
        for (Object raw : objects(task.get("evidence"))) {
            String id = str(map(raw), "id");
            if (!seen.add(id)) duplicates.add(id);
        }
    }

    static boolean sameExecution(Map<String, Object> item, Map<String, Object> other) {
        if (other == null) return false;
        for (String field : List.of("taskExecutionId", "dispatchActionId")) {
            if (!(item.get(field) instanceof String id) || id.isBlank() || !id.equals(other.get(field))) return false;
        }
        return sameWriteLease(item, other);
    }

    static boolean sameWriteLease(Map<String, Object> item, Map<String, Object> other) {
        // 早期根执行可没有现场写入租约。只要任一原件记载过租约，就必须一致。
        String field = "workspaceWriteLeaseId";
        if (!item.containsKey(field) && !other.containsKey(field)) return true;
        return item.get(field) instanceof String id && !id.isBlank() && id.equals(other.get(field));
    }

    void report(Map<String, Object> item, Map<String, Object> operation, boolean original) {
        reports.add(entry(item, operation, original));
    }

    void check(Map<String, Object> item, Map<String, Object> operation, boolean original) {
        boolean consistent = item.get("exitCode") instanceof Integer code && (code == 0
            ? "PASSED".equals(item.get("status")) : "FAILED".equals(item.get("status")));
        checks.add(entry(item, operation, original && consistent));
    }

    private Entry entry(Map<String, Object> item, Map<String, Object> operation, boolean original) {
        String id = str(item, "id");
        int position = reports.size() + checks.size();
        if (withdrawn.contains(id)) return new Entry(item, position, "INVALIDATED", null, null);
        if (original && !id.isBlank() && !duplicates.contains(id) && !bool(item, "handoffRestricted", false)) {
            try {
                Instant start = Instant.parse(str(operation, "createdAt"));
                Instant recorded = Instant.parse(str(item, "createdAt"));
                Instant acknowledged = Instant.parse(str(operation, "updatedAt"));
                if (!start.isAfter(recorded) && !recorded.isAfter(acknowledged)) {
                    return new Entry(item, position, "BOUND", recorded, acknowledged);
                }
            } catch (DateTimeParseException missingTime) {
                // 历史记录可能缺少时间，不能据此推断先后。
            }
        }
        return new Entry(item, position, "UNKNOWN", null, null);
    }

    Map<String, Object> snapshot() {
        return obj("schemaVersion", 1, "taskId", taskId, "reports", reports.stream().map(this::describe).toList());
    }

    private Map<String, Object> describe(Entry report) {
        var item = report.item();
        List<Map<String, Object>> receipts = new ArrayList<>();
        if ("BOUND".equals(report.state())) {
            for (Entry check : checks) {
                var command = check.item();
                if (!sameExecution(item, command) || !item.get("version").equals(command.get("version"))) continue;
                String timing = timing(report, check);
                var receipt = obj("evidenceId", command.get("id"), "command", command.get("command"), "timing", timing);
                if ("BEFORE".equals(timing) || "AFTER".equals(timing)) {
                    receipt.put("status", command.get("status"));
                    receipt.put("checkedAt", command.get("createdAt"));
                    receipt.put("acknowledgedAt", check.acknowledged().toString());
                }
                receipts.add(receipt);
            }
        }
        return obj("evidenceId", item.get("id"), "stage", item.get("stage"), "version", item.get("version"),
            "reportedAt", item.get("createdAt"), "state", report.state(), "checks", receipts);
    }

    private String timing(Entry report, Entry check) {
        if (!"BOUND".equals(check.state())) return check.state();
        if (check.position() < report.position() && check.acknowledged().isBefore(report.recorded())) return "BEFORE";
        if (check.position() > report.position() && check.recorded().isAfter(report.recorded())) return "AFTER";
        return "UNKNOWN";
    }
}
