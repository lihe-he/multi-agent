package dev.agentworkbench;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import static dev.agentworkbench.Json.*;

/**
 * 首次检查和两次修复后的检查均无进展时，给出一次新的核对方案。只引用原证据，执行仍由用户决定。
 */
final class RepairReplan {
    private RepairReplan() { }

    static Map<String, Object> propose(Map<String, Object> task, String trigger, Predicate<Map<String, Object>> original) {
        if (task.containsKey("repairReplan") || task.containsKey("integrationValidation") || num(task, "repairRounds", 0) != 2) return Map.of();
        String version = str(task, "version");
        List<String> commands = strings(map(task, "contract").get("commands"));
        boolean review = "review".equals(trigger);
        if (commands.isEmpty() || version.isBlank() || (!review && !"verify".equals(trigger))) return Map.of();
        var conclusion = map(task, review ? "review" : "verification");
        String expected = review ? "CHANGES_REQUESTED" : "FAILED";
        if (!version.equals(conclusion.get("version")) || !expected.equals(conclusion.get("status"))) return Map.of();

        // 每轮必须按原约定跑完全部命令。独立审查被拒时，还要逐轮核对通过的验证和原审查答复。
        int checks = commands.size() + (review ? 1 : 0);
        if (!(task.get("evidence") instanceof List<?> evidence)) return Map.of();
        int start = evidence.size() - (3 * checks + 2);
        if (start < 0) return Map.of();
        var unavailable = new HashSet<>(strings(task.get("invalidatedEvidence")));
        for (int i = 0; i < start; i++) unavailable.add(str(map(evidence.get(i)), "id"));
        var sequence = evidence.subList(start, evidence.size()).stream().map(Json::map).toList();
        for (var item : sequence) {
            String id = str(item, "id");
            if (id.isBlank() || !unavailable.add(id) || bool(item, "handoffRestricted", false)
                    || !version.equals(item.get("version")) || !VerificationTimeline.sameExecution(task, item)) return Map.of();
            if (!"AGENT".equals(item.get("kind")) && !version.equals(item.get("resultVersion"))) return Map.of();
        }

        var first = sequence.subList(0, checks);
        int failure = firstFailure(first, commands, review);
        if (failure < 0) return Map.of();
        if (review && !str(conclusion, "output").equals(first.getLast().get("output"))) return Map.of();
        List<String> failures = new ArrayList<>();
        failures.add(str(first.get(failure), "id"));
        for (int round = 1; round <= 2; round++) {
            int offset = round * (checks + 1);
            var repair = sequence.get(offset - 1);
            if (!"AGENT".equals(repair.get("kind")) || !("repair-" + round).equals(repair.get("stage"))
                    || !version.equals(repair.get("inputVersion"))) return Map.of();
            for (int index = 0; index < checks; index++) {
                if (!sameResult(first.get(index), sequence.get(offset + index))) return Map.of();
            }
            failures.add(str(sequence.get(offset + failure), "id"));
        }
        if (!sequence.stream().allMatch(original)) return Map.of();
        return obj("schemaVersion", 1, "taskId", task.get("id"), "taskExecutionId", task.get("taskExecutionId"),
            "version", version, "trigger", trigger, "createdAt", now(), "failureEvidenceIds", failures,
            "steps", review ? List.of("对照完成约定，逐项检查审查意见和答复格式。", "为第一个阻断项补充可复核的文件位置和验证依据。", "取得新依据后再独立审查，仍无法推进时记录停止原因。")
                : List.of("对照基线与三次验证，先定位相同的失败断言或环境错误。", "保留必要检查，选取能区分代码与环境问题的最小样例。", "取得新证据后再验证，仍无法推进时记录停止原因。"));
    }

    private static int firstFailure(List<Map<String, Object>> results, List<String> commands, boolean review) {
        int failure = -1;
        for (int index = 0; index < commands.size(); index++) {
            var item = results.get(index);
            if (!"VERIFICATION".equals(item.get("kind")) || commands.get(index).isBlank() || !commands.get(index).equals(item.get("command"))
                    || !(item.get("exitCode") instanceof Integer code) || map(item, "environment").isEmpty()) return -1;
            if (code != 0) {
                if (review || !"FAILED".equals(item.get("status"))) return -1;
                if (failure == -1) failure = index;
            } else if (!"PASSED".equals(item.get("status"))) return -1;
        }
        if (review && "REVIEW".equals(results.getLast().get("kind"))) return commands.size();
        return failure;
    }

    private static boolean sameResult(Map<String, Object> previous, Map<String, Object> current) {
        for (String key : List.of("kind", "stage", "command", "exitCode", "status", "environment", "output")) {
            if (!Objects.equals(previous.get(key), current.get(key))) return false;
        }
        return previous.get("output") instanceof String;
    }
}
