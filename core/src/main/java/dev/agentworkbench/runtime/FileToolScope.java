package dev.agentworkbench.runtime;

import dev.agentworkbench.AgentPermissions;
import java.nio.file.InvalidPathException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 模型可见的路径约束。具体调用仍由原会话权限和文件工具逐次核对。
 */
record FileToolScope(List<List<String>> layers, boolean exact) {
    static FileToolScope resolve(Map<String, Object> policy, String access, List<String> taskScope,
                                 Predicate<String> sensitive) {
        List<List<String>> all = new ArrayList<>(AgentPermissions.layers(policy, access));
        if (taskScope != null && !taskScope.isEmpty()) all.add(taskScope);
        var restrictions = all.stream().filter(layer -> !layer.contains("**") && !layer.contains("."))
            .distinct().toList();
        // 任一层仅含明确路径时，交集只能是该层的子集。目录与 glob 不能当作文件枚举。
        for (var layer : restrictions) {
            if (!layer.stream().allMatch(FileToolScope::literal)) continue;
            var paths = new ArrayList<String>();
            Map<String, Object> combined = Map.of(access + "ScopeLayers", restrictions);
            for (String path : layer) {
                try {
                    if (!sensitive.test(path) && AgentPermissions.permits(combined, access, path)) paths.add(path);
                } catch (InvalidPathException ignored) {
                    // 其他平台的文件名可能无法在当前文件系统上表示。
                }
            }
            return new FileToolScope(List.of(paths.stream().distinct().toList()), true);
        }
        return new FileToolScope(restrictions, false);
    }

    private static boolean literal(String path) {
        return !path.endsWith("/") && !path.contains("*") && !path.contains("?")
            && !path.contains("[") && !path.contains("{");
    }

    boolean empty() {
        return exact && layers.getFirst().isEmpty();
    }

    Map<String, Object> parameter() {
        String description = "项目相对路径，使用 / 分隔，不加工作目录前缀";
        if (exact && !empty()) return Map.of("type", "string", "description", description, "enum", layers.getFirst());
        return Map.of("type", "string", "description", description);
    }
}
