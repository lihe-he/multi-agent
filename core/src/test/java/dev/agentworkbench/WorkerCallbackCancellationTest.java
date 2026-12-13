package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.ModelCallObserver;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerCallbackCancellationTest {
    @Test
    void cancellationBeforeSendingDoesNotConsumeACallbackSequenceOrSendARequest() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.call.cancelled.set(true);
            assertThrows(CancellationException.class, () -> fixture.call.callback("CHECK_CURRENT", obj()));
            assertEquals(0, fixture.requests.get());
            assertEquals(0, fixture.worker.pendingRequests());
            fixture.call.cancelled.set(false);
            assertEquals(true, fixture.call.callback("CHECK_CURRENT", obj()));
            assertEquals(List.of("CHECK_CURRENT"), fixture.accepted);
            assertEquals(1, fixture.sequence.get());
        }
    }

    @Test
    void cancelledSentLogKeepsItsReplyAheadOfTheOriginalModelEndObservation() throws Exception {
        try (var fixture = new Fixture()) {
            assertTrue(fixture.observer.begin(obj()));
            fixture.holdLog.set(true);
            Future<?> running = fixture.threads.submit(() -> {
                try { fixture.call.callback("LOG", obj("text", "completion")); }
                finally { fixture.observer.end(obj("state", "UNKNOWN", "errorType", "CLI_INTERRUPTED", "remoteOutcome", "UNKNOWN")); }
            });
            assertTrue(fixture.logEntered.await(5, TimeUnit.SECONDS));
            fixture.call.cancelled.set(true);
            assertThrows(TimeoutException.class, () -> running.get(300, TimeUnit.MILLISECONDS));
            assertEquals(List.of("MODEL_BEGIN"), fixture.accepted);
            fixture.releaseLog.countDown();
            running.get(5, TimeUnit.SECONDS);
            assertEquals(List.of("MODEL_BEGIN", "LOG", "MODEL_END"), fixture.accepted);
            assertEquals(1, fixture.ends.get());
            assertEquals("UNKNOWN", fixture.observation.get().get("state"));
            assertEquals("CLI_INTERRUPTED", fixture.observation.get().get("errorType"));
            assertEquals("original-request", fixture.observer.lastRequestId());
            assertEquals(3, fixture.sequence.get());
            assertEquals(0, fixture.worker.pendingRequests());
        }
    }

    @Test
    void interruptedSentCallbackDrainsItsReplyAndRestoresTheInterruptFlag() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.holdLog.set(true);
            AtomicReference<Thread> caller = new AtomicReference<>();
            AtomicBoolean interrupted = new AtomicBoolean();
            Future<?> running = fixture.threads.submit(() -> {
                caller.set(Thread.currentThread());
                try { fixture.call.callback("LOG", obj("text", "completion")); }
                finally { interrupted.set(Thread.currentThread().isInterrupted()); }
            });
            assertTrue(fixture.logEntered.await(5, TimeUnit.SECONDS));
            caller.get().interrupt();
            assertThrows(TimeoutException.class, () -> running.get(300, TimeUnit.MILLISECONDS));
            assertTrue(fixture.accepted.isEmpty());
            fixture.releaseLog.countDown();
            ExecutionException failure = assertThrows(ExecutionException.class, () -> running.get(5, TimeUnit.SECONDS));
            assertInstanceOf(CancellationException.class, failure.getCause());
            assertEquals(List.of("LOG"), fixture.accepted);
            assertTrue(interrupted.get());
            assertEquals(0, fixture.worker.pendingRequests());
        }
    }

    @Test
    void wrongModelRequestRemainsAnApiRejectionWithTheOriginalCallbackOrder() throws Exception {
        try (var fixture = new Fixture()) {
            assertTrue(fixture.observer.begin(obj()));
            ApiException failure = assertThrows(ApiException.class, () -> fixture.call.callback("MODEL_END",
                obj("token", "", "modelRequestId", "another-request", "modelRequestLeaseId", "", "observation", obj("state", "UNKNOWN"))));
            assertEquals(409, failure.status());
            assertEquals(2, fixture.sequence.get());
            assertEquals(0, fixture.ends.get());
            assertEquals(List.of("MODEL_BEGIN"), fixture.accepted);
        }
    }

    @Test
    void genuineApiFailureDuringCancellationIsNotConvertedToCancellation() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.holdLog.set(true);
            fixture.rejectLog.set(true);
            Future<?> running = fixture.threads.submit(() -> fixture.call.callback("LOG", obj("text", "completion")));
            assertTrue(fixture.logEntered.await(5, TimeUnit.SECONDS));
            fixture.call.cancelled.set(true);
            fixture.releaseLog.countDown();
            ExecutionException failed = assertThrows(ExecutionException.class, () -> running.get(5, TimeUnit.SECONDS));
            ApiException rejection = assertInstanceOf(ApiException.class, failed.getCause());
            assertEquals(409, rejection.status());
            assertEquals(1, fixture.sequence.get());
        }
    }

    @Test
    void disconnectEndsAnAlreadySentCallbackWithoutWaitingForTheBlockedHandler() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.holdLog.set(true);
            Future<?> running = fixture.threads.submit(() -> fixture.call.callback("LOG", obj("text", "completion")));
            assertTrue(fixture.logEntered.await(5, TimeUnit.SECONDS));
            fixture.core.close();
            ExecutionException failure = assertThrows(ExecutionException.class, () -> running.get(5, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
            assertEquals(0, fixture.worker.pendingRequests());
            assertFalse(fixture.worker.open());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final AtomicInteger requests = new AtomicInteger();
        final AtomicInteger sequence = new AtomicInteger();
        final AtomicInteger ends = new AtomicInteger();
        final AtomicBoolean holdLog = new AtomicBoolean();
        final AtomicBoolean rejectLog = new AtomicBoolean();
        final CountDownLatch logEntered = new CountDownLatch(1);
        final CountDownLatch releaseLog = new CountDownLatch(1);
        final List<String> accepted = new CopyOnWriteArrayList<>();
        final AtomicReference<Map<String, Object>> observation = new AtomicReference<>();
        final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
        final WorkerRpc core;
        final WorkerRpc worker;
        final WorkerProcessMain.Call call;
        final ModelCallObserver observer;

        Fixture() throws Exception {
            Pipe forward = Pipe.open(), reverse = Pipe.open();
            core = new WorkerRpc(new WorkerWire(new ObjectMapper(), Channels.newInputStream(reverse.source()), Channels.newOutputStream(forward.sink())),
                this::callback, (name, message) -> {}, failure -> {});
            worker = new WorkerRpc(new WorkerWire(new ObjectMapper(), Channels.newInputStream(forward.source()), Channels.newOutputStream(reverse.sink())),
                (method, arguments) -> { throw new IllegalArgumentException("Fixture only accepts Worker callbacks"); }, (name, message) -> {}, failure -> {});
            WorkerProcessMain main = new WorkerProcessMain(worker, obj("id", "original-worker", "epoch", 1));
            call = main.new Call("original-call", obj("id", "original-lease", "operationId", "original-operation", "operationKind", "operation",
                "taskId", "original-task", "workspaceWriteLeaseId", "original-write"), obj(), 1);
            observer = call.observer;
        }

        private Object callback(String method, Map<String, Object> message) throws Exception {
            assertEquals("CALLBACK", method);
            requests.incrementAndGet();
            String action = str(message, "action");
            if ("LOG".equals(action)) {
                logEntered.countDown();
                if (holdLog.get() && !releaseLog.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Fixture LOG was not released");
            }
            if (num(message, "callbackSequence", -1) != sequence.incrementAndGet()) throw new ApiException(403, "Original callback sequence required");
            if ("MODEL_BEGIN".equals(action)) {
                accepted.add(action);
                return obj("state", "READY", "modelRequestId", "original-request", "modelRequestLeaseId", "");
            }
            if ("MODEL_END".equals(action)) {
                Map<String, Object> arguments = map(message, "arguments");
                if (!"original-request".equals(str(arguments, "modelRequestId"))) throw new ApiException(409, "Original model request required");
                observation.set(map(arguments, "observation"));
                accepted.add(action);
                ends.incrementAndGet();
                return "original-request";
            }
            if ("LOG".equals(action) && rejectLog.get()) throw new ApiException(409, "Original action rejected");
            accepted.add(action);
            return true;
        }

        @Override public void close() throws Exception {
            releaseLog.countDown();
            core.close();
            worker.close();
            threads.shutdownNow();
            assertTrue(threads.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
