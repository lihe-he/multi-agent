package dev.agentworkbench;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import static dev.agentworkbench.Json.*;

/**
 * 同一条私有管道的回执采用核心首次登记的时间。只有双方独立核过的父子关系才能换算，进程句柄始终使用本 JVM 的时间。
 */
public final class WorkerProcessClock {
    private final String startedAt;
    private final Map<String, Object> linuxBirth;
    private final long offsetSeconds;

    private WorkerProcessClock(String startedAt, Map<String, Object> linuxBirth, long offsetSeconds) {
        this.startedAt = startedAt;
        this.linuxBirth = Map.copyOf(linuxBirth);
        this.offsetSeconds = offsetSeconds;
    }

    public static WorkerProcessClock local() {
        return new WorkerProcessClock(birth(ProcessHandle.current()), Map.of(), 0);
    }

    public static Map<String, Object> observeChild(ProcessHandle worker) {
        return observe(worker, ProcessHandle.current());
    }

    public static WorkerProcessClock forCurrentWorker(Map<String, Object> identity) {
        ProcessHandle worker = ProcessHandle.current();
        return bind(observe(worker, worker.parent().orElseThrow()), identity);
    }

    static Map<String, Object> observe(ProcessHandle worker, ProcessHandle core) {
        String startedAt = birth(worker);
        Map<String, Object> identity = obj("pid", worker.pid(), "processStartedAt", startedAt, "corePid", core.pid(), "coreStartedAt", birth(core));
        if (LinuxProcessBirth.LINUX) identity.put("linuxBirth", LinuxProcessBirth.capture(worker.pid(), startedAt));
        return identity;
    }

    /**
     * HELLO 和 BIND 分别核对实际 PID、父 PID、启动 tick 和两个进程的时间差。缺失证据时拒绝跨基准绑定。
     */
    static WorkerProcessClock bind(Map<String, Object> local, Map<String, Object> peer) {
        long pid = pid(local, "pid");
        String own = str(local, "processStartedAt"), target = str(peer, "processStartedAt");
        if (pid != pid(peer, "pid") || pid(local, "corePid") != pid(peer, "corePid") || own.isBlank() || target.isBlank()) {
            throw new IllegalArgumentException("Worker 与实际父子进程不一致");
        }
        if (!LinuxProcessBirth.LINUX) {
            if (!own.equals(target) || peer.containsKey("linuxBirth")) throw new IllegalArgumentException("Worker 出生时间与实际句柄不一致");
            return new WorkerProcessClock(target, Map.of(), 0);
        }
        Map<String, Object> proof = map(peer, "linuxBirth");
        if (proof.isEmpty() || LinuxProcessBirth.compare(pid, target, proof, own, map(local, "linuxBirth")) != LinuxProcessBirth.Match.ORIGINAL) {
            throw new IllegalArgumentException("Worker 缺少一致的 Linux 进程出生证据");
        }
        Duration delta = Duration.between(Instant.parse(own), Instant.parse(target));
        WorkerProcessClock clock = new WorkerProcessClock(target, proof, delta.getSeconds());
        String parent = str(local, "coreStartedAt");
        if (delta.getNano() != 0 || parent.isBlank() || !clock.convert(parent).equals(str(peer, "coreStartedAt"))) {
            throw new IllegalArgumentException("Worker 与核心的启动基准不一致");
        }
        return clock;
    }

    private static String birth(ProcessHandle handle) {
        return handle.info().startInstant().map(Instant::toString).orElse("");
    }

    private static long pid(Map<String, Object> identity, String field) {
        Object value = identity.get(field);
        if ((value instanceof Integer || value instanceof Long) && ((Number) value).longValue() > 0) return ((Number) value).longValue();
        throw new IllegalArgumentException("缺少实际进程编号");
    }

    public String startedAt() { return startedAt; }

    public void requireExecutor(Map<String, Object> identity) {
        if (pid(identity, "executorPid") != ProcessHandle.current().pid() || startedAt.isBlank() || !startedAt.equals(str(identity, "processStartedAt"))
                || !Objects.equals(identity.get("linuxBirth"), linuxBirth.isEmpty() ? null : linuxBirth)) {
            throw new IllegalArgumentException("写入锁不属于当前实际 Worker 进程");
        }
    }

    Map<String, Object> report(Map<String, Object> facts) {
        if (offsetSeconds == 0) return facts;
        Map<String, Object> result = new LinkedHashMap<>(facts);
        if (facts.containsKey("processStartedAt")) result.put("processStartedAt", convert(str(facts, "processStartedAt")));
        if (facts.containsKey("observedFromStartedAt")) result.put("observedFromStartedAt", convert(str(facts, "observedFromStartedAt")));
        return result;
    }

    private String convert(String time) {
        if (time.isBlank()) return time;
        return Instant.parse(time).plusSeconds(offsetSeconds).toString();
    }
}
