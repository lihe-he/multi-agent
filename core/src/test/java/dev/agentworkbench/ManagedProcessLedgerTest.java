package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManagedProcessLedgerTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    private static final class ProcessFixture implements ManagedProcessLedger.ProcessAccess {
        final Map<Long, ManagedProcessLedger.ProcessSnapshot> facts = new HashMap<>();
        final List<Long> stopped = new ArrayList<>();
        boolean unavailable;
        @Override public ManagedProcessLedger.ProcessSnapshot inspect(long pid) {
            if (unavailable) throw new IllegalStateException("process observation unavailable");
            return facts.getOrDefault(pid, new ManagedProcessLedger.ProcessSnapshot(false, ""));
        }
        @Override public void stop(long pid, String birth) { stopped.add(pid); facts.put(pid, new ManagedProcessLedger.ProcessSnapshot(false, "")); }
    }

    private ExecutionStore store(Path data) throws Exception { return new ExecutionStore(mapper, data.toString()); }
    private Map<String, Object> confirmation() { return obj("processesStopped", true, "coverageChecked", true, "note", "Original processes and the unrecorded coverage were checked separately"); }
    private void historical(ExecutionStore store, String id, long pid, String birth) {
        store.put("processSession", obj("id", id, "type", "WORKER", "ownerCorePid", 9001L, "ownerCoreStartedAt", "previous-core", "ownerCoreSessionId", "previous-owner",
            "state", "RUNNING", "launchPhase", "PID_RECORDED", "launchReceipt", "RECORDED", "pid", pid, "processStartedAt", birth, "coverage", "OBSERVED_ONLY", "taskId", "task"));
        store.put("processObservation", obj("id", id + "-root", "sessionId", id, "pid", pid, "processStartedAt", birth, "origin", "ACTUAL_START", "role", "ROOT"));
    }

    @Test
    void trialMcpProcessPreservesOriginalToolSourceAndRejectsRebinding() throws Exception {
        try (var store = store(directory.resolve("trial-mcp-source"))) {
            var ledger = new ManagedProcessLedger(store, 100, "core", new ProcessFixture());
            Map<String, Object> source = obj("taskId", "task", "projectId", "project", "rootTaskId", "task",
                "taskExecutionId", "execution", "dispatchActionId", "dispatch", "workspaceWriteLeaseId", "write",
                "operationId", "mcp-operation", "agentRunId", "trial-run", "modelRequestId", "original-request", "toolCallId", "original-call",
                "workerLeaseId", "original-worker-lease", "workerId", "worker", "workerEpoch", 7, "executionNodeId", "node",
                "agentDefinitionTrialId", "trial", "candidateId", "candidate", "candidateDigest", "a".repeat(64),
                "actorKind", "AGENT_DEFINITION_TRIAL", "serverId", "server", "serverIdentity", "server-identity",
                "alias", "mcp_" + "b".repeat(40), "toolArgumentsDigest", "c".repeat(64), "fixedArguments", obj("private", "unrelated"));
            var tracking = ledger.begin("MCP_STDIO", source);
            Map<String, Object> session = store.get("processSession", tracking.id());
            for (String field : source.keySet()) {
                if (!"fixedArguments".equals(field)) assertEquals(source.get(field), session.get(field), field);
            }
            assertFalse(session.containsKey("fixedArguments"));
            for (String field : List.of("agentDefinitionTrialId", "candidateId", "candidateDigest", "workerLeaseId", "agentRunId",
                    "modelRequestId", "toolCallId", "alias", "toolArgumentsDigest")) {
                assertEquals(409, assertThrows(ApiException.class, () -> tracking.bind(obj(field, "replacement"))).status(), field);
            }
            assertEquals(session, store.get("processSession", tracking.id()));
        }
    }

    @Test
    void privateAnalysisPreservesItsOriginalRequestAndNestedIdentity() throws Exception {
        try (var store = store(directory.resolve("analysis-source"))) {
            var ledger = new ManagedProcessLedger(store, 100, "core", new ProcessFixture());
            Map<String, Object> identity = obj("snapshotId", "snapshot-1", "generationId", "generation-1", "authorizationVersion", 3);
            var tracking = ledger.begin("LANGUAGE_ANALYSIS", obj("taskId", "task", "projectId", "project", "analysisRequestId", "analysis-1", "analysisIdentity", identity));
            identity.put("generationId", "caller-mutation");
            Map<String, Object> original = store.get("processSession", tracking.id());
            assertEquals("LANGUAGE_ANALYSIS", original.get("type")); assertEquals("analysis-1", original.get("analysisRequestId"));
            assertEquals("generation-1", map(original, "analysisIdentity").get("generationId"));
            tracking.bind(obj("analysisRequestId", "analysis-1", "analysisIdentity", map(original, "analysisIdentity")));
            assertEquals(409, assertThrows(ApiException.class, () -> tracking.bind(obj("analysisRequestId", "analysis-2"))).status());
            assertEquals(409, assertThrows(ApiException.class, () -> tracking.bind(obj("analysisIdentity", obj("snapshotId", "snapshot-2", "generationId", "generation-1", "authorizationVersion", 3)))).status());
            assertEquals(409, assertThrows(ApiException.class, () -> tracking.bind(obj("analysisIdentity", obj("snapshotId", "snapshot-1", "generationId", "generation-1", "authorizationVersion", 4)))).status());
            assertEquals(original, store.get("processSession", tracking.id()));
        }
    }

    @Test
    void privateAnalysisLaunchGapsUseTheExistingPersistentRecoveryGate() throws Exception {
        Path data = directory.resolve("analysis-launch-gaps"); String prepared, attempted;
        try (var initial = store(data)) {
            var ledger = new ManagedProcessLedger(initial, 100, "old-core", new ProcessFixture());
            prepared = ledger.begin("LANGUAGE_ANALYSIS", obj("taskId", "task", "analysisRequestId", "not-started", "analysisIdentity", obj("generationId", "generation-1"))).id();
            var tracking = ledger.begin("LANGUAGE_ANALYSIS", obj("taskId", "task", "analysisRequestId", "start-pending", "analysisIdentity", obj("generationId", "generation-2")));
            attempted = tracking.id(); tracking.starting();
        }
        try (var reopened = store(data)) {
            var ledger = new ManagedProcessLedger(reopened, 101, "new-core", new ProcessFixture()); ledger.recoverWorkers();
            assertEquals("NOT_STARTED", reopened.get("processSession", prepared).get("launchReceipt"));
            assertEquals("CLOSED", reopened.get("processSession", prepared).get("state"));
            assertEquals("START_REQUESTED", reopened.get("processSession", attempted).get("launchPhase"));
            assertEquals("MISSING", reopened.get("processSession", attempted).get("launchReceipt"));
            assertEquals("start-pending", reopened.get("processSession", attempted).get("analysisRequestId"));
            assertEquals("generation-2", map(reopened.get("processSession", attempted), "analysisIdentity").get("generationId"));
            assertEquals(409, assertThrows(ApiException.class, ledger::requireDispatch).status());
            assertEquals(409, assertThrows(ApiException.class, () -> ledger.requireTaskStopped("task")).status());
            assertEquals(409, assertThrows(ApiException.class, () -> ledger.begin("LANGUAGE_ANALYSIS", obj("analysisRequestId", "replacement"))).status());
            assertEquals(2, reopened.list("processSession").size()); assertTrue(reopened.list("processObservation").isEmpty());
        }
    }

    @Test
    void descendantSnapshotRequiresTheOriginalParentBeforeAndAfterEnumeration() {
        ProcessHandle parent = mock(ProcessHandle.class), child = mock(ProcessHandle.class);
        ProcessHandle.Info original = mock(ProcessHandle.Info.class), replacement = mock(ProcessHandle.Info.class);
        String birth = "2026-11-08T01:02:03.004Z";
        when(original.startInstant()).thenReturn(java.util.Optional.of(java.time.Instant.parse(birth)));
        when(replacement.startInstant()).thenReturn(java.util.Optional.of(java.time.Instant.parse(birth).plusSeconds(1)));
        when(parent.isAlive()).thenReturn(true); when(parent.info()).thenReturn(replacement);
        assertTrue(ManagedProcessLedger.originalDescendants(parent, birth).isEmpty()); verify(parent, never()).descendants();
        assertTrue(ManagedProcessLedger.originalDescendants(parent, "").isEmpty()); verify(parent, never()).descendants();
        reset(parent); when(parent.isAlive()).thenReturn(true); when(parent.info()).thenReturn(original, replacement);
        when(parent.descendants()).thenReturn(java.util.stream.Stream.of(child));
        assertTrue(ManagedProcessLedger.originalDescendants(parent, birth).isEmpty(), "A replacement parent must not authorize the newly enumerated subtree");
        reset(parent); when(parent.isAlive()).thenReturn(true); when(parent.info()).thenReturn(original);
        when(parent.descendants()).thenReturn(java.util.stream.Stream.of(child));
        assertEquals(List.of(child), ManagedProcessLedger.originalDescendants(parent, birth));
        reset(parent); when(parent.isAlive()).thenReturn(false);
        assertTrue(ManagedProcessLedger.originalDescendants(parent, birth).isEmpty()); verify(parent, never()).descendants();
    }

    @Test
    void unverifiedParentCannotConfirmAnEmptyDescendantSnapshot() {
        ProcessHandle parent = mock(ProcessHandle.class);
        ProcessHandle.Info info = mock(ProcessHandle.Info.class);
        Instant birth = Instant.parse("2026-11-08T01:02:03.004Z");
        when(parent.isAlive()).thenReturn(true);
        when(parent.info()).thenReturn(info);
        when(info.startInstant()).thenReturn(Optional.of(birth), Optional.empty(), Optional.of(birth));

        assertTrue(ManagedProcessLedger.verifiedDescendants(parent, birth.toString(), List::of).isEmpty());
        assertEquals(List.of(), ManagedProcessLedger.verifiedDescendants(parent, birth.toString(), List::of).orElseThrow());
        assertTrue(ManagedProcessLedger.verifiedDescendants(parent, "").isEmpty());
    }

    @Test
    void freshDescendantSnapshotAvoidsTheLegacyEnumerationAndDoesNotCache() {
        ProcessHandle parent = mock(ProcessHandle.class), first = mock(ProcessHandle.class), second = mock(ProcessHandle.class);
        ProcessHandle.Info information = mock(ProcessHandle.Info.class);
        String birth = "2026-11-08T01:02:03.004Z";
        when(parent.isAlive()).thenReturn(true); when(parent.info()).thenReturn(information);
        when(information.startInstant()).thenReturn(java.util.Optional.of(java.time.Instant.parse(birth)));
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Supplier<List<ProcessHandle>> snapshot = () -> calls.getAndIncrement() == 0 ? List.of(first) : List.of(second);
        assertEquals(List.of(first), ManagedProcessLedger.verifiedDescendants(parent, birth, snapshot).orElseThrow());
        assertEquals(List.of(second), ManagedProcessLedger.verifiedDescendants(parent, birth, snapshot).orElseThrow());
        assertEquals(2, calls.get()); verify(parent, never()).descendants();
    }

    @Test
    void failedFastSnapshotFallsBackAndStillRejectsAChangedParent() {
        ProcessHandle parent = mock(ProcessHandle.class), child = mock(ProcessHandle.class);
        ProcessHandle.Info original = mock(ProcessHandle.Info.class), replacement = mock(ProcessHandle.Info.class);
        String birth = "2026-11-08T01:02:03.004Z";
        when(original.startInstant()).thenReturn(java.util.Optional.of(java.time.Instant.parse(birth)));
        when(replacement.startInstant()).thenReturn(java.util.Optional.of(java.time.Instant.parse(birth).plusSeconds(1)));
        when(parent.isAlive()).thenReturn(true); when(parent.info()).thenReturn(original);
        when(parent.descendants()).thenAnswer(ignored -> java.util.stream.Stream.of(child));
        assertEquals(List.of(child), ManagedProcessLedger.verifiedDescendants(parent, birth, () -> { throw new IllegalStateException("native snapshot unavailable"); }).orElseThrow());
        assertEquals(List.of(child), ManagedProcessLedger.verifiedDescendants(parent, birth, () -> { throw new UnsatisfiedLinkError("native library unavailable"); }).orElseThrow());
        reset(parent); when(parent.isAlive()).thenReturn(true); when(parent.info()).thenReturn(original, replacement);
        assertTrue(ManagedProcessLedger.verifiedDescendants(parent, birth, () -> { throw new IllegalStateException("native snapshot unavailable"); }).isEmpty());
        verify(parent, never()).descendants();
        reset(parent); when(parent.isAlive()).thenReturn(true); when(parent.info()).thenReturn(original, replacement);
        assertTrue(ManagedProcessLedger.verifiedDescendants(parent, birth, () -> List.of(child)).isEmpty());
        verify(parent, never()).descendants();
    }

    @Test
    void nativeDescendantsRequireFreshMatchingChildHandlesAndResolveOnlyTheSubtree() {
        String birth = "2026-11-08T01:02:03.004Z", childBirth = "2026-11-08T01:02:04.005Z";
        long ticks = (java.time.Instant.parse(birth).toEpochMilli() + 11644473600000L) * 10000;
        Map<Long, WindowsProcessSnapshot.ProcessDetails> snapshot = Map.of(
            41L, new WindowsProcessSnapshot.ProcessDetails(41, 10, birth, ticks),
            42L, new WindowsProcessSnapshot.ProcessDetails(42, 41, childBirth, ticks + 10010000),
            99L, new WindowsProcessSnapshot.ProcessDetails(99, 10, childBirth, ticks + 10010000));
        ProcessHandle child = mock(ProcessHandle.class); ProcessHandle.Info information = mock(ProcessHandle.Info.class);
        when(child.isAlive()).thenReturn(true); when(child.info()).thenReturn(information);
        when(information.startInstant()).thenReturn(java.util.Optional.of(java.time.Instant.parse(childBirth)));
        List<Long> resolved = new ArrayList<>();
        assertEquals(List.of(child), ManagedProcessLedger.windowsDescendants(41, birth, snapshot, pid -> { resolved.add(pid); return java.util.Optional.of(child); }));
        assertEquals(List.of(42L), resolved);
        assertThrows(IllegalStateException.class, () -> ManagedProcessLedger.windowsDescendants(41, birth, snapshot, pid -> java.util.Optional.empty()));
        when(information.startInstant()).thenReturn(java.util.Optional.empty());
        assertThrows(IllegalStateException.class, () -> ManagedProcessLedger.windowsDescendants(41, birth, snapshot, pid -> java.util.Optional.of(child)));
        when(information.startInstant()).thenReturn(java.util.Optional.of(java.time.Instant.parse(childBirth).plusSeconds(1)));
        assertThrows(IllegalStateException.class, () -> ManagedProcessLedger.windowsDescendants(41, birth, snapshot, pid -> java.util.Optional.of(child)));
        when(information.startInstant()).thenReturn(java.util.Optional.of(java.time.Instant.parse(childBirth))); when(child.isAlive()).thenReturn(false);
        assertThrows(IllegalStateException.class, () -> ManagedProcessLedger.windowsDescendants(41, birth, snapshot, pid -> java.util.Optional.of(child)));
    }

    @Test
    void recordedLiveProcessCannotBeOverriddenByAnAcknowledgement() throws Exception {
        ProcessFixture actual = new ProcessFixture(); actual.facts.put(41L, new ManagedProcessLedger.ProcessSnapshot(true, "original"));
        Path data = directory.resolve("live");
        try (var initial = store(data)) { historical(initial, "original-session", 41, "original"); }
        try (var reopened = store(data)) {
            var ledger = new ManagedProcessLedger(reopened, 100, "new-core", actual);
            assertEquals(409, assertThrows(ApiException.class, ledger::requireDispatch).status());
            assertEquals(409, assertThrows(ApiException.class, () -> ledger.reconcile("original-session", confirmation())).status());
            assertEquals(409, assertThrows(ApiException.class, () -> ledger.requireTaskStopped("task")).status());
            assertEquals("RUNNING", reopened.get("processSession", "original-session").get("state"));
            ledger.stop("original-session"); assertEquals(List.of(41L), actual.stopped);
            assertThrows(ApiException.class, ledger::requireDispatch, "stopping the recorded process does not prove complete historical coverage");
            ledger.reconcile("original-session", confirmation()); ledger.requireDispatch();
            assertEquals("OBSERVED_ONLY", reopened.get("processSession", "original-session").get("coverage"));
            assertEquals("original", reopened.processObservations("original-session").getFirst().get("processStartedAt"));
        }
    }

    @Test
    void orphanedWriteHistoryStillProtectsItsOriginalWorkerProcesses() throws Exception {
        ProcessFixture actual = new ProcessFixture(); actual.facts.put(41L, new ManagedProcessLedger.ProcessSnapshot(true, "original"));
        try (var store = store(directory.resolve("orphaned-write"))) {
            historical(store, "original-session", 41, "original");
            Map<String, Object> session = store.get("processSession", "original-session"); session.remove("taskId"); session.put("workerId", "original-worker"); store.put("processSession", session);
            store.put("workspaceWriteLease", obj("id", "original-write", "taskId", "deleted-task", "taskExecutionId", "original-root", "scopeKey", "original-scope", "workerId", "original-worker", "state", "UNKNOWN", "protectionReleased", false));
            var ledger = new ManagedProcessLedger(store, 100, "new-core", actual);
            assertNull(store.find("task", "deleted-task")); assertEquals(1, store.workspaceWriteLeases("deleted-task").size());
            assertEquals(1, ledger.taskSessions("deleted-task").size()); assertEquals(1, ledger.taskObservations("deleted-task").size());
            assertEquals(409, assertThrows(ApiException.class, () -> ledger.requireTaskStopped("deleted-task")).status());
            assertEquals(404, assertThrows(ApiException.class, () -> store.taskDispatchRecords("workspaceWriteLease", "deleted-task")).status());
            assertEquals(404, assertThrows(ApiException.class, () -> store.workspaceWriteLeasePage("deleted-task", 0, 30, "")).status());
            assertEquals("UNKNOWN", store.get("workspaceWriteLease", "original-write").get("state")); assertTrue(actual.stopped.isEmpty());
        }
    }

    @Test
    void reusedPidPreservesTheNewProcessAndTheOriginalBirthRecord() throws Exception {
        ProcessFixture actual = new ProcessFixture(); actual.facts.put(42L, new ManagedProcessLedger.ProcessSnapshot(true, "new-birth"));
        try (var store = store(directory.resolve("reuse"))) {
            historical(store, "reused-session", 42, "old-birth"); var ledger = new ManagedProcessLedger(store, 100, "core", actual);
            Map<String, Object> view = ledger.stop("reused-session"); assertEquals(0, actual.stopped.size());
            assertEquals("PID_REUSED", objects(view.get("recordedProcesses")).getFirst().get("observation"));
            assertEquals("old-birth", objects(view.get("recordedProcesses")).getFirst().get("processStartedAt"));
            assertEquals("new-birth", objects(view.get("recordedProcesses")).getFirst().get("currentProcessStartedAt"));
            ledger.reconcile("reused-session", confirmation()); assertTrue(actual.facts.get(42L).alive());
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void legacyLinuxBirthWithAnAmbiguousBootSecondCannotProveReuseOrAuthorizeStop() throws Exception {
        Process child = new ProcessBuilder("node", "-e", "setInterval(() => {}, 1000)").start();
        try (var store = store(directory.resolve("legacy-boot-second"))) {
            Instant observed = child.info().startInstant().orElseThrow();
            historical(store, "old-record", child.pid(), observed.minusSeconds(1).toString());
            var ledger = new ManagedProcessLedger(store);
            var view = ledger.stop("old-record");
            assertEquals("UNVERIFIABLE", objects(view.get("recordedProcesses")).getFirst().get("observation"));
            assertTrue(child.isAlive());
            assertFalse(ledger.dispatchAllowed());
            assertThrows(ApiException.class, () -> ledger.reconcile("old-record", confirmation()));
            child.destroyForcibly();
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            ledger.reconcile("old-record", confirmation());
            ledger.requireDispatch();
        } finally {
            if (child.isAlive()) child.destroyForcibly();
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void originalLinuxClockAndObservedParentSurviveRecoveryAfterBootSecondChanges() throws Exception {
        Path data = directory.resolve("two-jvm-observations");
        Process original = new ProcessBuilder("node", "-e", "setInterval(() => {}, 1000)").start();
        try {
            String id;
            Instant birth = original.info().startInstant().orElseThrow();
            try (var initial = store(data)) {
                var ledger = new ManagedProcessLedger(initial);
                var tracking = ledger.begin("MCP_STDIO", obj("serverId", "fixture"));
                id = tracking.id();
                tracking.starting();
                tracking.launched(original.toHandle());
                var root = initial.processObservations(id).getFirst();
                var session = initial.get("processSession", id);
                var proof = new LinkedHashMap<>(map(root, "linuxBirth"));
                assertFalse(proof.isEmpty());
                assertEquals(session.get("linuxBirth"), proof);
                proof.put("jvmBootSecond", ((Number) proof.get("jvmBootSecond")).longValue() + 1);
                root.putAll(obj("processStartedAt", birth.plusSeconds(1).toString(), "linuxBirth", proof));
                session.putAll(obj("processStartedAt", root.get("processStartedAt"), "linuxBirth", proof));
                initial.commitRecords(Map.of("processSession", List.of(session), "processObservation", List.of(root)), null, null, null);
            }
            try (var reopened = store(data)) {
                var ledger = new ManagedProcessLedger(reopened);
                var snapshot = objects(ledger.detail(id).get("processes")).getFirst();
                assertEquals("LINUX_BOOT_TICKS", snapshot.get("identityBasis"));
                assertEquals("RUNNING", snapshot.get("observation"));
                assertEquals(birth.toString(), snapshot.get("currentProcessStartedAt"));
                assertEquals(birth.plusSeconds(1).toString(), snapshot.get("processStartedAt"));
                assertFalse(ledger.dispatchAllowed());
                assertThrows(ApiException.class, () -> ledger.reconcile(id, confirmation()));
                ledger.stop(id);
                assertTrue(original.waitFor(5, TimeUnit.SECONDS));
                assertFalse(ledger.dispatchAllowed());
                ledger.reconcile(id, confirmation());
                ledger.requireDispatch();
                assertEquals(snapshot.get("processStartedAt"), reopened.processObservations(id).getFirst().get("processStartedAt"));
            }
        } finally {
            if (original.isAlive()) original.destroyForcibly();
            assertTrue(original.waitFor(5, TimeUnit.SECONDS));
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void reusedTicksAndUnverifiableNamespacesDoNotSignalAnUnrelatedProcess() throws Exception {
        Process child = new ProcessBuilder("node", "-e", "setInterval(() => {}, 1000)").start();
        try (var store = store(directory.resolve("same-time-different-ticks"))) {
            String birth = child.info().startInstant().orElseThrow().toString();
            var proof = LinuxProcessBirth.capture(child.pid(), birth);
            assertFalse(proof.isEmpty());
            historical(store, "reused", child.pid(), birth);
            var ledger = new ManagedProcessLedger(store);
            var root = store.processObservations("reused").getFirst();
            var replacement = new LinkedHashMap<>(proof);
            replacement.put("jvmBootSecond", ((Number) proof.get("jvmBootSecond")).longValue() - 1);
            replacement.put("startTicks", ((Number) proof.get("startTicks")).longValue() + ((Number) proof.get("ticksPerSecond")).longValue());
            root.put("linuxBirth", replacement);
            store.put("processObservation", root);
            assertEquals("PID_REUSED", objects(ledger.stop("reused").get("recordedProcesses")).getFirst().get("observation"));
            assertTrue(child.isAlive());
            for (String field : List.of("pidNamespace", "timeNamespace", "bootId", "startTicks")) {
                var invalid = new LinkedHashMap<>(proof);
                invalid.put(field, "unreadable");
                root.put("linuxBirth", invalid);
                store.put("processObservation", root);
                var observation = objects(ledger.stop("reused").get("processes")).getFirst();
                assertEquals("UNVERIFIABLE", observation.get("observation"), field);
                assertEquals("LINUX_PROOF_UNVERIFIED", observation.get("identityBasis"));
                assertThrows(ApiException.class, () -> ledger.reconcile("reused", confirmation()));
                assertTrue(child.isAlive());
            }
            var foreign = new LinkedHashMap<>(proof);
            foreign.put("pidNamespace", "pid:[1]");
            root.put("linuxBirth", foreign);
            store.put("processObservation", root);
            child.destroyForcibly();
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            assertThrows(ApiException.class, () -> ledger.reconcile("reused", confirmation()));
            for (String missing : List.of("startTicks", "pid", "jvmBootSecond")) {
                var incomplete = new LinkedHashMap<>(proof);
                incomplete.remove(missing);
                root.put("linuxBirth", incomplete);
                store.put("processObservation", root);
                assertThrows(ApiException.class, () -> ledger.reconcile("reused", confirmation()), missing);
                assertFalse(ManagedProcessLedger.originalProcessStopped(child.pid(), obj("executorPid", child.pid(),
                    "processStartedAt", birth, "linuxBirth", incomplete)), missing);
            }
            root.put("linuxBirth", proof);
            store.put("processObservation", root);
            ledger.reconcile("reused", confirmation());
        } finally {
            if (child.isAlive()) child.destroyForcibly();
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void actualRestrictedWindowsPidReuseLeavesTheReplacementRunning() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name", "").startsWith("Windows"), "Windows restricted process identity");
        var snapshot = WindowsProcessSnapshot.capture();
        var candidate = ProcessHandle.allProcesses().filter(process -> process.pid() != ProcessHandle.current().pid() && process.isAlive()
            && process.info().startInstant().isEmpty() && !snapshot.getOrDefault(process.pid(), "").isBlank())
            .min(java.util.Comparator.comparing(process -> java.time.Instant.parse(snapshot.get(process.pid()))));
        org.junit.jupiter.api.Assumptions.assumeTrue(candidate.isPresent(), "No restricted live PID on this runner");
        long pid = candidate.orElseThrow().pid(); String replacementBirth = snapshot.get(pid), originalBirth = java.time.Instant.parse(replacementBirth).minusSeconds(1).toString();
        try (var store = store(directory.resolve("restricted-reuse"))) {
            historical(store, "restricted-session", pid, originalBirth);
            var ledger = new ManagedProcessLedger(store);
            Map<String, Object> view = ledger.detail("restricted-session");
            assertEquals("PID_REUSED", objects(view.get("recordedProcesses")).getFirst().get("observation"));
            assertEquals(originalBirth, objects(view.get("recordedProcesses")).getFirst().get("processStartedAt"));
            assertEquals(replacementBirth, objects(view.get("recordedProcesses")).getFirst().get("currentProcessStartedAt"));
            ledger.reconcile("restricted-session", confirmation());
            assertEquals(replacementBirth, WindowsProcessSnapshot.capture().get(pid));
        }
    }

    @Test
    void missingWindowsHandleBirthUsesTheActualNativeBirthWithoutChangingHistory() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name", "").startsWith("Windows"), "Windows native process identity fallback");
        long pid = ProcessHandle.current().pid(); String actualBirth = ProcessHandle.current().info().startInstant().orElseThrow().toString();
        String originalBirth = java.time.Instant.parse(actualBirth).minusSeconds(1).toString();
        ProcessHandle missing = mock(ProcessHandle.class); ProcessHandle.Info information = mock(ProcessHandle.Info.class);
        when(missing.isAlive()).thenReturn(true); when(missing.info()).thenReturn(information); when(information.startInstant()).thenReturn(java.util.Optional.empty());
        try (var handles = mockStatic(ProcessHandle.class, CALLS_REAL_METHODS); var store = store(directory.resolve("missing-handle-birth"))) {
            handles.when(() -> ProcessHandle.of(pid)).thenReturn(java.util.Optional.of(missing));
            historical(store, "missing-handle-session", pid, originalBirth); var ledger = new ManagedProcessLedger(store);
            var view = ledger.detail("missing-handle-session"); var observation = objects(view.get("recordedProcesses")).getFirst();
            assertEquals("PID_REUSED", observation.get("observation")); assertEquals(actualBirth, observation.get("currentProcessStartedAt"));
            assertEquals(originalBirth, observation.get("processStartedAt")); ledger.reconcile("missing-handle-session", confirmation());
            assertEquals(originalBirth, store.processObservations("missing-handle-session").getFirst().get("processStartedAt"));
            verify(missing, never()).destroyForcibly();
        }
    }

    @Test
    void failedWindowsSnapshotStillRejectsAnUnverifiableLivePid() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name", "").startsWith("Windows"), "Windows native process identity failure");
        long pid = ProcessHandle.current().pid(); String birth = ProcessHandle.current().info().startInstant().orElseThrow().toString();
        ProcessHandle missing = mock(ProcessHandle.class); ProcessHandle.Info information = mock(ProcessHandle.Info.class);
        when(missing.isAlive()).thenReturn(true); when(missing.info()).thenReturn(information); when(information.startInstant()).thenReturn(java.util.Optional.empty());
        try (var handles = mockStatic(ProcessHandle.class, CALLS_REAL_METHODS); var nativeSnapshot = mockStatic(WindowsProcessSnapshot.class); var store = store(directory.resolve("failed-native-snapshot"))) {
            handles.when(() -> ProcessHandle.of(pid)).thenReturn(java.util.Optional.of(missing));
            nativeSnapshot.when(WindowsProcessSnapshot::capture).thenThrow(new IllegalStateException("Actual fixture native snapshot unavailable"));
            historical(store, "unverifiable-session", pid, birth); var ledger = new ManagedProcessLedger(store);
            assertEquals("UNVERIFIABLE", objects(ledger.detail("unverifiable-session").get("recordedProcesses")).getFirst().get("observation"));
            assertEquals(409, assertThrows(ApiException.class, () -> ledger.reconcile("unverifiable-session", confirmation())).status());
            assertEquals(birth, store.processObservations("unverifiable-session").getFirst().get("processStartedAt")); verify(missing, never()).destroyForcibly();
        }
    }

    @Test
    void missingBirthAndFailedObservationCannotBeClaimedAsStopped() throws Exception {
        ProcessFixture actual = new ProcessFixture(); actual.facts.put(43L, new ManagedProcessLedger.ProcessSnapshot(true, "known-current-birth"));
        try (var store = store(directory.resolve("unknown-birth"))) {
            historical(store, "unknown-session", 43, ""); var ledger = new ManagedProcessLedger(store, 100, "core", actual);
            assertEquals("UNVERIFIABLE", objects(ledger.detail("unknown-session").get("processes")).getFirst().get("observation"));
            ledger.stop("unknown-session"); assertTrue(actual.stopped.isEmpty());
            assertThrows(ApiException.class, () -> ledger.reconcile("unknown-session", confirmation()));
            actual.unavailable = true;
            assertEquals("OBSERVATION_FAILED", objects(ledger.detail("unknown-session").get("processes")).getFirst().get("observation"));
            assertThrows(ApiException.class, () -> ledger.reconcile("unknown-session", confirmation()));
            actual.unavailable = false; actual.facts.put(43L, new ManagedProcessLedger.ProcessSnapshot(false, ""));
            ledger.reconcile("unknown-session", confirmation()); ledger.requireDispatch();
        }
    }

    @Test
    void missingCurrentBirthIsAlsoUnverifiableAndNeverSignalled() throws Exception {
        ProcessFixture actual = new ProcessFixture(); actual.facts.put(44L, new ManagedProcessLedger.ProcessSnapshot(true, ""));
        try (var store = store(directory.resolve("missing-current-birth"))) {
            historical(store, "missing-current", 44, "original-birth"); var ledger = new ManagedProcessLedger(store, 100, "core", actual);
            ledger.stop("missing-current"); assertTrue(actual.stopped.isEmpty());
            assertThrows(ApiException.class, () -> ledger.reconcile("missing-current", confirmation()));
            assertEquals("UNVERIFIABLE", objects(ledger.detail("missing-current").get("processes")).getFirst().get("observation"));
        }
    }

    @Test
    void displayLimitsDoNotHideARecordedLiveDescendantFromTheGate() throws Exception {
        ProcessFixture actual = new ProcessFixture(); actual.facts.put(55L, new ManagedProcessLedger.ProcessSnapshot(true, "child-birth"));
        try (var store = store(directory.resolve("display-limit"))) {
            historical(store, "many-processes", 50, "root-birth");
            store.put("processObservation", obj("id", "oldest-child", "sessionId", "many-processes", "pid", 55L, "processStartedAt", "child-birth", "role", "DESCENDANT"));
            for (long pid = 1000; pid < 1060; pid++) store.put("processObservation", obj("id", "exited-" + pid, "sessionId", "many-processes", "pid", pid, "processStartedAt", "old-" + pid, "role", "DESCENDANT"));
            var ledger = new ManagedProcessLedger(store, 100, "core", actual); Map<String, Object> view = ledger.detail("many-processes");
            assertEquals(62, view.get("observedProcessCount")); assertEquals(50, objects(view.get("recordedProcesses")).size());
            assertEquals(62, ledger.taskObservations("task").size(), "Export must preserve original observations beyond the display limit");
            assertEquals(1L, view.get("unconfirmedProcessCount")); assertTrue(bool(view, "processesTruncated", false));
            assertThrows(ApiException.class, () -> ledger.reconcile("many-processes", confirmation()));
            ledger.stop("many-processes"); assertEquals(List.of(55L), actual.stopped);
        }
    }

    @Test
    void stoppingLongHistoryBoundsSystemSnapshotsWithoutSignallingUnknownOrReusedProcesses() throws Exception {
        class HistoryAccess implements ManagedProcessLedger.ProcessAccess {
            final Map<Long, ManagedProcessLedger.ProcessSnapshot> facts = new HashMap<>();
            final List<Long> stopped = new ArrayList<>();
            boolean inspecting, snapshotLoaded;
            int systemSnapshots;
            @Override public ManagedProcessLedger.Inspection inspection() {
                if (inspecting) return () -> {};
                inspecting = true; snapshotLoaded = false;
                return () -> { inspecting = false; snapshotLoaded = false; };
            }
            @Override public ManagedProcessLedger.ProcessSnapshot inspect(long pid) {
                var fact = facts.getOrDefault(pid, new ManagedProcessLedger.ProcessSnapshot(false, ""));
                if (!fact.alive() && (!inspecting || !snapshotLoaded)) { systemSnapshots++; snapshotLoaded = true; }
                return fact;
            }
            @Override public void stop(long pid, String birth) { stopped.add(pid); facts.put(pid, new ManagedProcessLedger.ProcessSnapshot(false, "")); }
        }
        HistoryAccess actual = new HistoryAccess();
        actual.facts.put(55L, new ManagedProcessLedger.ProcessSnapshot(true, "original-child"));
        actual.facts.put(56L, new ManagedProcessLedger.ProcessSnapshot(true, "replacement-child"));
        actual.facts.put(57L, new ManagedProcessLedger.ProcessSnapshot(true, ""));
        try (var store = store(directory.resolve("stop-history"))) {
            historical(store, "stop-history", 50, "root-birth");
            for (long pid = 1000; pid < 1060; pid++) store.put("processObservation", obj("id", "exited-" + pid, "sessionId", "stop-history", "pid", pid, "processStartedAt", "old-" + pid, "role", "DESCENDANT"));
            for (long pid = 55; pid <= 57; pid++) store.put("processObservation", obj("id", "child-" + pid, "sessionId", "stop-history", "pid", pid,
                "processStartedAt", pid == 55 ? "original-child" : "old-child", "role", "DESCENDANT"));
            var ledger = new ManagedProcessLedger(store, 100, "core", actual);
            Map<String, Object> view = ledger.stop("stop-history");
            assertTrue(actual.systemSnapshots <= 4, "Stopping 64 recorded identities must not enumerate the system separately for every exited PID; observed " + actual.systemSnapshots);
            assertEquals(List.of(55L), actual.stopped); assertEquals(64, view.get("observedProcessCount"));
            assertEquals(1L, view.get("unconfirmedProcessCount")); assertFalse(bool(view, "observedProcessesStopped", true));
            assertEquals("UNVERIFIABLE", objects(view.get("processes")).getFirst().get("observation"));
            assertTrue(actual.facts.get(56L).alive()); assertTrue(actual.facts.get(57L).alive());
            assertEquals(409, assertThrows(ApiException.class, () -> ledger.reconcile("stop-history", confirmation())).status());
        }
    }

    @Test
    void unattemptedLaunchAndMissingPidReceiptHaveDifferentRecoveryBoundaries() throws Exception {
        Path data = directory.resolve("launch-gaps"); String unattempted, attempted;
        try (var initial = store(data)) {
            var ledger = new ManagedProcessLedger(initial);
            unattempted = ledger.begin("WORKER", obj()).id();
            var pending = ledger.begin("WORKER", obj()); attempted = pending.id(); pending.starting();
        }
        try (var reopened = store(data)) {
            var ledger = new ManagedProcessLedger(reopened); ledger.recoverWorkers();
            assertEquals("NOT_STARTED", reopened.get("processSession", unattempted).get("launchReceipt"));
            assertEquals("CLOSED", reopened.get("processSession", unattempted).get("state"));
            assertEquals("MISSING", reopened.get("processSession", attempted).get("launchReceipt"));
            assertEquals(1, ledger.snapshot().get("pendingCount")); assertThrows(ApiException.class, ledger::requireDispatch);
            assertEquals(400, assertThrows(ApiException.class, () -> ledger.reconcile(attempted, obj("processesStopped", true, "note", "No PID was returned"))).status());
            ledger.reconcile(attempted, confirmation()); ledger.requireDispatch();
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void resnapshotKeepsOneRecordPerLinuxBirthEvenWhenUtcLabelsCollide() throws Exception {
        ProcessHandle root = ProcessHandle.current();
        Process child = new ProcessBuilder("node", "-e", "setInterval(() => {}, 1000)").start();
        try (var store = store(directory.resolve("clock-collision"))) {
            String rootBirth = root.info().startInstant().orElseThrow().toString();
            String childBirth = child.info().startInstant().orElseThrow().toString();
            var observation = obj("pid", child.pid(), "processStartedAt", childBirth, "observedFromPid", root.pid(), "observedFromStartedAt", rootBirth);
            var requests = new ArrayList<Long>();
            var snapshot = new ManagedProcessLedger.ProcessAccess() {
                @Override public boolean linuxClock() { return true; }
                @Override public ManagedProcessLedger.ProcessSnapshot inspect(long pid) {
                    return new ManagedProcessLedger.ProcessSnapshot(requests.isEmpty(), pid == root.pid() ? rootBirth : childBirth);
                }
                @Override public List<Map<String, Object>> descendants(long pid, String startedAt) {
                    return pid == root.pid() ? List.of(observation, observation) : List.of();
                }
                @Override public void stop(long pid, String startedAt) { requests.add(pid); }
            };
            var ledger = new ManagedProcessLedger(store, Long.MAX_VALUE, "core", snapshot);
            var tracking = ledger.begin("WORKER", obj());
            tracking.starting();
            tracking.launched(root);
            tracking.observed(observation, "WORKER_PIPE");
            var earlier = store.processObservations(tracking.id()).getFirst();
            var proof = map(earlier, "linuxBirth");
            proof.put("jvmBootSecond", ((Number) proof.get("jvmBootSecond")).longValue() - 1);
            proof.put("startTicks", ((Number) proof.get("startTicks")).longValue() + ((Number) proof.get("ticksPerSecond")).longValue());
            store.put("processObservation", earlier);
            tracking.failed();
            ledger.stop(tracking.id());
            var children = store.processObservationsForPid(tracking.id(), child.pid());
            assertEquals(2, children.size());
            assertEquals("RECOVERY_SNAPSHOT", children.getFirst().get("origin"));
            assertNotEquals(earlier.get("id"), children.getFirst().get("id"));
            assertEquals(childBirth, children.getFirst().get("processStartedAt"));
            assertEquals(earlier.get("id"), children.getLast().get("id"));
            assertEquals("WORKER_PIPE", children.getLast().get("origin"));
            assertEquals(List.of(child.pid()), requests);
        } finally {
            if (child.isAlive()) child.destroyForcibly();
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void registeringChildrenChecksOnlyTheirOriginalSourceAndTheIndexedSessionLimit() throws Exception {
        Path data = directory.resolve("process-observation-limit");
        try (var store = new ExecutionStore(mapper, data.toString()) {
            @Override synchronized List<Map<String, Object>> processObservations(String sessionId) {
                throw new AssertionError("Registering a child must not decode the entire session history");
            }
        }) {
            var ledger = new ManagedProcessLedger(store, 100, "core", new ProcessFixture());
            ProcessHandle root = mock(ProcessHandle.class);
            ProcessHandle.Info info = mock(ProcessHandle.Info.class);
            Instant birth = Instant.parse("2026-12-01T00:00:00Z");
            when(root.pid()).thenReturn(200L);
            when(root.info()).thenReturn(info);
            when(info.startInstant()).thenReturn(Optional.of(birth));
            var tracking = ledger.begin("WORKER", obj());
            var child = obj("pid", 201L, "processStartedAt", "first", "observedFromPid", 0L, "observedFromStartedAt", "");
            assertEquals(403, assertThrows(ApiException.class, () -> tracking.observed(child, "WORKER_PIPE")).status());
            tracking.starting();
            tracking.launched(root);
            child.put("observedFromPid", root.pid());
            child.put("observedFromStartedAt", birth.toString());
            tracking.observed(child, "WORKER_PIPE");
            var descendant = obj("pid", 202L, "processStartedAt", "second", "observedFromPid", 201L, "observedFromStartedAt", "wrong");
            assertEquals(403, assertThrows(ApiException.class, () -> tracking.observed(descendant, "WORKER_PIPE")).status());
            descendant.put("observedFromStartedAt", "first");
            tracking.observed(descendant, "WORKER_PIPE");
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite"));
                 var fill = db.prepareStatement("""
                     WITH RECURSIVE ids(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM ids WHERE i<32764)
                     INSERT INTO entities(kind,id,body)
                     SELECT 'processObservation','fixture-' || i,json_object('sessionId',?,'pid',100000+i) FROM ids
                     """)) {
                fill.setString(1, tracking.id());
                assertEquals(32_764, fill.executeUpdate());
            }
            store.put("processObservation", obj("id", "other", "pid", 203L, "processStartedAt", "foreign", "sessionId", "other-session"));
            var next = obj("pid", 204L, "processStartedAt", "last", "observedFromPid", 203L, "observedFromStartedAt", "foreign");
            assertEquals(403, assertThrows(ApiException.class, () -> tracking.observed(next, "WORKER_PIPE")).status());
            next.putAll(obj("observedFromPid", 202L, "observedFromStartedAt", "second"));
            tracking.observed(next, "WORKER_PIPE");
            tracking.observed(next, "CORE_SNAPSHOT");
            next.put("pid", 205L);
            assertEquals(409, assertThrows(ApiException.class, () -> tracking.observed(next, "WORKER_PIPE")).status());
        }
        try (var reopened = store(data)) {
            var records = reopened.processObservations(str(reopened.list("processSession").getFirst(), "id"));
            assertEquals(32_768, records.size());
            assertEquals(204, records.getFirst().get("pid"));
            assertEquals("WORKER_PIPE", records.getFirst().get("origin"));
        }
    }

    @Test
    void lateObservationReopensTheGateAndPreservesPreviousReconciliations() throws Exception {
        ProcessFixture actual = new ProcessFixture();
        try (var store = store(directory.resolve("late-observation"))) {
            var ledger = new ManagedProcessLedger(store, 100, "core", actual); var tracking = ledger.begin("WORKER", obj());
            assertEquals(409, assertThrows(ApiException.class, () -> ledger.stop(tracking.id())).status());
            tracking.starting(); tracking.launched(ProcessHandle.current()); tracking.finished(true);
            ledger.reconcile(tracking.id(), confirmation()); ledger.reconcile(tracking.id(), confirmation());
            assertEquals(1, objects(store.get("processSession", tracking.id()).get("reconciliations")).size());
            assertEquals(409, assertThrows(ApiException.class, () -> ledger.reconcile(tracking.id(), obj("processesStopped", true, "coverageChecked", true, "note", "Replacement assertion"))).status());
            actual.facts.put(55L, new ManagedProcessLedger.ProcessSnapshot(true, "late-child"));
            tracking.observed(obj("pid", 55L, "processStartedAt", "late-child", "observedFromPid", ProcessHandle.current().pid(),
                "observedFromStartedAt", ProcessHandle.current().info().startInstant().orElseThrow().toString()), "WORKER_PIPE");
            assertEquals("UNKNOWN", str(store.get("processSession", tracking.id()), "state")); assertThrows(ApiException.class, ledger::requireDispatch);
            assertEquals(1, objects(store.get("processSession", tracking.id()).get("reconciliations")).size());
            ledger.stop(tracking.id()); assertEquals(List.of(55L), actual.stopped);
            Map<String, Object> next = obj("processesStopped", true, "coverageChecked", true, "note", "Late child and coverage checked again");
            ledger.reconcile(tracking.id(), next); ledger.requireDispatch();
            tracking.finished(false); ledger.stop(tracking.id()); ledger.requireDispatch();
            assertEquals("RECONCILED", str(store.get("processSession", tracking.id()), "state"), "Late cleanup and repeated stop must preserve a completed coverage receipt");
            var history = objects(store.get("processSession", tracking.id()).get("reconciliations")); assertEquals(2, history.size());
            assertEquals(confirmation().get("note"), history.getFirst().get("note")); assertEquals(next.get("note"), history.getLast().get("note"));
        }
    }

    @Test
    void realProcessRemainsBlockedAcrossStoreReopenAndForeignObservationIsRejected() throws Exception {
        Path data = directory.resolve("real-reopen"), script = directory.resolve("live.mjs");
        Files.writeString(script, "setInterval(()=>{},1000);\n");
        Process original = new ProcessBuilder("node", script.toString()).start(); String sessionId, birth = original.info().startInstant().orElseThrow().toString();
        try {
            try (var initial = store(data)) {
                var ledger = new ManagedProcessLedger(initial); var tracking = ledger.begin("WORKER", obj()); sessionId = tracking.id(); tracking.starting(); tracking.launched(original.toHandle());
                assertEquals(403, assertThrows(ApiException.class, () -> tracking.observed(obj("pid", original.pid() + 1, "processStartedAt", birth,
                    "observedFromPid", 99999L, "observedFromStartedAt", "foreign"), "WORKER_PIPE")).status());
                assertEquals(1, initial.processObservations(sessionId).size());
            }
            try (var reopened = store(data)) {
                var ledger = new ManagedProcessLedger(reopened);
                assertThrows(ApiException.class, ledger::requireDispatch);
                assertThrows(ApiException.class, () -> ledger.reconcile(sessionId, confirmation())); assertTrue(original.isAlive());
                ledger.stop(sessionId); assertTrue(original.waitFor(5, TimeUnit.SECONDS)); assertFalse(original.isAlive());
                ledger.reconcile(sessionId, confirmation()); ledger.requireDispatch();
                List<Map<String, Object>> recorded = reopened.processObservations(sessionId);
                Map<String, Object> root = recorded.stream().filter(item -> "ROOT".equals(str(item, "role")) && ((Number) item.get("pid")).longValue() == original.pid()).findFirst().orElseThrow();
                assertEquals(birth, root.get("processStartedAt"));
            }
        } finally { if (original.isAlive()) original.destroyForcibly(); assertTrue(original.waitFor(5, TimeUnit.SECONDS)); }
    }

    @Test
    void currentCoreCannotBeKilledOrAcknowledgedAsAnOldStoppedProcess() throws Exception {
        try (var store = store(directory.resolve("current-core"))) {
            String birth = ProcessHandle.current().info().startInstant().orElseThrow().toString();
            historical(store, "legacy-core", ProcessHandle.current().pid(), birth); var ledger = new ManagedProcessLedger(store);
            assertEquals("CURRENT_CORE", objects(ledger.stop("legacy-core").get("processes")).getFirst().get("observation"));
            assertThrows(ApiException.class, () -> ledger.reconcile("legacy-core", confirmation())); assertTrue(ProcessHandle.current().isAlive());
        }
    }

    @Test
    void intentPersistenceFailurePreventsStartingAnActualWorker() throws Exception {
        Path data = directory.resolve("intent-failure");
        try (var store = store(data)) {
            var runtime = new ProcessWorkspaceRuntime(mapper, data.toString()); var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); catalog.nodes().localNode();
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var sql = db.createStatement()) {
                sql.execute("CREATE TRIGGER reject_process_intent BEFORE INSERT ON entities WHEN new.kind='processSession' BEGIN SELECT RAISE(ABORT,'injected process intent failure'); END");
            }
            List<Long> before = ProcessHandle.current().descendants().map(ProcessHandle::pid).sorted().toList();
            assertThrows(RuntimeException.class, () -> runtime.startWorker(store, catalog.nodes())); assertFalse(store.healthy());
            assertEquals(before, ProcessHandle.current().descendants().map(ProcessHandle::pid).sorted().toList());
            assertTrue(store.list("worker").isEmpty()); assertTrue(store.list("processObservation").isEmpty()); runtime.closeProcess();
        }
    }

    @Test
    void pidReceiptFailureKeepsTheOriginalStartIntentAndStopsTheLaunchedWorker() throws Exception {
        Path data = directory.resolve("pid-failure"); String originalIntent;
        try (var store = store(data)) {
            var runtime = new ProcessWorkspaceRuntime(mapper, data.toString()); var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator()); catalog.nodes().localNode();
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var sql = db.createStatement()) {
                sql.execute("CREATE TRIGGER reject_process_pid BEFORE INSERT ON entities WHEN new.kind='processObservation' BEGIN SELECT RAISE(ABORT,'injected PID receipt failure'); END");
            }
            List<Long> before = ProcessHandle.current().descendants().map(ProcessHandle::pid).sorted().toList();
            assertThrows(RuntimeException.class, () -> runtime.startWorker(store, catalog.nodes())); assertFalse(store.healthy());
            assertEquals(before, ProcessHandle.current().descendants().map(ProcessHandle::pid).sorted().toList());
            assertEquals(1, store.list("processSession").size()); Map<String, Object> intent = store.list("processSession").getFirst(); originalIntent = str(intent, "id");
            assertEquals("START_REQUESTED", intent.get("launchPhase")); assertEquals("MISSING", intent.get("launchReceipt")); assertFalse(intent.containsKey("pid"));
            assertTrue(store.list("worker").isEmpty()); assertTrue(store.list("modelRequest").isEmpty());
        }
        try (var reopened = store(data)) {
            var ledger = new ManagedProcessLedger(reopened); ledger.recoverWorkers();
            assertThrows(ApiException.class, ledger::requireDispatch); assertEquals(originalIntent, str(objects(ledger.snapshot().get("sessions")).getFirst(), "id"));
        }
    }

    @Test
    void schemaFourMigratesProcessIndexesWithoutChangingOriginalEffects() throws Exception {
        Path data = directory.resolve("migration");
        try (var initial = store(data)) { initial.put("operation", obj("id", "original", "state", "UNKNOWN", "dispatchCount", 1, "taskId", "task")); }
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var sql = db.createStatement()) {
            sql.execute("DROP INDEX entities_process_session_owner"); sql.execute("DROP INDEX entities_process_observation_session"); sql.execute("PRAGMA user_version=4");
        }
        try (var reopened = store(data)) {
            assertEquals("UNKNOWN", reopened.get("operation", "original").get("state")); assertEquals(1, reopened.get("operation", "original").get("dispatchCount"));
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var sql = db.createStatement()) {
                try (var version = sql.executeQuery("PRAGMA user_version")) { assertTrue(version.next()); assertEquals(ExecutionStore.SCHEMA_VERSION, version.getInt(1)); }
                try (var index = sql.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE name IN ('entities_process_session_owner','entities_process_observation_session')")) { assertTrue(index.next()); assertEquals(2, index.getInt(1)); }
            }
        }
    }

    @Test
    void realLegacyProcessBlocksTaskCheckboxUntilProcessAndCoverageAreChecked() throws Exception {
        Path data = directory.resolve("legacy-task"), script = directory.resolve("legacy-live.mjs"); Files.writeString(script, "setInterval(()=>{},1000);\n");
        Process original = new ProcessBuilder("node", script.toString()).start();
        WorkbenchEngine engine = null; ExecutionStore reopened = null;
        try {
            String birth = original.info().startInstant().orElseThrow().toString();
            try (var initial = store(data)) {
                var runtime = new dev.agentworkbench.runtime.WorkspaceRuntime(mapper, data.toString()); var nodes = new ExecutionNodes(initial, runtime); var node = nodes.localNode();
                initial.put("worker", obj("id", "original-worker", "executionNodeId", node.get("id"), "epoch", 1, "state", "RUNNING", "deployment", "LOCAL_PROCESS",
                    "pid", original.pid(), "processStartedAt", birth, "protocolVersion", 1, "expiresAt", java.time.Instant.now().plusSeconds(30).toString()));
                initial.createTask(obj("id", "old-task", "projectId", "fixture-project", "state", "UNKNOWN", "workspace", directory.toString(), "budget", obj("usedCalls", 3), "plan", List.of(), "evidence", new ArrayList<>()));
                initial.put("operation", obj("id", "old-operation", "taskId", "old-task", "state", "UNKNOWN", "workerLeaseId", "old-lease"));
                initial.put("workerLease", obj("id", "old-lease", "taskId", "old-task", "workerId", "original-worker", "executionNodeId", node.get("id"),
                    "operationKind", "operation", "operationId", "old-operation", "state", "UNKNOWN", "stopState", "UNKNOWN"));
            }
            reopened = store(data); var runtime = new ProcessWorkspaceRuntime(mapper, data.toString()); var catalog = new WorkbenchCatalog(reopened, runtime, new PlanValidator());
            engine = new WorkbenchEngine(reopened, catalog, runtime, new ResourceManager(), mapper); engine.recover();
            WorkbenchEngine active = engine;
            Map<String, Object> taskConfirmation = obj("processesStopped", true, "sideEffectsChecked", true,
                "note", "This declaration must not bypass the original live process", "modelRequestReconciliations",
                List.of());
            assertEquals(409, assertThrows(ApiException.class, () -> active.action("old-task", "reconcile", taskConfirmation)).status()); assertTrue(original.isAlive());
            assertEquals("UNKNOWN", reopened.get("task", "old-task").get("state")); assertEquals("UNKNOWN", reopened.get("workerLease", "old-lease").get("state"));
            String sessionId = "legacy-worker-original-worker"; active.processRecoveryAction(sessionId, "stop", obj());
            assertTrue(original.waitFor(5, TimeUnit.SECONDS)); assertFalse(original.isAlive());
            assertThrows(ApiException.class, () -> active.action("old-task", "reconcile", taskConfirmation));
            active.processRecoveryAction(sessionId, "reconcile", confirmation());
            assertEquals("UNKNOWN", reopened.get("operation", "old-operation").get("state")); assertEquals(3, map(reopened.get("task", "old-task"), "budget").get("usedCalls"));
            assertEquals("PAUSED", active.action("old-task", "reconcile", taskConfirmation).get("state"));
            assertEquals("RECONCILED", reopened.get("workerLease", "old-lease").get("state")); assertEquals("LEGACY_NO_LIST", reopened.get("processSession", sessionId).get("coverage"));
            assertTrue(reopened.list("modelRequest").isEmpty());
        } finally {
            if (engine != null) engine.shutdown(); if (reopened != null) reopened.close();
            if (original.isAlive()) original.destroyForcibly(); assertTrue(original.waitFor(5, TimeUnit.SECONDS));
        }
    }
}
