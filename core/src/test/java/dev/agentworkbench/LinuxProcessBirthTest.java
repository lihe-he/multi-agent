package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.*;
import static dev.agentworkbench.LinuxProcessBirth.Match.*;
import static org.junit.jupiter.api.Assertions.*;

class LinuxProcessBirthTest {
    private static final String BOOT = "57c7b2c7-fc26-4978-be45-72a621b8e341";

    @Test
    void statUsesTheLastCommandDelimiterAndValidatesPidAndFullTickValue() {
        String stat = "15 (a) has )\nspaces) S " + "0 ".repeat(18);
        assertEquals(4294967301L, LinuxProcessBirth.parseTicks(15, stat + "4294967301 52 123\n"));
        assertThrows(IllegalArgumentException.class, () -> LinuxProcessBirth.parseTicks(16, stat + "100 5"));
        for (String invalid : List.of("", "-5", "1e4", "99.4", "9223372036854775808")) {
            assertThrows(IllegalArgumentException.class, () -> LinuxProcessBirth.parseTicks(15, stat + invalid + " 17"));
        }
    }

    @Test
    void clockTicksComeFromTheNativeElfAuxiliaryVector() {
        for (ByteOrder order : List.of(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            var elf32 = ByteBuffer.allocate(24).order(order);
            elf32.putInt(8).putInt(17).putInt(17).putInt(250).putInt(0).putInt(0).flip();
            assertEquals(250, LinuxProcessBirth.frequency(elf32, 4));
            var elf64 = ByteBuffer.allocate(48).order(order);
            elf64.putLong(6).putLong(4096).putLong(17).putLong(1024).putLong(0).putLong(0).flip();
            assertEquals(1024, LinuxProcessBirth.frequency(elf64, 8));
        }
        assertThrows(IllegalArgumentException.class, () -> LinuxProcessBirth.frequency(ByteBuffer.allocate(16), 8));
        assertThrows(IllegalArgumentException.class, () -> LinuxProcessBirth.frequency(ByteBuffer.allocate(16).putLong(17).putLong(100).flip(), 8));
        var duplicate = ByteBuffer.allocate(24).putInt(17).putInt(100).putInt(17).putInt(100).putInt(0).putInt(0).flip();
        assertThrows(IllegalArgumentException.class, () -> LinuxProcessBirth.frequency(duplicate, 4));
    }

    private Map<String, Object> proof(long bootSecond, long ticks) {
        return obj("bootId", BOOT, "pidNamespace", "pid:[54]", "timeNamespace", "time:[110]", "ticksPerSecond", 100,
            "pid", 322, "jvmBootSecond", bootSecond, "startTicks", ticks);
    }

    @Test
    void workerRegistrationDistinguishesRepeatedBirthsFromReusedPids(@TempDir Path directory) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (var store = new ExecutionStore(mapper, directory.toString())) {
            var ledger = new WorkerLedger(store, new ExecutionNodes(store, new WorkspaceRuntime(mapper, directory.toString())));
            Instant time = Instant.ofEpochSecond(1_700_000_001L, 80_000_000);
            var process = obj("deployment", "LOCAL_PROCESS", "protocolVersion", WorkerWire.PROTOCOL_VERSION,
                "pid", 322, "processStartedAt", time.toString(), "linuxBirth", proof(1_700_000_000L, 108));
            var first = ledger.start(time, process);
            var shifted = new LinkedHashMap<>(process);
            shifted.put("linuxBirth", proof(1_700_000_001L, 108));
            shifted.put("processStartedAt", time.plusSeconds(1).toString());
            assertEquals(409, assertThrows(ApiException.class, () -> ledger.start(time, shifted)).status());
            assertEquals(1, store.list("worker").size());

            process.put("linuxBirth", proof(1_699_999_999L, 208));
            var second = ledger.start(time.plusSeconds(1), process);
            assertNotEquals(first.get("id"), second.get("id"));
            assertEquals("LOST", store.get("worker", str(first, "id")).get("state"));
            assertEquals("RUNNING", store.get("worker", str(second, "id")).get("state"));
            assertEquals(second.get("linuxBirth"), store.get("worker", str(second, "id")).get("linuxBirth"));
            var wrong = new LinkedHashMap<>(second);
            wrong.put("linuxBirth", first.get("linuxBirth"));
            assertEquals(409, assertThrows(ApiException.class, () -> ledger.requireOwner(wrong, time.plusSeconds(2))).status());
            assertEquals(403, assertThrows(ApiException.class, () -> ledger.stop(wrong, time, "invalid stop")).status());
            assertEquals(403, assertThrows(ApiException.class, () -> ledger.observeStopped(wrong, obj("treeStopped", true), time)).status());
            assertFalse(store.get("worker", str(second, "id")).containsKey("processStopFacts"));
            ledger.requireOwner(second, time.plusSeconds(2));
        }
    }

    @Test
    void equalTimestampsDoNotOverrideDifferentTicksAndDifferentBoots() {
        String time = Instant.ofEpochSecond(1_700_000_001L, 80_000_000).toString();
        var first = proof(1_700_000_000L, 108);
        var replacement = proof(1_699_999_999L, 208);
        assertEquals(REUSED, LinuxProcessBirth.compare(322, time, first, time, replacement));
        replacement = new LinkedHashMap<>(first);
        replacement.put("bootId", UUID.randomUUID().toString());
        assertEquals(REUSED, LinuxProcessBirth.compare(322, time, first, time, replacement));
        assertEquals(UNVERIFIABLE, LinuxProcessBirth.compare(322, time, first, time, Map.of()));
        assertEquals(UNVERIFIABLE, LinuxProcessBirth.compare(323, time, first, time, first));
        assertEquals(UNVERIFIABLE, LinuxProcessBirth.compare(322, time, first, time, proof(1_700_000_000L, 109)));
        for (String field : first.keySet()) {
            var truncated = new LinkedHashMap<>(first);
            truncated.remove(field);
            assertEquals(UNVERIFIABLE, LinuxProcessBirth.compare(322, time, truncated, time, first), field);
        }
    }

    @Test
    void legacyClocksDoNotInventReplacementFromAnIntegralSecondChange() {
        var first = proof(1_700_000_000L, 101);
        Instant start = Instant.ofEpochMilli(1_700_000_001_010L);
        assertEquals(ORIGINAL, LinuxProcessBirth.compare(322, start.toString(), null, start.toString(), first));
        assertEquals(UNVERIFIABLE, LinuxProcessBirth.compare(322, start.plusSeconds(27).toString(), null, start.toString(), first));
        assertEquals(UNVERIFIABLE, LinuxProcessBirth.compare(322, "invalid", null, start.toString(), first));
        assertEquals(REUSED, LinuxProcessBirth.compare(322, start.plusMillis(10).toString(), null, start.toString(), first));
        assertEquals(REUSED, LinuxProcessBirth.compare(322, start.plusSeconds(1).toString(), null, start.toString(), null));
    }

    @ParameterizedTest
    @EnabledOnOs(OS.LINUX)
    @ValueSource(ints = {-3, -1, 0, 1, 4})
    void bothDirectionsOfTheHandshakeCheckTheParentAndChildWithoutChangingLocalTime(int seconds) throws Exception {
        ProcessHandle worker = ProcessHandle.current(), core = worker.parent().orElseThrow();
        var local = WorkerProcessClock.observe(worker, core);
        var peer = new LinkedHashMap<>(local);
        var proof = new LinkedHashMap<>(map(local, "linuxBirth"));
        assertFalse(proof.isEmpty());
        String stat = Files.readString(Path.of("/proc/self/stat"));
        assertEquals(Long.parseLong(stat.substring(stat.lastIndexOf(')') + 2).split(" ")[19]), ((Number) proof.get("startTicks")).longValue());
        assertEquals(Files.readString(Path.of("/proc/sys/kernel/random/boot_id")).strip(), proof.get("bootId"));
        proof.put("jvmBootSecond", ((Number) proof.get("jvmBootSecond")).longValue() + seconds);
        peer.put("linuxBirth", proof);
        for (String field : List.of("processStartedAt", "coreStartedAt")) peer.put(field, Instant.parse(str(local, field)).plusSeconds(seconds).toString());
        var clock = WorkerProcessClock.forCurrentWorker(peer);
        assertEquals(peer.get("processStartedAt"), clock.startedAt());
        var original = obj("pid", 347L, "processStartedAt", "2026-11-04T14:08:11.210Z", "observedFromPid", worker.pid(), "observedFromStartedAt", local.get("processStartedAt"));
        var reported = clock.report(original);
        assertEquals(peer.get("processStartedAt"), reported.get("observedFromStartedAt"));
        assertEquals(Instant.parse(str(original, "processStartedAt")).plusSeconds(seconds).toString(), reported.get("processStartedAt"));
        assertEquals(original, WorkerProcessClock.bind(peer, local).report(reported));
        assertEquals(worker.info().startInstant().orElseThrow().toString(), local.get("processStartedAt"));
        assertEquals("", clock.report(obj("processStartedAt", "")).get("processStartedAt"));
        var writer = obj("executorPid", worker.pid(), "processStartedAt", clock.startedAt(), "linuxBirth", proof);
        clock.requireExecutor(writer);
        writer.remove("linuxBirth");
        assertThrows(IllegalArgumentException.class, () -> clock.requireExecutor(writer));
        peer.put("coreStartedAt", Instant.parse(str(peer, "coreStartedAt")).plusSeconds(1).toString());
        assertThrows(IllegalArgumentException.class, () -> WorkerProcessClock.bind(local, peer));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void changedOrMissingBirthEvidenceRejectsThePrivateHandshakeEvenForMatchingTimestamps() {
        ProcessHandle worker = ProcessHandle.current();
        var local = WorkerProcessClock.observe(worker, worker.parent().orElseThrow());
        for (String field : List.of("pid", "corePid", "processStartedAt", "coreStartedAt", "linuxBirth")) {
            var peer = new LinkedHashMap<>(local);
            peer.remove(field);
            assertThrows(IllegalArgumentException.class, () -> WorkerProcessClock.bind(local, peer), field);
        }
        for (String field : List.of("startTicks", "pid", "bootId", "ticksPerSecond", "jvmBootSecond", "pidNamespace", "timeNamespace")) {
            var peer = new LinkedHashMap<>(local);
            var proof = new LinkedHashMap<>(map(local, "linuxBirth"));
            proof.put(field, switch (field) {
                case "pidNamespace" -> "pid:[1]";
                case "timeNamespace" -> "time:[1]";
                case "bootId" -> UUID.randomUUID().toString();
                default -> ((Number) proof.get(field)).longValue() + 1;
            });
            peer.put("linuxBirth", proof);
            assertThrows(IllegalArgumentException.class, () -> WorkerProcessClock.bind(local, peer), field);
        }
    }
}
