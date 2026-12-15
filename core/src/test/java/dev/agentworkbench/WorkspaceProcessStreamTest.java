package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceProcessStreamTest {
    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    @TempDir Path workspace;

    @Test
    void baselineLogFailureCannotConfirmSuccessOrReplayTheCommand() throws Exception {
        Files.writeString(workspace.resolve("verify.mjs"), """
            import {appendFileSync} from 'node:fs';
            appendFileSync('runs', 'x');
            console.log('original verified');
            """);
        WorkspaceRuntime runtime = new WorkspaceRuntime(new ObjectMapper(), workspace.resolve("data").toString());
        Map<String, Object> result = runtime.verify(workspace.toString(), "node verify.mjs", () -> false, chunk -> {
            throw new IllegalStateException("private callback detail");
        });

        assertEquals("x", Files.readString(workspace.resolve("runs")));
        assertEquals(0, result.get("exitCode"));
        assertEquals("original verified", result.get("stdout").toString().strip());
        assertEquals("UNKNOWN", result.get("status"), result.toString());
        assertEquals(false, result.get("outputComplete"));
        assertTrue(result.get("output").toString().contains("stdout=LOG_FAILED"));
        assertFalse(result.toString().contains("private callback detail"));
    }

    @Test
    void blockedOutputCallbacksLeaveBothStreamsUnconfirmed() throws Exception {
        WorkspaceRuntime runtime = new WorkspaceRuntime(new ObjectMapper(), workspace.resolve("data").toString());
        String command = WINDOWS ? "[Console]::Out.Write('out'); [Console]::Error.Write('err')"
            : "printf out; printf err >&2";
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(2);
        AtomicInteger callbacks = new AtomicInteger();
        Map<String, Object> result;
        try {
            result = runtime.verify(workspace.toString(), command, () -> false, chunk -> {
                callbacks.incrementAndGet();
                try {
                    release.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    stopped.countDown();
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(stopped.await(2, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }

        assertEquals(2, callbacks.get());
        assertEquals(0, result.get("exitCode"));
        assertEquals("UNKNOWN", result.get("status"), result.toString());
        assertEquals(false, result.get("outputComplete"));
        String output = result.get("output").toString();
        assertTrue(output.contains("stdout=LOG_TIMEOUT"), output);
        assertTrue(output.contains("stderr=LOG_TIMEOUT"), output);
        assertTrue(output.contains("stdin=COMPLETE"), output);
    }
}
