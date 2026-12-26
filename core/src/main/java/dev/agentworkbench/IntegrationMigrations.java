package dev.agentworkbench;

import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.RepositoryIntegrationConflicts.warningLimit;

/**
 * 比较默认 db/migration 目录中的版本化 SQL 脚本，各模块独立核对。
 */
final class IntegrationMigrations {
    private static final Pattern VERSION = Pattern.compile("[0-9]+(?:[._][0-9]+)*");
    private static final int MAX_SCRIPTS = 64;
    private static final long STRUCTURE_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(8);

    private IntegrationMigrations() {}

    private record Version(String directory, String number) {}

    static int inspect(WorkspaceRuntime runtime, String source, Map<String, Map<String, Object>> changes,
            Map<String, byte[]> projected, List<Map<String, Object>> warnings, List<Map<String, Object>> issues) {
        Map<String, Version> selected = new LinkedHashMap<>();
        Set<String> directories = new TreeSet<>();
        for (String path : changes.keySet()) {
            if (!path.endsWith(".sql") || !path.contains("/")) continue;
            String directory = path.substring(0, path.lastIndexOf('/'));
            if (!directory.equals("db/migration") && !directory.endsWith("/db/migration")) continue;
            Version version = version(path);
            if (version == null) {
                issues.add(obj("path", path, "status", "UNSUPPORTED_FORMAT", "reason", "仅核对 V数字版本__说明.sql 形式的迁移脚本"));
                continue;
            }
            directories.add(directory);
            selected.put(path, version);
        }
        if (selected.isEmpty()) return 0;
        List<String> current;
        try {
            current = runtime.integrationSqlFiles(source, directories);
        } catch (RuntimeException exception) {
            issues.add(obj("path", selected.keySet().iterator().next(), "status", "READ_FAILED",
                "reason", "无法完整核对目标迁移文件清单，目录不可读或脚本超过 4096 项"));
            return 0;
        }
        Map<Version, String> byVersion = new HashMap<>();
        for (String path : current) {
            if (changes.containsKey(path)) continue;
            Version version = version(path);
            if (version != null) byVersion.putIfAbsent(version, path);
        }
        Set<Version> reported = new HashSet<>();
        int checked = 0;
        int scripts = 0;
        long started = System.nanoTime();
        boolean exhausted = false;
        for (var entry : selected.entrySet()) {
            String path = entry.getKey();
            Version version = entry.getValue();
            Map<String, Object> change = changes.get(path);
            boolean exists = bool(change, "afterExists", false);
            String resource = version.directory() + " · V" + version.number();
            if (bool(change, "beforeExists", false) && (!exists || !str(change, "beforeSha256").equals(str(change, "afterSha256")))) {
                if (warningLimit(path, warnings, issues)) break;
                warnings.add(obj("kind", exists ? "SQL_MIGRATION_REWRITTEN" : "SQL_MIGRATION_REMOVED",
                    "path", path, "resource", resource, "beforeSha256", str(change, "beforeSha256"), "afterSha256", str(change, "afterSha256"),
                    "reason", path + (exists ? " 已修改，请核对已执行环境的迁移校验和" : " 已移除，请核对已执行环境的迁移记录")));
            }
            if (!exists) {
                checked++;
                continue;
            }
            String other = byVersion.putIfAbsent(version, path);
            if (other != null && reported.add(version)) {
                if (warningLimit(path, warnings, issues)) break;
                warnings.add(obj("kind", "SQL_MIGRATION_VERSION_CONFLICT", "path", path, "conflictingPath", other,
                    "resource", resource, "reason", path + " 与 " + other + " 使用同一迁移版本，请协调执行顺序"));
            }
            // 结构核对达到上限后，仍核对其余迁移文件的版本冲突和改写。
            if (exhausted) continue;
            if (++scripts > MAX_SCRIPTS || System.nanoTime() - started >= STRUCTURE_BUDGET_NANOS || Thread.currentThread().isInterrupted()) {
                String reason = scripts > MAX_SCRIPTS ? "单次最多核对 64 个迁移脚本的表结构" : "本批表结构核对时间已用尽或被中断";
                issues.add(obj("path", path, "status", "LIMIT", "reason", reason));
                exhausted = true;
                continue;
            }
            if (SqlMigrationContract.inspect(runtime, change, projected.get(path), warnings, issues)) checked++;
        }
        return checked;
    }

    private static Version version(String path) {
        int slash = path.lastIndexOf('/');
        String name = path.substring(slash + 1);
        int separator = name.indexOf("__");
        if (!name.startsWith("V") || separator < 2 || separator > 129 || separator + 2 >= name.length() - 4) return null;
        String raw = name.substring(1, separator);
        if (!VERSION.matcher(raw).matches()) return null;
        List<String> parts = new ArrayList<>();
        for (String part : raw.split("[._]")) parts.add(new BigInteger(part).toString());
        while (parts.size() > 1 && parts.getLast().equals("0")) parts.removeLast();
        return new Version(path.substring(0, slash), String.join(".", parts));
    }
}
