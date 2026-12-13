package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 使用原根领取与操作账本验证普通阶段输入，不启动 CLI 或模型服务。
 */
class RootStageInputsTest {
    private static final String INPUT_VERSION = "a".repeat(64);
    private static final String ORIGINAL_PROMPT = "Frozen root goal\nFrozen contract and context\nFrozen stage handoff and extra";
    private static final String CLAIM_TOKEN = "private-original-worker-token";
    private static final String ROUTE_SECRET = "private-original-route-secret";
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path directory;

    private final class Fixture implements AutoCloseable {
        final Path data;
        final Path workspace;
        final Path runWorkspace;
        final ExecutionStore store;
        final WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);
        final WorkbenchCatalog catalog;
        final Map<String, Object> stage;
        final Map<String, Object> worker;
        final Map<String, Object> lease;
        final String runId;
        final String operationId;
        final String executionId;
        final String actionId;
        final AtomicReference<String> currentPrompt = new AtomicReference<>(ORIGINAL_PROMPT);
        RootStageInputs projection;

        Fixture() throws Exception { this("IMPLEMENT"); }

        Fixture(String kind) throws Exception {
            data = Files.createDirectories(directory.resolve("data")).toRealPath();
            Path source = Files.createDirectories(directory.resolve("source")).toRealPath();
            workspace = Files.createDirectories(data.resolve("workspaces/task/work")).toRealPath();
            boolean review = "REVIEW".equals(kind);
            runWorkspace = review ? Files.createDirectories(data.resolve("reviews/task/input-copy")).toRealPath() : workspace;
            boolean readOnly = !List.of("IMPLEMENT", "REPAIR").contains(kind);
            String role = switch (kind) {
                case "INVESTIGATE" -> "lead";
                case "REVIEW" -> "reviewer";
                default -> "developer";
            };
            String stageId = switch (kind) {
                case "INVESTIGATE" -> "analysis";
                case "REPAIR" -> "repair-1";
                case "REVIEW" -> "review";
                default -> "implement";
            };
            stage = obj("id", stageId, "kind", kind, "title", "Fixture stage", "role", role, "readOnly", readOnly, "state", "PENDING");
            if (!"REPAIR".equals(kind)) stage.put("permissions", readOnly ? List.of("read", "search") : List.of("read", "search", "write"));
            store = new ExecutionStore(mapper, data.toString());
            catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            ExecutionNodes nodes = catalog.nodes();
            WorkerLedger ledger = new WorkerLedger(store, nodes);
            Instant time = Instant.now();
            worker = ledger.start(time);
            nodes.bindImportedProject(obj("id", "project", "name", "Fixture project", "path", source.toString()));
            Map<String, Object> execution = nodes.snapshot("project", obj(), 1);
            Map<String, Object> route = store.put("route", obj("id", "route", "version", 1, "enabled", true, "engine", "CODEX",
                "provider", "fixture", "model", "fixture-model", "name", "Frozen route", "baseUrl", "http://private-route.invalid/v1", "apiKey", ROUTE_SECRET));
            Map<String, Object> profile = obj("id", "fixed-profile", "version", 1, "role", role, "instructions", "Frozen role instructions",
                "capabilities", List.of("read", "search", "write", "verify"));
            store.put("profile", profile);
            Map<String, Object> task = obj("id", "task", "projectId", "project", "state", "DRAFT", "mode", "LEAD",
                "goal", "Frozen root goal", "workspace", workspace.toString(), "version", INPUT_VERSION, "execution", execution,
                "contract", obj("id", "contract", "version", 1, "confirmed", true, "permissions", List.of("read", "search", "write", "verify"),
                    "scope", List.of("**"), "commands", List.of()),
                "routeId", "route", "routeSnapshot", route, "profileSnapshot", List.of(profile), "locks", obj(),
                "context", List.of(obj("id", "frozen-memory", "version", 1, "content", "Frozen context")),
                "collaboration", obj("enabled", false, "version", 1), "mcpAuthorization", obj("version", 1, "bindings", List.of()),
                "budget", obj("maxCalls", 12, "reserveCalls", 4, "usedCalls", 0), "evidence", new ArrayList<>(),
                "plan", "REPAIR".equals(kind) ? List.of() : List.of(stage), "currentStage", "implement",
                "verification", obj("status", "PASSED", "version", INPUT_VERSION));
            if ("REPAIR".equals(kind)) task.put("repairRounds", 1);
            store.createTask(task);
            TaskDispatchQueue queue = new TaskDispatchQueue(store);
            actionId = str(queue.enqueue("task", "USER_APPROVAL", ignored -> { }), "id");
            executionId = str(queue.claim(actionId, 1, ignored -> { }), "id");
            assertFalse(executionId.isBlank());
            store.editTask("task", value -> value.put("state", "RUNNING"), null, "");
            runId = str(store.queueAgentRun("task", stage, runWorkspace.toString(), INPUT_VERSION, review), "id");
            String operationKind = review ? "REVIEW" : "MODEL";
            operationId = str(store.beginOperation("task", stageId, operationKind, runWorkspace.toString(), runId), "id");
            lease = ledger.claim(worker, "operation", operationId, runWorkspace.toString(), CLAIM_TOKEN,
                obj("routeId", "route", "routeVersion", 1), time);
            freeze();
        }

        void freeze() { freeze(currentPrompt::get); }

        void freeze(Callable<String> prompt) {
            projection = new RootStageInputs(store, catalog, mapper, "task", runId, stage, ORIGINAL_PROMPT, prompt);
        }

        void change(String kind, String id, String field, Object value) {
            Map<String, Object> record = store.get(kind, id);
            record.put(field, value);
            store.put(kind, record);
        }

        void changeTask(String field, Object value) { change("task", "task", field, value); }

        void changeTaskMap(String field, String key, Object value) {
            Map<String, Object> task = store.get("task", "task");
            Map<String, Object> changed = map(task, field);
            changed.put(key, value);
            task.put(field, changed);
            store.put("task", task);
        }

        Map<String, Object> read() { return projection.read(lease); }

        void rejected() { assertThrows(ApiException.class, this::read); }

        @Override public void close() throws Exception { store.close(); }
    }

    @Test
    void originalClaimProjectsFrozenPromptAndAllowlistedIdentityWithoutWrites() throws Exception {
        try (var fixture = new Fixture()) {
            Map<String, Object> task = fixture.store.get("task", "task");
            Map<String, Object> run = fixture.store.get("agentRun", fixture.runId);
            long event = fixture.store.latestEvent();
            Map<String, Object> input = fixture.read();
            assertEquals(ORIGINAL_PROMPT, input.get("prompt"));
            assertEquals("task", str(map(input, "identity"), "taskId"));
            assertEquals(fixture.runId, str(map(input, "identity"), "agentRunId"));
            assertEquals(INPUT_VERSION, str(map(input, "identity"), "inputVersion"));
            String json = mapper.writeValueAsString(input);
            for (String privateValue : List.of(ROUTE_SECRET, CLAIM_TOKEN, str(fixture.lease, "claimDigest"), "private-route.invalid",
                    fixture.workspace.toString().replace("\\", "\\\\"))) {
                assertFalse(json.contains(privateValue), privateValue);
            }
            map(input, "identity").put("inputVersion", "caller-mutated-version");
            map(map(input, "identity"), "permissions").put("capabilities", List.of("read"));
            assertEquals(INPUT_VERSION, str(map(fixture.read(), "identity"), "inputVersion"));
            assertEquals(run.get("permissions"), map(map(fixture.read(), "identity"), "permissions"));
            assertEquals(task, fixture.store.get("task", "task"));
            assertEquals(run, fixture.store.get("agentRun", fixture.runId));
            assertEquals(event, fixture.store.latestEvent());
            assertTrue(fixture.store.list("modelRequest").isEmpty());
        }
    }

    @Test
    void promptCallbackCannotReplaceTheOriginalInput() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.currentPrompt.set(ORIGINAL_PROMPT + "\nNewly added handoff or extra");
            fixture.rejected();
            fixture.currentPrompt.set(ORIGINAL_PROMPT);
            assertEquals(ORIGINAL_PROMPT, fixture.read().get("prompt"));
        }
    }

    @Test
    void promptRevalidationFailureCannotReturnTheCachedInput() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.freeze(() -> { throw new IOException("Original input source unavailable"); });
            fixture.rejected();
        }
    }

    @Test
    void callerStageMutationCannotChangeFrozenStageIdentity() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.stage.put("role", "reviewer");
            assertEquals("developer", str(map(fixture.read(), "identity"), "role"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CANCELLING", "CANCELLED", "PAUSING", "PAUSED", "UNKNOWN", "COMPLETED"})
    void stoppedRootCannotReadOriginalInput(String state) throws Exception {
        try (var fixture = new Fixture()) {
            fixture.changeTask("state", state);
            fixture.rejected();
        }
    }

    @Test
    void withdrawnConfirmationAndCurrentExecutionCannotRead() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.changeTaskMap("contract", "confirmed", false);
            fixture.rejected();
            fixture.changeTaskMap("contract", "confirmed", true);
            fixture.change("taskExecution", fixture.executionId, "state", "CANCELLED");
            fixture.rejected();
            fixture.change("taskExecution", fixture.executionId, "state", "RUNNING");
            fixture.change("dispatchAction", fixture.actionId, "state", "SETTLED");
            fixture.rejected();
        }
    }

    @Test
    void changedCallerClaimExpiredLeaseAndReleasedLeaseCannotRead() throws Exception {
        try (var fixture = new Fixture()) {
            Map<String, Object> otherClaim = obj();
            otherClaim.putAll(fixture.lease);
            otherClaim.put("claimDigest", "another-claim");
            assertThrows(ApiException.class, () -> fixture.projection.read(otherClaim));
            fixture.change("workerLease", str(fixture.lease, "id"), "expiresAt", Instant.EPOCH.toString());
            fixture.rejected();
            fixture.change("workerLease", str(fixture.lease, "id"), "expiresAt", Instant.now().plusSeconds(30).toString());
            fixture.change("workerLease", str(fixture.lease, "id"), "state", "RELEASED");
            fixture.rejected();
        }
    }

    @Test
    void endedRunAndAcknowledgedOperationCannotRead() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.change("agentRun", fixture.runId, "state", "SUCCEEDED");
            fixture.rejected();
            fixture.change("agentRun", fixture.runId, "state", "RUNNING");
            fixture.change("operation", fixture.operationId, "state", "ACKNOWLEDGED");
            fixture.rejected();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"taskExecutionId", "dispatchActionId", "workspaceWriteLeaseId"})
    void operationMustRetainTheOriginalExecutionSource(String field) throws Exception {
        try (var fixture = new Fixture()) {
            fixture.change("operation", fixture.operationId, field, "another-source");
            fixture.rejected();
        }
    }

    @Test
    void fixedRouteAndMatchingProfileCannotBeReplaced() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.changeTaskMap("routeSnapshot", "model", "another-model");
            fixture.rejected();
            fixture.changeTaskMap("routeSnapshot", "model", "fixture-model");
            Map<String, Object> task = fixture.store.get("task", "task");
            List<Map<String, Object>> profiles = objects(task.get("profileSnapshot"));
            profiles.getFirst().put("instructions", "Changed fixed instructions");
            fixture.changeTask("profileSnapshot", profiles);
            fixture.rejected();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"task", "taskExecution", "dispatchAction", "all"})
    void changedPolicyCannotReplaceTheOriginalNativeInput(String target) throws Exception {
        try (var fixture = new Fixture()) {
            assertFalse(fixture.read().containsKey("source"));
            String anotherPolicy = "1.1/another-build";
            if (target.equals("all") || target.equals("task")) {
                fixture.changeTask("policyVersion", anotherPolicy);
            }
            if (target.equals("all") || target.equals("taskExecution")) {
                fixture.change("taskExecution", fixture.executionId, "policyVersion", anotherPolicy);
            }
            if (target.equals("all") || target.equals("dispatchAction")) {
                Map<String, Object> action = fixture.store.get("dispatchAction", fixture.actionId);
                map(action, "authorization").put("policyVersion", anotherPolicy);
                fixture.store.put("dispatchAction", action);
            }
            fixture.rejected();
            if (!target.equals("all")) assertThrows(ApiException.class, () -> fixture.freeze());
        }
    }

    @Test
    void runPermissionsMustStillMatchTheFrozenRootIntersection() throws Exception {
        try (var fixture = new Fixture()) {
            Map<String, Object> permissions = map(fixture.store.get("agentRun", fixture.runId), "permissions");
            permissions.put("capabilities", List.of("read", "search"));
            fixture.change("agentRun", fixture.runId, "permissions", permissions);
            fixture.rejected();
        }
    }

    @Test
    void currentRootPermissionChangeInvalidatesTheOriginalRun() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.changeTaskMap("contract", "permissions", List.of("read", "search"));
            fixture.rejected();
        }
    }

    @Test
    void liveRouteAndProfileUpdatesPreserveTheTaskFixedVersions() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.change("route", "route", "version", 2);
            fixture.change("route", "route", "model", "new-live-model");
            fixture.change("profile", "fixed-profile", "version", 2);
            fixture.change("profile", "fixed-profile", "instructions", "New live role instructions");
            fixture.change("profile", "fixed-profile", "capabilities", List.of("read"));
            Map<String, Object> identity = map(fixture.read(), "identity");
            assertEquals(1, num(identity, "routeVersion", -1));
            assertTrue(AgentPermissions.has(map(identity, "permissions"), "write"));
            assertEquals(ORIGINAL_PROMPT, fixture.read().get("prompt"));
            fixture.change("route", "route", "enabled", false);
            fixture.rejected();
        }
    }

    @Test
    void changedStagePermissionsCannotBeHiddenByTheOriginalRun() throws Exception {
        try (var fixture = new Fixture()) {
            Map<String, Object> task = fixture.store.get("task", "task");
            List<Map<String, Object>> plan = objects(task.get("plan"));
            plan.getFirst().put("permissions", List.of("read", "search"));
            fixture.changeTask("plan", plan);
            fixture.rejected();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"kind", "role", "readOnly", "workerId", "workerEpoch"})
    void inconsistentRunCannotBecomeAuthorizedWhenProjectionIsCreated(String field) throws Exception {
        try (var fixture = new Fixture()) {
            Object changed = switch (field) {
                case "kind" -> "REVIEW";
                case "role" -> "reviewer";
                case "readOnly" -> true;
                case "workerEpoch" -> num(fixture.lease, "epoch", 0) + 1;
                default -> "another-worker";
            };
            fixture.change("agentRun", fixture.runId, field, changed);
            assertThrows(ApiException.class, () -> { fixture.freeze(); fixture.read(); });
        }
    }

    @Test
    void writableStageKeepsOriginalInputAfterFileBudgetCheckpointAndHeartbeatUpdates() throws Exception {
        try (var fixture = new Fixture()) {
            Map<String, Object> original = fixture.read();
            Files.writeString(fixture.workspace.resolve("implementation.txt"), "A legitimate model change\n");
            assertTrue(fixture.store.acquireAgentCall("task", fixture.runId, false));
            fixture.changeTask("version", "b".repeat(64));
            fixture.changeTask("latestCheckpointId", "new-tool-checkpoint");
            fixture.change("workerLease", str(fixture.lease, "id"), "heartbeatAt", now());
            fixture.change("workerLease", str(fixture.lease, "id"), "expiresAt", Instant.now().plusSeconds(30).toString());
            assertEquals(original, fixture.read());
            assertEquals(INPUT_VERSION, str(map(fixture.read(), "identity"), "inputVersion"));
            assertEquals("A legitimate model change\n", Files.readString(fixture.workspace.resolve("implementation.txt")));
            verify(fixture.runtime, never()).fingerprint(anyString());
        }
    }

    @Test
    void changedPersistedInputVersionCannotSubstituteTheOriginalInput() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.change("agentRun", fixture.runId, "inputVersion", "b".repeat(64));
            fixture.rejected();
        }
    }

    @Test
    void absentBlankAndNonTextInputVersionCannotAuthorizeAProjection() throws Exception {
        try (var fixture = new Fixture()) {
            for (Object inputVersion : new Object[] {null, "", "   ", 7}) {
                fixture.change("agentRun", fixture.runId, "inputVersion", inputVersion);
                assertThrows(ApiException.class, () -> { fixture.freeze(); fixture.read(); });
            }
            fixture.change("agentRun", fixture.runId, "inputVersion", INPUT_VERSION);
            fixture.freeze();
            assertEquals(INPUT_VERSION, str(map(fixture.read(), "identity"), "inputVersion"));
        }
    }

    @Test
    void repairUsesTheCurrentRepairRoundWithoutAPlanOrCurrentStageMatch() throws Exception {
        try (var fixture = new Fixture("REPAIR")) {
            assertTrue(objects(fixture.store.get("task", "task").get("plan")).isEmpty());
            assertEquals("implement", str(fixture.store.get("task", "task"), "currentStage"));
            assertEquals("repair-1", str(map(fixture.read(), "identity"), "stageId"));
            fixture.changeTask("repairRounds", 2);
            fixture.rejected();
        }
    }

    @Test
    void reviewReadsTheIndependentCopyWhileTheRootCurrentStageRemainsElsewhere() throws Exception {
        try (var fixture = new Fixture("REVIEW")) {
            assertNotEquals(fixture.workspace, fixture.runWorkspace);
            assertEquals("implement", str(fixture.store.get("task", "task"), "currentStage"));
            assertEquals("PENDING", str(objects(fixture.store.get("task", "task").get("plan")).getFirst(), "state"));
            assertEquals(ORIGINAL_PROMPT, fixture.read().get("prompt"));
            fixture.change("operation", fixture.operationId, "target", fixture.workspace.toString());
            fixture.rejected();
        }
    }

    @Test
    void originalReviewInputStaysFrozenAfterCopyChangesUntilExistingIntegrityChecksRun() throws Exception {
        try (var fixture = new Fixture("REVIEW")) {
            Map<String, Object> original = fixture.read();
            Files.writeString(fixture.runWorkspace.resolve("unexpected-copy-change.txt"), "Review integrity must be checked at completion\n");
            assertEquals(original, fixture.read());
            assertEquals(INPUT_VERSION, str(map(fixture.read(), "identity"), "inputVersion"));
            verify(fixture.runtime, never()).fingerprint(anyString());
        }
    }

    @Test
    void collaborationWorkflowAndTrialIdentitiesCannotUseOrdinaryRootInput() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.changeTaskMap("collaboration", "enabled", true);
            fixture.rejected();
            fixture.changeTaskMap("collaboration", "enabled", false);
            fixture.changeTask("workflow", obj("definitionId", "another-workflow"));
            fixture.rejected();
            fixture.changeTask("workflow", obj());
            fixture.change("agentRun", fixture.runId, "agentDefinitionTrialId", "trial");
            fixture.rejected();
        }
    }
}
