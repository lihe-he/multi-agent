package dev.agentworkbench;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;

/**
 * 按任务检查点比较文件，保留任务开始时已存在的本地改动作为原始内容。
 */
record CheckpointChange(String path, Map<String, Object> before, Map<String, Object> after) {
    static List<CheckpointChange> between(Map<String, Object> before, Map<String, Object> after) {
        var left = files(before);
        var right = files(after);
        var paths = new TreeSet<>(left.keySet());
        paths.addAll(right.keySet());
        List<CheckpointChange> result = new ArrayList<>();
        var absent = obj("exists", false, "state", "ABSENT");
        for (String path : paths) {
            var original = left.getOrDefault(path, absent);
            var current = right.getOrDefault(path, absent);
            if (!logical(original).equals(logical(current))) result.add(new CheckpointChange(path, original, current));
        }
        return result;
    }

    private static Map<String, Map<String, Object>> files(Map<String, Object> manifest) {
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        for (Map<String, Object> value : objects(manifest.get("files"))) {
            String path = str(value, "path");
            if (path.isBlank() || result.putIfAbsent(path, value) != null) throw new ApiException(409, "检查点文件路径缺失或重复");
        }
        return result;
    }

    private static List<Object> logical(Map<String, Object> value) {
        return List.of(bool(value, "exists", false), str(value, "state"), str(value, "sha256"), bool(value, "executable", false));
    }

    boolean archived() {
        var complete = Set.of("STORED", "ABSENT");
        return complete.contains(str(before, "state")) && complete.contains(str(after, "state"));
    }

    Map<String, Object> description() {
        return obj("path", path, "beforeExists", bool(before, "exists", false), "beforeSha256", str(before, "sha256"),
            "beforeExecutable", bool(before, "executable", false), "beforeBlob", str(before, "blob"),
            "afterExists", bool(after, "exists", false), "afterSha256", str(after, "sha256"),
            "afterExecutable", bool(after, "executable", false), "afterBlob", str(after, "blob"));
    }
}
