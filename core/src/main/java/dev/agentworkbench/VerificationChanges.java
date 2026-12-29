package dev.agentworkbench;

import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.strings;

/**
 * 检查脚本和断言的对照来自任务基线与审查前的归档。普通文件差异可能使用不同的 Git 基线。
 */
record VerificationChanges(Map<String, Object> report, List<Map<String, Object>> excerpts) {
    private static final Set<String> BUILD = Set.of("package.json", "pom.xml", "build.gradle", "build.gradle.kts",
        "settings.gradle", "settings.gradle.kts", "gradlew", "gradlew.bat", "mvnw", "mvnw.cmd", "makefile", "cmakelists.txt",
        "build.xml", "build.sh", "build.ps1", "build.bat", "cargo.toml", "pyproject.toml", "tox.ini", "setup.cfg", "setup.py");
    private static final Set<String> CONFIG = Set.of("pytest.ini", "conftest.py", "tsconfig.json", "phpunit.xml",
        "junit-platform.properties", ".coveragerc", ".eslintignore", ".nycrc", "rustfmt.toml", "checkstyle.xml", ".gitlab-ci.yml");
    private static final Pattern CONFIG_NAME = Pattern.compile("(jest|vitest|playwright|cypress|karma|babel|eslint|vite|webpack|nyc)\\.config\\..+|\\.(eslintrc|mocharc|nycrc)(\\..+)?");
    private static final Pattern TEST_NAME = Pattern.compile("(test|spec|check|verify)([._-].+)?|.+[._-](test|spec|tests|specs)([._-].+)?");
    private static final Pattern TEST_CLASS = Pattern.compile(".*(Tests?|Spec|IT|TestCase)\\.[^.]+|Test[A-Z].*\\.[^.]+");
    private static final Pattern ASSERTION = Pattern.compile("\\b(?:assert\\s|require\\.[A-Z]|(?:assert(?:[A-Z]\\w*|_\\w+)?|expect|should|fail|CHECK|REQUIRE|(?:ASSERT|EXPECT)(?:_\\w+)?)\\s*[.(!])");
    private static final Pattern ARGUMENT = Pattern.compile("\"([^\"]+)\"|'([^']+)'|[^\\s\"'=;&|()<>]+");
    private static final Set<String> REVIEW_FIELDS = Set.of("path", "preserved", "reason", "evidence");

    static VerificationChanges inspect(WorkspaceRuntime runtime, CheckpointLedger checkpoints, Map<String, Object> task,
                                       String reviewCheckpointId, String executionId, String version) {
        if (!task.containsKey("verificationBaselineCheckpointId") || task.containsKey("integrationValidation")) {
            return new VerificationChanges(Map.of(), List.of());
        }
        if (executionId.isBlank()) throw new ApiException(409, "验收检查缺少对应的审查执行编号");
        String baselineId = str(task, "verificationBaselineCheckpointId");
        var before = checkpoints.stageManifest(task, baselineId, "baseline", str(task, "baselineVersion"), "");
        var after = checkpoints.stageManifest(task, reviewCheckpointId, "review", version, executionId);
        var commands = strings(map(task, "contract").get("commands"));
        return compare(runtime, commands, before, after);
    }

    static VerificationChanges compare(WorkspaceRuntime runtime, List<String> commands, Map<String, Object> before, Map<String, Object> after) {
        Set<String> arguments = commandPaths(commands);
        List<Map<String, Object>> files = new ArrayList<>();
        List<Map<String, Object>> excerpts = new ArrayList<>();
        int unscanned = 0;
        for (var change : CheckpointChange.between(before, after)) {
            var facts = change.description();
            boolean sameBytes = facts.get("beforeSha256").equals(facts.get("afterSha256"));
            if (sameBytes && facts.get("beforeExecutable").equals(facts.get("afterExecutable"))) continue;
            var reasons = reasons(change.path(), arguments);
            var file = change.archived() ? RepositoryIntegrationFiles.preview(runtime, str(after, "id"), facts) : Map.<String, Object>of();
            var original = map(file, "before");
            var current = map(file, "after");
            boolean readable = textOrMissing(original) && textOrMissing(current);
            if (!readable) unscanned++;
            if (readable && !sameBytes) {
                var removed = assertions(str(original, "text"));
                var added = assertions(str(current, "text"));
                if (!removed.equals(added)) {
                    reasons.add("ASSERTION");
                    int deletions = difference(removed, added, change.path(), "REMOVE", excerpts);
                    int additions = difference(added, removed, change.path(), "ADD", excerpts);
                    facts.put("removedAssertions", deletions);
                    facts.put("addedAssertions", additions);
                }
            }
            if (reasons.isEmpty()) continue;
            facts.remove("beforeBlob");
            facts.remove("afterBlob");
            facts.put("reasons", reasons);
            facts.put("textCompared", readable);
            files.add(facts);
        }
        var report = obj("schemaVersion", 1, "baselineCheckpointId", before.get("id"), "baselineVersion", before.get("version"),
            "reviewCheckpointId", after.get("id"), "version", after.get("version"), "unscannedFiles", unscanned, "files", files);
        return new VerificationChanges(report, excerpts);
    }

    private static boolean textOrMissing(Map<String, Object> content) {
        return Set.of("UTF8_TEXT", "ABSENT").contains(str(content, "format"));
    }

    /**
     * 仅匹配命令中的路径字面量，不能执行或展开任意 Shell 表达式。
     */
    private static Set<String> commandPaths(List<String> commands) {
        Set<String> paths = new HashSet<>();
        for (String command : commands) {
            var args = ARGUMENT.matcher(command);
            while (args.find()) {
                String path = args.group();
                if (args.group(1) != null || args.group(2) != null) path = path.substring(1, path.length() - 1);
                path = path.replace('\\', '/');
                while (path.startsWith("./")) path = path.substring(2);
                paths.add(path.toLowerCase(Locale.ROOT));
            }
        }
        return paths;
    }

    private static List<String> reasons(String path, Set<String> arguments) {
        List<String> reasons = new ArrayList<>();
        String normalized = path.toLowerCase(Locale.ROOT);
        String name = path.substring(path.lastIndexOf('/') + 1);
        String lower = name.toLowerCase(Locale.ROOT);
        String directory = "/" + normalized;
        if (arguments.contains(normalized)) reasons.add("COMMAND");
        if (directory.contains("/test/") || directory.contains("/tests/") || directory.contains("/__tests__/")
            || directory.contains("/spec/") || TEST_NAME.matcher(lower).matches() || TEST_CLASS.matcher(name).matches()) reasons.add("TEST");
        if (BUILD.contains(lower) || lower.endsWith(".csproj") || lower.endsWith(".targets")) reasons.add("BUILD");
        if (CONFIG.contains(lower) || CONFIG_NAME.matcher(lower).matches() || directory.contains("/.github/workflows/")) reasons.add("CONFIG");
        return reasons;
    }

    private static Map<String, Integer> assertions(String text) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String line : text.lines().toList()) {
            if (ASSERTION.matcher(line).find()) counts.merge(line.strip(), 1, Integer::sum);
        }
        return counts;
    }

    /**
     * 同一断言重复出现时按次数核对，行号移动不算移除。片段只供模型定位，数量按完整文本计算。
     */
    private static int difference(Map<String, Integer> left, Map<String, Integer> right, String path, String kind,
                                  List<Map<String, Object>> excerpts) {
        int total = 0;
        for (var entry : left.entrySet()) {
            String line = entry.getKey();
            int count = entry.getValue() - right.getOrDefault(line, 0);
            if (count <= 0) continue;
            total += count;
            if (excerpts.size() < 40) {
                int end = line.offsetByCodePoints(0, Math.min(300, line.codePointCount(0, line.length())));
                excerpts.add(obj("path", path, "kind", kind, "count", count, "text", line.substring(0, end), "truncated", end < line.length()));
            }
        }
        return total;
    }

    boolean required() {
        return !objects(report.get("files")).isEmpty();
    }

    boolean approved(Map<String, Object> review) {
        if (!required()) return !review.containsKey("checkReviews");
        if (!(review.get("checkReviews") instanceof List<?> decisions)) return false;
        var remaining = new HashSet<String>();
        for (var file : objects(report.get("files"))) remaining.add(str(file, "path"));
        for (Object value : decisions) {
            if (!(value instanceof Map<?, ?> decision) || !REVIEW_FIELDS.equals(decision.keySet())
                || !Boolean.TRUE.equals(decision.get("preserved")) || !remaining.remove(decision.get("path"))
                || !(decision.get("reason") instanceof String reason) || reason.isBlank()
                || !(decision.get("evidence") instanceof String evidence) || evidence.isBlank()) return false;
        }
        return remaining.isEmpty();
    }
}
