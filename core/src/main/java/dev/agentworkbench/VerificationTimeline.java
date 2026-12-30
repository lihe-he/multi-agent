package dev.agentworkbench;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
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
    private final String baselineVersion;
    private final List<String> commands;
    private final Set<String> withdrawn;
    private final Set<String> duplicates = new HashSet<>();
    private final List<Entry> reports = new ArrayList<>();
    private final List<Entry> baselines = new ArrayList<>();
    private final List<Entry> checks = new ArrayList<>();

    VerificationTimeline(Map<String, Object> task) {
        taskId = str(task, "id");
        baselineVersion = str(task, "baselineVersion");
        commands = strings(map(task, "contract").get("commands"));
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

    /**
     * 已分别核实归属的任务历史可跨执行对照，同一执行的派发和写入租约仍须一致。
     */
    static boolean comparableExecutions(Map<String, Object> first, Map<String, Object> second) {
        for (String field : List.of("taskExecutionId", "dispatchActionId")) {
            if (!(first.get(field) instanceof String left) || left.isBlank()
                || !(second.get(field) instanceof String right) || right.isBlank()) return false;
        }
        if (first.get("taskExecutionId").equals(second.get("taskExecutionId"))) {
            return sameExecution(first, second);
        }
        return !first.get("dispatchActionId").equals(second.get("dispatchActionId"));
    }

    static boolean sameRecordedEnvironment(Map<String, Object> first, Map<String, Object> second) {
        for (String field : List.of("executionNodeId", "repositoryBindingId")) {
            if (!(first.get(field) instanceof String value) || value.isBlank() || !value.equals(second.get(field))) return false;
        }
        if (!(first.get("bindingVersion") instanceof Integer version) || version <= 0
            || !first.get("bindingVersion").equals(second.get("bindingVersion"))) return false;
        var environment = map(first, "environment");
        return environment.keySet().equals(Set.of("os", "osVersion", "arch", "java", "workspace"))
            && environment.values().stream().allMatch(value -> value instanceof String text && !text.isBlank())
            && environment.equals(map(second, "environment"));
    }

    void report(Map<String, Object> item, Map<String, Object> operation, boolean original) {
        reports.add(entry(item, operation, original));
    }

    void check(Map<String, Object> item, Map<String, Object> operation, boolean original) {
        boolean consistent = item.get("exitCode") instanceof Integer code && (code == 0
            ? "PASSED".equals(item.get("status")) : "FAILED".equals(item.get("status")));
        var receipt = entry(item, operation, original && consistent);
        if ("BASELINE".equals(item.get("kind"))) baselines.add(receipt);
        else checks.add(receipt);
    }

    private Entry entry(Map<String, Object> item, Map<String, Object> operation, boolean original) {
        String id = str(item, "id");
        int position = reports.size() + baselines.size() + checks.size();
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
        return obj("schemaVersion", 1, "taskId", taskId, "reports", reports.stream().map(this::describe).toList(),
            "comparisons", checks.stream().map(this::compare).toList());
    }

    /**
     * 同一命令可能在完成约定中重复。所有对应的基线回执都可核实时才比较，避免只取最后一次成功。
     */
    private Map<String, Object> compare(Entry check) {
        var item = check.item();
        String command = str(item, "command");
        var result = obj("evidenceId", item.get("id"), "command", command, "version", item.get("version"),
            "baselineVersion", baselineVersion, "baselineEvidenceIds", List.of(), "environmentChanges", List.of(), "result", "UNKNOWN");
        if (!comparable(check) || !commands.contains(command) || command.isBlank()) return result;
        var matches = baselines.stream().filter(entry -> command.equals(entry.item().get("command"))).toList();
        if (matches.isEmpty()) {
            result.put("result", "BASELINE_MISSING");
            return result;
        }
        if (baselineVersion.isBlank() || matches.size() != Collections.frequency(commands, command)) return result;
        var changes = new LinkedHashSet<String>();
        for (var entry : matches) {
            var baseline = entry.item();
            if (!comparable(entry) || !baselineVersion.equals(baseline.get("version")) || !comparableExecutions(baseline, item)
                || !"BEFORE".equals(timing(check, entry))) return result;
            for (String field : List.of("executionNodeId", "repositoryBindingId", "bindingVersion")) {
                if (!baseline.get(field).equals(item.get(field))) changes.add(field);
            }
            var before = map(baseline, "environment");
            var after = map(item, "environment");
            for (String field : before.keySet()) {
                if (!before.get(field).equals(after.get(field))) changes.add(field);
            }
        }
        result.put("baselineEvidenceIds", matches.stream().map(entry -> entry.item().get("id")).toList());
        result.put("environmentChanges", List.copyOf(changes));
        result.put("result", changes.isEmpty() ? outcome(item, matches) : "ENVIRONMENT_CHANGED");
        return result;
    }

    private boolean comparable(Entry entry) {
        var item = entry.item();
        if (!"BOUND".equals(entry.state()) || str(item, "version").isBlank() || !item.get("version").equals(item.get("resultVersion"))
            || num(item, "exitCode", -1) < 0 || !(item.get("output") instanceof String)
            || !(item.get("bindingVersion") instanceof Integer version) || version <= 0) return false;
        for (String field : List.of("executionNodeId", "repositoryBindingId")) {
            if (!(item.get(field) instanceof String value) || value.isBlank()) return false;
        }
        var environment = map(item, "environment");
        return environment.keySet().equals(Set.of("os", "osVersion", "arch", "java", "workspace"))
            && environment.values().stream().allMatch(value -> value instanceof String text && !text.isBlank());
    }

    /**
     * 记录中的平台信息只覆盖部分运行环境，不能仅凭退出码推断具体根因。
     */
    private String outcome(Map<String, Object> item, List<Entry> matches) {
        long failures = matches.stream().filter(entry -> "FAILED".equals(entry.item().get("status"))).count();
        if (failures > 0 && failures < matches.size()) return "BASELINE_UNSTABLE";
        boolean passed = "PASSED".equals(item.get("status"));
        if (baselineVersion.equals(item.get("version")) && passed != (failures == 0)) return "SUSPECTED_FLAKY";
        if (passed) return failures == 0 ? "BOTH_PASSED" : "PASSED_AFTER_FAILURE";
        if (failures == 0) return "POSSIBLE_REGRESSION";
        boolean same = matches.stream().allMatch(entry -> item.get("exitCode").equals(entry.item().get("exitCode"))
            && item.get("output").equals(entry.item().get("output")));
        if (!same) return "DIFFERENT_FAILURE";
        return str(item, "output").isBlank() ? "UNKNOWN" : "REPEATED_FAILURE";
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
