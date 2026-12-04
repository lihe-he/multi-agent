package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LanguageAnalysisSupervisorTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private ExecutionStore store;
    private ExecutionNodes nodes;
    private ManagedProcessLedger ledger;
    private ResourceManager resources;
    private LanguageAnalysisSupervisor supervisor;
    private String taskId;
    private AnalysisSupervisorEvidence descendantEvidence;
    private LanguageAnalysisSupervisor.Run descendantRun;

    @BeforeEach
    void prepare() throws Exception {
        directory = directory.toRealPath();
        store = spy(new ExecutionStore(mapper, directory.resolve("data").toString()));
        resources = new ResourceManager(); nodes = new ExecutionNodes(store, mock(WorkspaceRuntime.class)); ledger = new ManagedProcessLedger(store);
        supervisor = new LanguageAnalysisSupervisor(store, nodes, ledger, resources, mapper);
        Map<String, Object> project = obj("id", "project-1", "path", Files.createDirectories(directory.resolve("source")).toRealPath().toString(), "name", "fixture");
        store.put("project", project); project = nodes.bindImportedProject(project);
        Map<String, Object> execution = nodes.snapshot("project-1", obj(), 1);
        taskId = "task-1";
        store.put("task", obj("id", taskId, "projectId", "project-1", "state", "RUNNING", "execution", execution,
            "taskExecutionId", "root-1", "dispatchActionId", "dispatch-1", "workspaceSelection", obj()));
        store.put("taskExecution", obj("id", "root-1", "taskId", taskId, "dispatchActionId", "dispatch-1", "state", "RUNNING",
            "ownerCoreSessionId", store.coreSessionId(), "workspaceSelection", obj()));
        store.put("dispatchAction", obj("id", "dispatch-1", "taskId", taskId, "taskExecutionId", "root-1", "state", "CLAIMED",
            "dispatchCount", 1, "ownerCoreSessionId", store.coreSessionId()));
    }

    @AfterEach
    void close() throws Exception {
        if (descendantEvidence == null) {
            if (supervisor != null) {
                supervisor.close();
                await(() -> resources.snapshot().getOrDefault("process", 0) == 0, 8_000);
            }
            if (store != null) store.close();
            return;
        }
        Throwable original = null;
        try {
            if (supervisor != null) {
                supervisor.close();
                await(() -> resources.snapshot().getOrDefault("process", 0) == 0, 8_000);
            }
        } catch (Exception | Error failure) { original = failure; }
        try { captureDescendantEvidence("after-supervisor-close", original, true); }
        catch (Exception | Error failure) { original = failure; }
        try { if (store != null) store.close(); }
        catch (Exception | Error failure) { if (original == null) original = failure; else original.addSuppressed(failure); }
        try { captureDescendantEvidence("after-store-close", original, false); }
        catch (Exception | Error failure) { original = failure; }
        if (original instanceof Exception exception) throw exception;
        if (original instanceof Error error) throw error;
    }

    private LanguageAnalysisSupervisor.CapturedRequest request() throws Exception {
        return request(obj("schemaVersion", 1, "requestId", "request-1", "snapshotId", "snapshot-1", "generationId", "generation-1"));
    }

    private LanguageAnalysisSupervisor.CapturedRequest request(Map<String, Object> input) throws Exception {
        return new LanguageAnalysisSupervisor.CapturedRequest("request-1", "snapshot-1", "generation-1", mapper.writeValueAsBytes(input));
    }

    private LanguageAnalysisSupervisor.Limits limits(long timeout) { return new LanguageAnalysisSupervisor.Limits(timeout, 3_000, 600, 32 * 1024 * 1024, 4096, 1024); }

    private LanguageAnalysisSupervisor.Launcher fixture(String mode, String... arguments) {
        return new LanguageAnalysisSupervisor.Launcher() {
            @Override public LanguageAnalysisSupervisor.LaunchSpec prepare(Path working) throws Exception {
                String executable = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toRealPath().toString();
                String classes = Path.of(LanguageAnalysisFixtureMain.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath().toString();
                List<String> command = new ArrayList<>(List.of(executable, "-cp", classes, LanguageAnalysisFixtureMain.class.getName(), mode));
                command.addAll(List.of(arguments));
                return new LanguageAnalysisSupervisor.LaunchSpec(command, TypeScriptAnalysisLauncher.environment(working, working, System.getenv()), obj("fixture", mode));
            }
            @Override public Map<String, Object> validate(byte[] output, int exitCode, LanguageAnalysisSupervisor.CapturedRequest input) throws Exception {
                if (exitCode != 0) throw new IllegalArgumentException("Unexpected fixture exit");
                return mapper.readValue(output, new TypeReference<Map<String, Object>>() {});
            }
        };
    }

    private LanguageAnalysisSupervisor.Result run(String mode) throws Exception {
        return supervisor.submit(taskId, request(), fixture(mode), limits(4_000)).result().get(8, TimeUnit.SECONDS);
    }

    private void await(BooleanSupplier condition, long timeout) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(10);
        assertTrue(condition.getAsBoolean(), "Original condition did not settle within " + timeout + " ms");
    }

    private void released() throws Exception { await(() -> resources.snapshot().getOrDefault("process", 0) == 0, 8_000); }

    private void revokeNode() {
        Map<String, Object> node = nodes.localNode();
        nodes.saveNode(obj("id", node.get("id"), "expectedVersion", node.get("version"), "name", node.get("name"), "enabled", false));
    }

    @Test
    void physicalOwnerCheckReleasesStoreAndRechecksRevocationBeforeQueueing() throws Exception {
        supervisor.close();
        ExecutionNodes checkedNodes = spy(nodes);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger checks = new AtomicInteger(), starts = new AtomicInteger();
        doAnswer(call -> {
            assertFalse(Thread.holdsLock(store));
            if (checks.incrementAndGet() == 1) {
                entered.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
            }
            return call.callRealMethod();
        }).when(checkedNodes).requireCurrent(anyMap());
        supervisor = new LanguageAnalysisSupervisor(store, checkedNodes, ledger, resources, mapper, builder -> {
            starts.incrementAndGet(); return builder.start();
        });
        var input = request();
        var submitted = CompletableFuture.supplyAsync(() -> supervisor.submit(taskId, input, fixture("echo"), limits(4_000)));
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                synchronized (store) { store.editTask(taskId, task -> task.put("state", "PAUSED"), "FIXTURE", "revoke during physical check"); }
            });
        } finally { release.countDown(); }
        ExecutionException failure = assertThrows(ExecutionException.class, () -> submitted.get(5, TimeUnit.SECONDS));
        assertInstanceOf(ApiException.class, failure.getCause());
        assertEquals(0, starts.get());
        assertTrue(store.list("processSession").isEmpty());
        assertEquals(0, resources.snapshot().getOrDefault("process", 0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"content", "options", "coverage"})
    void sourceInputMutationCannotStartWithOriginalRegisteredView(String field) throws Exception {
        Map<String, Object> wire;
        try (var stream = getClass().getResourceAsStream("/symbols/launcher-v2/symbols.input.json")) {
            assertNotNull(stream);
            wire = mapper.readValue(stream, new TypeReference<>() { });
        }
        if (field.equals("content")) {
            Map<String, Object> file = objects(wire.get("files")).stream().filter(value -> "SOURCE".equals(value.get("kind"))).findFirst().orElseThrow();
            String changed = str(file, "content") + "\nexport const inserted = 1;";
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(changed.getBytes(StandardCharsets.UTF_8)));
            file.put("content", changed); file.put("sha256", hash); file.put("version", "sha256:" + hash);
        } else if (field.equals("options")) map(wire, "options").put("strict", !bool(map(wire, "options"), "strict", false));
        else {
            Map<String, Object> coverage = map(wire, "captureCoverage");
            coverage.put("status", "PARTIAL"); coverage.put("dependencyClosureComplete", false); coverage.put("omissionCount", 1);
            coverage.put("gaps", List.of(obj("reason", "DEPENDENCY_CLOSURE_UNPROVEN", "path", "capture-policy", "impact", "DEPENDENCY_CLOSURE")));
        }
        assertNotEquals(str(wire, "analysisViewId"), new TypeScriptAnalysisLauncher(mapper, null).analysisViewId(wire));
        var captured = new LanguageAnalysisSupervisor.CapturedRequest(str(wire, "requestId"), str(wire, "snapshotId"), str(wire, "generationId"), mapper.writeValueAsBytes(wire));
        SourceSnapshotRegistry registry = mock(SourceSnapshotRegistry.class);
        SourceSnapshotRegistry.Snapshot snapshot = mock(SourceSnapshotRegistry.Snapshot.class);
        when(snapshot.id()).thenReturn(captured.snapshotId());
        AtomicInteger starts = new AtomicInteger();
        supervisor.close();
        supervisor = new LanguageAnalysisSupervisor(store, nodes, ledger, resources, mapper, builder -> {
            starts.incrementAndGet(); return builder.start();
        });
        assertEquals(400, assertThrows(ApiException.class, () -> supervisor.submitSource(registry, snapshot, captured, "request", "tool", fixture("echo"), limits(4_000))).status());
        assertEquals(0, starts.get());
        verifyNoInteractions(registry);
        assertTrue(store.list("processSession").isEmpty());
    }

    @Test
    void normalResponseWaitsForExitPersistenceAndCapacityRelease() throws Exception {
        var captured = request(); byte[] copied = captured.input(); copied[0] = 0;
        var run = supervisor.submit(taskId, captured, fixture("echo"), limits(4_000));
        var result = run.result().get(8, TimeUnit.SECONDS);
        assertEquals("RESPONSE_RECEIVED", result.outcome()); assertEquals("STOP_CONFIRMED_OBSERVED", result.cleanup());
        assertEquals("request-1", result.response().get("requestId")); assertEquals("CLOSED", store.get("processSession", run.sessionId()).get("state"));
        assertEquals(0, resources.snapshot().getOrDefault("process", 0)); assertFalse(supervisor.hasUnsettledTask(taskId));
        assertEquals("OBSERVED_ONLY", result.receipt().get("coverage")); assertEquals(captured.input().length, ((Number) result.receipt().get("inputBytesWritten")).longValue());
        Map<String, Object> identity = map(store.get("processSession", run.sessionId()), "analysisIdentity");
        assertEquals(sha256(captured.input()), identity.get("inputSha256"));
        assertEquals("root-1", map(identity, "owner").get("taskExecutionId"));
    }

    @Test
    void legacyOrUnclaimedRootCannotLaunch() throws Exception {
        store.editTask(taskId, task -> task.remove("taskExecutionId"), "FIXTURE", "missing source");
        assertEquals(409, assertThrows(ApiException.class, () -> supervisor.submit(taskId, request(), fixture("echo"), limits(4_000))).status());
        assertTrue(store.list("processSession").isEmpty());
        store.editTask(taskId, task -> task.put("taskExecutionId", "root-1"), "FIXTURE", "restore source");
        var action = store.get("dispatchAction", "dispatch-1"); action.put("dispatchCount", 0); store.put("dispatchAction", action);
        assertEquals(409, assertThrows(ApiException.class, () -> supervisor.submit(taskId, request(), fixture("echo"), limits(4_000))).status());
    }

    @Test
    void disabledNodeIsRejectedBeforeSpawning() {
        revokeNode();
        assertEquals(409, assertThrows(ApiException.class, () -> supervisor.submit(taskId, request(), fixture("echo"), limits(4_000))).status());
        assertTrue(store.list("processSession").isEmpty());
    }

    @Test
    void queueRechecksAuthorizationAfterCapacityIsGranted() throws Exception {
        try (var held = resources.acquire(Map.of("process", 4), () -> false)) {
            var run = supervisor.submit(taskId, request(), fixture("echo"), limits(4_000)); revokeNode(); held.close();
            var result = run.result().get(8, TimeUnit.SECONDS);
            assertEquals("FAILED", result.outcome()); assertEquals("NOT_STARTED", result.cleanup()); assertTrue(result.response().isEmpty());
            assertTrue(store.list("processSession").isEmpty()); released();
        }
    }

    @Test
    void cancellationWhileQueuedDoesNotLaunchOrReleaseAnotherOwnersCapacity() throws Exception {
        try (var held = resources.acquire(Map.of("process", 4), () -> false)) {
            var run = supervisor.submit(taskId, request(), fixture("echo"), limits(4_000)); supervisor.requestTaskStop(taskId);
            var result = run.result().get(4, TimeUnit.SECONDS);
            assertEquals("CANCELLED", result.outcome()); assertEquals("NOT_STARTED", result.cleanup()); assertEquals("", run.sessionId());
            assertEquals(4, resources.snapshot().get("process")); assertFalse(supervisor.hasUnsettledTask(taskId));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid-utf8", "duplicate", "trailing", "wrong-identity", "no-newline", "nonzero"})
    void malformedOrUnacceptedResponseCannotBecomeConsumable(String mode) throws Exception {
        var result = run(mode); assertEquals("FAILED", result.outcome()); assertTrue(result.response().isEmpty()); released();
        assertTrue(supervisor.hasUnsettledTask(taskId));
        var session = store.list("processSession").getFirst(); assertEquals("UNKNOWN", session.get("state"));
        assertEquals(409, assertThrows(ApiException.class, () -> supervisor.requireTaskStopped(taskId)).status());
        ledger.reconcile(str(session, "id"), obj("processesStopped", true, "coverageChecked", true, "note", "Fixture process and historical coverage checked"));
        assertFalse(supervisor.hasUnsettledTask(taskId));
    }

    @ParameterizedTest
    @ValueSource(strings = {"response-hang", "no-read"})
    void parentTimeoutCoversHungResponseAndBlockedInput(String mode) throws Exception {
        Map<String, Object> payload = obj("schemaVersion", 1, "requestId", "request-1", "snapshotId", "snapshot-1", "generationId", "generation-1", "content", "no-read".equals(mode) ? "x".repeat(2 * 1024 * 1024) : "small");
        long started = System.nanoTime();
        var run = supervisor.submit(taskId, request(payload), fixture(mode), new LanguageAnalysisSupervisor.Limits(1_200, 3_000, 600, 4 * 1024 * 1024, 4 * 1024 * 1024 / 4, 1024));
        var result = run.result().get(5, TimeUnit.SECONDS);
        assertEquals("TIMED_OUT", result.outcome()); assertTrue(result.response().isEmpty());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 5_000); released();
        assertFalse(Boolean.TRUE.equals(ledger.detail(run.sessionId()).get("launchReceiptMissing")));
    }

    @Test
    void stdoutOverflowStopsTheProcessAndStderrRetentionDoesNotBlockIt() throws Exception {
        var overflow = run("flood"); assertEquals("LIMIT_REACHED", overflow.outcome()); assertTrue(overflow.response().isEmpty()); released();
        assertTrue(((Number) overflow.receipt().get("stdoutBytes")).longValue() > 4096);
        String sessionId = str(store.list("processSession").getFirst(), "id");
        ledger.reconcile(sessionId, obj("processesStopped", true, "coverageChecked", true, "note", "Overflow fixture fully checked"));
        var drained = run("stderr"); assertEquals("RESPONSE_RECEIVED", drained.outcome());
        assertEquals(256L * 1024, drained.receipt().get("stderrBytes")); assertFalse(drained.receipt().containsKey("stderr"));
    }

    @Test
    void cancellationDuringStartRetainsCapacityAndKillsTheLateOriginalWithoutInput() throws Exception {
        supervisor.close(); CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1); AtomicInteger starts = new AtomicInteger();
        supervisor = new LanguageAnalysisSupervisor(store, nodes, ledger, resources, mapper, builder -> {
            entered.countDown(); if (!release.await(8, TimeUnit.SECONDS)) throw new IOException("fixture launch release not delivered");
            starts.incrementAndGet(); return builder.start();
        });
        var run = supervisor.submit(taskId, request(), fixture("no-read"), limits(4_000));
        assertTrue(entered.await(4, TimeUnit.SECONDS)); supervisor.requestTaskStop(taskId);
        try {
            var result = run.result().get(3, TimeUnit.SECONDS);
            assertEquals("CANCELLED", result.outcome()); assertEquals("STOP_UNKNOWN", result.cleanup()); assertEquals(true, result.receipt().get("launchPending"));
            assertEquals(1, resources.snapshot().get("process")); assertEquals(0, starts.get());
            assertEquals(409, assertThrows(ApiException.class, () -> supervisor.requireTaskStopped(taskId)).status());
        } finally { release.countDown(); }
        released(); assertEquals(1, starts.get()); var session = store.get("processSession", run.sessionId());
        assertEquals("UNKNOWN", session.get("state")); assertEquals(0L, ((Number) map(session, "analysisOutcome").get("inputBytesWritten")).longValue());
        assertTrue(Boolean.TRUE.equals(ledger.detail(run.sessionId()).get("observedProcessesStopped"))); assertTrue(supervisor.hasUnsettledTask(taskId));
    }

    @Test
    void failedStartRetainsUnknownUntilExistingManualReconciliation() throws Exception {
        supervisor.close(); supervisor = new LanguageAnalysisSupervisor(store, nodes, ledger, resources, mapper, builder -> { throw new IOException("controlled start failure"); });
        var run = supervisor.submit(taskId, request(), fixture("echo"), limits(4_000)); var result = run.result().get(6, TimeUnit.SECONDS);
        assertEquals("FAILED", result.outcome()); assertEquals("STOP_UNKNOWN", result.cleanup()); assertEquals(false, result.receipt().get("launchPending"));
        assertEquals(1, resources.snapshot().get("process")); assertTrue(supervisor.hasUnsettledTask(taskId));
        ledger.reconcile(run.sessionId(), obj("processesStopped", true, "coverageChecked", true, "note", "Launch failure and unrecorded coverage explicitly checked"));
        released(); assertFalse(supervisor.hasUnsettledTask(taskId));
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "binding", "taskExecutionId", "dispatchActionId"})
    void finalAuthorizationCheckRejectsAValidatedButRevokedResponse(String field) throws Exception {
        var original = fixture("echo");
        var launcher = new LanguageAnalysisSupervisor.Launcher() {
            @Override public LanguageAnalysisSupervisor.LaunchSpec prepare(Path working) throws Exception { return original.prepare(working); }
            @Override public Map<String, Object> validate(byte[] output, int exit, LanguageAnalysisSupervisor.CapturedRequest request) throws Exception {
                var result = original.validate(output, exit, request);
                if ("node".equals(field)) revokeNode();
                else if ("binding".equals(field)) {
                    synchronized (store) {
                        var task = store.get("task", taskId); var binding = store.get("repositoryBinding", str(map(task, "execution"), "repositoryBindingId"));
                        binding.put("enabled", false); store.put("repositoryBinding", binding);
                    }
                } else store.editTask(taskId, task -> task.remove(field), "FIXTURE", "revoke original root source");
                return result;
            }
        };
        var result = supervisor.submit(taskId, request(), launcher, limits(4_000)).result().get(8, TimeUnit.SECONDS);
        assertEquals("FAILED", result.outcome()); assertTrue(result.response().isEmpty()); released();
        assertEquals("UNKNOWN", store.list("processSession").getFirst().get("state"));
    }

    @Test
    void missingTrustedLauncherConfigurationReturnsUnavailableWithoutLaunching() throws Exception {
        var result = supervisor.submit(taskId, request(), new TypeScriptAnalysisLauncher(mapper, null), limits(4_000)).result().get(5, TimeUnit.SECONDS);
        assertEquals("UNAVAILABLE", result.outcome()); assertEquals("NOT_STARTED", result.cleanup()); assertTrue(result.response().isEmpty());
        assertTrue(store.list("processSession").isEmpty()); assertEquals(0, resources.snapshot().getOrDefault("process", 0));
    }

    @Test
    void failurePersistingNormalClosureNeverPublishesTheAcceptedResponse() throws Exception {
        doAnswer(call -> {
            Map<String, Object> record = call.getArgument(1);
            if ("LANGUAGE_ANALYSIS".equals(str(record, "type")) && "CLOSED".equals(str(record, "state"))) throw new ApiException(503, "controlled closure failure");
            return call.callRealMethod();
        }).when(store).put(eq("processSession"), anyMap());
        var result = run("echo"); assertEquals("FAILED", result.outcome()); assertEquals(true, result.receipt().get("persistenceFailed"));
        assertTrue(result.response().isEmpty()); released(); assertEquals("UNKNOWN", store.list("processSession").getFirst().get("state"));
    }

    @Test
    void observedChildOutlivingRootCannotDeliverAnEarlyResponse() throws Exception {
        Path ready = directory.resolve("child-ready"), release = directory.resolve("release-root");
        descendantEvidence = new AnalysisSupervisorEvidence(directory, ready, release);
        Throwable original = null;
        try {
            var run = supervisor.submit(taskId, request(), fixture("descendant", ready.toString(), release.toString()), limits(4_000));
            descendantRun = run;
            await(() -> Files.exists(ready), 3_000);
            await(() -> !run.sessionId().isBlank() && store.processObservations(run.sessionId()).stream().anyMatch(row -> "DESCENDANT".equals(str(row, "role"))), 3_000);
            long readyPid = Long.parseLong(Files.readString(ready).trim());
            String readyBirth = ProcessHandle.of(readyPid).orElseThrow().info().startInstant().orElseThrow().toString();
            await(() -> store.processObservations(run.sessionId()).stream().anyMatch(row -> "DESCENDANT".equals(str(row, "role"))
                && row.get("pid") instanceof Number pid && pid.longValue() == readyPid && readyBirth.equals(str(row, "processStartedAt"))), 3_000);
            descendantEvidence.capture("before-root-release", store, resources, run, true);
            Files.writeString(release, "release"); Thread.sleep(150); assertFalse(run.result().isDone());
            var result = run.result().get(7, TimeUnit.SECONDS); assertEquals("TIMED_OUT", result.outcome()); assertTrue(result.response().isEmpty()); released();
            assertTrue(((Number) result.receipt().get("observedDescendants")).intValue() >= 1);
            assertEquals(true, ledger.detail(run.sessionId()).get("observedProcessesStopped"));
            assertFalse(ProcessHandle.of(readyPid).map(ProcessHandle::isAlive).orElse(false));
        } catch (Exception | Error failure) { original = failure; throw failure; }
        finally { captureDescendantEvidence("method-finally", original, true); }
    }

    private void captureDescendantEvidence(String phase, Throwable original, boolean storeOpen) throws Exception {
        if (descendantEvidence == null) return;
        try { descendantEvidence.capture(phase, store, resources, descendantRun, storeOpen); }
        catch (Exception | Error diagnosticFailure) {
            if (original != null) original.addSuppressed(diagnosticFailure);
            else throw diagnosticFailure;
        }
    }

    @Test
    void shutdownFencesActiveWorkAndRejectsNewSubmissions() throws Exception {
        var run = supervisor.submit(taskId, request(), fixture("no-read"), limits(4_000));
        await(() -> !run.sessionId().isBlank() && "RUNNING".equals(str(store.get("processSession", run.sessionId()), "state")), 3_000);
        supervisor.close(); assertEquals("CANCELLED", run.result().get(5, TimeUnit.SECONDS).outcome()); released();
        assertEquals(503, assertThrows(ApiException.class, () -> supervisor.submit(taskId, request(), fixture("echo"), limits(4_000))).status());
    }

    @Test
    void repeatedNormalProcessesReleaseCapacityAndLeaveNoActiveRun() throws Exception {
        for (int index = 0; index < 4; index++) {
            assertEquals("RESPONSE_RECEIVED", run("echo").outcome());
            assertEquals(0, resources.snapshot().getOrDefault("process", 0)); assertFalse(supervisor.hasUnsettledTask(taskId));
        }
        assertEquals(4, store.list("processSession").size());
        assertTrue(store.list("processSession").stream().allMatch(session -> "CLOSED".equals(str(session, "state"))));
    }

    @Test
    void explicitlyRequiredPinnedTypeScriptPerformsARealSupervisorRoundtrip() throws Exception {
        assumeTrue(Boolean.getBoolean("workbench.analysis.typescript.real.required"), "Explicit trusted real TypeScript execution was not requested");
        var configuration = TypeScriptAnalysisLauncher.Configuration.fromSystem();
        assertNotNull(configuration.libraryDirectory(), "Required real execution must supply pinned assets");
        List<Map<String, Object>> files = new ArrayList<>();
        String source = "export function original() { return 1; }\nexport const result = original();\n";
        files.add(obj("sourceId", "source-0", "path", "src/main.ts", "kind", "SOURCE", "version", "fixture-1", "sha256", sha256(source.getBytes(StandardCharsets.UTF_8)), "content", source));
        List<Path> libraries;
        try (var paths = Files.list(configuration.libraryDirectory())) { libraries = paths.filter(path -> path.getFileName().toString().matches("lib\\.[a-z0-9.]+\\.d\\.ts")).sorted().toList(); }
        int ordinal = 0;
        for (Path library : libraries) {
            byte[] bytes = Files.readAllBytes(library);
            files.add(obj("sourceId", "lib-" + ordinal++, "path", library.getFileName().toString(), "kind", "LIB", "version", "5.7.2", "sha256", sha256(bytes), "content", new String(bytes, StandardCharsets.UTF_8)));
        }
        String snapshotId = "sha256:" + "a".repeat(64);
        var input = obj("schemaVersion", 1, "requestId", "request-1", "snapshotId", snapshotId, "generationId", "generation-1",
            "libraryManifestSha256", TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256, "files", files,
            "scope", obj("sourceSetDeclaredComplete", true, "dependencyClosureComplete", true),
            "options", obj("target", "ES2022", "module", "ESNext", "moduleResolution", "Bundler", "jsx", "Preserve", "strict", true),
            "query", obj("operation", "references", "path", "src/main.ts", "position", obj("line", 0, "character", 18), "includeDeclaration", true, "limit", 100), "timeoutMs", 20_000);
        var captured = new LanguageAnalysisSupervisor.CapturedRequest("request-1", snapshotId, "generation-1", mapper.writeValueAsBytes(input));
        var run = supervisor.submit(taskId, captured, new TypeScriptAnalysisLauncher(mapper, configuration), LanguageAnalysisSupervisor.Limits.defaults());
        var result = run.result().get(35, TimeUnit.SECONDS);
        assertEquals("RESPONSE_RECEIVED", result.outcome(), result.toString()); assertEquals("STOP_CONFIRMED_OBSERVED", result.cleanup());
        assertEquals("OK", result.response().get("status")); assertEquals(2, result.response().get("resultCount"));
        assertEquals("CONFIRMED_BINDING", result.response().get("semanticLevel"));
        var groups = objects(result.response().get("groups")); assertEquals(1, groups.size());
        assertEquals("function original(): number", map(groups.getFirst(), "definition").get("name"));
        Map<String, Object> declaration = map(map(groups.getFirst(), "definition"), "location");
        assertEquals("src/main.ts", declaration.get("path"));
        assertEquals(obj("start", obj("line", 0, "character", 16), "end", obj("line", 0, "character", 24)), declaration.get("range"));
        var references = objects(groups.getFirst().get("references")); assertEquals(2, references.size());
        assertEquals(List.of("DEFINITION", "REFERENCE"), references.stream().map(reference -> reference.get("role")).toList());
        assertEquals(declaration.get("range"), map(references.getFirst(), "location").get("range"));
        assertEquals(obj("start", obj("line", 1, "character", 22), "end", obj("line", 1, "character", 30)), map(references.get(1), "location").get("range"));
        assertEquals("CLOSED", store.get("processSession", run.sessionId()).get("state")); released();
        assertEquals("PINNED_TYPESCRIPT", map(map(store.get("processSession", run.sessionId()), "analysisIdentity"), "launcher").get("launcher"));
    }

    private static String sha256(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
}
