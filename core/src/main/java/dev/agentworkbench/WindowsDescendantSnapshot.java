package dev.agentworkbench;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * 只在一份新鲜详细快照内选择原父进程的后代，不读取句柄或授予停止权限。
 */
final class WindowsDescendantSnapshot {
    static final int MAXIMUM_DESCENDANTS = 32768;
    private static final long WINDOWS_EPOCH_MILLISECONDS = 11644473600000L;

    private WindowsDescendantSnapshot() { }

    /**
     * 相关链无法核验时抛出以触发原枚举回退；旧父 PID 复用的分支直接排除。
     */
    static List<WindowsProcessSnapshot.ProcessDetails> select(Map<Long, WindowsProcessSnapshot.ProcessDetails> snapshot, long rootPid, String rootBirth) {
        Map<Long, WindowsProcessSnapshot.ProcessDetails> rows = Map.copyOf(snapshot);
        WindowsProcessSnapshot.ProcessDetails root = rows.get(rootPid);
        if (root == null || rootBirth.isBlank() || !rootBirth.equals(root.birth())) throw new IllegalArgumentException("原父进程不在详细快照中或出生时间不符");
        Map<Long, List<WindowsProcessSnapshot.ProcessDetails>> children = new HashMap<>();
        for (var entry : rows.entrySet()) {
            var process = entry.getValue();
            if (entry.getKey().longValue() != process.pid() || process.pid() <= 0 || process.pid() > 0xffffffffL
                    || process.parentPid() < 0 || process.parentPid() > 0xffffffffL || process.createTimeTicks() < 0)
                throw new IllegalArgumentException("详细进程快照包含无效身份字段");
            children.computeIfAbsent(process.parentPid(), ignored -> new ArrayList<>()).add(process);
        }
        requireBirth(root);
        var ancestry = new HashSet<Long>();
        for (var ancestor = root; ancestor != null; ancestor = rows.get(ancestor.parentPid())) {
            if (!ancestry.add(ancestor.pid())) throw new IllegalArgumentException("原父进程相关链出现 PID 环");
        }
        ArrayDeque<WindowsProcessSnapshot.ProcessDetails> pending = new ArrayDeque<>();
        var visited = new HashSet<Long>();
        Map<Long, Integer> depth = new HashMap<>();
        List<WindowsProcessSnapshot.ProcessDetails> selected = new ArrayList<>();
        pending.add(root); visited.add(rootPid); depth.put(rootPid, 0);
        while (!pending.isEmpty()) {
            var parent = pending.removeFirst();
            for (var child : children.getOrDefault(parent.pid(), List.of())) {
                if (visited.contains(child.pid())) throw new IllegalArgumentException("原父进程相关链出现 PID 环");
                requireBirth(child);
                if (child.createTimeTicks() < parent.createTimeTicks()) continue;
                if (selected.size() >= MAXIMUM_DESCENDANTS) throw new IllegalArgumentException("原父进程后代超过有界快照上限");
                visited.add(child.pid()); depth.put(child.pid(), depth.get(parent.pid()) + 1);
                selected.add(child); pending.addLast(child);
            }
        }
        selected.sort(Comparator.comparingLong(WindowsProcessSnapshot.ProcessDetails::createTimeTicks)
            .thenComparingInt(process -> depth.get(process.pid())).thenComparingLong(WindowsProcessSnapshot.ProcessDetails::pid));
        return List.copyOf(selected);
    }

    private static void requireBirth(WindowsProcessSnapshot.ProcessDetails process) {
        if (process.birth() == null || process.birth().isBlank() || process.createTimeTicks() <= 0
                || !process.birth().equals(Instant.ofEpochMilli(process.createTimeTicks() / 10000 - WINDOWS_EPOCH_MILLISECONDS).toString()))
            throw new IllegalArgumentException("原父进程相关链缺少可核验出生时间");
    }
}
