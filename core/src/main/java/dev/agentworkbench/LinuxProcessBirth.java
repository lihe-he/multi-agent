package dev.agentworkbench;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import static dev.agentworkbench.Json.*;

/**
 * Linux 的启动 tick 属于本次开机。OpenJDK 在各 JVM 内缓存整秒启动基准，两个 JVM 可能给同一 tick 标出不同的 UTC 时间。
 */
final class LinuxProcessBirth {
    static final boolean LINUX = "Linux".equals(System.getProperty("os.name"));
    private static final int AT_CLKTCK = 17;
    private static final Clock LOCAL = LINUX ? localClock() : null;

    private LinuxProcessBirth() { }

    enum Match { ORIGINAL, REUSED, UNVERIFIABLE }

    /**
     * 仅在内核原件与本 JVM 的实际句柄时间精确相符时出具证明。短命进程退出后不反推 tick。
     */
    static Map<String, Object> capture(long pid, String startedAt) {
        if (LOCAL == null || pid < 1 || startedAt.isBlank()) return Map.of();
        try {
            long ticks = ticks(pid);
            if (LOCAL.startedAt(ticks).equals(startedAt)) return LOCAL.record(pid, ticks);
        } catch (IOException | RuntimeException unavailable) { }
        return Map.of();
    }

    /**
     * 登记时核对原件，并将整数统一成 SQLite JSON 读回的类型。后续租约继续逐字段比对这份回执。
     */
    static Map<String, Object> registration(long pid, String startedAt, Map<String, Object> proof) {
        Clock clock = Clock.parse(proof);
        return clock.record(pid, clock.requireTicks(pid, startedAt, proof));
    }

    static Match compare(long pid, String recordedAt, Map<String, Object> recorded, String actualAt, Map<String, Object> actual) {
        if (recordedAt.isBlank() || actualAt.isBlank()) return Match.UNVERIFIABLE;
        if (recorded == null) {
            if (actual == null) return recordedAt.equals(actualAt) ? Match.ORIGINAL : Match.REUSED;
            if (actual.isEmpty()) return Match.UNVERIFIABLE;
            if (recordedAt.equals(actualAt)) return Match.ORIGINAL;
            // 旧版只有 UTC 时间。整秒差可能来自基准漂移，不能据此认定 PID 已复用。
            try {
                return Instant.parse(recordedAt).getNano() == Instant.parse(actualAt).getNano() ? Match.UNVERIFIABLE : Match.REUSED;
            } catch (RuntimeException invalid) { return Match.UNVERIFIABLE; }
        }
        if (actual == null || actual.isEmpty()) return Match.UNVERIFIABLE;
        try {
            Clock original = Clock.parse(recorded), observed = Clock.parse(actual);
            long first = original.requireTicks(pid, recordedAt, recorded);
            long current = observed.requireTicks(pid, actualAt, actual);
            if (!original.bootId.equals(observed.bootId)) return Match.REUSED;
            if (!original.sameNamespace(observed)) return Match.UNVERIFIABLE;
            return first == current ? Match.ORIGINAL : Match.REUSED;
        } catch (RuntimeException invalid) { return Match.UNVERIFIABLE; }
    }

    /**
     * 原 PID 在另一个命名空间中可能不可见。相同开机内必须有可比的观察范围，才能采用“未见 PID”。
     */
    static boolean canConfirmAbsence(long pid, Map<String, Object> record) {
        if (!record.containsKey("linuxBirth")) return true;
        if (LOCAL == null) return false;
        try {
            Map<String, Object> proof = map(record, "linuxBirth");
            Clock original = Clock.parse(proof);
            original.requireTicks(pid, str(record, "processStartedAt"), proof);
            return !original.bootId.equals(LOCAL.bootId) || original.sameNamespace(LOCAL);
        } catch (RuntimeException invalid) { return false; }
    }

    private static Clock localClock() {
        try {
            ProcessHandle self = ProcessHandle.current();
            long ticks = ticks(self.pid());
            int wordBytes = switch (System.getProperty("sun.arch.data.model", "")) {
                case "64" -> Long.BYTES;
                case "32" -> Integer.BYTES;
                default -> throw new IllegalStateException("未知 Linux ELF 字宽");
            };
            int frequency = frequency(ByteBuffer.wrap(read(Path.of("/proc/self/auxv"))).order(ByteOrder.nativeOrder()), wordBytes);
            Instant startedAt = self.info().startInstant().orElseThrow();
            long base = Math.subtractExact(startedAt.toEpochMilli(), millis(ticks, frequency));
            if (base <= 0 || base % 1000 != 0) return null;
            String boot = Files.readString(Path.of("/proc/sys/kernel/random/boot_id"), StandardCharsets.US_ASCII).strip();
            String pidNamespace = Files.readSymbolicLink(Path.of("/proc/self/ns/pid")).toString();
            String timeNamespace;
            try { timeNamespace = Files.readSymbolicLink(Path.of("/proc/self/ns/time")).toString(); }
            catch (NoSuchFileException olderKernel) { timeNamespace = "unavailable"; }
            Clock clock = new Clock(boot, pidNamespace, timeNamespace, frequency, base / 1000);
            return clock.startedAt(ticks).equals(startedAt.toString()) ? clock : null;
        } catch (IOException | RuntimeException unavailable) { return null; }
    }

    private static byte[] read(Path path) throws IOException {
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(8193);
            if (bytes.length > 8192) throw new IOException("Linux 进程身份记录超过读取上限");
            return bytes;
        }
    }

    private static long ticks(long pid) throws IOException {
        byte[] bytes = read(Path.of("/proc", Long.toString(pid), "stat"));
        return parseTicks(pid, new String(bytes, StandardCharsets.ISO_8859_1));
    }

    static long parseTicks(long pid, String stat) {
        // comm 可含空格、右括号、换行和非 UTF-8 字节。最后一个右括号之后，从字段 3 起计数。
        int end = stat.lastIndexOf(") ");
        String prefix = pid + " (";
        if (pid < 1 || !stat.startsWith(prefix) || end < prefix.length()) throw new IllegalArgumentException("Linux PID 与进程记录不符");
        String[] fields = stat.substring(end + 2).split(" ", 21);
        if (fields.length < 20 || fields[0].length() != 1 || !fields[19].matches("[0-9]{1,19}")) throw new IllegalArgumentException("Linux 进程缺少启动 tick");
        return Long.parseLong(fields[19]);
    }

    /**
     * ELF 辅助向量按本机字宽保存类型和值，AT_CLKTCK 与 OpenJDK 使用同一用户态时钟频率。
     */
    static int frequency(ByteBuffer input, int wordBytes) {
        if (wordBytes != Long.BYTES && wordBytes != Integer.BYTES) throw new IllegalArgumentException("未知 ELF 字宽");
        int result = 0;
        while (input.remaining() >= wordBytes * 2) {
            long type = wordBytes == Long.BYTES ? input.getLong() : Integer.toUnsignedLong(input.getInt());
            long value = wordBytes == Long.BYTES ? input.getLong() : Integer.toUnsignedLong(input.getInt());
            if (type == 0) {
                if (result > 0) return result;
                break;
            }
            if (type == AT_CLKTCK) {
                if (result != 0 || value < 1 || value > Integer.MAX_VALUE) throw new IllegalArgumentException("Linux 进程时钟频率无效");
                result = (int) value;
            }
        }
        throw new IllegalArgumentException("缺少完整 Linux 进程时钟记录");
    }

    private static long millis(long ticks, int frequency) {
        return Math.multiplyExact(ticks, 1000L) / frequency;
    }

    private static long integer(Map<String, Object> record, String key) {
        Object value = record.get(key);
        if (value instanceof Long || value instanceof Integer) return ((Number) value).longValue();
        throw new IllegalArgumentException("Linux 进程身份字段无效");
    }

    private record Clock(String bootId, String pidNamespace, String timeNamespace, int frequency, long bootSecond) {
        Clock {
            if (!UUID.fromString(bootId).toString().equals(bootId) || !pidNamespace.matches("pid:\\[[0-9]+]")
                    || !(timeNamespace.equals("unavailable") || timeNamespace.matches("time:\\[[0-9]+]"))
                    || frequency < 1 || bootSecond < 1) throw new IllegalArgumentException("Linux 进程时钟身份无效");
        }

        static Clock parse(Map<String, Object> record) {
            return new Clock(str(record, "bootId"), str(record, "pidNamespace"), str(record, "timeNamespace"),
                Math.toIntExact(integer(record, "ticksPerSecond")), integer(record, "jvmBootSecond"));
        }

        String startedAt(long ticks) {
            return Instant.ofEpochSecond(bootSecond).plusMillis(millis(ticks, frequency)).toString();
        }

        boolean sameNamespace(Clock other) {
            return pidNamespace.equals(other.pidNamespace) && timeNamespace.equals(other.timeNamespace) && frequency == other.frequency;
        }

        long requireTicks(long pid, String startedAt, Map<String, Object> record) {
            long ticks = integer(record, "startTicks");
            if (ticks < 0 || pid < 1 || pid != integer(record, "pid") || !startedAt(ticks).equals(startedAt)) throw new IllegalArgumentException("Linux 进程出生证据不一致");
            return ticks;
        }

        Map<String, Object> record(long pid, long ticks) {
            // 与私有管道和 SQLite 读回的 JSON 整数保持同一表示。
            return Map.of("bootId", bootId, "pidNamespace", pidNamespace, "timeNamespace", timeNamespace, "ticksPerSecond", frequency,
                "pid", jsonNumber(pid), "jvmBootSecond", jsonNumber(bootSecond), "startTicks", jsonNumber(ticks));
        }

        private static Number jsonNumber(long value) {
            if (value <= Integer.MAX_VALUE) return (int) value;
            return value;
        }
    }
}
