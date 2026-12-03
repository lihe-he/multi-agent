package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class LanguageAnalysisQueryOwnerTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicInteger starts = new AtomicInteger();
    private ExecutionStore store;
    private ResourceManager resources;
    private ManagedProcessLedger ledger;
    private LanguageAnalysisSupervisor supervisor;
    private Map<String, Object> wire;
    private LanguageAnalysisSupervisor.CapturedRequest request;

    @BeforeEach
    void prepare() throws Exception {
        directory = directory.toRealPath();
        store = new ExecutionStore(mapper, directory.resolve("data").toString());
        resources = new ResourceManager();
        ledger = new ManagedProcessLedger(store);
        supervisor = supervisor();
        try (var stream = getClass().getResourceAsStream("/symbols/launcher-v2/symbols.input.json")) {
            assertNotNull(stream);
            wire = mapper.readValue(stream, new TypeReference<>() { });
        }
        request = input(wire);
    }

    @AfterEach
    void close() throws Exception {
        if (supervisor != null) {
            supervisor.close();
            await(() -> resources.snapshot().getOrDefault("process", 0) == 0, 8_000);
        }
        if (store != null) store.close();
    }

    private LanguageAnalysisSupervisor supervisor() {
        return new LanguageAnalysisSupervisor(store, null, ledger, resources, mapper, builder -> {
            starts.incrementAndGet();
            return builder.start();
        });
    }

    private LanguageAnalysisSupervisor.CapturedRequest input(Map<String, Object> value) throws Exception {
        return new LanguageAnalysisSupervisor.CapturedRequest(str(value, "requestId"), str(value, "snapshotId"), str(value, "generationId"), mapper.writeValueAsBytes(value));
    }

    private LanguageAnalysisSupervisor.Limits limits() {
        return new LanguageAnalysisSupervisor.Limits(10_000, 5_000, 1_000, 32 * 1024 * 1024, 4096, 1024);
    }

    private LanguageAnalysisSupervisor.Launcher fixture(String mode, Path ready, Runnable afterValidation) {
        return new LanguageAnalysisSupervisor.Launcher() {
            @Override public LanguageAnalysisSupervisor.LaunchSpec prepare(Path working) throws Exception {
                String java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toRealPath().toString();
                String classes = Path.of(QueryAnalysisFixtureMain.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath().toString();
                String response = mapper.writeValueAsString(obj("schemaVersion", 2, "requestId", request.requestId(), "snapshotId", request.snapshotId(),
                    "generationId", request.generationId(), "analysisViewId", wire.get("analysisViewId"), "fixture", "QUERY_OWNER"));
                List<String> command = List.of(java, "-cp", classes, QueryAnalysisFixtureMain.class.getName(), mode,
                    Base64.getEncoder().encodeToString(response.getBytes(StandardCharsets.UTF_8)), ready.toString());
                return new LanguageAnalysisSupervisor.LaunchSpec(command, TypeScriptAnalysisLauncher.environment(working, working, System.getenv()), obj("fixture", "QUERY_OWNER"));
            }

            @Override public Map<String, Object> validate(byte[] output, int exitCode, LanguageAnalysisSupervisor.CapturedRequest captured) throws Exception {
                assertEquals(0, exitCode);
                Map<String, Object> response = mapper.readValue(output, new TypeReference<>() { });
                afterValidation.run();
                return response;
            }
        };
    }

    private LanguageAnalysisSupervisor.Launcher fixture(String mode, Path ready) { return fixture(mode, ready, () -> { }); }

    private void await(BooleanSupplier condition, long timeout) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(10);
        assertTrue(condition.getAsBoolean(), "Original condition did not settle within " + timeout + " ms");
    }

    /**
     * 测试宿主同时证明锁边界、原登记身份和撤权；它不创建 ROOT 或模型记录。
     */
    private final class Authorization implements LanguageAnalysisSupervisor.QueryAuthorization {
        private final String queryId;
        private final String taskId;
        private final Map<String, Object> identity;
        private final AtomicBoolean registered = new AtomicBoolean(true);
        private final AtomicBoolean current = new AtomicBoolean(true);
        private final AtomicBoolean physicalCurrent = new AtomicBoolean(true);
        private final AtomicInteger physicalChecks = new AtomicInteger();
        private Runnable physicalHook = () -> { };

        private Authorization(String queryId, String taskId) {
            this.queryId = queryId; this.taskId = taskId;
            identity = obj("ownerKind", "PUBLIC_SYMBOL_QUERY", "queryId", queryId, "projectId", "project-a", "taskId", taskId,
                "authorityDigest", "a".repeat(64), "snapshotId", request.snapshotId(), "analysisViewId", wire.get("analysisViewId"),
                "queryDigest", RetrievalLedger.digest(RetrievalLedger.json(wire.get("query"))));
        }

        @Override public String queryId() { return queryId; }
        @Override public String projectId() { return "project-a"; }
        @Override public String taskId() { return taskId; }
        @Override public String authorityDigest() { return "a".repeat(64); }
        @Override public Map<String, Object> identity() { return identity; }
        @Override public void requireCurrent() {
            assertFalse(Thread.holdsLock(store), "Physical query verification must release the store monitor");
            physicalChecks.incrementAndGet(); physicalHook.run();
            if (!current.get() || !physicalCurrent.get()) throw new ApiException(409, "Query authority revoked during physical verification");
        }
        @Override public void requireCurrentFacts() {
            assertTrue(Thread.holdsLock(store), "Registered query facts must share the store transaction monitor");
            if (!registered.get() || !current.get()) throw new ApiException(409, "Original query registration is no longer current");
        }
    }

    @Test
    void registeredProjectQueryUsesARealProcessWithoutTaskOrModelProvenance() throws Exception {
        var owner = new Authorization("query-project", "");
        var run = supervisor.submitQuery(owner, request, fixture("echo", directory.resolve("unused")), limits());
        var result = run.result().get(8, TimeUnit.SECONDS);
        assertEquals("RESPONSE_RECEIVED", result.outcome()); assertEquals("STOP_CONFIRMED_OBSERVED", result.cleanup());
        assertEquals("query-project", result.receipt().get("queryId")); assertEquals(wire.get("analysisViewId"), result.receipt().get("analysisViewId"));
        assertTrue(owner.physicalChecks.get() >= 4);
        var session = store.get("processSession", run.sessionId());
        assertEquals("CLOSED", session.get("state")); assertEquals("project-a", session.get("projectId")); assertFalse(session.containsKey("taskId"));
        var identity = map(session, "analysisIdentity");
        assertEquals("PUBLIC_SYMBOL_QUERY", identity.get("ownerKind")); assertEquals("query-project", identity.get("queryId"));
        assertEquals(owner.identity, identity.get("hostQuery"));
        for (String field : List.of("modelRequestId", "operationId", "agentRunId", "workerLeaseId", "taskExecutionId", "dispatchActionId")) assertFalse(session.containsKey(field));
        assertTrue(store.list("task").isEmpty()); assertTrue(store.list("modelRequest").isEmpty()); assertTrue(store.list("operation").isEmpty());
        assertFalse(supervisor.hasUnsettledQuery(owner.queryId())); assertFalse(supervisor.hasUnsettledTask(""));
        assertEquals(0, resources.snapshot().getOrDefault("process", 0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"unregistered", "root-owner", "snapshot", "view", "query-digest"})
    void unregisteredOrBorrowedSourceIdentitiesNeverStart(String mutation) {
        var owner = new Authorization("query-rejected", "");
        switch (mutation) {
            case "unregistered" -> owner.registered.set(false);
            case "root-owner" -> owner.identity.put("ownerKind", "ROOT_STAGE");
            case "snapshot" -> owner.identity.put("snapshotId", id());
            case "view" -> owner.identity.put("analysisViewId", "sha256:" + "b".repeat(64));
            case "query-digest" -> owner.identity.put("queryDigest", "b".repeat(64));
            default -> fail("Unexpected mutation");
        }
        assertThrows(ApiException.class, () -> supervisor.submitQuery(owner, request, fixture("echo", directory.resolve("unused")), limits()));
        assertEquals(0, starts.get()); assertTrue(store.list("processSession").isEmpty());
    }

    @Test
    void publicEntryRequiresV2AndOriginalQueryWhileLegacyRootEntryStillRejectsV2() throws Exception {
        var owner = new Authorization("query-protocol", "");
        assertEquals(400, assertThrows(ApiException.class, () -> supervisor.submit("unused-task", request, fixture("echo", directory.resolve("unused")), limits())).status());
        Map<String, Object> v1 = obj("schemaVersion", 1, "requestId", "legacy", "snapshotId", "legacy-snapshot", "generationId", "legacy-generation");
        assertEquals(400, assertThrows(ApiException.class, () -> supervisor.submitQuery(owner, input(v1), fixture("echo", directory.resolve("unused")), limits())).status());
        map(wire, "query").put("name", "anotherSymbol");
        assertEquals(403, assertThrows(ApiException.class, () -> supervisor.submitQuery(owner, input(wire), fixture("echo", directory.resolve("unused")), limits())).status());
        assertEquals(0, starts.get()); assertTrue(store.list("processSession").isEmpty());
    }

    @Test
    void physicalQueryVerificationReleasesStoreAndRechecksRevocationBeforeQueueing() throws Exception {
        var owner = new Authorization("query-race", "");
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        owner.physicalHook = () -> {
            entered.countDown();
            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException(failure); }
        };
        var submitting = CompletableFuture.supplyAsync(() -> supervisor.submitQuery(owner, request, fixture("echo", directory.resolve("unused")), limits()));
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> { synchronized (store) { owner.current.set(false); } });
        } finally { release.countDown(); }
        assertInstanceOf(ApiException.class, assertThrows(ExecutionException.class, () -> submitting.get(5, TimeUnit.SECONDS)).getCause());
        assertEquals(0, starts.get()); assertTrue(store.list("processSession").isEmpty());
    }

    @Test
    void queuedQueryCancellationCreatesNoProcessOrSyntheticTask() throws Exception {
        var owner = new Authorization("query-queued", "");
        try (var occupied = resources.acquire(Map.of("process", 4), () -> false)) {
            var run = supervisor.submitQuery(owner, request, fixture("echo", directory.resolve("unused")), limits());
            assertTrue(supervisor.hasUnsettledQuery(owner.queryId())); supervisor.requestQueryStop(owner.queryId());
            var result = run.result().get(4, TimeUnit.SECONDS);
            assertEquals("CANCELLED", result.outcome()); assertEquals("NOT_STARTED", result.cleanup()); assertEquals("", run.sessionId());
            assertEquals(0, starts.get()); assertTrue(store.list("processSession").isEmpty()); assertTrue(store.list("task").isEmpty());
            assertFalse(supervisor.hasUnsettledQuery(owner.queryId()));
        }
    }

    @Test
    void projectQueriesHaveIndependentNamespacesAndEmptyTaskStopCannotCancelEither() throws Exception {
        var first = new Authorization("query-first", "");
        var second = new Authorization("query-second", "");
        Path readyFirst = directory.resolve("first-ready"), readySecond = directory.resolve("second-ready");
        var one = supervisor.submitQuery(first, request, fixture("hold", readyFirst), limits());
        var two = supervisor.submitQuery(second, request, fixture("hold", readySecond), limits());
        await(() -> Files.exists(readyFirst) && Files.exists(readySecond), 6_000);
        assertEquals(2, starts.get()); assertFalse(supervisor.hasUnsettledTask("")); supervisor.requestTaskStop("");
        assertFalse(one.result().isDone()); assertFalse(two.result().isDone());
        assertEquals(409, assertThrows(ApiException.class, () -> supervisor.submitQuery(first, request, fixture("echo", directory.resolve("unused")), limits())).status());
        supervisor.requestQueryStop(first.queryId()); assertEquals("CANCELLED", one.result().get(5, TimeUnit.SECONDS).outcome());
        assertFalse(two.result().isDone()); assertTrue(supervisor.hasUnsettledQuery(second.queryId()));
        supervisor.requestQueryStop(second.queryId()); assertEquals("CANCELLED", two.result().get(5, TimeUnit.SECONDS).outcome());
        await(() -> resources.snapshot().getOrDefault("process", 0) == 0, 6_000);
    }

    @Test
    void taskQueryFollowsOriginalTaskCancellationWithoutRootDispatchRecords() throws Exception {
        var owner = new Authorization("query-task", "task-owned"); Path ready = directory.resolve("task-ready");
        var run = supervisor.submitQuery(owner, request, fixture("hold", ready), limits());
        await(() -> Files.exists(ready), 5_000);
        assertTrue(supervisor.hasUnsettledTask(owner.taskId())); supervisor.requestTaskStop("other-task"); assertFalse(run.result().isDone());
        supervisor.requestTaskStop(owner.taskId()); assertEquals("CANCELLED", run.result().get(5, TimeUnit.SECONDS).outcome());
        var session = store.get("processSession", run.sessionId()); assertEquals(owner.taskId(), session.get("taskId"));
        assertFalse(session.containsKey("taskExecutionId")); assertFalse(session.containsKey("dispatchActionId")); assertTrue(store.list("modelRequest").isEmpty());
        assertTrue(supervisor.hasUnsettledTask(owner.taskId())); assertTrue(supervisor.hasUnsettledQuery(owner.queryId()));
    }

    @Test
    void revokedQueryCannotDeliverResponseAndPersistentUnknownBlocksANewSupervisor() throws Exception {
        var owner = new Authorization("query-revoked", ""); Path ready = directory.resolve("revoked-ready");
        var run = supervisor.submitQuery(owner, request, fixture("hold", ready), limits());
        await(() -> Files.exists(ready), 5_000); owner.current.set(false);
        var result = run.result().get(5, TimeUnit.SECONDS); assertEquals("FAILED", result.outcome()); assertTrue(result.response().isEmpty());
        await(() -> resources.snapshot().getOrDefault("process", 0) == 0, 6_000); assertEquals("UNKNOWN", store.get("processSession", run.sessionId()).get("state"));
        supervisor.close(); supervisor = supervisor(); owner.current.set(true);
        assertTrue(supervisor.hasUnsettledQuery(owner.queryId())); assertEquals(409, assertThrows(ApiException.class, () -> supervisor.submitQuery(owner, request, fixture("echo", directory.resolve("unused")), limits())).status());
        assertEquals(1, starts.get());
    }

    @Test
    void finalPhysicalRevocationAfterValidatedOutputStillRejectsTheCandidate() throws Exception {
        var owner = new Authorization("query-final-check", "");
        var run = supervisor.submitQuery(owner, request, fixture("echo", directory.resolve("unused"), () -> owner.physicalCurrent.set(false)), limits());
        var result = run.result().get(8, TimeUnit.SECONDS);
        assertEquals("FAILED", result.outcome()); assertTrue(result.response().isEmpty()); assertTrue(supervisor.hasUnsettledQuery(owner.queryId()));
        assertEquals("UNKNOWN", store.get("processSession", run.sessionId()).get("state"));
    }
}
