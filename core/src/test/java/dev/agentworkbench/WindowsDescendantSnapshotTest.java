package dev.agentworkbench;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WindowsDescendantSnapshotTest {
    private static final long EPOCH_MILLISECONDS = 11644473600000L;
    private static final long TICKS = (Instant.parse("2026-11-10T01:02:03.004Z").toEpochMilli() + EPOCH_MILLISECONDS) * 10000;

    private WindowsProcessSnapshot.ProcessDetails process(long pid, long parentPid, long ticks) {
        return new WindowsProcessSnapshot.ProcessDetails(pid, parentPid,
            ticks == 0 ? "" : Instant.ofEpochMilli(ticks / 10000 - EPOCH_MILLISECONDS).toString(), ticks);
    }

    private Map<Long, WindowsProcessSnapshot.ProcessDetails> rows(WindowsProcessSnapshot.ProcessDetails... processes) {
        Map<Long, WindowsProcessSnapshot.ProcessDetails> result = new LinkedHashMap<>();
        for (var process : processes) result.put(process.pid(), process);
        return result;
    }

    private List<Long> pids(List<WindowsProcessSnapshot.ProcessDetails> processes) {
        return processes.stream().map(WindowsProcessSnapshot.ProcessDetails::pid).toList();
    }

    @Test
    void selectsOnlyTheRootTreeUsingRawTicksWithinTheSameMillisecond() {
        var root = process(41, 0, TICKS);
        var result = WindowsDescendantSnapshot.select(rows(root, process(90, 41, TICKS + 4), process(50, 41, TICKS + 2),
            process(60, 90, TICKS + 8), process(70, 400, TICKS + 1)), 41, root.birth());
        assertEquals(List.of(50L, 90L, 60L), pids(result));
        assertTrue(result.stream().allMatch(child -> child.birth().equals(root.birth())));
        assertEquals(TICKS + 2, result.getFirst().createTimeTicks());
        assertThrows(UnsupportedOperationException.class, () -> result.clear());
    }

    @Test
    void equalTicksKeepAncestorsBeforeDescendantsWithDeterministicPidTies() {
        var root = process(41, 0, TICKS);
        var result = WindowsDescendantSnapshot.select(rows(root, process(90, 41, TICKS + 1), process(1, 90, TICKS + 1),
            process(30, 41, TICKS + 1)), 41, root.birth());
        assertEquals(List.of(30L, 90L, 1L), pids(result));
    }

    @Test
    void staleReusedParentIdsAndTheirBranchesDoNotBecomeCurrentDescendants() {
        var root = process(41, 0, TICKS + 100);
        var result = WindowsDescendantSnapshot.select(rows(root, process(42, 41, TICKS + 10), process(43, 42, TICKS + 20),
            process(44, 41, TICKS + 101), process(55, 56, TICKS), process(56, 55, TICKS), process(80, 9999, 0)), 41, root.birth());
        assertEquals(List.of(44L), pids(result));
    }

    @Test
    void cyclesRelatedToTheRootAreRejectedEvenAcrossAnInvalidTimeEdge() {
        var root = process(41, 42, TICKS + 100);
        assertThrows(IllegalArgumentException.class, () -> WindowsDescendantSnapshot.select(rows(root, process(42, 41, TICKS)), 41, root.birth()));
        var selfCycle = process(41, 41, TICKS);
        assertThrows(IllegalArgumentException.class, () -> WindowsDescendantSnapshot.select(rows(selfCycle), 41, selfCycle.birth()));
        var belowAncestorCycle = process(41, 70, TICKS + 100);
        assertThrows(IllegalArgumentException.class, () -> WindowsDescendantSnapshot.select(rows(belowAncestorCycle,
            process(70, 71, TICKS), process(71, 70, TICKS)), 41, belowAncestorCycle.birth()));
    }

    @Test
    void missingOrMismatchedRootAndUnknownRelevantBirthCannotMasqueradeAsEmpty() {
        var root = process(41, 9999, TICKS);
        assertTrue(WindowsDescendantSnapshot.select(rows(root), 41, root.birth()).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> WindowsDescendantSnapshot.select(Map.of(), 41, root.birth()));
        assertThrows(IllegalArgumentException.class, () -> WindowsDescendantSnapshot.select(rows(root), 41, ""));
        assertThrows(IllegalArgumentException.class, () -> WindowsDescendantSnapshot.select(rows(root), 41, "different"));
        assertThrows(IllegalArgumentException.class, () -> WindowsDescendantSnapshot.select(rows(root, process(42, 41, 0)), 41, root.birth()));
        var inconsistent = new WindowsProcessSnapshot.ProcessDetails(42, 41, root.birth(), TICKS + 10000);
        assertThrows(IllegalArgumentException.class, () -> WindowsDescendantSnapshot.select(rows(root, inconsistent), 41, root.birth()));
        var unknownRoot = process(41, 0, 0);
        assertThrows(IllegalArgumentException.class, () -> WindowsDescendantSnapshot.select(rows(unknownRoot), 41, root.birth()));
    }

    @Test
    void unsignedParentIdsAreKeptAndMalformedRowKeysAreRejected() {
        var root = process(0xfffffff0L, 0, TICKS);
        assertEquals(List.of(42L), pids(WindowsDescendantSnapshot.select(rows(root, process(42, root.pid(), TICKS + 1)), root.pid(), root.birth())));
        assertThrows(IllegalArgumentException.class, () -> WindowsDescendantSnapshot.select(Map.of(root.pid(), root, 43L, process(42, root.pid(), TICKS + 1)), root.pid(), root.birth()));
        assertThrows(IllegalArgumentException.class, () -> WindowsDescendantSnapshot.select(rows(root, process(42, 0x100000000L, TICKS + 1)), root.pid(), root.birth()));
    }

    @Test
    void actualDescendantLimitIsInclusiveAndDoesNotCountUnrelatedRows() {
        var root = process(1, 0, TICKS);
        var snapshot = rows(root);
        for (long pid = 2; pid <= WindowsDescendantSnapshot.MAXIMUM_DESCENDANTS + 1L; pid++) snapshot.put(pid, process(pid, 1, TICKS + 1));
        snapshot.put(999999L, process(999999, 999998, TICKS));
        assertEquals(WindowsDescendantSnapshot.MAXIMUM_DESCENDANTS, WindowsDescendantSnapshot.select(snapshot, 1, root.birth()).size());
        snapshot.put(999997L, process(999997, 1, TICKS + 1));
        assertThrows(IllegalArgumentException.class, () -> WindowsDescendantSnapshot.select(snapshot, 1, root.birth()));
    }

    @Test
    void everySelectionUsesOnlyItsSuppliedSnapshotWithoutCrossCallCaching() {
        var root = process(41, 0, TICKS);
        assertEquals(List.of(42L), pids(WindowsDescendantSnapshot.select(rows(root, process(42, 41, TICKS + 1)), 41, root.birth())));
        assertEquals(List.of(43L), pids(WindowsDescendantSnapshot.select(rows(root, process(43, 41, TICKS + 2)), 41, root.birth())));
        assertTrue(WindowsDescendantSnapshot.select(rows(root), 41, root.birth()).isEmpty());
    }
}
