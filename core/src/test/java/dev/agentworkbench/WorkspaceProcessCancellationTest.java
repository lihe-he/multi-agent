package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 原子进程真实退出后，系统快照可能暂时仍显示该进程。
 */
class WorkspaceProcessCancellationTest {
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    @TempDir Path workspace;
    private final Map<Long, String> births = new ConcurrentHashMap<>();
    private ProcessHandle child;
    private long parentPid;
    private int stoppedChecks;
    private boolean parentExited;

    private WorkspaceRuntime detachedChildRuntime() throws IOException {
        Files.writeString(workspace.resolve("child.mjs"), """
            import {existsSync, renameSync, writeFileSync} from 'node:fs';
            writeFileSync('pid.tmp', String(process.pid));
            renameSync('pid.tmp', 'child-pid');
            setInterval(() => { if (existsSync('release-child')) process.exit(0); }, 10);
            setTimeout(() => process.exit(2), 60000);
            """);
        Files.writeString(workspace.resolve("parent.mjs"), """
            import {spawn} from 'node:child_process';
            import {existsSync, writeFileSync} from 'node:fs';
            writeFileSync('parent-pid', String(process.pid));
            spawn(process.execPath, ['child.mjs'], {detached:true, windowsHide:true, stdio:'ignore'}).unref();
            const wait = setInterval(() => {
                if (existsSync('release-parent')) { clearInterval(wait); process.exit(0); }
            }, 10);
            setTimeout(() => process.exit(2), 60000);
            """);
        return new WorkspaceRuntime(new ObjectMapper(), workspace.resolve("data").toString());
    }

    @AfterEach
    void stopDetachedChild() throws Exception {
        if (child != null && child.isAlive()) {
            child.destroyForcibly();
            child.onExit().get(5, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest(name = "parentAlreadyExited={0}, persistentLag={1}, expected={2}")
    @CsvSource({"false,false,CANCELLED", "true,false,CANCELLED", "false,true,UNKNOWN", "true,true,UNKNOWN"})
    void cancellationRequiresConfirmationOfTheOriginalChild(boolean parentAlreadyExited, boolean persistentLag, String expected) throws Exception {
        parentExited = parentAlreadyExited;
        WorkspaceRuntime runtime = detachedChildRuntime();
        runtime.observeProcesses(facts -> births.put(((Number) facts.get("pid")).longValue(), (String) facts.get("processStartedAt")));
        Map<String, Object> result;
        try (var ledger = mockStatic(ManagedProcessLedger.class, CALLS_REAL_METHODS)) {
            ledger.when(() -> ManagedProcessLedger.observedProcessStopped(anyLong(), anyString())).thenAnswer(query -> {
                boolean stopped = (boolean) query.callRealMethod();
                long pid = query.getArgument(0);
                if (!stopped || child == null || child.pid() != pid || !births.get(pid).equals(query.getArgument(1))) return stopped;
                stoppedChecks++;
                return !persistentLag && stoppedChecks > 1;
            });
            String command = "node parent.mjs; " + (WINDOWS ? "Start-Sleep -Seconds 60" : "sleep 60");
            result = runtime.verify(workspace.toString(), command, this::cancel, ignored -> {});
            assertNotNull(child, result.toString());
            assertFalse(child.isAlive());
        }
        assertTrue(ManagedProcessLedger.observedProcessStopped(child.pid(), births.get(child.pid())));
        assertTrue(stoppedChecks > 0, "The original child must have actually stopped before injecting snapshot lag");
        assertEquals(true, result.get("outputComplete"));
        assertEquals(expected, result.get("status"), result.toString());
        if (!persistentLag) assertTrue(stoppedChecks >= 2, "Cancellation requires a fresh process snapshot");
    }

    @Test
    void cancellationRemainsUnknownWhenRootExitsBeforeTheFirstChildSnapshot() throws Exception {
        WorkspaceRuntime runtime = detachedChildRuntime();
        long javaPid = ProcessHandle.current().pid();
        runtime.observeProcesses(facts -> {
            long observedFromPid = ((Number) facts.get("observedFromPid")).longValue();
            if (observedFromPid != javaPid) return;

            long rootPid = ((Number) facts.get("pid")).longValue();
            ProcessHandle root = ProcessHandle.of(rootPid).orElseThrow();
            awaitCondition(() -> Files.isRegularFile(workspace.resolve("child-pid")), "detached child did not start");
            try {
                long childPid = Long.parseLong(Files.readString(workspace.resolve("child-pid")));
                child = ProcessHandle.of(childPid).orElseThrow();
                Files.writeString(workspace.resolve("release-parent"), "release");
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            awaitCondition(() -> !root.isAlive(), "root process did not exit before its first child snapshot");
        });

        String command = WINDOWS ? "node parent.mjs" : "exec node parent.mjs";
        Map<String, Object> result = runtime.verify(workspace.toString(), command, () -> child != null && child.isAlive(), ignored -> {});
        assertNotNull(child, result.toString());
        assertTrue(child.isAlive(), "The detached child was not in any confirmed process snapshot");
        assertEquals("UNKNOWN", result.get("status"), result.toString());
    }

    @Test
    void cancellationRemainsUnknownWhenRootExitsDuringTheTerminationSnapshot() throws Exception {
        WorkspaceRuntime runtime = detachedChildRuntime();
        long currentPid = ProcessHandle.current().pid();
        AtomicLong commandPid = new AtomicLong(-1);
        AtomicBoolean cancellationRequested = new AtomicBoolean();
        runtime.observeProcesses(facts -> {
            if (((Number) facts.get("observedFromPid")).longValue() == currentPid) {
                commandPid.set(((Number) facts.get("pid")).longValue());
            }
        });

        String command = WINDOWS ? "node parent.mjs" : "exec node parent.mjs";
        Map<String, Object> result;
        try (var ledger = mockStatic(ManagedProcessLedger.class, CALLS_REAL_METHODS)) {
            ledger.when(() -> ManagedProcessLedger.verifiedDescendants(any(ProcessHandle.class), anyString()))
                .thenAnswer(query -> {
                    ProcessHandle root = query.getArgument(0);
                    if (root.pid() != commandPid.get()) return query.callRealMethod();
                    if (!cancellationRequested.get()) return Optional.of(List.of());

                    Files.writeString(workspace.resolve("release-parent"), "release");
                    awaitCondition(() -> !root.isAlive(), "root process did not exit during the termination snapshot");
                    return query.callRealMethod();
                });

            result = runtime.verify(workspace.toString(), command, () -> {
                Path childPidFile = workspace.resolve("child-pid");
                if (!Files.isRegularFile(childPidFile) || commandPid.get() < 0) return false;
                try {
                    long pid = Long.parseLong(Files.readString(childPidFile));
                    child = ProcessHandle.of(pid).orElseThrow();
                    cancellationRequested.set(true);
                    return true;
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }, ignored -> {});

            assertNotNull(child, result.toString());
            assertTrue(child.isAlive(), "The unobserved detached child must remain alive until test cleanup");
            assertEquals("UNKNOWN", result.get("status"), result.toString());
        }
    }

    @Test
    void cancellationArrivingDuringTheFinalChildCheckTakesPrecedenceOverSuccess() {
        WorkspaceRuntime runtime = new WorkspaceRuntime(new ObjectMapper(), workspace.resolve("data").toString());
        AtomicBoolean cancelled = new AtomicBoolean();
        try (var ledger = mockStatic(ManagedProcessLedger.class, CALLS_REAL_METHODS)) {
            ledger.when(() -> ManagedProcessLedger.observedProcessStopped(anyLong(), anyString())).thenAnswer(query -> {
                boolean stopped = (boolean) query.callRealMethod();
                if (stopped) {
                    stoppedChecks++;
                    cancelled.set(true);
                }
                return stopped;
            });
            String command = "node -e \"setTimeout(() => {}, 800)\"; exit 0";
            Map<String, Object> result = runtime.verify(workspace.toString(), command, cancelled::get, ignored -> {});
            assertTrue(cancelled.get(), "The last check must observe a stopped child");
            assertEquals(0, result.get("exitCode"));
            assertEquals("CANCELLED", result.get("status"), result.toString());
            assertTrue(stoppedChecks >= 2, "The final snapshot must include children registered by the stop thread");
        }
    }

    @Test
    void missingBirthOfAPreviouslySeenChildPreventsCancellationConfirmation() {
        ProcessHandle unknown = mock(ProcessHandle.class);
        ProcessHandle.Info info = mock(ProcessHandle.Info.class);
        when(unknown.pid()).thenReturn((long) Integer.MAX_VALUE);
        when(unknown.info()).thenReturn(info);
        when(info.startInstant()).thenReturn(Optional.empty());
        WorkspaceRuntime runtime = new WorkspaceRuntime(new ObjectMapper(), workspace.resolve("data").toString());
        runtime.observeProcesses(facts -> births.put(((Number) facts.get("pid")).longValue(), (String) facts.get("processStartedAt")));
        try (var ledger = mockStatic(ManagedProcessLedger.class, CALLS_REAL_METHODS)) {
            ledger.when(() -> ManagedProcessLedger.originalDescendants(any(ProcessHandle.class), anyString())).thenReturn(List.of(unknown));
            ledger.when(() -> ManagedProcessLedger.observedProcessStopped(unknown.pid(), "")).thenReturn(true);
            String command = WINDOWS ? "Start-Sleep -Seconds 60" : "exec sleep 60";
            Map<String, Object> result = runtime.verify(workspace.toString(), command, () -> true, ignored -> {});
            assertEquals("", births.get(unknown.pid()));
            assertEquals("UNKNOWN", result.get("status"), result.toString());
        }
    }

    private static void awaitCondition(BooleanSupplier condition, String failureMessage) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            try { Thread.sleep(10); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failureMessage, interrupted);
            }
        }
        if (!condition.getAsBoolean()) throw new IllegalStateException(failureMessage);
    }

    /**
     * 父进程先返回的场景在首次收尾核验时取消，另一个场景在进程运行时取消。
     */
    private boolean cancel() {
        Path pidFile = workspace.resolve("child-pid");
        if (child == null && Files.exists(pidFile)) {
            try {
                long pid = Long.parseLong(Files.readString(pidFile));
                ProcessHandle observed = ProcessHandle.of(pid).orElseThrow();
                parentPid = Long.parseLong(Files.readString(workspace.resolve("parent-pid")));
                if (!births.containsKey(pid) || !births.containsKey(parentPid)) return false;
                assertEquals(observed.info().startInstant().orElseThrow().toString(), births.get(pid));
                child = observed;
            } catch (IOException failure) { throw new UncheckedIOException(failure); }
        }
        if (child == null) return false;
        if (!parentExited) return true;
        try {
            if (ProcessHandle.of(parentPid).map(ProcessHandle::isAlive).orElse(false)) {
                Files.writeString(workspace.resolve("release-parent"), "release");
                return false;
            }
            if (child.isAlive()) {
                Files.writeString(workspace.resolve("release-child"), "release");
                return false;
            }
            return true;
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
    }
}
