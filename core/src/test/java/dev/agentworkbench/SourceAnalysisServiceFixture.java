package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.SourceObjectStore;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 完整根账本与实际目录夹具；私有 claim 为显式测试钩子，不替代实际 Worker RPC。
 */
final class SourceAnalysisServiceFixture implements AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String INPUT = "a".repeat(64), POLICY = "1.1/" + WorkbenchVersion.CURRENT;
    static final Instant NOW = Instant.parse("2026-11-30T04:00:00Z");
    final Path data;
    final Path source;
    final Path workspace;
    final ExecutionStore store;
    final WorkspaceRuntime runtime;
    final ExecutionNodes nodes;
    final WorkerLedger ledger;
    final Map<String, Object> worker;
    final SourceObjectStore objects;
    final String operationId;
    final String runId;
    final SourceAuthorityResolver resolver;
    final AtomicBoolean claimLive = new AtomicBoolean(true);
    final AtomicInteger physicalCalls = new AtomicInteger();

    SourceAnalysisServiceFixture(Path directory) throws Exception {
        this(directory, "API", "fixture");
    }

    SourceAnalysisServiceFixture(Path directory, String engine, String model) throws Exception {
        data = Files.createDirectories(directory.resolve("data")).toRealPath();
        source = Files.createDirectories(directory.resolve("source")).toRealPath();
        workspace = Files.createDirectories(data.resolve("workspaces/task/work")).toRealPath();
        store = new ExecutionStore(JSON, data.toString());
        runtime = new WorkspaceRuntime(JSON, data.toString()) { @Override public String fingerprint(String value) { return INPUT; } };
        nodes = new ExecutionNodes(store, runtime); ledger = new WorkerLedger(store, nodes); worker = ledger.start(NOW);
        objects = new SourceObjectStore(data);
        Files.createDirectories(workspace.resolve(".git"));
        Files.writeString(workspace.getParent().resolve("preparation.json"), JSON.writeValueAsString(obj("taskId", "task", "source", source.toString(), "baseline", "1".repeat(40), "state", "READY", "version", INPUT)));
        nodes.bindImportedProject(obj("id", "project", "name", "fixture", "path", source.toString()));
        Map<String, Object> execution = nodes.snapshot("project", obj(), 1);
        Map<String, Object> route = store.put("route", obj("id", "route", "version", 1, "engine", engine, "model", model, "provider", "", "enabled", true));
        Map<String, Object> stage = obj("id", "analysis", "kind", "INVESTIGATE", "title", "fixture", "role", "lead", "readOnly", true, "permissions", List.of("read", "search"), "state", "RUNNING");
        store.put("session", obj("id", "session", "projectId", "project", "version", 1, "isOpen", true));
        store.createTask(obj("id", "task", "projectId", "project", "sessionId", "session", "state", "DRAFT", "outcome", "UNDETERMINED", "workspace", workspace.toString(), "version", INPUT, "baseline", "1".repeat(40),
            "execution", execution, "contract", obj("id", "contract", "version", 1, "confirmed", true, "permissions", List.of("read", "search", "write", "verify"), "scope", List.of("src/**")),
            "routeId", "route", "routeSnapshot", route, "profileSnapshot", List.of(obj("id", "lead", "role", "lead", "version", 1, "capabilities", List.of("read", "search"))),
            "policyVersion", POLICY, "collaboration", CollaborationPolicy.snapshot(store, "project", route, obj(), obj("enabled", false)), "mcpAuthorization", obj("version", 1, "bindings", List.of()),
            "locks", obj(), "budget", obj("maxCalls", 12, "reserveCalls", 4, "usedCalls", 0), "plan", List.of(stage), "evidence", new ArrayList<>()));
        TaskDispatchQueue queue = new TaskDispatchQueue(store);
        String action = str(queue.enqueue("task", "USER_APPROVAL", ignored -> { }), "id"); queue.claim(action, 1, ignored -> { });
        store.editTask("task", task -> task.put("state", "RUNNING"), null, "");
        runId = str(store.queueAgentRun("task", stage, workspace.toString(), INPUT, false), "id");
        operationId = str(store.beginOperation("task", "analysis", "MODEL", workspace.toString(), runId), "id");
        ledger.claim(worker, "operation", operationId, workspace.toString(), "private-claim", obj("routeId", "route", "routeVersion", 1), NOW);
        resolver = new SourceAuthorityResolver(store, ignored -> {
            assertTrue(Thread.holdsLock(store));
            if (!claimLive.get()) throw new ApiException(403, "fixture private claim revoked");
            return new SourceAuthorityResolver.HostClaim(worker, SourceSnapshotMetadata.digest("private-claim"));
        }, facts -> {
            assertFalse(Thread.holdsLock(store)); physicalCalls.incrementAndGet(); return SourceAuthorityResolver.physicalVerifier(runtime).verify(facts);
        }, Clock.fixed(NOW, ZoneOffset.UTC), POLICY,
            new SourceAuthorityResolver.View(2, SourceAnalysisService.optionsDigest(JSON), TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256));
    }

    String successfulRequest() {
        store.agentRunWaiting(runId, "RUNNING");
        String requestId = store.beginModelRequest("task", runId, false, obj("requestKind", "MODEL_RESPONSE"));
        assertFalse(requestId.isBlank()); store.finishModelRequest(requestId, obj("state", "SUCCEEDED"));
        return requestId;
    }

    List<String> sourceCaptureStates() throws Exception {
        return sourceCaptureStates(data);
    }

    static List<String> sourceCaptureStates(Path data) throws Exception {
        List<String> states = new ArrayList<>();
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var query = database.createStatement(); var rows = query.executeQuery("SELECT c.state FROM source_captures c ORDER BY c.capture_id")) {
            while (rows.next()) states.add(rows.getString(1));
        }
        return states;
    }

    @Override public void close() throws Exception { runtime.closeWorkspaceWrites(); store.close(); }
}
