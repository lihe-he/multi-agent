package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 独立候选 ledger 夹具；不替代真实 WorkbenchEngine 模型调度与注册快照端到端证明。
 */
class SourceAuthorityResolverTest {
    private static final String POLICY = "1.1/" + WorkbenchVersion.CURRENT;
    private static final Instant NOW = Instant.parse("2026-11-30T04:00:00Z");
    private static final String INPUT = "a".repeat(64);
    private static final String DROP = "<REMOVE-FIELD>";
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;

    @BeforeEach
    void canonicalTemporaryRoot() throws Exception { directory = directory.toRealPath(); }

    private final class Fixture implements AutoCloseable {
        final Path data = Files.createDirectories(directory.resolve("data"));
        final Path source = Files.createDirectories(directory.resolve("source")).toRealPath();
        final Path workspace = Files.createDirectories(data.resolve("workspaces/task/work")).toRealPath();
        final ExecutionStore store = new ExecutionStore(JSON, data.toString());
        final WorkspaceRuntime runtime = new WorkspaceRuntime(JSON, data.toString()) {
            @Override public String fingerprint(String path) { return currentFingerprint.get(); }
        };
        final ExecutionNodes nodes = new ExecutionNodes(store, runtime);
        final WorkerLedger ledger = new WorkerLedger(store, nodes);
        final Map<String, Object> worker;
        final Map<String, Object> project;
        final Map<String, Object> execution;
        final Map<String, Object> stage = obj("id", "analysis", "kind", "INVESTIGATE", "title", "调查", "role", "lead", "readOnly", true, "permissions", List.of("read", "search"), "state", "RUNNING");
        final AtomicReference<String> currentFingerprint = new AtomicReference<>(INPUT);
        final AtomicReference<String> currentToken = new AtomicReference<>("private-host-claim");
        final AtomicBoolean claimLive = new AtomicBoolean(true);
        final AtomicInteger physicalCalls = new AtomicInteger();
        final TaskDispatchQueue queue;
        final String rootId;
        final String actionId;
        final String runId;
        final String operationId;
        final String leaseId;
        final SourceAuthorityResolver.View view = new SourceAuthorityResolver.View("b".repeat(64), "c".repeat(64));
        SourceAuthorityResolver.PhysicalVerifier physical = facts -> {
            assertFalse(Thread.holdsLock(store)); physicalCalls.incrementAndGet();
            return SourceAuthorityResolver.physicalVerifier(runtime).verify(facts);
        };
        Runnable duringPhysical = () -> { };

        Fixture() throws Exception { this(false); }

        /**
         * LOCAL_PROCESS 使用本测试进程的实际锁句柄验证 ledger，未启动真实 RPC Worker。
         */
        Fixture(boolean localProcess) throws Exception { this(localProcess, false); }

        Fixture(boolean localProcess, boolean selected) throws Exception { this(localProcess, selected, false); }

        Fixture(boolean localProcess, boolean selected, boolean collaborative) throws Exception {
            String birth = ProcessHandle.current().info().startInstant().map(Instant::toString).orElseThrow();
            worker = localProcess ? ledger.start(NOW, obj("deployment", "LOCAL_PROCESS", "pid", ProcessHandle.current().pid(), "processStartedAt", birth,
                "protocolVersion", WorkerWire.PROTOCOL_VERSION, "corePid", ProcessHandle.current().pid(), "coreStartedAt", birth, "parentPid", ProcessHandle.current().pid(), "processSessionId", id())) : ledger.start(NOW);
            project = nodes.bindImportedProject(obj("id", "project", "name", "fixture", "path", source.toString()));
            execution = nodes.snapshot("project", obj(), 1);
            queue = localProcess ? new TaskDispatchQueue(store, new WorkspaceWriteLedger(store), () -> worker) : new TaskDispatchQueue(store);
            Map<String, Object> workspaceFacts = new LinkedHashMap<>();
            if (selected) {
                git(source, "init"); git(source, "config", "user.name", "authority-fixture"); git(source, "config", "user.email", "authority-fixture@localhost");
                Files.writeString(source.resolve("source.ts"), "export const value = 1;\n"); git(source, "add", "source.ts"); git(source, "commit", "-m", "fixture baseline");
                Map<String, Object> selection = runtime.selectWorkspace(source.toString(), obj("strategy", "CLONE", "ref", "HEAD"), false, 1);
                Files.delete(workspace);
                workspaceFacts.putAll(runtime.prepareSelected(source.toString(), "task", false, selection));
            } else {
                Files.createDirectories(workspace.resolve(".git"));
                Files.writeString(workspace.getParent().resolve("preparation.json"), JSON.writeValueAsString(obj("taskId", "task", "source", source.toString(), "baseline", "1".repeat(40), "state", "READY", "version", INPUT)));
            }
            Map<String, Object> route = store.put("route", obj("id", "route", "version", 1, "engine", "API", "model", "fixture", "provider", "fixture", "enabled", true, "name", "fixture"));
            if (collaborative) store.put("agentDefinition", obj("id", "delegate-definition", "name", "fixture delegate", "version", 1, "enabled", true, "role", "reader", "capabilities", List.of("read", "search"), "scope", List.of("**"), "maxCalls", 8, "routeId", "route"));
            Map<String, Object> taskRecord = obj("id", "task", "projectId", "project", "sessionId", "session", "state", "DRAFT", "outcome", "UNDETERMINED",
                "workspace", workspace.toString(), "version", INPUT, "baseline", "1".repeat(40), "execution", execution,
                "contract", obj("id", "contract", "version", 1, "confirmed", true, "permissions", List.of("read", "search", "write", "verify"), "scope", List.of("src/**")),
                "routeId", "route", "routeSnapshot", route, "profileSnapshot", List.of(obj("id", "lead", "version", 1, "role", "lead", "capabilities", List.of("read", "search"))),
                "policyVersion", POLICY, "collaboration", CollaborationPolicy.snapshot(store, "project", route, obj(), obj("enabled", collaborative)), "mcpAuthorization", obj("version", 1, "bindings", List.of()),
                "locks", obj(), "budget", obj("maxCalls", 12, "reserveCalls", 4, "usedCalls", 0), "plan", List.of(stage), "evidence", new ArrayList<>());
            if (collaborative) taskRecord.put("teamId", id());
            store.put("session", obj("id", "session", "projectId", "project", "version", 1, "title", "fixture", "isOpen", true));
            taskRecord.putAll(workspaceFacts); store.createTask(taskRecord);
            Map<String, Object> action = queue.enqueue("task", "USER_APPROVAL", ignored -> { }); actionId = str(action, "id");
            Map<String, Object> root = queue.claim(actionId, 1, ignored -> { }); rootId = str(root, "id");
            store.editTask("task", task -> task.put("state", "RUNNING"), null, "");
            if (localProcess) {
                String writeOperation = str(store.beginOperation("task", "prepare", "WORKSPACE_WRITE", workspace.toString()), "id");
                ledger.claim(worker, "operation", writeOperation, workspace.toString(), "write-preparation-token", obj(), NOW);
                Map<String, Object> writeLease = new WorkspaceWriteLedger(store).current("task");
                Map<String, Object> grant = runtime.acquireWorkspaceWrite(WorkspaceWriteLedger.identity(writeLease));
                Map<String, Object> receiptLease = ledger.receipt(worker, "operation", writeOperation, "write-preparation-token", "ACKNOWLEDGED", NOW);
                store.markWorkerOperation(writeOperation, "ACKNOWLEDGED", obj("workspaceWriteGrant", grant), receiptLease);
            }
            runId = str(store.queueAgentRun("task", stage, workspace.toString(), INPUT, false), "id");
            operationId = str(store.beginOperation("task", "analysis", "MODEL", workspace.toString(), runId), "id");
            Map<String, Object> lease = ledger.claim(worker, "operation", operationId, workspace.toString(), currentToken.get(), obj("routeId", "route", "routeVersion", 1), NOW);
            leaseId = str(lease, "id");
        }

        SourceAuthorityResolver resolver() {
            return resolver(Clock.fixed(NOW, ZoneOffset.UTC));
        }

        SourceAuthorityResolver resolver(Clock clock) {
            return resolver(clock, view);
        }

        SourceAuthorityResolver resolver(Clock clock, SourceAuthorityResolver.View requestedView) {
            return new SourceAuthorityResolver(store, id -> {
                assertTrue(Thread.holdsLock(store));
                if (!claimLive.get()) throw new ApiException(409, "host claim lost");
                if (currentToken.get() == null) return null;
                return new SourceAuthorityResolver.HostClaim(worker, SourceSnapshotMetadata.digest(currentToken.get()));
            }, facts -> {
                Map<String, Object> result = physical.verify(facts); duringPhysical.run(); return result;
            }, clock, POLICY, requestedView);
        }

        String recordId(String kind) {
            return switch (kind) {
                case "task" -> "task";
                case "taskExecution" -> rootId;
                case "dispatchAction" -> actionId;
                case "agentRun" -> runId;
                case "operation" -> operationId;
                case "workerLease" -> leaseId;
                case "worker" -> str(worker, "id");
                case "executionNode" -> str(worker, "executionNodeId");
                case "repositoryBinding" -> str(execution, "repositoryBindingId");
                case "route" -> "route";
                case "executionSettings" -> "local";
                case "workspaceWriteLease" -> str(store.get("task", "task"), "workspaceWriteLeaseId");
                case "team" -> str(store.get("task", "task"), "teamId");
                default -> throw new IllegalArgumentException(kind);
            };
        }

        void alter(String kind, String path, Object value) {
            Map<String, Object> entity = store.get(kind, recordId(kind));
            String[] parts = path.split("\\."); Map<String, Object> target = entity;
            for (int index = 0; index < parts.length - 1; index++) target = map(target, parts[index]);
            if (DROP.equals(value)) target.remove(parts[parts.length - 1]); else target.put(parts[parts.length - 1], value);
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var statement = db.prepareStatement("UPDATE entities SET body=? WHERE kind=? AND id=?")) {
                statement.setString(1, JSON.writeValueAsString(entity)); statement.setString(2, kind); statement.setString(3, recordId(kind)); assertEquals(1, statement.executeUpdate());
            } catch (Exception exception) { throw new IllegalStateException(exception); }
        }

        @Override public void close() throws Exception { runtime.closeWorkspaceWrites(); store.close(); }
    }

    @Test
    void completeLedgerResolvesImmutableHostReferencesAndReadSearchUseReadScope() throws Exception {
        try (var fixture = new Fixture()) {
            var resolver = fixture.resolver(); var envelope = resolver.resolve(fixture.operationId);
            assertEquals("ROOT_STAGE", envelope.fields().get("actorKind")); assertEquals("task", envelope.taskId());
            assertEquals(fixture.rootId, map(envelope.fields(), "references").get("taskExecutionId"));
            assertEquals(fixture.runId, map(envelope.fields(), "references").get("agentRunId"));
            assertEquals(INPUT, envelope.fields().get("inputVersion")); assertEquals("TASK_OWNED", envelope.workspace().get("selectionKind"));
            assertEquals(SourceSnapshotMetadata.digest(envelope.canonicalJson()), envelope.digest());
            assertEquals(envelope.canonicalJson(), resolver.requireCurrent(envelope).canonicalJson());
            assertEquals(envelope.digest(), resolver.resolveStored(envelope.canonicalJson(), envelope.digest()).digest());
            assertTrue(envelope.permitsRead("outside-write-scope/visible.ts")); assertTrue(envelope.permitsSearch("outside-write-scope/visible.ts"));
            for (String path : List.of("../escape.ts", ".git/config", "nested/.GIT/config", "C:/secret", "a\\b.ts", "a//b.ts", "./a", "", "a".repeat(1025), "a\uD800.ts")) assertFalse(envelope.permitsSearch(path), path);
            assertEquals(List.of("src/**"), map(fixture.store.get("task", "task"), "contract").get("scope"));
            assertThrows(UnsupportedOperationException.class, () -> envelope.fields().put("actorKind", "SUBTASK"));
            assertThrows(UnsupportedOperationException.class, () -> map(envelope.fields(), "references").put("taskId", "another"));
            assertThrows(UnsupportedOperationException.class, () -> ((List<?>) map(envelope.fields(), "scope").get("capabilities")).clear());
            assertEquals(3, fixture.physicalCalls.get());
        }
    }

    static Stream<Mutation> mutations() {
        List<Mutation> cases = new ArrayList<>();
        add(cases, "task", "state", "PAUSED", "activeOperation", "another", "taskExecutionId", DROP, "dispatchActionId", DROP, "workspace", "C:\\wrong", "policyVersion", "old", "sessionId", "other", "projectId", "other",
            "contract.confirmed", false, "contract.version", 2, "contract.permissions", List.of("read"), "contract.scope", DROP, "execution.version", 2, "execution.nodeVersion", 2, "execution.bindingVersion", 2,
            "execution.repositoryBindingId", DROP, "execution.sourcePath", "C:\\wrong", "execution.protocolVersion", DROP, "workflow", obj("id", "workflow"), "pendingWorkflowGenerationId", "generation",
            "collaboration.spawned", -1, "collaboration.spawned", 1000, "collaboration.maxTotal", 1, "taskExecution.attempt", 2, "dispatch.id", "other", "teamId", "other");
        add(cases, "operation", "kind", "REVIEW", "state", "PREPARED", "dispatchCount", 0, "agentRunId", DROP, "stage", "other", "target", "C:\\wrong", "routeVersion", 2, "taskExecutionId", "other",
            "workerId", "other", "workerEpoch", 2, "workerLeaseId", "other", "workingDirectory", "C:\\wrong", "deployment", "NATIVE_CLI", "bindingVersion", 2);
        add(cases, "agentRun", "rootTaskId", "other", "operationId", "other", "state", "WAITING_RESOURCE", "state", "WAITING_AGENT", "state", "SUCCEEDED", "state", "FAILED", "state", "UNKNOWN", "state", "CANCELLED", "state", "QUEUED", "attempt", DROP, "attempt", 2, "stage", "other", "kind", "REVIEW", "role", "other", "inputVersion", DROP,
            "workspace", "C:\\wrong", "engine", "CLI", "model", "changed", "provider", "changed", "routeId", "other", "routeVersion", 2, "workerLeaseId", "other", "workerEpoch", 2, "depth", 1, "depth", 0, "teamId", "other",
            "subtaskId", "sub", "parentRunId", "parent", "workflowNodeAttemptId", "node", "permissions.capabilities", List.of("read"), "permissions.readScopeLayers", DROP,
            "permissions.readScopeLayers", List.of(), "permissions.readScopeLayers", List.of(List.of()), "permissions.readScopeLayers", List.of(List.of("src/**")), "permissions.readScopeLayers", List.of(List.of(42)),
            "permissions.readScopeLayers", List.of(List.of("../bad")), "permissions.writeScopeLayers", DROP, "profileVersions", List.of(obj("id", "lead", "version", 2)));
        add(cases, "taskExecution", "rootTaskId", "other", "state", "QUEUED", "ownerCoreSessionId", "previous-core", "ownerCorePid", 1, "ownerCoreStartedAt", "old", "attempt", 2,
            "dispatchActionId", "other", "contractVersion", 2, "authorizationVersion", 2, "policyVersion", "old", "endedAt", NOW.toString());
        add(cases, "dispatchAction", "kind", "USER_TERMINAL", "state", "PENDING", "dispatchCount", 2, "taskExecutionId", "other", "ownerCoreSessionId", "previous-core", "attempt", 2,
            "authorization.policyVersion", "old", "version", DROP);
        add(cases, "workerLease", "state", "RELEASED", "stopState", "UNKNOWN", "expiresAt", NOW.toString(), "operationKind", "teamOperation", "operationType", "SUBAGENT_MODEL", "subjectId", "subtask",
            "operationId", "other", "agentRunId", "other", "claimDigest", "0".repeat(64), "epoch", 2, "workerId", "other", "authorizationVersion", 2, "workingDirectory", "C:\\wrong", "processStartedAt", "old");
        add(cases, "worker", "state", "LOST", "expiresAt", NOW.toString(), "expiresAt", "not-an-instant", "pid", 1, "epoch", 2, "processStartedAt", "old", "protocolVersion", DROP);
        add(cases, "executionNode", "enabled", false, "version", 2, "epoch", 2, "workerId", "other");
        add(cases, "repositoryBinding", "enabled", false, "version", 2, "path", "C:\\wrong", "projectId", "other", "executionNodeId", "other");
        add(cases, "route", "engine", "CLI", "version", 2, "enabled", false, "model", "different-model");
        add(cases, "executionSettings", "executionNodeId", "other");
        return cases.stream();
    }

    private static void add(List<Mutation> cases, String kind, Object... values) {
        for (int index = 0; index < values.length; index += 2) cases.add(new Mutation(kind, (String) values[index], values[index + 1]));
    }

    private static void git(Path path, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", path.toString())); command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }

    record Mutation(String kind, String field, Object value) {
        @Override public String toString() { return kind + "." + field + "=" + value; }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("mutations")
    void eachTamperedOrMissingLedgerFieldRejectsBeforePhysicalEnumeration(Mutation mutation) throws Exception {
        try (var fixture = new Fixture()) {
            fixture.alter(mutation.kind(), mutation.field(), mutation.value());
            assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId));
            assertEquals(0, fixture.physicalCalls.get(), mutation.toString());
            assertTrue(fixture.store.list("sourceCapture").isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void originalRootCanEnterAndLeaveToolPhaseWithoutChangingAuthority(boolean collaborative) throws Exception {
        try (var fixture = new Fixture(false, false, collaborative)) {
            var resolver = fixture.resolver();
            var original = resolver.resolve(fixture.operationId);
            fixture.alter("agentRun", "state", "WAITING_TOOL");
            assertEquals(original.canonicalJson(), resolver.requireCurrent(original).canonicalJson());
            synchronized (fixture.store) { resolver.requireCurrentFacts(original); }
            assertEquals(original.digest(), resolver.resolveStored(original.canonicalJson(), original.digest()).digest());
            fixture.alter("task", "state", "WAITING_RESOURCE");
            assertThrows(ApiException.class, () -> resolver.requireCurrent(original));
            fixture.alter("task", "state", "RUNNING");
            fixture.alter("workerLease", "state", "RELEASED");
            assertThrows(ApiException.class, () -> resolver.requireCurrent(original));
            fixture.alter("workerLease", "state", "ACTIVE");
            fixture.alter("agentRun", "state", "RUNNING");
            assertEquals(original.canonicalJson(), resolver.requireCurrent(original).canonicalJson());
        }
    }

    @Test
    void privateClaimPossessionContinuityAndExactExpiryAreRequired() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.claimLive.set(false); assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId));
            fixture.claimLive.set(true); fixture.currentToken.set(null); assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId));
            fixture.currentToken.set("different-token"); assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId));
            fixture.currentToken.set("private-host-claim");
            assertThrows(ApiException.class, () -> fixture.resolver(Clock.fixed(NOW.plusMillis(30_000), ZoneOffset.UTC)).resolve(fixture.operationId));
            assertEquals(0, fixture.physicalCalls.get());
        }
    }

    @Test
    void twoPhaseResolutionRejectsDbDriftAndCannotHoldStoreLockDuringFilesIo() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.duringPhysical = () -> fixture.alter("task", "state", "PAUSING");
            assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId)); assertEquals(1, fixture.physicalCalls.get());
            fixture.alter("task", "state", "RUNNING"); fixture.duringPhysical = () -> { };
            synchronized (fixture.store) { assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId)); }
            assertEquals(1, fixture.physicalCalls.get());
        }
    }

    @Test
    void storedDigestAndEnvelopeCannotAuthorizeAnotherActorOrChangedView() throws Exception {
        try (var fixture = new Fixture()) {
            var resolver = fixture.resolver(); var original = resolver.resolve(fixture.operationId);
            String forged = original.canonicalJson().replace("\"actorKind\":\"ROOT_STAGE\"", "\"actorKind\":\"SUBTASK\"");
            assertThrows(ApiException.class, () -> resolver.resolveStored(forged, SourceSnapshotMetadata.digest(forged)));
            assertThrows(ApiException.class, () -> resolver.resolveStored(original.canonicalJson(), "0".repeat(64)));
            assertThrows(ApiException.class, () -> resolver.resolveStored(" " + original.canonicalJson(), original.digest()));
            fixture.alter("agentRun", "inputVersion", "d".repeat(64));
            assertThrows(ApiException.class, () -> resolver.requireCurrent(original));
            fixture.currentFingerprint.set("d".repeat(64));
            assertThrows(ApiException.class, () -> resolver.resolveStored(original.canonicalJson(), original.digest()));
        }
    }

    @Test
    void physicalIdentityRequiresLegacyReceiptAndCurrentInputVersion() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.currentFingerprint.set("changed"); assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId));
            fixture.currentFingerprint.set(INPUT);
            Path receipt = fixture.workspace.getParent().resolve("preparation.json");
            String original = Files.readString(receipt);
            Files.writeString(receipt, original.replace("READY", "PREPARED")); assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId));
            Files.writeString(receipt, original.replace("task\"", "other\"")); assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId));
            Files.delete(receipt); assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId));
        }
    }

    @Test
    void rootWithoutClaimedExecutionNeverUsesLegacyStoreFallback() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.alter("task", "taskExecutionId", DROP); fixture.alter("task", "dispatchActionId", DROP);
            fixture.alter("operation", "taskExecutionId", DROP); fixture.alter("operation", "dispatchActionId", DROP);
            fixture.alter("agentRun", "taskExecutionId", DROP); fixture.alter("agentRun", "dispatchActionId", DROP);
            assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId)); assertEquals(0, fixture.physicalCalls.get());
        }
    }

    @Test
    void localProcessLedgerBindsRealDirectoryAndHeldWriteIdentity() throws Exception {
        try (var fixture = new Fixture(true)) {
            var envelope = fixture.resolver().resolve(fixture.operationId);
            assertEquals(fixture.workspace.toString(), map(envelope.fields(), "references").get("claimedRealDirectory"));
            assertFalse(map(map(envelope.fields(), "references"), "workspaceWriteIdentity").isEmpty());
            fixture.alter("workerLease", "realWorkingDirectory", DROP);
            assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId));
            fixture.alter("workerLease", "realWorkingDirectory", fixture.source.toString());
            assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId));
            fixture.alter("workerLease", "realWorkingDirectory", fixture.workspace.toString());
            fixture.alter("workspaceWriteLease", "state", "UNKNOWN");
            assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId));
        }
    }

    @Test
    void ownershipPresenceMustMatchOriginalLeaseInBothDirections() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.alter("task", "workspaceOwnership", obj("owner", "original"));
            assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId)); assertEquals(0, fixture.physicalCalls.get());
            fixture.alter("task", "workspaceOwnership", DROP);
            fixture.alter("workerLease", "workspaceOwnership", obj("owner", "forged"));
            assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId)); assertEquals(0, fixture.physicalCalls.get());
        }
    }

    @Test
    void currentProbeObservationsDoNotChangeFrozenRouteAuthorization() throws Exception {
        try (var fixture = new Fixture()) {
            var resolver = fixture.resolver(); var before = resolver.resolve(fixture.operationId);
            fixture.alter("route", "probe", obj("status", "AVAILABLE", "latencyMs", 10)); fixture.alter("route", "probedAt", NOW.toString());
            assertEquals(before.canonicalJson(), resolver.requireCurrent(before).canonicalJson());
            fixture.alter("route", "baseUrl", "https://changed.invalid");
            assertThrows(ApiException.class, () -> resolver.resolve(fixture.operationId));
        }
    }

    @Test
    void ignoredSameRoleProfilesAndEmptyProviderRemainValid() throws Exception {
        try (var fixture = new Fixture()) {
            List<Map<String, Object>> profiles = List.of(obj("id", "lead", "version", 1, "role", "lead", "capabilities", List.of("read", "search")), obj("id", "ignored", "version", 2, "role", "lead", "capabilities", List.of("read")));
            fixture.alter("task", "profileSnapshot", profiles);
            fixture.alter("agentRun", "profileVersions", List.of(obj("id", "lead", "version", 1), obj("id", "ignored", "version", 2)));
            fixture.alter("route", "provider", ""); fixture.alter("task", "routeSnapshot.provider", ""); fixture.alter("agentRun", "provider", "");
            fixture.alter("dispatchAction", "authorization.routeSnapshot.provider", "");
            assertNotNull(fixture.resolver().resolve(fixture.operationId));
        }
    }

    @Test
    void selectedCloneUsesActualReadyOwnershipAndOriginalLeasePresence() throws Exception {
        try (var fixture = new Fixture(true, true)) {
            var envelope = fixture.resolver().resolve(fixture.operationId);
            assertEquals("SELECTED", envelope.workspace().get("selectionKind"));
            assertFalse(map(fixture.store.get("workerLease", fixture.leaseId), "workspaceOwnership").isEmpty());
            fixture.alter("workerLease", "workspaceOwnership", DROP);
            assertThrows(ApiException.class, () -> fixture.resolver().resolve(fixture.operationId));
            assertEquals(1, fixture.physicalCalls.get());
        }
    }

    @Test
    void spawnedUsageAndIndependentHeartbeatDoNotRewriteAuthorityPolicy() throws Exception {
        try (var fixture = new Fixture(false, false, true)) {
            var resolver = fixture.resolver(); var original = resolver.resolve(fixture.operationId);
            fixture.alter("task", "collaboration.spawned", 1);
            fixture.duringPhysical = () -> fixture.ledger.heartbeat(fixture.worker, NOW.plusSeconds(1));
            assertEquals(original.canonicalJson(), resolver.requireCurrent(original).canonicalJson());
            fixture.alter("task", "collaboration.maxActive", 2);
            assertThrows(ApiException.class, () -> resolver.resolve(fixture.operationId));
        }
    }

    @Test
    void collaborativeRootPreservesOriginalTeamReferenceAndRejectsTeamTamper() throws Exception {
        try (var fixture = new Fixture(false, false, true)) {
            var resolver = fixture.resolver(); var original = resolver.resolve(fixture.operationId);
            assertEquals(str(fixture.store.get("task", "task"), "teamId"), map(map(original.fields(), "references"), "team").get("id"));
            fixture.alter("team", "taskId", "other"); assertThrows(ApiException.class, () -> resolver.resolve(fixture.operationId));
            fixture.alter("team", "taskId", "task"); fixture.alter("team", "projectId", "other"); assertThrows(ApiException.class, () -> resolver.resolve(fixture.operationId));
            fixture.alter("team", "projectId", "project"); fixture.alter("team", "version", 2); assertThrows(ApiException.class, () -> resolver.requireCurrent(original));
        }
    }
    @Test
    void registrationPersistsOriginalEnvelopeAndReadsOnlyVerifiedRegisteredObjects() throws Exception {
        try (var fixture = new Fixture()) {
            var resolver = fixture.resolver(Clock.fixed(NOW, ZoneOffset.UTC), new SourceAuthorityResolver.View(2, "b".repeat(64), "c".repeat(64)));
            var objectStore = new dev.agentworkbench.runtime.SourceObjectStore(fixture.data);
            var registry = new SourceSnapshotRegistry(fixture.store, resolver, objectStore);
            var reserved = registry.reserve(fixture.operationId);
            Map<String, Object> binding = fixture.store.sourceSnapshotAuthority(reserved.snapshotId());
            assertEquals(reserved.authority().canonicalJson(), binding.get("envelopeJson"));
            assertEquals(fixture.operationId, binding.get("operationId"));
            assertEquals("CAPTURING", fixture.store.sourceCapture(reserved.captureId()).get("state"));
            int physicalCalls = fixture.physicalCalls.get();
            synchronized (fixture.store) { resolver.requireCurrentFacts(reserved.authority()); }
            assertEquals(physicalCalls, fixture.physicalCalls.get());
            var metadata = registryManifest(reserved, objectStore);
            var snapshot = registry.publish(reserved, metadata.manifestJson(), metadata.coverageJson(), metadata.manifestDigest());
            assertEquals("export const captured = 1;\n", snapshot.files().getFirst().text());
            assertThrows(UnsupportedOperationException.class, () -> snapshot.files().clear());
            assertEquals(snapshot.files(), registry.read(snapshot.id()).files());
            physicalCalls = fixture.physicalCalls.get();
            synchronized (fixture.store) { assertEquals(snapshot.reference(), registry.requireRegisteredFacts(snapshot)); }
            assertEquals(physicalCalls, fixture.physicalCalls.get());
            assertThrows(ApiException.class, () -> registry.publish(reserved, metadata.manifestJson(), metadata.coverageJson(), metadata.manifestDigest()));
            assertEquals("PREPARED", fixture.store.sourceSnapshot(snapshot.id()).get("state"));
            fixture.claimLive.set(false); assertThrows(ApiException.class, () -> registry.read(snapshot.id()));
            fixture.claimLive.set(true);
            assertTrue(fixture.store.transitionSourceSnapshot(snapshot.id(), "task", 0, reserved.authority().digest(), "INVALIDATED"));
            assertThrows(ApiException.class, () -> registry.read(snapshot.id()));
        }
    }

    @Test
    void registryRejectsLegacyUnboundSnapshotsAndTamperedPersistedEnvelope() throws Exception {
        try (var fixture = new Fixture()) {
            var resolver = fixture.resolver(Clock.fixed(NOW, ZoneOffset.UTC), new SourceAuthorityResolver.View(2, "b".repeat(64), "c".repeat(64)));
            var objects = new dev.agentworkbench.runtime.SourceObjectStore(fixture.data);
            var registry = new SourceSnapshotRegistry(fixture.store, resolver, objects);
            var reservation = registry.reserve(fixture.operationId); var metadata = registryManifest(reservation, objects);
            registry.publish(reservation, metadata.manifestJson(), metadata.coverageJson(), metadata.manifestDigest());
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite")); var sql = db.prepareStatement("UPDATE source_authorities SET envelope_json=?")) {
                sql.setString(1, "{}"); assertEquals(1, sql.executeUpdate());
            }
            assertThrows(ApiException.class, () -> registry.read(reservation.snapshotId()));
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite")); var sql = db.createStatement()) { assertEquals(1, sql.executeUpdate("DELETE FROM source_capture_authorities")); }
            assertEquals(403, assertThrows(ApiException.class, () -> registry.read(reservation.snapshotId())).status());
            assertEquals("PREPARED", fixture.store.sourceSnapshot(reservation.snapshotId()).get("state"));
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"source_authorities", "source_captures", "source_capture_authorities", "events"})
    void authorityReservationFaultRollsBackEnvelopeCaptureBindingAndEvent(String failedTable) throws Exception {
        try (var fixture = new Fixture()) {
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite")); var sql = db.createStatement()) {
                sql.execute("CREATE TRIGGER fail_authority BEFORE INSERT ON " + failedTable + " BEGIN SELECT RAISE(ABORT,'reservation fault'); END");
            }
            var resolver = fixture.resolver(Clock.fixed(NOW, ZoneOffset.UTC), new SourceAuthorityResolver.View(2, "b".repeat(64), "c".repeat(64)));
            var registry = new SourceSnapshotRegistry(fixture.store, resolver, new dev.agentworkbench.runtime.SourceObjectStore(fixture.data));
            assertEquals(503, assertThrows(ApiException.class, () -> registry.reserve(fixture.operationId)).status());
            assertFalse(fixture.store.healthy());
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite")); var sql = db.createStatement()) {
                for (String table : List.of("source_authorities", "source_captures", "source_capture_authorities")) {
                    try (var rows = sql.executeQuery("SELECT COUNT(*) FROM " + table)) { assertTrue(rows.next()); assertEquals(0, rows.getInt(1)); }
                }
                try (var rows = sql.executeQuery("SELECT COUNT(*) FROM events WHERE type='SOURCE_CAPTURE_STARTED'")) { assertTrue(rows.next()); assertEquals(0, rows.getInt(1)); }
            }
        }
    }

    @Test
    void registrationRejectsChangedOwnerBeforeCasAndDuplicateReservationDoesNotAddEvents() throws Exception {
        try (var fixture = new Fixture()) {
            var resolver = fixture.resolver(Clock.fixed(NOW, ZoneOffset.UTC), new SourceAuthorityResolver.View(2, "b".repeat(64), "c".repeat(64)));
            var objects = new dev.agentworkbench.runtime.SourceObjectStore(fixture.data);
            var registry = new SourceSnapshotRegistry(fixture.store, resolver, objects);
            var reservation = registry.reserve(fixture.operationId); var metadata = registryManifest(reservation, objects);
            assertFalse(fixture.store.beginAuthorizedSourceCapture(reservation.authority(), reservation.captureId(), reservation.snapshotId()));
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite")); var sql = db.createStatement(); var rows = sql.executeQuery("SELECT COUNT(*) FROM events WHERE type='SOURCE_CAPTURE_STARTED'")) { assertTrue(rows.next()); assertEquals(1, rows.getInt(1)); }
            fixture.alter("task", "state", "PAUSED");
            assertThrows(ApiException.class, () -> registry.publish(reservation, metadata.manifestJson(), metadata.coverageJson(), metadata.manifestDigest()));
            assertNull(fixture.store.sourceSnapshot(reservation.snapshotId()));
            registry.abandon(reservation, "REJECTED");
            assertEquals("REJECTED", fixture.store.sourceCapture(reservation.captureId()).get("state"));
        }
    }

    @Test
    void registryRequiresV2AndKeepsPhysicalOperationsOutsideStoreLock() throws Exception {
        try (var fixture = new Fixture()) {
            var objects = new dev.agentworkbench.runtime.SourceObjectStore(fixture.data);
            var registry = new SourceSnapshotRegistry(fixture.store, fixture.resolver(), objects);
            assertThrows(ApiException.class, () -> registry.reserve(fixture.operationId));
            synchronized (fixture.store) {
                assertThrows(ApiException.class, () -> registry.reserve(fixture.operationId));
                assertThrows(ApiException.class, () -> registry.read(java.util.UUID.randomUUID().toString()));
            }
        }
    }

    @Test
    void registeredAnalysisViewIsQueryIndependentAndBoundToExactSnapshotOptionsAndCoverage() throws Exception {
        try (var fixture = new Fixture()) {
            Map<String, Object> options = obj("target", "ES2022", "module", "CommonJS", "moduleResolution", "Node10", "jsx", "Preserve", "strict", true);
            String optionsDigest = SourceSnapshotMetadata.digest(SourceSnapshotMetadata.canonicalJson(JSON.writeValueAsString(options)));
            var resolver = fixture.resolver(Clock.fixed(NOW, ZoneOffset.UTC), new SourceAuthorityResolver.View(2, optionsDigest, "c".repeat(64)));
            var objectStore = new dev.agentworkbench.runtime.SourceObjectStore(fixture.data);
            var registry = new SourceSnapshotRegistry(fixture.store, resolver, objectStore);
            var reserved = registry.reserve(fixture.operationId); var metadata = registryManifest(reserved, objectStore);
            var snapshot = registry.publish(reserved, metadata.manifestJson(), metadata.coverageJson(), metadata.manifestDigest());
            assertEquals(403, assertThrows(ApiException.class, () -> registry.registerAnalysisView(snapshot, obj("target", "ESNext"))).status());
            var view = registry.registerAnalysisView(snapshot, options);
            assertEquals("sha256:" + SourceSnapshotMetadata.digest(view.descriptorJson()), view.id());
            assertEquals(view, registry.registerAnalysisView(snapshot, options));
            assertEquals(snapshot.id(), fixture.store.sourceAnalysisView(view.id()).get("snapshotId"));
            assertFalse(view.descriptorJson().contains("query")); assertTrue(view.descriptorJson().contains("DEPENDENCY_CLOSURE_UNPROVEN"));
            registry.requireAnalysisViewFacts(snapshot, view.id());
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite")); var sql = db.createStatement()) {
                try (var rows = sql.executeQuery("SELECT COUNT(*) FROM events WHERE type='SOURCE_ANALYSIS_VIEW_REGISTERED'")) { assertTrue(rows.next()); assertEquals(1, rows.getInt(1)); }
                assertEquals(1, sql.executeUpdate("UPDATE source_analysis_views SET descriptor_json='{}'"));
            }
            assertEquals(409, assertThrows(ApiException.class, () -> registry.requireAnalysisViewFacts(snapshot, view.id())).status());
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"source_analysis_views", "events"})
    void analysisViewBindingAndEventRollbackTogetherOnInsertFault(String failedTable) throws Exception {
        try (var fixture = new Fixture()) {
            Map<String, Object> options = obj("target", "ES2022");
            String optionsDigest = SourceSnapshotMetadata.digest(SourceSnapshotMetadata.canonicalJson(JSON.writeValueAsString(options)));
            var resolver = fixture.resolver(Clock.fixed(NOW, ZoneOffset.UTC), new SourceAuthorityResolver.View(2, optionsDigest, "c".repeat(64)));
            var objectStore = new dev.agentworkbench.runtime.SourceObjectStore(fixture.data); var registry = new SourceSnapshotRegistry(fixture.store, resolver, objectStore);
            var reserved = registry.reserve(fixture.operationId); var metadata = registryManifest(reserved, objectStore);
            var snapshot = registry.publish(reserved, metadata.manifestJson(), metadata.coverageJson(), metadata.manifestDigest());
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite")); var sql = db.createStatement()) { sql.execute("CREATE TRIGGER fail_view BEFORE INSERT ON " + failedTable + " BEGIN SELECT RAISE(ABORT,'view fault'); END"); }
            assertEquals(503, assertThrows(ApiException.class, () -> registry.registerAnalysisView(snapshot, options)).status());
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite")); var sql = db.createStatement()) {
                try (var rows = sql.executeQuery("SELECT COUNT(*) FROM source_analysis_views")) { assertTrue(rows.next()); assertEquals(0, rows.getInt(1)); }
                try (var rows = sql.executeQuery("SELECT COUNT(*) FROM events WHERE type='SOURCE_ANALYSIS_VIEW_REGISTERED'")) { assertTrue(rows.next()); assertEquals(0, rows.getInt(1)); }
            }
        }
    }

    private static SourceSnapshotMetadata.Validated registryManifest(SourceSnapshotRegistry.Reservation reservation, dev.agentworkbench.runtime.SourceObjectStore objects) throws Exception {
        var authority = reservation.authority();
        dev.agentworkbench.runtime.SourceObjectStore.ObjectReference object;
        try (var writer = objects.createSnapshot(reservation.snapshotId())) { object = writer.put("export const captured = 1;\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
        Map<String, Object> coverage = obj("schemaVersion", 1, "status", "PARTIAL", "universe", "EFFECTIVE_AUTHORIZED_SCOPE", "scopeDigest", authority.scopeDigest(),
            "candidateCount", 1, "capturedCount", 1, "omissionCount", 1, "enumerationComplete", true, "sourceSetComplete", true, "dependencyClosureComplete", false,
            "gaps", List.of(obj("path", "capture-policy", "reason", "DEPENDENCY_CLOSURE_UNPROVEN", "impact", "DEPENDENCY_CLOSURE")));
        Map<String, Object> manifest = obj("schemaVersion", 2, "captureId", reservation.captureId(), "snapshotId", reservation.snapshotId(), "taskId", authority.taskId(), "authorityDigest", authority.digest(),
            "workspace", authority.workspace(), "scopeDigest", authority.scopeDigest(), "view", authority.view(), "files", List.of(obj("sourceId", "source-1", "namespace", "PROJECT", "path", "src/a.ts", "role", "SOURCE", "state", "CAPTURED",
                "reason", null, "byteLength", object.byteLength(), "contentSha256", object.contentSha256(), "objectId", object.objectId())), "lookups", List.of(), "coverage", coverage);
        String json = SourceSnapshotMetadata.canonicalJson(JSON.writeValueAsString(manifest));
        return SourceSnapshotMetadata.validate(reservation.captureId(), authority.taskId(), authority.digest(), reservation.snapshotId(), json, JSON.writeValueAsString(coverage), SourceSnapshotMetadata.digest(json));
    }
}
