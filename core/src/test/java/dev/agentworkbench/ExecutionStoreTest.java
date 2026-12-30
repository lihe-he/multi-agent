package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionStoreTest {
    @TempDir Path directory;

    @Test
    void reproductionIntentsAreExclusiveAndKeepTheirLimitAcrossReopen() throws Exception {
        try (var store = new ExecutionStore(new ObjectMapper(), directory.toString())) {
            store.createTask(obj("id", "task", "state", "RUNNING", "evidence", new ArrayList<>(),
                "taskExecutionId", "execution", "dispatchActionId", "dispatch", "workspaceWriteLeaseId", "write-lease",
                "contract", obj("commands", List.of("node test.js")), "budget", obj("usedCalls", 0)));
            var environment = obj("os", "Linux", "osVersion", "6.8", "arch", "amd64", "java", "21", "workspace", "/sample");
            var receipts = List.of(
                obj("id", "baseline", "stage", "baseline", "kind", "BASELINE", "status", "FAILED", "exitCode", 1),
                obj("id", "check", "stage", "verify", "kind", "VERIFICATION", "status", "PASSED", "exitCode", 0));
            for (var receipt : receipts) {
                receipt.putAll(obj("command", "node test.js", "version", "v1", "resultVersion", "v1", "output", "original",
                    "environment", environment, "executionNodeId", "node", "repositoryBindingId", "binding", "bindingVersion", 1));
                var operation = store.beginOperation("task", str(receipt, "stage"), "VERIFICATION", "node test.js");
                store.recordEvidence("task", str(operation, "id"), receipt);
            }
            var ready = new CountDownLatch(8);
            var start = new CountDownLatch(1);
            var prepared = new ArrayList<Map<String, Object>>();
            try (var executor = Executors.newFixedThreadPool(8)) {
                var futures = new ArrayList<Future<Map<String, Object>>>();
                for (int index = 0; index < 8; index++) {
                    futures.add(executor.submit(() -> {
                        ready.countDown();
                        start.await();
                        try {
                            return store.beginVerificationReproduction("task", "check", "baseline");
                        } catch (ApiException exception) {
                            if (exception.status() != 409) throw exception;
                            return Map.of();
                        }
                    }));
                }
                boolean allReady = ready.await(5, TimeUnit.SECONDS);
                start.countDown();
                assertTrue(allReady);
                for (var future : futures) {
                    var result = future.get(5, TimeUnit.SECONDS);
                    if (!result.isEmpty()) prepared.add(result);
                }
            }
            assertEquals(1, prepared.size());
            var first = prepared.getFirst();
            assertEquals(1, map(first, "reproduction").get("attempt"));
            assertEquals("task", map(first, "reproduction").get("rootTaskId"));
            assertEquals(first.get("id"), store.get("task", "task").get("activeOperation"));
            store.recordEvidence("task", str(first, "id"), obj("id", "repeated", "kind", "REPRODUCTION", "stage", "verify",
                "status", "PASSED", "exitCode", 0, "reproduction", first.get("reproduction")));
            var second = store.beginVerificationReproduction("task", "check", "baseline");
            assertEquals(2, map(second, "reproduction").get("attempt"));
            assertEquals("PREPARED", second.get("state"));
            var gate = store.latestGateOperations("task", 1);
            assertEquals(1, gate.size());
            assertFalse(gate.getFirst().containsKey("reproduction"));
        }
        try (var reopened = new ExecutionStore(new ObjectMapper(), directory.toString())) {
            assertTrue(reopened.beginVerificationReproduction("task", "check", "baseline").isEmpty());
            assertEquals(2, reopened.list("operation").stream().filter(item -> item.containsKey("reproduction")).count());
            assertEquals(0, num(map(reopened.get("task", "task"), "budget"), "usedCalls", -1));
        }
    }

    @Test
    void acknowledgedResultAndEvidenceSurviveReopen() throws Exception {
        try (var close = new StoreHandle(new ExecutionStore(new ObjectMapper(), directory.toString()))) {
            var store = close.store;
            store.createTask(obj("id", "task", "state", "RUNNING", "evidence", new ArrayList<>()));
            var operation = store.beginOperation("task", "verify", "VERIFICATION", "test");
            store.markOperation(str(operation, "id"), "DISPATCHED", obj());
            store.recordEvidence("task", str(operation, "id"), obj("id", "proof", "stage", "verify", "status", "FAILED", "output", "assertion failed"));
            assertEquals(1, objects(store.get("task", "task").get("evidence")).size());
            assertEquals("ACKNOWLEDGED", str(store.get("operation", str(operation, "id")), "state"));
        }
        var reopened = new ExecutionStore(new ObjectMapper(), directory.toString());
        try {
            assertEquals("FAILED", str(reopened.get("evidence", "proof"), "status"));
            assertFalse(reopened.get("task", "task").containsKey("activeOperation"));
        } finally { reopened.close(); }
    }

    @Test
    void eventCursorReturnsBoundedCompletePages() throws Exception {
        var store = new ExecutionStore(new ObjectMapper(), directory.toString());
        try {
            for (int index = 0; index < 425; index++) { store.event("task", "LOG", "event " + index); }
            var first = store.events("task", 0, 10000);
            assertEquals(200, objects(first.get("events")).size()); assertTrue(bool(first, "hasMore", false));
            long cursor = ((Number) first.get("cursor")).longValue();
            var second = store.events("task", cursor, 200);
            var third = store.events("task", ((Number) second.get("cursor")).longValue(), 200);
            assertEquals(200, objects(second.get("events")).size()); assertEquals(25, objects(third.get("events")).size());
            assertFalse(bool(third, "hasMore", true)); assertEquals(425L, third.get("cursor"));
        } finally { store.close(); }
    }

    @Test
    void unknownResultIsNotAcknowledgedAsSuccessful() throws Exception {
        var store = new ExecutionStore(new ObjectMapper(), directory.toString());
        try {
            store.createTask(obj("id", "task", "evidence", new ArrayList<>()));
            var operation = store.beginOperation("task", "external", "TOOL", "remote");
            store.recordEvidence("task", str(operation, "id"), obj("id", "unknown", "stage", "external", "status", "UNKNOWN", "exitCode", 0));
            assertEquals("UNKNOWN", str(store.get("operation", str(operation, "id")), "state"));
        } finally { store.close(); }
    }

    @Test
    void dataDirectoryHasOneOwnerUntilFirstStoreCloses() throws Exception {
        var first = new ExecutionStore(new ObjectMapper(), directory.toString());
        try {
            IllegalStateException rejected = assertThrows(IllegalStateException.class, () -> new ExecutionStore(new ObjectMapper(), directory.toString()));
            assertTrue(rejected.getMessage().contains("另一个实例"));
            first.put("probe", obj("id", "still-owned", "value", 1));
            assertEquals(1, num(first.get("probe", "still-owned"), "value", 0));
        } finally { first.close(); }
        var reopened = new ExecutionStore(new ObjectMapper(), directory.toString());
        try { assertEquals(1, num(reopened.get("probe", "still-owned"), "value", 0)); }
        finally { reopened.close(); }
    }

    @Test
    void failedDatabaseInitializationReleasesOwnershipLock() throws Exception {
        Files.writeString(directory.resolve("workbench.sqlite"), "not a valid SQLite database");
        assertThrows(Exception.class, () -> new ExecutionStore(new ObjectMapper(), directory.toString()));
        try (var channel = FileChannel.open(directory.resolve(".core.lock"), StandardOpenOption.WRITE); var lock = channel.tryLock()) { assertNotNull(lock); }
        Files.delete(directory.resolve("workbench.sqlite"));
        var valid = new ExecutionStore(new ObjectMapper(), directory.toString());
        valid.close();
    }

    @Test
    void anotherJavaProcessCannotOwnTheSameDataDirectory() throws Exception {
        var first = new ExecutionStore(new ObjectMapper(), directory.toString());
        Process probe = null;
        try {
            String executable = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
            probe = new ProcessBuilder(executable, "-Djdk.net.unixdomain.tmpdir=" + directory, "-cp", System.getProperty("java.class.path"), OwnershipProbe.class.getName(), directory.toString()).redirectErrorStream(true).start();
            assertTrue(probe.waitFor(15, java.util.concurrent.TimeUnit.SECONDS));
            String output = new String(probe.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0, probe.exitValue(), output); assertTrue(output.contains("LOCK_REJECTED"), output);
        } finally {
            if (probe != null && probe.isAlive()) { probe.destroyForcibly(); }
            first.close();
        }
    }

    public static class OwnershipProbe {
        public static void main(String[] args) throws Exception {
            try {
                var opened = new ExecutionStore(new ObjectMapper(), args[0]); opened.close();
                throw new IllegalStateException("Unexpected second owner");
            } catch (IllegalStateException exception) {
                if (!exception.getMessage().contains("另一个实例")) { throw exception; }
                System.out.println("LOCK_REJECTED");
            }
        }
    }

    private static class StoreHandle implements AutoCloseable {
        private final ExecutionStore store;
        StoreHandle(ExecutionStore store) { this.store = store; }
        public void close() throws Exception { store.close(); }
    }
}
