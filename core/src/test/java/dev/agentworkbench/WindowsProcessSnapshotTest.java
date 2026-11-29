package dev.agentworkbench;

import com.sun.jna.Memory;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WindowsProcessSnapshotTest {
    private static final String BIRTH = "2026-11-10T01:02:03.004Z";

    private void entry(Memory buffer, int offset, int next, int pointerBytes, long pid, String birth) {
        buffer.setInt(offset, next);
        buffer.setLong(offset + 32, (Instant.parse(birth).toEpochMilli() + 11644473600000L) * 10000 + 9999);
        if (pointerBytes == 8) buffer.setLong(offset + 80, pid); else buffer.setInt(offset + 68, (int) pid);
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 8 })
    void bothPointerWidthsPreservePidAndTheSameMillisecondBirth(int pointerBytes) {
        try (Memory buffer = new Memory(256)) {
            buffer.clear(); entry(buffer, 0, 128, pointerBytes, 41, BIRTH); entry(buffer, 128, 0, pointerBytes, 42, "2026-11-10T02:03:04.005Z");
            var snapshot = WindowsProcessSnapshot.parse(buffer, 256, pointerBytes, 41, BIRTH);
            assertEquals(BIRTH, snapshot.get(41L)); assertEquals("2026-11-10T02:03:04.005Z", snapshot.get(42L)); assertEquals(2, snapshot.size());
        }
    }

    @Test
    void corruptLinksOrIdentityNeverProduceAUsableSnapshot() {
        try (Memory buffer = new Memory(256)) {
            buffer.clear(); entry(buffer, 0, 128, 8, 41, BIRTH); entry(buffer, 128, 0, 8, 42, BIRTH);
            assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parse(buffer, 257, 8, 41, BIRTH));
            assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parse(buffer, 256, 16, 41, BIRTH));
            assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parse(buffer, 256, 8, 41, "wrong-birth"));
            buffer.setInt(0, -1); assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parse(buffer, 256, 8, 41, BIRTH));
            buffer.setInt(0, 8); assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parse(buffer, 256, 8, 41, BIRTH));
            buffer.setInt(0, 128); buffer.setLong(128 + 80, 41); assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parse(buffer, 256, 8, 41, BIRTH));
            buffer.setLong(128 + 80, 42); buffer.setLong(128 + 32, -1); assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parse(buffer, 256, 8, 41, BIRTH));
        }
    }

    @Test
    void actualWindowsSnapshotMatchesReadableProcessBirths() {
        assumeTrue(System.getProperty("os.name", "").startsWith("Windows"), "Windows native system process snapshot");
        var snapshot = WindowsProcessSnapshot.capture();
        assertEquals(ProcessHandle.current().info().startInstant().orElseThrow().toString(), snapshot.get(ProcessHandle.current().pid()));
        ProcessHandle parent = ProcessHandle.current().parent().orElseThrow();
        assertEquals(parent.info().startInstant().orElseThrow().toString(), snapshot.get(parent.pid()));
    }

    private void detailedEntry(Memory buffer, int offset, int next, int pointerBytes, long pid, long parentPid, String birth) {
        entry(buffer, offset, next, pointerBytes, pid, birth);
        if (pointerBytes == 8) buffer.setLong(offset + 88, parentPid); else buffer.setInt(offset + 72, (int) parentPid);
    }

    @ParameterizedTest
    @ValueSource(ints = { 4, 8 })
    void detailedRecordsPreserveUnsignedParentsAndRawSubMillisecondTicks(int pointerBytes) {
        try (Memory buffer = new Memory(256)) {
            buffer.clear(); detailedEntry(buffer, 0, 128, pointerBytes, 41, 0xfffffff0L, BIRTH);
            detailedEntry(buffer, 128, 0, pointerBytes, 0xfffffff0L, 0, "2026-11-10T01:02:03.003Z");
            var details = WindowsProcessSnapshot.parseDetails(buffer, 256, pointerBytes, 41, BIRTH);
            assertEquals(0xfffffff0L, details.get(41L).parentPid());
            assertEquals(BIRTH, details.get(41L).birth()); assertEquals(41, details.get(41L).pid());
            assertEquals((Instant.parse(BIRTH).toEpochMilli() + 11644473600000L) * 10000 + 9999, details.get(41L).createTimeTicks());
            WindowsProcessSnapshot.verifySelfParent(details, 41, BIRTH, 0xfffffff0L, "2026-11-10T01:02:03.003Z");
            assertThrows(UnsupportedOperationException.class, () -> details.clear());
        }
    }

    @Test
    void legacyParserKeepsItsOriginalShortPrefixWithoutRequiringParentFields() {
        try (Memory buffer = new Memory(88)) {
            buffer.clear(); entry(buffer, 0, 0, 8, 41, BIRTH);
            assertEquals(BIRTH, WindowsProcessSnapshot.parse(buffer, 88, 8, 41, BIRTH).get(41L));
            assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parseDetails(buffer, 88, 8, 41, BIRTH));
        }
    }

    @Test
    void detailedParserRejectsInvalidParentsAndCorruptBounds() {
        try (Memory buffer = new Memory(256)) {
            buffer.clear(); detailedEntry(buffer, 0, 128, 8, 41, 42, BIRTH); detailedEntry(buffer, 128, 0, 8, 42, 0, BIRTH);
            assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parseDetails(buffer, 257, 8, 41, BIRTH));
            assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parseDetails(buffer, 256, 16, 41, BIRTH));
            assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parseDetails(buffer, 256, 8, 41, "wrong-birth"));
            buffer.setLong(88, 0x100000000L);
            assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parseDetails(buffer, 256, 8, 41, BIRTH));
            buffer.setLong(88, -1);
            assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parseDetails(buffer, 256, 8, 41, BIRTH));
            buffer.setLong(88, 42); buffer.setInt(0, 88);
            assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parseDetails(buffer, 256, 8, 41, BIRTH));
            buffer.setInt(0, 128); buffer.setLong(128 + 80, 41);
            assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parseDetails(buffer, 256, 8, 41, BIRTH));
            buffer.setLong(128 + 80, 42); buffer.setLong(128 + 32, -1);
            assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.parseDetails(buffer, 256, 8, 41, BIRTH));
        }
    }

    @Test
    void detailedSelfParentGuardRejectsMissingWrongOrNewerParents() {
        long ticks = (Instant.parse(BIRTH).toEpochMilli() + 11644473600000L) * 10000;
        var self = new WindowsProcessSnapshot.ProcessDetails(41, 42, BIRTH, ticks + 1);
        var parent = new WindowsProcessSnapshot.ProcessDetails(42, 0, BIRTH, ticks);
        Map<Long, WindowsProcessSnapshot.ProcessDetails> details = Map.of(41L, self, 42L, parent);
        WindowsProcessSnapshot.verifySelfParent(details, 41, BIRTH, 42, BIRTH);
        assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.verifySelfParent(details, 41, BIRTH, 43, BIRTH));
        assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.verifySelfParent(details, 41, BIRTH, 42, ""));
        assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.verifySelfParent(Map.of(41L, self), 41, BIRTH, 42, BIRTH));
        var newer = new WindowsProcessSnapshot.ProcessDetails(42, 0, BIRTH, ticks + 2);
        assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.verifySelfParent(Map.of(41L, self, 42L, newer), 41, BIRTH, 42, BIRTH));
        var wrong = new WindowsProcessSnapshot.ProcessDetails(41, 43, BIRTH, ticks + 1);
        assertThrows(IllegalArgumentException.class, () -> WindowsProcessSnapshot.verifySelfParent(Map.of(41L, wrong, 42L, parent), 41, BIRTH, 42, BIRTH));
    }

    @Test
    void actualWindowsDetailedSnapshotMatchesReadableParentChain() {
        assumeTrue(System.getProperty("os.name", "").startsWith("Windows"), "Windows native detailed process snapshot");
        ProcessHandle self = ProcessHandle.current(), parent = self.parent().orElseThrow();
        String selfBirth = self.info().startInstant().orElseThrow().toString(), parentBirth = parent.info().startInstant().orElseThrow().toString();
        var details = WindowsProcessSnapshot.captureDetails();
        assertEquals(selfBirth, details.get(self.pid()).birth()); assertEquals(parent.pid(), details.get(self.pid()).parentPid());
        assertEquals(parentBirth, details.get(parent.pid()).birth());
        assertTrue(details.get(parent.pid()).createTimeTicks() > 0);
        assertTrue(details.get(parent.pid()).createTimeTicks() <= details.get(self.pid()).createTimeTicks());
        var selected = WindowsDescendantSnapshot.select(details, parent.pid(), parentBirth);
        var selectedSelf = selected.stream().filter(process -> process.pid() == self.pid()).findFirst().orElseThrow();
        ProcessHandle resolved = ProcessHandle.of(selectedSelf.pid()).orElseThrow();
        assertTrue(resolved.isAlive()); assertEquals(selfBirth, selectedSelf.birth());
        assertEquals(selectedSelf.birth(), resolved.info().startInstant().orElseThrow().toString());
    }
}
