package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.TerminalOutputArchive;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 SQLite 原根领取下验证控制意图；此夹具不启动原生终端进程。
 */
@ExtendWith(CheckpointFailureEvidence.class)
class TerminalLedgerTest {
    @TempDir(cleanup = CleanupMode.ON_SUCCESS) Path data;
    private ExecutionStore store;
    private TerminalLedger ledger;
    private String taskId, terminalId;
    private Map<String, Object> controller;

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(new ObjectMapper(), data.toString()); ledger = new TerminalLedger(store); taskId = id();
        Path work = Files.createDirectories(data.resolve("workspaces").resolve(taskId).resolve("work")).toRealPath();
        store.put("task", obj("id", taskId, "projectId", "terminal-ledger-fixture", "sessionId", "fixture-session", "state", "PAUSED",
            "workspace", work.toString(), "workspaceOwnership", obj("owner", "original-owned-workspace"),
            "execution", obj("version", 1, "executionNodeId", "local", "bindingVersion", 1),
            "contract", obj("confirmed", true, "version", 1), "budget", obj("usedCalls", 7, "maxCalls", 20)));
        Map<String, Object> terminal = ledger.newSession(store.get("task", taskId), "SYSTEM_CMD", 80, 24); terminalId = str(terminal, "id");
        TaskDispatchQueue queue = new TaskDispatchQueue(store);
        Map<String, Object> action = queue.enqueue(taskId, "USER_TERMINAL", task -> task.put("pendingTerminalId", terminalId), Map.of("terminalSession", List.of(terminal)));
        Map<String, Object> execution = queue.claim(str(action, "id"), 1, ignored -> {}); assertFalse(execution.isEmpty());
        store.editTask(taskId, task -> task.put("state", "RUNNING"), null, "");
        Map<String, Object> lease = obj("id", id(), "operationType", "TERMINAL", "operationId", id(), "taskId", taskId,
            "state", "ACTIVE", "taskExecutionId", execution.get("id"), "dispatchActionId", action.get("id"), "workspaceWriteLeaseId", "",
            "workerId", "original-ledger-fixture-worker", "epoch", 1, "workingDirectory", work.toString(),
            "executorPid", ProcessHandle.current().pid(), "processStartedAt", ProcessHandle.current().info().startInstant().orElseThrow().toString(),
            "executionNodeId", "local", "repositoryBindingId", "fixture-binding", "bindingVersion", 1, "authorizationVersion", 1);
        store.put("workerLease", lease); ledger.bind(terminalId, lease); ledger.nativeLaunch(terminalId);
        ledger.started(terminalId, obj("pid", ProcessHandle.current().pid(), "processStartedAt", ProcessHandle.current().info().startInstant().orElseThrow().toString(),
            "backend", "SQLITE_LEDGER_FIXTURE_WITHOUT_PTY"));
        controller = ledger.acquire(terminalId, obj("expectedGeneration", 0, "controllerId", id()));
    }

    @AfterEach
    void close() throws Exception { if (store != null) store.close(); }

    private Map<String, Object> input(String text, long sequence) {
        Map<String, Object> terminal = map(controller, "terminal");
        return obj("requestId", id(), "kind", "INPUT", "sequence", sequence, "controllerId", terminal.get("controllerId"),
            "generation", controller.get("generation"), "controlSecret", controller.get("controlSecret"),
            "dataBase64", Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)));
    }

    private Map<String, Object> dispatch(Map<String, Object> body) {
        assertTrue(ledger.prepare(terminalId, body).dispatch()); return ledger.dispatched(terminalId, str(body, "requestId"));
    }

    @Test
    void lostResponseQueriesOnlyTheOriginalUnknownActionWithoutInputOrControlSecrets() {
        Map<String, Object> body = input("QUERY_ONLY_PRIVATE_INPUT\r", 1), action = dispatch(body);
        ledger.authorize(terminalId, action); Map<String, Object> original = ledger.finishAction(terminalId, str(body, "requestId"), "UNKNOWN");
        long eventCursor = store.latestEvent();
        assertEquals(original, ledger.observation(terminalId, str(body, "requestId"))); assertEquals(original, ledger.observation(terminalId, str(body, "requestId")));
        assertEquals(eventCursor, store.latestEvent()); assertEquals(1, store.list("terminalAction").size());
        assertEquals(1, num(original, "dispatchCount", -1)); assertEquals(1, num(original, "nativeAuthorizationCount", -1));
        assertFalse(original.toString().contains("QUERY_ONLY_PRIVATE_INPUT")); assertFalse(original.toString().contains(str(controller, "controlSecret")));
        assertFalse(ledger.observation(terminalId, str(body, "requestId")).containsKey("dataBase64"));
        assertEquals(404, assertThrows(ApiException.class, () -> ledger.observation(terminalId, id())).status());
        assertEquals(400, assertThrows(ApiException.class, () -> ledger.observation(terminalId, "../../another-input")).status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"EXTRA_INPUT_FIELD", "INPUT_AS_OBJECT", "FLOAT_SEQUENCE", "STRING_GENERATION", "STOP_WITH_INPUT", "RESIZE_WITH_INPUT", "HUGE_COLUMNS", "NULL_ROWS"})
    void malformedControlBodiesNeverCreateAnInputIntent(String malformed) {
        Map<String, Object> body = input("UNSENT_PRIVATE_INPUT\r", 1);
        switch (malformed) {
            case "EXTRA_INPUT_FIELD" -> body.put("command", "another executable");
            case "INPUT_AS_OBJECT" -> body.put("dataBase64", obj("unexpected", "input"));
            case "FLOAT_SEQUENCE" -> body.put("sequence", 1.0);
            case "STRING_GENERATION" -> body.put("generation", "1");
            case "STOP_WITH_INPUT" -> body.put("kind", "STOP");
            case "RESIZE_WITH_INPUT" -> body.putAll(obj("kind", "RESIZE", "columns", 80, "rows", 24));
            case "HUGE_COLUMNS", "NULL_ROWS" -> { body.remove("dataBase64"); body.putAll(obj("kind", "RESIZE", "columns", 80, "rows", 24)); body.put("HUGE_COLUMNS".equals(malformed) ? "columns" : "rows", "HUGE_COLUMNS".equals(malformed) ? Long.MAX_VALUE : null); }
            default -> throw new IllegalArgumentException(malformed);
        }
        long eventCursor = store.latestEvent(); assertEquals(400, assertThrows(ApiException.class, () -> ledger.prepare(terminalId, body)).status());
        assertEquals(eventCursor, store.latestEvent()); assertTrue(store.list("terminalAction").isEmpty()); assertEquals(0, num(store.get("terminalSession", terminalId), "lastActionSequence", -1));
    }

    @Test
    void malformedTakeoverCannotReplaceTheOriginalController() {
        Map<String, Object> before = store.get("terminalSession", terminalId);
        for (Map<String, Object> body : List.of(obj("controllerId", id()), obj("controllerId", id(), "expectedGeneration", 1, "controlSecret", str(controller, "controlSecret")), obj("controllerId", id(), "expectedGeneration", 1.0))) {
            assertEquals(400, assertThrows(ApiException.class, () -> ledger.acquire(terminalId, body)).status()); assertEquals(before, store.get("terminalSession", terminalId));
        }
        assertFalse(TerminalLedger.visible(before).containsKey("controllerDigest"));
    }

    @Test
    void sessionKeepsOriginalNestedWorkspaceAndAuthorizationSnapshots() {
        Map<String, Object> task = store.get("task", taskId), session = ledger.newSession(task, "SYSTEM_CMD", 80, 24);
        map(task, "workspaceOwnership").put("owner", "changed-after-intent"); map(task, "execution").put("version", 2);
        assertEquals("original-owned-workspace", map(session, "workspaceOwnership").get("owner"));
        assertEquals(1, num(map(session, "execution"), "version", -1));
    }

    @Test
    void sameInputIdentityReturnsOriginalIntentAndChangedBytesCannotDispatch() throws Exception {
        Map<String, Object> body = input("ledger-only original input\r", 1);
        TerminalLedger.Prepared prepared = ledger.prepare(terminalId, body); assertTrue(prepared.dispatch());
        assertFalse(ledger.prepare(terminalId, body).dispatch());
        Map<String, Object> changed = new java.util.LinkedHashMap<>(body);
        changed.put("dataBase64", Base64.getEncoder().encodeToString("foreign input\r".getBytes(StandardCharsets.UTF_8)));
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.prepare(terminalId, changed)).status());
        ledger.dispatched(terminalId, str(body, "requestId")); assertFalse(ledger.prepare(terminalId, body).dispatch());
        assertEquals(1, store.list("terminalAction").size()); assertEquals(7, num(map(store.get("task", taskId), "budget"), "usedCalls", -1));
        String persisted = new ObjectMapper().writeValueAsString(store.list("terminalAction"));
        assertFalse(persisted.contains("ledger-only original input")); assertFalse(persisted.contains(str(body, "dataBase64")));
    }

    @Test
    void nativeInputAuthorizationCanBeConsumedOnlyOnceForTheOriginalAction() {
        Map<String, Object> body = input("original one-shot native write\r", 1), action = dispatch(body);
        ledger.authorize(terminalId, action);
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.authorize(terminalId, action)).status());
        assertEquals(1, num(store.get("terminalAction", terminalId + ":" + str(body, "requestId")), "nativeAuthorizationCount", 0));
    }

    @Test
    void failedDurableAuthorizationCannotReleaseInputToTheNativeWrite() throws Exception {
        Map<String, Object> body = input("must remain unsent after SQLite failure\r", 1), action = dispatch(body);
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var statement = database.createStatement()) {
            statement.execute("CREATE TRIGGER fail_terminal_authorization BEFORE UPDATE ON entities WHEN new.kind='terminalAction' AND json_extract(new.body,'$.nativeAuthorizationCount')=1 BEGIN SELECT RAISE(ABORT,'terminal authorization fault'); END");
        }
        assertEquals(503, assertThrows(ApiException.class, () -> ledger.authorize(terminalId, action)).status());
        assertFalse(store.healthy());
        assertEquals(0, num(store.get("terminalAction", terminalId + ":" + str(body, "requestId")), "nativeAuthorizationCount", 0));
        assertEquals("DISPATCHED", str(store.get("terminalAction", terminalId + ":" + str(body, "requestId")), "state"));
    }

    @Test
    void lostInputAcknowledgmentBlocksMoreInputAndControllerTakeover() {
        Map<String, Object> body = input("original input with lost acknowledgment\r", 1); dispatch(body);
        ledger.finishAction(terminalId, str(body, "requestId"), "UNKNOWN");
        assertFalse(ledger.prepare(terminalId, body).dispatch());
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.prepare(terminalId, input("next input\r", 2))).status());
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.acquire(terminalId, obj("expectedGeneration", 1, "controllerId", id()))).status());
        assertEquals(1, store.list("terminalAction").size()); assertTrue(bool(store.get("terminalSession", terminalId), "inputFenced", false));
    }

    @Test
    void explicitTakeoverAfterSettlementRejectsEveryOldControllerAction() {
        Map<String, Object> old = input("first input\r", 1); ledger.authorize(terminalId, dispatch(old)); ledger.finishAction(terminalId, str(old, "requestId"), "ACKNOWLEDGED");
        Map<String, Object> next = ledger.acquire(terminalId, obj("expectedGeneration", 1, "controllerId", id()));
        assertEquals(2, ((Number) next.get("generation")).longValue());
        assertEquals(403, assertThrows(ApiException.class, () -> ledger.prepare(terminalId, old)).status());
        assertFalse(map(next, "terminal").containsKey("controllerDigest")); assertEquals(1, store.list("terminalAction").size());
    }

    @Test
    void reopenedCoreRetainsUnknownOriginalDispatchAndNeverReplaysInput() throws Exception {
        Map<String, Object> body = input("original dispatched input\r", 1); dispatch(body);
        String originalEpoch = str(store.get("terminalSession", terminalId), "epoch");
        store.close(); store = new ExecutionStore(new ObjectMapper(), data.toString()); ledger = new TerminalLedger(store);
        new TaskDispatchQueue(store).recover(); ledger.recover();
        assertEquals("UNKNOWN", str(store.get("terminalSession", terminalId), "state"));
        assertEquals(originalEpoch, str(store.get("terminalSession", terminalId), "epoch"));
        assertEquals("UNKNOWN", str(store.get("terminalAction", terminalId + ":" + str(body, "requestId")), "state"));
        assertEquals(1, num(store.get("terminalAction", terminalId + ":" + str(body, "requestId")), "dispatchCount", 0));
        assertThrows(ApiException.class, () -> ledger.prepare(terminalId, body));
        assertEquals(1, store.list("terminalSession").size()); assertEquals(1, store.list("terminalAction").size());
        assertEquals(7, num(map(store.get("task", taskId), "budget"), "usedCalls", -1));
    }

    @Test
    void preparedInputOwnsItsBytesAndCallerCannotChangeDeferredNativeData() {
        Map<String, Object> body = input("original deferred bytes\r", 1); TerminalLedger.Prepared prepared = ledger.prepare(terminalId, body);
        byte[] copy = prepared.input(); copy[0] = 0;
        assertArrayEquals("original deferred bytes\r".getBytes(StandardCharsets.UTF_8), prepared.input());
        assertThrows(UnsupportedOperationException.class, () -> prepared.observation().put("state", "changed"));
    }

    @Test
    void originalInputWithoutNativeAuthorizationCannotBeAcknowledged() {
        Map<String, Object> body = input("never authorized native input\r", 1); dispatch(body);
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.finishAction(terminalId, str(body, "requestId"), "ACKNOWLEDGED")).status());
        assertEquals("DISPATCHED", str(store.get("terminalAction", terminalId + ":" + str(body, "requestId")), "state"));
        ledger.finishAction(terminalId, str(body, "requestId"), "REJECTED");
        assertEquals("REJECTED", str(store.get("terminalAction", terminalId + ":" + str(body, "requestId")), "state"));
    }

    @Test
    void changedNativeInputFactsCannotConsumeTheOriginalPermission() {
        Map<String, Object> body = input("original framed bytes\r", 1), action = dispatch(body);
        Map<String, Object> foreign = new java.util.LinkedHashMap<>(action); foreign.put("length", num(action, "length", 0) + 1);
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.authorize(terminalId, foreign)).status());
        assertEquals(0, num(store.get("terminalAction", terminalId + ":" + str(body, "requestId")), "nativeAuthorizationCount", -1));
        ledger.authorize(terminalId, action);
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.finishAction(terminalId, str(body, "requestId"), "REJECTED")).status());
        ledger.finishAction(terminalId, str(body, "requestId"), "UNKNOWN");
        assertTrue(bool(store.get("terminalSession", terminalId), "inputFenced", false));
    }

    private TerminalOutputArchive.Writer outputWriter() {
        Map<String, Object> context = ledger.outputContext(terminalId);
        return new TerminalOutputArchive(new ObjectMapper(), data).create(terminalId, str(context, "epoch"), map(context, "owner"), ((Number) context.get("outputLimit")).longValue());
    }

    @Test
    void outputPublicationReadReleasesTheStoreForUnrelatedEvents() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        PausedOutputRead reading = new PausedOutputRead();
        try (var threads = Executors.newFixedThreadPool(2)) {
            var publishing = threads.submit(() -> ledger.publishOutput(terminalId, descriptor, reading));
            assertTrue(reading.entered.await(5, TimeUnit.SECONDS));
            try {
                var unrelated = threads.submit(() -> {
                    store.event(taskId, "OUTPUT_PUBLICATION_PROBE", "保存独立存储观测");
                    return store.latestEvent();
                });
                assertTrue(assertDoesNotThrow(() -> unrelated.get(2, TimeUnit.SECONDS), "Segment publication read blocked the shared store") > 0);
            } finally {
                reading.released.countDown();
            }
            assertEquals(2, ((Number) publishing.get(10, TimeUnit.SECONDS).get("next")).longValue());
        }
    }

    @Test
    void outputPageReadReleasesTheStoreForUnrelatedEvents() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        ledger.publishOutput(terminalId, descriptor);
        PausedOutputRead reading = new PausedOutputRead();
        try (var threads = Executors.newFixedThreadPool(2)) {
            var page = threads.submit(() -> ledger.outputPage(terminalId, str(descriptor, "epoch"), 0, 2, reading));
            assertTrue(reading.entered.await(5, TimeUnit.SECONDS));
            try {
                var unrelated = threads.submit(() -> {
                    store.event(taskId, "OUTPUT_PAGE_PROBE", "保存独立存储观测");
                    return store.latestEvent();
                });
                assertTrue(assertDoesNotThrow(() -> unrelated.get(2, TimeUnit.SECONDS), "Output page read blocked the shared store") > 0);
            } finally {
                reading.released.countDown();
            }
            assertEquals(2, ((Number) page.get(10, TimeUnit.SECONDS).get("next")).longValue());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"EPOCH", "WORKER_SOURCE", "CORE_SESSION", "WORKSPACE", "WORKSPACE_OWNER", "EXECUTION_CONFIG",
        "PENDING_TERMINAL", "TASK_EXECUTION", "DISPATCH_ACTION", "EXECUTION_FINISHED", "FINAL_STATE", "OUTPUT_ENDED", "OUTPUT_FENCE"})
    void changedPublicationAuthorityCannotCommitThePreviouslyReadSegment(String changedFact) throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        PausedOutputRead reading = new PausedOutputRead();
        Map<String, Object> afterChange;
        long eventCursor;
        try (var threads = Executors.newSingleThreadExecutor()) {
            var publishing = threads.submit(() -> ledger.publishOutput(terminalId, descriptor, reading));
            assertTrue(reading.entered.await(5, TimeUnit.SECONDS));
            try {
                changeOutputFact(changedFact);
                afterChange = store.get("terminalSession", terminalId);
                eventCursor = store.latestEvent();
            } finally {
                reading.released.countDown();
            }
            ExecutionException failure = assertThrows(ExecutionException.class, () -> publishing.get(10, TimeUnit.SECONDS));
            assertEquals(409, assertInstanceOf(ApiException.class, failure.getCause()).status());
        }
        assertEquals(afterChange, store.get("terminalSession", terminalId));
        assertEquals(eventCursor, store.latestEvent());
        assertTrue(store.list("terminalOutputSegment").isEmpty());
    }

    @Test
    void failedReadFromAnOlderSourceCannotFenceTheReplacementSource() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        PausedOutputRead reading = new PausedOutputRead();
        Map<String, Object> afterChange;
        long eventCursor;
        try (var threads = Executors.newSingleThreadExecutor()) {
            var publishing = threads.submit(() -> ledger.publishOutput(terminalId, descriptor, () -> {
                reading.run();
                throw new IllegalStateException("Original source read failed");
            }));
            assertTrue(reading.entered.await(5, TimeUnit.SECONDS));
            try {
                changeOutputFact("WORKER_SOURCE");
                afterChange = store.get("terminalSession", terminalId);
                eventCursor = store.latestEvent();
            } finally {
                reading.released.countDown();
            }
            ExecutionException failure = assertThrows(ExecutionException.class, () -> publishing.get(10, TimeUnit.SECONDS));
            assertEquals(409, assertInstanceOf(ApiException.class, failure.getCause()).status());
        }
        assertEquals(afterChange, store.get("terminalSession", terminalId));
        assertEquals(eventCursor, store.latestEvent());
        assertFalse(bool(afterChange, "outputFenced", false));
    }

    @Test
    void identicalPublicationCommittedDuringReadKeepsOneReferenceAndEvent() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        PausedOutputRead reading = new PausedOutputRead();
        Map<String, Object> original;
        long eventCursor;
        try (var threads = Executors.newSingleThreadExecutor()) {
            var publishing = threads.submit(() -> ledger.publishOutput(terminalId, descriptor, reading));
            assertTrue(reading.entered.await(5, TimeUnit.SECONDS));
            try {
                original = new TerminalLedger(store).publishOutput(terminalId, descriptor);
                eventCursor = store.latestEvent();
            } finally {
                reading.released.countDown();
            }
            assertEquals(original, publishing.get(10, TimeUnit.SECONDS));
        }
        assertEquals(eventCursor, store.latestEvent());
        assertEquals(1, store.list("terminalOutputSegment").size());
        assertEquals(1, num(store.get("terminalSession", terminalId), "outputSegments", -1));
    }

    @Test
    void conflictingReferenceCommittedDuringReadFencesTheOriginalOutput() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        PausedOutputRead reading = new PausedOutputRead();
        Map<String, Object> conflicting;
        try (var threads = Executors.newSingleThreadExecutor()) {
            var publishing = threads.submit(() -> ledger.publishOutput(terminalId, descriptor, reading));
            assertTrue(reading.entered.await(5, TimeUnit.SECONDS));
            try {
                conflicting = new TerminalLedger(store).publishOutput(terminalId, descriptor);
                conflicting.put("sha256", "0".repeat(64));
                store.put("terminalOutputSegment", conflicting);
            } finally {
                reading.released.countDown();
            }
            ExecutionException failure = assertThrows(ExecutionException.class, () -> publishing.get(10, TimeUnit.SECONDS));
            assertEquals(409, assertInstanceOf(ApiException.class, failure.getCause()).status());
        }
        assertEquals("0".repeat(64), store.get("terminalOutputSegment", str(conflicting, "id")).get("sha256"));
        assertTrue(bool(store.get("terminalSession", terminalId), "outputFenced", false));
        assertEquals(1, store.list("terminalOutputSegment").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"OWNER", "RAW_BYTES"})
    void realArchiveValidationStillRejectsFilesChangedWhilePublicationWasWaiting(String changedFile) throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        PausedOutputRead reading = new PausedOutputRead();
        try (var threads = Executors.newSingleThreadExecutor()) {
            var publishing = threads.submit(() -> ledger.publishOutput(terminalId, descriptor, reading));
            assertTrue(reading.entered.await(5, TimeUnit.SECONDS));
            try {
                Path folder = data.resolve("terminal-output").resolve(terminalId);
                if ("OWNER".equals(changedFile)) {
                    Path ownerFile = folder.resolve("owner.json");
                    ObjectMapper json = new ObjectMapper();
                    Map<String, Object> owner = json.readValue(Files.readAllBytes(ownerFile), new TypeReference<>() {});
                    map(map(owner, "owner"), "source").put("workerId", "replacement-file-worker");
                    Files.write(ownerFile, json.writeValueAsBytes(owner));
                } else {
                    Path bytes;
                    try (var entries = Files.list(folder)) {
                        bytes = entries.filter(path -> path.toString().endsWith(".bin")).findFirst().orElseThrow();
                    }
                    Files.write(bytes, new byte[] {3, 4});
                }
            } finally {
                reading.released.countDown();
            }
            ExecutionException failure = assertThrows(ExecutionException.class, () -> publishing.get(10, TimeUnit.SECONDS));
            assertEquals(409, assertInstanceOf(ApiException.class, failure.getCause()).status());
        }
        assertTrue(bool(store.get("terminalSession", terminalId), "outputFenced", false));
        assertTrue(store.list("terminalOutputSegment").isEmpty());
    }

    @Test
    void publicationFromAClosedStoreCannotAdvanceTheReopenedCore() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        TerminalLedger originalLedger = ledger;
        PausedOutputRead reading = new PausedOutputRead();
        try (var threads = Executors.newSingleThreadExecutor()) {
            var publishing = threads.submit(() -> originalLedger.publishOutput(terminalId, descriptor, reading));
            assertTrue(reading.entered.await(5, TimeUnit.SECONDS));
            try {
                store.close();
                store = new ExecutionStore(new ObjectMapper(), data.toString());
                ledger = new TerminalLedger(store);
                new TaskDispatchQueue(store).recover();
                ledger.recover();
            } finally {
                reading.released.countDown();
            }
            ExecutionException failure = assertThrows(ExecutionException.class, () -> publishing.get(10, TimeUnit.SECONDS));
            assertEquals(503, assertInstanceOf(ApiException.class, failure.getCause()).status());
        }
        assertEquals("UNKNOWN", store.get("terminalSession", terminalId).get("state"));
        assertEquals(0, num(store.get("terminalSession", terminalId), "outputEnd", -1));
        assertTrue(store.list("terminalOutputSegment").isEmpty());
    }

    @Test
    void callerCannotChangeTheDescriptorSelectedBeforeItsRead() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        String originalEpoch = str(descriptor, "epoch");
        PausedOutputRead reading = new PausedOutputRead();
        try (var threads = Executors.newSingleThreadExecutor()) {
            var publishing = threads.submit(() -> ledger.publishOutput(terminalId, descriptor, reading));
            assertTrue(reading.entered.await(5, TimeUnit.SECONDS));
            try {
                descriptor.put("epoch", id());
                descriptor.put("offset", 20L);
                descriptor.put("next", 22L);
                descriptor.put("sha256", "0".repeat(64));
            } finally {
                reading.released.countDown();
            }
            Map<String, Object> published = publishing.get(10, TimeUnit.SECONDS);
            assertEquals(originalEpoch, published.get("epoch"));
            assertEquals(0, num(published, "offset", -1));
            assertEquals(2, num(published, "next", -1));
        }
    }

    @Test
    void controllerTakeoverDuringPublicationKeepsTheNewController() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        PausedOutputRead reading = new PausedOutputRead();
        String nextController = id();
        try (var threads = Executors.newSingleThreadExecutor()) {
            var publishing = threads.submit(() -> ledger.publishOutput(terminalId, descriptor, reading));
            assertTrue(reading.entered.await(5, TimeUnit.SECONDS));
            try {
                ledger.acquire(terminalId, obj("expectedGeneration", 1, "controllerId", nextController));
            } finally {
                reading.released.countDown();
            }
            publishing.get(10, TimeUnit.SECONDS);
        }
        Map<String, Object> terminal = store.get("terminalSession", terminalId);
        assertEquals(nextController, terminal.get("controllerId"));
        assertEquals(2, num(terminal, "controllerGeneration", -1));
        assertEquals(2, num(terminal, "outputEnd", -1));
    }

    @Test
    void duplicatePublicationStillVerifiesTheOriginalRawBytes() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        ledger.publishOutput(terminalId, descriptor);
        Path bytes;
        try (var entries = Files.list(data.resolve("terminal-output").resolve(terminalId))) {
            bytes = entries.filter(path -> path.toString().endsWith(".bin")).findFirst().orElseThrow();
        }
        Files.write(bytes, new byte[] {3, 4});
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.publishOutput(terminalId, descriptor)).status());
        assertTrue(bool(store.get("terminalSession", terminalId), "outputFenced", false));
        assertEquals(1, store.list("terminalOutputSegment").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"EPOCH", "WORKER_SOURCE", "CORE_SESSION", "WORKSPACE", "WORKSPACE_OWNER", "EXECUTION_CONFIG",
        "REFERENCE_SHA", "REFERENCE_SOURCE", "TAIL_RETRACTION"})
    void changedPageSourceOrReferenceCannotReturnTheOlderSelectedFrame(String changedFact) throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        Map<String, Object> published = ledger.publishOutput(terminalId, descriptor);
        PausedOutputRead reading = new PausedOutputRead();
        Map<String, Object> afterChange;
        long eventCursor;
        try (var threads = Executors.newSingleThreadExecutor()) {
            var page = threads.submit(() -> ledger.outputPage(terminalId, str(descriptor, "epoch"), 0, 2, reading));
            assertTrue(reading.entered.await(5, TimeUnit.SECONDS));
            try {
                if ("REFERENCE_SHA".equals(changedFact) || "REFERENCE_SOURCE".equals(changedFact)) {
                    Map<String, Object> record = store.get("terminalOutputSegment", str(published, "id"));
                    if ("REFERENCE_SHA".equals(changedFact)) record.put("sha256", "0".repeat(64));
                    else map(record, "source").put("workerId", "replacement-reference-source");
                    store.put("terminalOutputSegment", record);
                } else {
                    changeOutputFact(changedFact);
                }
                afterChange = store.get("terminalSession", terminalId);
                eventCursor = store.latestEvent();
            } finally {
                reading.released.countDown();
            }
            ExecutionException failure = assertThrows(ExecutionException.class, () -> page.get(10, TimeUnit.SECONDS));
            assertEquals(409, assertInstanceOf(ApiException.class, failure.getCause()).status());
        }
        assertEquals(afterChange, store.get("terminalSession", terminalId));
        assertEquals(eventCursor, store.latestEvent());
    }

    @Test
    void outputPageKeepsItsSelectedPublishedTailDuringConcurrentAppend() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        ledger.publishOutput(terminalId, descriptor);
        Map<String, Object> next = writer.append(new byte[] {3, 4});
        PausedOutputRead reading = new PausedOutputRead();
        try (var threads = Executors.newSingleThreadExecutor()) {
            var page = threads.submit(() -> ledger.outputPage(terminalId, str(descriptor, "epoch"), 0, 2, reading));
            assertTrue(reading.entered.await(5, TimeUnit.SECONDS));
            try {
                ledger.publishOutput(terminalId, next);
            } finally {
                reading.released.countDown();
            }
            Map<String, Object> selected = page.get(10, TimeUnit.SECONDS);
            assertEquals(2, num(selected, "publishedEnd", -1));
            assertFalse(bool(selected, "hasMore", true));
            assertArrayEquals(new byte[] {1, 2}, Base64.getDecoder().decode(str(selected, "dataBase64")));
        }
        assertEquals(4, num(store.get("terminalSession", terminalId), "outputEnd", -1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"FINAL_STATE", "OUTPUT_ENDED", "OUTPUT_FENCE", "EXECUTION_FINISHED"})
    void selectedHistoricalOutputRemainsReadableWhileTheOriginalRootEnds(String changedFact) throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        ledger.publishOutput(terminalId, descriptor);
        PausedOutputRead reading = new PausedOutputRead();
        try (var threads = Executors.newSingleThreadExecutor()) {
            var page = threads.submit(() -> ledger.outputPage(terminalId, str(descriptor, "epoch"), 0, 2, reading));
            assertTrue(reading.entered.await(5, TimeUnit.SECONDS));
            try {
                changeOutputFact(changedFact);
            } finally {
                reading.released.countDown();
            }
            Map<String, Object> selected = page.get(10, TimeUnit.SECONDS);
            assertEquals("RUNNING", selected.get("terminalState"));
            assertEquals(2, num(selected, "publishedEnd", -1));
            assertArrayEquals(new byte[] {1, 2}, Base64.getDecoder().decode(str(selected, "dataBase64")));
        }
    }

    private void changeOutputFact(String changedFact) {
        Map<String, Object> terminal = store.get("terminalSession", terminalId);
        switch (changedFact) {
            case "EPOCH" -> terminal.put("epoch", id());
            case "WORKER_SOURCE" -> map(terminal, "source").put("workerId", "replacement-source-worker");
            case "CORE_SESSION" -> terminal.put("coreSessionId", id());
            case "WORKSPACE" -> {
                String workspace = data.resolve("replacement-workspace").toAbsolutePath().toString();
                terminal.put("workspace", workspace);
                store.editTask(taskId, task -> task.put("workspace", workspace), null, "");
            }
            case "WORKSPACE_OWNER" -> {
                map(terminal, "workspaceOwnership").put("owner", "replacement-owner");
                store.editTask(taskId, task -> map(task, "workspaceOwnership").put("owner", "replacement-owner"), null, "");
            }
            case "EXECUTION_CONFIG" -> {
                map(terminal, "execution").put("version", 2);
                store.editTask(taskId, task -> map(task, "execution").put("version", 2), null, "");
            }
            case "PENDING_TERMINAL" -> store.editTask(taskId, task -> task.put("pendingTerminalId", id()), null, "");
            case "TASK_EXECUTION" -> store.editTask(taskId, task -> task.put("taskExecutionId", id()), null, "");
            case "DISPATCH_ACTION" -> store.editTask(taskId, task -> task.put("dispatchActionId", id()), null, "");
            case "EXECUTION_FINISHED" -> {
                new TaskDispatchQueue(store).finish(str(map(terminal, "source"), "taskExecutionId"));
                terminal = store.get("terminalSession", terminalId);
            }
            case "FINAL_STATE" -> terminal.put("state", "UNKNOWN");
            case "OUTPUT_ENDED" -> terminal.putAll(obj("state", "STOPPING", "outputEnded", true));
            case "OUTPUT_FENCE" -> terminal.putAll(obj("inputFenced", true, "outputFenced", true, "outputIntegrity", "UNCONFIRMED"));
            case "TAIL_RETRACTION" -> terminal.put("outputEnd", 0L);
            default -> throw new IllegalArgumentException(changedFact);
        }
        store.put("terminalSession", terminal);
    }

    private static final class PausedOutputRead implements Runnable {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch released = new CountDownLatch(1);

        @Override
        public void run() {
            entered.countDown();
            try {
                if (!released.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Output read was not released");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Output read was interrupted", exception);
            }
        }
    }

    @Test
    void outputInspectionReleasesTheStoreForUnrelatedEvents() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        ledger.publishOutput(terminalId, writer.append(new byte[] {1, 2}));
        Map<String, Object> end = writer.finish(true);
        PausedInspection inspection = new PausedInspection();
        try (var threads = Executors.newFixedThreadPool(2)) {
            var finishing = threads.submit(() -> ledger.finishOutput(terminalId, end, inspection));
            assertTrue(inspection.entered.await(5, TimeUnit.SECONDS));
            try {
                var unrelated = threads.submit(() -> {
                    store.event(taskId, "OUTPUT_INSPECTION_PROBE", "保存独立存储观测");
                    return store.latestEvent();
                });
                assertTrue(assertDoesNotThrow(() -> unrelated.get(2, TimeUnit.SECONDS), "Archive inspection blocked the shared store") > 0);
            } finally {
                inspection.released.countDown();
            }
            assertEquals("COMPLETE", finishing.get(10, TimeUnit.SECONDS).get("outputIntegrity"));
        }
    }

    @Test
    void outputPublishedDuringInspectionCannotCommitTheOlderTailObservation() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        ledger.publishOutput(terminalId, writer.append(new byte[] {1, 2}));
        Map<String, Object> next = writer.append(new byte[] {3, 4});
        Map<String, Object> end = writer.finish(true);
        PausedInspection inspection = new PausedInspection();
        try (var threads = Executors.newSingleThreadExecutor()) {
            var finishing = threads.submit(() -> ledger.finishOutput(terminalId, end, inspection));
            assertTrue(inspection.entered.await(5, TimeUnit.SECONDS));
            try {
                ledger.publishOutput(terminalId, next);
            } finally {
                inspection.released.countDown();
            }
            ExecutionException failure = assertThrows(ExecutionException.class, () -> finishing.get(10, TimeUnit.SECONDS));
            assertEquals(409, assertInstanceOf(ApiException.class, failure.getCause()).status());
        }
        Map<String, Object> terminal = store.get("terminalSession", terminalId);
        assertFalse(bool(terminal, "outputEnded", false));
        assertEquals(4, ((Number) terminal.get("outputEnd")).longValue());
        assertEquals(2, store.list("terminalOutputSegment").size());
        assertEquals("COMPLETE", ledger.finishOutput(terminalId, end).get("outputIntegrity"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"EPOCH", "SOURCE", "CORE_SESSION", "PENDING_TERMINAL", "TASK_EXECUTION", "DISPATCH_ACTION", "EXECUTION_FINISHED", "OUTPUT_FENCE", "FINAL_STATE"})
    void changedOutputOwnershipOrFenceRejectsAnInspectionInProgress(String changedFact) throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        ledger.publishOutput(terminalId, descriptor);
        Map<String, Object> end = writer.finish(true);
        PausedInspection inspection = new PausedInspection();
        Map<String, Object> afterChange;
        long eventCursor;
        try (var threads = Executors.newSingleThreadExecutor()) {
            var finishing = threads.submit(() -> ledger.finishOutput(terminalId, end, inspection));
            assertTrue(inspection.entered.await(5, TimeUnit.SECONDS));
            try {
                Map<String, Object> terminal = store.get("terminalSession", terminalId);
                switch (changedFact) {
                    case "EPOCH" -> terminal.put("epoch", id());
                    case "SOURCE" -> map(terminal, "source").put("workerId", "changed-worker");
                    case "CORE_SESSION" -> terminal.put("coreSessionId", id());
                    case "PENDING_TERMINAL" -> store.editTask(taskId, task -> task.put("pendingTerminalId", id()), null, "");
                    case "TASK_EXECUTION" -> store.editTask(taskId, task -> task.put("taskExecutionId", id()), null, "");
                    case "DISPATCH_ACTION" -> store.editTask(taskId, task -> task.put("dispatchActionId", id()), null, "");
                    case "EXECUTION_FINISHED" -> {
                        String executionId = str(map(terminal, "source"), "taskExecutionId");
                        new TaskDispatchQueue(store).finish(executionId);
                        assertNotEquals("RUNNING", store.get("taskExecution", executionId).get("state"));
                        terminal = store.get("terminalSession", terminalId);
                    }
                    case "FINAL_STATE" -> terminal.putAll(obj("state", "UNKNOWN", "inputFenced", true, "outputIntegrity", "UNCONFIRMED"));
                    case "OUTPUT_FENCE" -> {
                        Map<String, Object> missing = new LinkedHashMap<>(descriptor);
                        missing.put("offset", 1L); missing.put("next", 3L);
                        assertEquals(409, assertThrows(ApiException.class, () -> ledger.publishOutput(terminalId, missing)).status());
                        terminal = store.get("terminalSession", terminalId);
                    }
                    default -> throw new IllegalArgumentException(changedFact);
                }
                store.put("terminalSession", terminal);
                afterChange = store.get("terminalSession", terminalId);
                eventCursor = store.latestEvent();
            } finally {
                inspection.released.countDown();
            }
            ExecutionException failure = assertThrows(ExecutionException.class, () -> finishing.get(10, TimeUnit.SECONDS));
            assertEquals(409, assertInstanceOf(ApiException.class, failure.getCause()).status());
        }
        assertEquals(afterChange, store.get("terminalSession", terminalId));
        assertEquals(eventCursor, store.latestEvent());
        assertFalse(bool(afterChange, "outputEnded", false));
        assertEquals(1, store.list("terminalOutputSegment").size());
    }

    @Test
    void reopenedCoreKeepsTheOriginalInspectionFromPublishingIntoTheNewSession() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        ledger.publishOutput(terminalId, writer.append(new byte[] {1, 2}));
        Map<String, Object> end = writer.finish(true);
        TerminalLedger originalLedger = ledger;
        PausedInspection inspection = new PausedInspection();
        try (var threads = Executors.newSingleThreadExecutor()) {
            var finishing = threads.submit(() -> originalLedger.finishOutput(terminalId, end, inspection));
            assertTrue(inspection.entered.await(5, TimeUnit.SECONDS));
            try {
                store.close();
                store = new ExecutionStore(new ObjectMapper(), data.toString());
                ledger = new TerminalLedger(store);
                new TaskDispatchQueue(store).recover();
                ledger.recover();
            } finally {
                inspection.released.countDown();
            }
            ExecutionException failure = assertThrows(ExecutionException.class, () -> finishing.get(10, TimeUnit.SECONDS));
            assertEquals(503, assertInstanceOf(ApiException.class, failure.getCause()).status());
        }
        Map<String, Object> terminal = store.get("terminalSession", terminalId);
        assertEquals("UNKNOWN", terminal.get("state"));
        assertEquals("UNCONFIRMED", terminal.get("outputIntegrity"));
        assertFalse(bool(terminal, "outputEnded", false));
    }

    @Test
    void concurrentIdenticalOutputEndKeepsOneOriginalEndEvent() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        ledger.publishOutput(terminalId, writer.append(new byte[] {1, 2}));
        Map<String, Object> end = writer.finish(true);
        PausedInspection inspection = new PausedInspection();
        Map<String, Object> original;
        long eventCursor;
        try (var threads = Executors.newSingleThreadExecutor()) {
            var finishing = threads.submit(() -> ledger.finishOutput(terminalId, end, inspection));
            assertTrue(inspection.entered.await(5, TimeUnit.SECONDS));
            try {
                new TerminalLedger(store).finishOutput(terminalId, end);
                original = TerminalLedger.visible(store.get("terminalSession", terminalId));
                eventCursor = store.latestEvent();
            } finally {
                inspection.released.countDown();
            }
            assertEquals(original, finishing.get(10, TimeUnit.SECONDS));
        }
        assertEquals(eventCursor, store.latestEvent());
        assertEquals(original, ledger.finishOutput(terminalId, end, (currentTerminalId, epoch) -> { throw new AssertionError("Ended output was inspected again"); }));
        assertEquals(eventCursor, store.latestEvent());
    }

    @Test
    void concurrentConflictingOutputEndCannotReplaceTheCommittedObservation() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        ledger.publishOutput(terminalId, writer.append(new byte[] {1, 2}));
        Map<String, Object> end = writer.finish(true);
        Map<String, Object> conflicting = new LinkedHashMap<>(end);
        conflicting.put("complete", false);
        PausedInspection inspection = new PausedInspection();
        Map<String, Object> original;
        long eventCursor;
        try (var threads = Executors.newSingleThreadExecutor()) {
            var finishing = threads.submit(() -> ledger.finishOutput(terminalId, end, inspection));
            assertTrue(inspection.entered.await(5, TimeUnit.SECONDS));
            try {
                new TerminalLedger(store).finishOutput(terminalId, conflicting);
                original = TerminalLedger.visible(store.get("terminalSession", terminalId));
                eventCursor = store.latestEvent();
            } finally {
                inspection.released.countDown();
            }
            ExecutionException failure = assertThrows(ExecutionException.class, () -> finishing.get(10, TimeUnit.SECONDS));
            assertEquals(409, assertInstanceOf(ApiException.class, failure.getCause()).status());
        }
        assertEquals("UNCONFIRMED", original.get("outputIntegrity"));
        assertEquals(original, TerminalLedger.visible(store.get("terminalSession", terminalId)));
        assertEquals(eventCursor, store.latestEvent());
    }

    @Test
    void changedArchiveOwnerAfterInspectionCannotConfirmTheOriginalOutput() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        ledger.publishOutput(terminalId, writer.append(new byte[] {1, 2}));
        Map<String, Object> end = writer.finish(true);
        PausedInspection inspection = new PausedInspection();
        Map<String, Object> before = store.get("terminalSession", terminalId);
        try (var threads = Executors.newSingleThreadExecutor()) {
            var finishing = threads.submit(() -> ledger.finishOutput(terminalId, end, inspection));
            assertTrue(inspection.entered.await(5, TimeUnit.SECONDS));
            try {
                Path ownerFile = data.resolve("terminal-output").resolve(terminalId).resolve("owner.json");
                ObjectMapper json = new ObjectMapper();
                Map<String, Object> owner = json.readValue(Files.readAllBytes(ownerFile), new TypeReference<>() {});
                map(map(owner, "owner"), "source").put("workerId", "changed-worker");
                Files.write(ownerFile, json.writeValueAsBytes(owner));
            } finally {
                inspection.released.countDown();
            }
            ExecutionException failure = assertThrows(ExecutionException.class, () -> finishing.get(10, TimeUnit.SECONDS));
            assertEquals(409, assertInstanceOf(ApiException.class, failure.getCause()).status());
        }
        assertEquals(before, store.get("terminalSession", terminalId));
    }

    @Test
    void callerCannotChangeTheOriginalEndWhileItsInspectionIsInProgress() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        ledger.publishOutput(terminalId, writer.append(new byte[] {1, 2}));
        Map<String, Object> end = writer.finish(true);
        Map<String, Object> original = new LinkedHashMap<>(end);
        PausedInspection inspection = new PausedInspection();
        try (var threads = Executors.newSingleThreadExecutor()) {
            var finishing = threads.submit(() -> ledger.finishOutput(terminalId, end, inspection));
            assertTrue(inspection.entered.await(5, TimeUnit.SECONDS));
            try {
                end.put("bytes", 9L);
                end.put("complete", false);
            } finally {
                inspection.released.countDown();
            }
            Map<String, Object> terminal = finishing.get(10, TimeUnit.SECONDS);
            assertEquals("COMPLETE", terminal.get("outputIntegrity"));
            Map<String, Object> recorded = map(terminal, "outputEndObservation");
            assertEquals(((Number) original.get("bytes")).longValue(), ((Number) recorded.get("bytes")).longValue());
            assertEquals(original.get("complete"), recorded.get("complete"));
        }
    }

    private final class PausedInspection implements BiFunction<String, String, Map<String, Object>> {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch released = new CountDownLatch(1);

        @Override
        public Map<String, Object> apply(String originalTerminalId, String epoch) {
            Map<String, Object> observation = new TerminalOutputArchive(new ObjectMapper(), data).inspect(originalTerminalId, epoch);
            entered.countDown();
            try {
                if (!released.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Archive inspection was not released");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Archive inspection was interrupted", exception);
            }
            return observation;
        }
    }

    @Test
    void splitOutputFramesAndReopenedViewPreserveTheExactRawByteCursor() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter();
        byte[] original = "\u001b[32m中文\u001b[0m\r\n原尾部".getBytes(StandardCharsets.UTF_8);
        ledger.publishOutput(terminalId, writer.append(java.util.Arrays.copyOfRange(original, 0, 7)));
        ledger.publishOutput(terminalId, writer.append(java.util.Arrays.copyOfRange(original, 7, original.length)));
        Map<String, Object> terminal = ledger.finishOutput(terminalId, writer.finish(true)); assertEquals("COMPLETE", terminal.get("outputIntegrity"));
        String epoch = str(terminal, "epoch"); var output = new java.io.ByteArrayOutputStream(); long cursor = 0;
        do {
            Map<String, Object> frame = ledger.outputPage(terminalId, epoch, cursor, 3);
            assertEquals(cursor, ((Number) frame.get("offset")).longValue()); byte[] bytes = Base64.getDecoder().decode(str(frame, "dataBase64"));
            assertEquals(bytes.length, ((Number) frame.get("length")).intValue()); assertTrue(bytes.length <= 3);
            output.write(bytes); cursor = ((Number) frame.get("next")).longValue();
        } while (cursor < original.length);
        assertArrayEquals(original, output.toByteArray());
        assertEquals(0, ((Number) ledger.outputPage(terminalId, epoch, cursor, 3).get("length")).longValue());
        store.close(); store = new ExecutionStore(new ObjectMapper(), data.toString()); ledger = new TerminalLedger(store);
        new TaskDispatchQueue(store).recover(); ledger.recover();
        Map<String, Object> resumed = ledger.outputPage(terminalId, epoch, 7, 65536);
        assertArrayEquals(java.util.Arrays.copyOfRange(original, 7, original.length), Base64.getDecoder().decode(str(resumed, "dataBase64")));
        assertEquals("UNKNOWN", str(store.get("terminalSession", terminalId), "state")); assertEquals(2, store.list("terminalOutputSegment").size());
    }

    @Test
    void duplicateOutputPublicationKeepsOneOriginalReferenceAndNoExtraCursorAdvance() {
        TerminalOutputArchive.Writer writer = outputWriter(); Map<String, Object> descriptor = writer.append(new byte[] {1, 2, 3});
        Map<String, Object> original = ledger.publishOutput(terminalId, descriptor);
        assertEquals(original, ledger.publishOutput(terminalId, descriptor));
        assertEquals(1, store.list("terminalOutputSegment").size());
        assertEquals(3, ((Number) store.get("terminalSession", terminalId).get("outputEnd")).longValue());
        assertEquals(1, ((Number) store.get("terminalSession", terminalId).get("outputSegments")).longValue());
        assertEquals("COMPLETE", ledger.finishOutput(terminalId, writer.finish(true)).get("outputIntegrity"));
    }

    @Test
    void savedOutputSurvivesSqlitePublicationFailureAndIsNotAHealthyEmptyTranscript() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter(); Map<String, Object> descriptor = writer.append("original unpublished tail".getBytes(StandardCharsets.UTF_8));
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var statement = database.createStatement()) {
            statement.execute("CREATE TRIGGER fail_terminal_output BEFORE INSERT ON entities WHEN new.kind='terminalOutputSegment' BEGIN SELECT RAISE(ABORT,'terminal output publication fault'); END");
        }
        assertEquals(503, assertThrows(ApiException.class, () -> ledger.publishOutput(terminalId, descriptor)).status());
        assertFalse(store.healthy()); assertEquals(0, ((Number) store.get("terminalSession", terminalId).get("outputEnd")).longValue());
        assertTrue(store.list("terminalOutputSegment").isEmpty()); writer.finish(false);
        TerminalOutputArchive archive = new TerminalOutputArchive(new ObjectMapper(), data);
        assertArrayEquals("original unpublished tail".getBytes(StandardCharsets.UTF_8), archive.read(terminalId, str(descriptor, "epoch"), descriptor));
        assertFalse(bool(archive.inspect(terminalId, str(descriptor, "epoch")), "complete", true));
        assertThrows(ApiException.class, () -> ledger.prepare(terminalId, input("unsent after SQLite output fault\r", 1)));
    }

    @Test
    void missingEarlierOutputPublicationFencesInputAndCannotBecomeHealthyByRetry() {
        TerminalOutputArchive.Writer writer = outputWriter(); Map<String, Object> first = writer.append(new byte[] {1, 2}), second = writer.append(new byte[] {3, 4});
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.publishOutput(terminalId, second)).status());
        assertTrue(store.list("terminalOutputSegment").isEmpty());
        assertTrue(bool(store.get("terminalSession", terminalId), "inputFenced", false));
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.publishOutput(terminalId, first)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.prepare(terminalId, input("unsent after output gap\r", 1))).status());
        assertEquals("UNCONFIRMED", ledger.finishOutput(terminalId, writer.finish(false)).get("outputIntegrity"));
    }

    @Test
    void corruptedPublishedBytesRefuseReadWithoutSkippingTheOriginalCursor() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter(); Map<String, Object> descriptor = writer.append("original".getBytes(StandardCharsets.UTF_8));
        ledger.publishOutput(terminalId, descriptor); ledger.finishOutput(terminalId, writer.finish(true));
        Path file;
        try (var files = Files.list(data.resolve("terminal-output").resolve(terminalId))) { file = files.filter(path -> path.toString().endsWith(".bin")).findFirst().orElseThrow(); }
        Files.writeString(file, "modified");
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.outputPage(terminalId, str(descriptor, "epoch"), 0, 1024)).status());
        assertEquals(8, ((Number) store.get("terminalSession", terminalId).get("outputEnd")).longValue());
        assertEquals("modified", Files.readString(file)); assertEquals(1, store.list("terminalOutputSegment").size());
    }

    @Test
    void foreignOutputOwnerCannotReplaceTheOriginalWorkerSource() throws Exception {
        TerminalOutputArchive.Writer writer = outputWriter(); Map<String, Object> descriptor = writer.append(new byte[] {1, 2});
        Path owner = data.resolve("terminal-output").resolve(terminalId).resolve("owner.json"); ObjectMapper json = new ObjectMapper();
        Map<String, Object> changed = json.readValue(Files.readAllBytes(owner), new com.fasterxml.jackson.core.type.TypeReference<>() {});
        map(map(changed, "owner"), "source").put("workerId", "foreign-worker"); byte[] bytes = json.writeValueAsBytes(changed); Files.write(owner, bytes);
        assertEquals(409, assertThrows(ApiException.class, () -> ledger.publishOutput(terminalId, descriptor)).status());
        assertArrayEquals(bytes, Files.readAllBytes(owner)); assertTrue(store.list("terminalOutputSegment").isEmpty());
        assertEquals("UNCONFIRMED", store.get("terminalSession", terminalId).get("outputIntegrity"));
        assertTrue(bool(store.get("terminalSession", terminalId), "inputFenced", false));
    }

    @Test
    void completeActionHistoryUsesItsOwnCursorAndKeepsOriginalInputSequences() {
        for (int sequence = 1; sequence <= 135; sequence++) {
            Map<String, Object> body = input("history input\r", sequence); ledger.authorize(terminalId, dispatch(body)); ledger.finishAction(terminalId, str(body, "requestId"), "ACKNOWLEDGED");
        }
        Map<String, Object> first = store.terminalActionPage(terminalId, 0, 100), second = store.terminalActionPage(terminalId, ((Number) first.get("cursor")).longValue(), 100);
        assertEquals(100, objects(first.get("actions")).size()); assertTrue(bool(first, "hasMore", false));
        assertEquals(35, objects(second.get("actions")).size()); assertFalse(bool(second, "hasMore", true));
        var actions = new java.util.ArrayList<>(objects(first.get("actions"))); actions.addAll(objects(second.get("actions")));
        for (int index = 0; index < actions.size(); index++) { assertEquals(135 - index, num(actions.get(index), "sequence", -1)); assertTrue(actions.get(index).containsKey("historyCursor")); }
        assertEquals(135, actions.stream().map(action -> action.get("id")).distinct().count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"PAUSING", "CANCELLING"})
    void completeNativeReceiptPreservesTheOriginalTaskStopDisposition(String requestedState) {
        TerminalOutputArchive.Writer writer = outputWriter(); ledger.publishOutput(terminalId, writer.append("original manual tail\r\n".getBytes(StandardCharsets.UTF_8)));
        ledger.finishOutput(terminalId, writer.finish(true));
        store.editTask(taskId, task -> task.put("state", requestedState), null, "");
        Map<String, Object> result = obj("status", "CANCELLED", "startupAcknowledged", true, "originalProcessStopped", true, "observedChildrenStopped", true,
            "outputReaderCompleted", true, "nativeCleanupThreadCompleted", true, "ownedStreamsClosed", true, "scope", "SQLITE_LEDGER_FIXTURE_WITHOUT_PTY");
        assertEquals("CANCELLED", ledger.completed(terminalId, result, "manual-version").get("state"));
        Map<String, Object> task = store.get("task", taskId);
        assertEquals("CANCELLING".equals(requestedState) ? "CANCELLED" : "PAUSED", task.get("state"));
        if ("CANCELLING".equals(requestedState)) assertEquals("CANCELLED", task.get("outcome"));
        assertFalse(task.containsKey("pendingTerminalId")); assertEquals("manual-version", task.get("version"));
        assertEquals("NOT_RUN", map(task, "verification").get("status")); assertEquals("NOT_RUN", map(task, "review").get("status"));
        assertEquals(7, num(map(task, "budget"), "usedCalls", -1));
    }

    @Test
    void completeOutputAndNativeStopCannotReplaceAnUnknownOriginalInputReceipt() {
        Map<String, Object> body = input("original uncertain write\r", 1), action = dispatch(body);
        ledger.authorize(terminalId, action); ledger.finishAction(terminalId, str(body, "requestId"), "UNKNOWN");
        TerminalOutputArchive.Writer writer = outputWriter(); ledger.publishOutput(terminalId, writer.append("saved tail".getBytes(StandardCharsets.UTF_8))); ledger.finishOutput(terminalId, writer.finish(true));
        Map<String, Object> result = obj("status", "EXITED", "startupAcknowledged", true, "originalProcessStopped", true, "observedChildrenStopped", true,
            "outputReaderCompleted", true, "nativeCleanupThreadCompleted", true, "ownedStreamsClosed", true, "scope", "SQLITE_LEDGER_FIXTURE_WITHOUT_PTY");
        assertEquals("UNKNOWN", ledger.completed(terminalId, result, "manual-version").get("state"));
        assertEquals("UNKNOWN", store.get("task", taskId).get("state")); assertEquals(terminalId, store.get("task", taskId).get("pendingTerminalId"));
        assertEquals("UNKNOWN", store.get("terminalAction", str(action, "id")).get("state")); assertTrue(store.hasUnknownTerminalEffects(taskId));
        assertEquals("COMPLETE_WITH_UNCONFIRMED_INPUT_OR_NATIVE_RESULT", store.get("terminalSession", terminalId).get("outputIntegrity"));
    }
}
