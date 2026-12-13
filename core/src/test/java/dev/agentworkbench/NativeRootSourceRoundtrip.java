package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.strings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 独立 Worker 通过阶段输入取得已登记的 TypeScript 快照，CLI 夹具按原视图写入可核验的文件。
 */
@ExtendWith(CheckpointFailureEvidence.class)
class NativeRootSourceRoundtrip extends NativeStageInputFixture {
    private static final String VERIFY = """
        import assert from 'node:assert/strict';
        import {readFileSync} from 'node:fs';
        const marker = readFileSync('source.txt', 'utf8');
        if (marker !== 'base\\n') {
            assert.match(marker, /^native-root-goal-[a-f0-9-]{36}\\n$/);
            assert.match(readFileSync('source-view.txt', 'utf8'), /^sha256:[a-f0-9]{64}\\n[0-9]+\\n$/);
        }
        """;
    @TempDir Path directory;
    private boolean includeProjectSources;

    @Override
    void prepareProjectFiles() throws Exception {
        Files.writeString(source.resolve("package.json"), "{\"name\":\"metadata-marker\",\"private\":true}\n");
        Path excluded = Files.createDirectories(source.resolve(".env.omitted-marker"));
        Files.writeString(excluded.resolve("hidden.ts"), "export const omittedMarker = true;\n");
        if (includeProjectSources) {
            Files.writeString(source.resolve("module-marker.ts"), "export const confidentialSourceMarker = 5;\n");
            Files.writeString(source.resolve("view-marker.tsx"), "export const viewMarker = 6;\n");
        }
    }

    private String createNativeTask(String cliEngine, String mode, String marker) throws Exception {
        Path executable = launcher(cliEngine, mode);
        Map<String, Object> route = post("/api/routes", obj("name", "Native SOURCE fixture", "engine", cliEngine,
            "executable", executable.toString(), "enabled", true));
        Map<String, Object> task = post("/api/tasks", obj("projectId", project.get("id"), "routeId", route.get("id"),
            "mode", "LEAD", "title", "Read registered capture coverage", "goal", "Record the authorized implementation view and " + marker,
            "contract", obj("scope", List.of("**"), "commands", List.of("node verify.mjs"), "acceptance", List.of("Record the exact original view")),
            "budget", obj("maxCalls", 16, "reserveCalls", 5), "collaboration", obj("enabled", false)));
        return str(task, "id");
    }

    @ParameterizedTest
    @CsvSource({"CODEX,2", "CLAUDE,2", "CODEX,0"})
    void nativeWorkerUsesOnlyTheAuthorizedRegisteredView(String cliEngine, int expectedSources) throws Exception {
        includeProjectSources = expectedSources > 0;
        openRootFixture(directory, VERIFY, true);
        String marker = "native-root-goal-" + UUID.randomUUID();
        String taskId = createNativeTask(cliEngine, "SOURCE", marker);
        post("/api/tasks/" + taskId + "/approve", obj());
        Map<String, Object> finished = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals("LOCAL_PROCESS", engine.workerIdentity().get("deployment"));
        assertEquals("PASSED", map(finished, "verification").get("status"));
        assertEquals("APPROVED", map(finished, "review").get("status"));
        List<Map<String, Object>> observations = cliObservations();
        assertEquals(3, observations.size());
        Set<String> stages = new HashSet<>();
        Set<String> snapshotIds = new HashSet<>();
        for (Map<String, Object> observation : observations) {
            Map<String, Object> input = map(observation, "snapshot");
            Map<String, Object> identity = map(input, "identity");
            String kind = str(identity, "kind");
            assertEquals(registry.snapshots.get(str(identity, "agentRunId")), input);
            assertTrue(stages.add(kind));
            assertEquals(cliEngine, identity.get("engine"));
            assertFalse(strings(observation.get("arguments")).contains("--model"));
            assertFalse(str(observation, "stdin").contains(marker));
            if ("REVIEW".equals(kind)) {
                assertEquals(Set.of("identity", "prompt"), input.keySet());
                continue;
            }
            assertEquals(Set.of("identity", "prompt", "source"), input.keySet());
            Map<String, Object> facts = map(input, "source");
            assertTrue(snapshotIds.add(str(facts, "snapshotId")));
            assertFalse(str(observation, "stdin").contains(str(facts, "analysisViewId")));
            assertSourceBinding(input, expectedSources);
            if ("IMPLEMENT".equals(kind)) {
                assertEquals(input, observation.get("stageInputAfterWrite"));
                Path receipt = Path.of(str(finished, "workspace")).resolve("source-view.txt");
                assertEquals(str(facts, "analysisViewId") + "\n" + expectedSources + "\n", Files.readString(receipt));
            }
        }
        assertEquals(Set.of("INVESTIGATE", "IMPLEMENT", "REVIEW"), stages);
        assertEquals(2, snapshotIds.size());
        assertEquals(3, store.list("modelRequest").size());
        assertTrue(store.list("retrievalDiagnostic").isEmpty());
        assertTrue(store.list("processSession").stream().noneMatch(session -> "LANGUAGE_ANALYSIS".equals(session.get("type"))));
        assertTrue(serverFailures.isEmpty(), serverFailures.toString());
        assertRevokedAndNoPublishedToken(taskId);
    }

    @ParameterizedTest
    @ValueSource(strings = {"read", "search"})
    void singleReadOrSearchPermissionNeverStartsACapture(String capability) throws Exception {
        includeProjectSources = true;
        openRootFixture(directory, """
            import assert from 'node:assert/strict';
            import {readFileSync} from 'node:fs';
            assert.match(readFileSync('source.txt', 'utf8'), /^(base|native-root-goal-[a-f0-9-]{36})\\n$/);
            """, true);
        String marker = "native-root-goal-" + UUID.randomUUID();
        String taskId = createNativeTask("CODEX", "NORMAL", marker);
        store.editTask(taskId, task -> {
            for (Map<String, Object> profile : objects(task.get("profileSnapshot"))) {
                if ("lead".equals(profile.get("role"))) profile.put("capabilities", List.of(capability));
                if ("developer".equals(profile.get("role"))) profile.put("capabilities", List.of(capability, "write"));
            }
        }, null, "");
        post("/api/tasks/" + taskId + "/approve", obj());
        Map<String, Object> finished = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertEquals("PASSED", map(finished, "verification").get("status"));
        assertEquals(3, registry.snapshots.size());
        for (Map<String, Object> input : registry.snapshots.values()) {
            assertEquals(Set.of("identity", "prompt"), input.keySet());
            Map<String, Object> identity = map(input, "identity");
            if ("INVESTIGATE".equals(identity.get("kind"))) {
                assertEquals(List.of(capability), map(identity, "permissions").get("capabilities"));
            }
        }
        assertTrue(SourceAnalysisServiceFixture.sourceCaptureStates(store.directory()).isEmpty());
        assertTrue(store.list("retrievalDiagnostic").isEmpty());
        assertRevokedAndNoPublishedToken(taskId);
    }

    @ParameterizedTest
    @ValueSource(strings = {"claim", "permissions", "snapshot", "view"})
    void registeredViewRejectsRereadsAfterRevocation(String revoked) throws Exception {
        try (var fixture = new SourceAnalysisServiceFixture(directory, "CLAUDE", "")) {
            Path libraryDirectory = SourceEngineRoundtrip.explicitPath("workbench.source.test.compiler").getParent();
            var capture = new SourceSnapshotCapture(fixture.store, fixture.objects, SourceSnapshotCapture.TrustedLibraries.load(libraryDirectory));
            var supervisor = mock(LanguageAnalysisSupervisor.class);
            var service = new SourceAnalysisService(fixture.store, fixture.resolver, fixture.objects, capture, supervisor,
                new TypeScriptAnalysisLauncher(mapper, null), mapper);
            var prepared = service.prepare(fixture.operationId);
            Map<String, Object> original = prepared.nativeStageInputFacts(fixture.operationId);
            assertEquals("PREPARED", original.get("state"));
            assertEquals(0, original.get("projectSourceCount"));
            assertEquals(List.of("DEPENDENCY_CLOSURE_UNPROVEN"), map(original, "captureCoverage").get("reasons"));
            int physicalCalls = fixture.physicalCalls.get();
            assertEquals(original, prepared.nativeStageInputFacts(fixture.operationId));
            switch (revoked) {
                case "claim" -> fixture.claimLive.set(false);
                case "permissions" -> {
                    Map<String, Object> run = fixture.store.get("agentRun", fixture.runId);
                    map(run, "permissions").put("capabilities", List.of("search"));
                    fixture.store.put("agentRun", run);
                }
                case "snapshot" -> assertTrue(fixture.store.transitionSourceSnapshot(str(original, "snapshotId"), "task",
                    0, str(original, "authorityDigest"), "INVALIDATED"));
                case "view" -> {
                    try (var database = DriverManager.getConnection("jdbc:sqlite:" + fixture.data.resolve("workbench.sqlite"));
                            var update = database.prepareStatement("UPDATE source_analysis_views AS v SET descriptor_json='{}' WHERE v.analysis_view_id=?")) {
                        update.setString(1, str(original, "analysisViewId"));
                        assertEquals(1, update.executeUpdate());
                    }
                }
                default -> throw new IllegalArgumentException(revoked);
            }
            assertThrows(ApiException.class, () -> prepared.nativeStageInputFacts(fixture.operationId));
            assertEquals(physicalCalls, fixture.physicalCalls.get());
            verifyNoInteractions(supervisor);
        }
    }

    private void assertSourceBinding(Map<String, Object> input, int expectedSources) throws Exception {
        Map<String, Object> identity = map(input, "identity");
        Map<String, Object> facts = map(input, "source");
        assertEquals(Set.of("schemaVersion", "state", "snapshotId", "manifestDigest", "authorityDigest", "analysisViewId",
            "engine", "engineVersion", "projectSourceCount", "captureCoverage"), facts.keySet());
        assertEquals(2, facts.get("schemaVersion"));
        assertEquals("PREPARED", facts.get("state"));
        assertEquals("typescript", facts.get("engine"));
        assertEquals(TypeScriptAnalysisLauncher.TYPESCRIPT_VERSION, facts.get("engineVersion"));
        assertEquals(expectedSources, facts.get("projectSourceCount"));
        String snapshotId = str(facts, "snapshotId");
        Map<String, Object> snapshot = store.sourceSnapshot(snapshotId);
        Map<String, Object> binding = store.sourceSnapshotAuthority(snapshotId);
        Map<String, Object> view = store.sourceAnalysisView(str(facts, "analysisViewId"));
        assertEquals("PREPARED", snapshot.get("state"));
        assertEquals(identity.get("taskId"), snapshot.get("taskId"));
        assertEquals(snapshotId, view.get("snapshotId"));
        assertEquals(snapshot.get("manifestDigest"), facts.get("manifestDigest"));
        assertEquals(binding.get("authorityDigest"), facts.get("authorityDigest"));
        assertEquals(view.get("authorityDigest"), facts.get("authorityDigest"));
        Map<String, Object> run = store.get("agentRun", str(identity, "agentRunId"));
        assertEquals(run.get("operationId"), binding.get("operationId"));
        Map<String, Object> request = store.list("modelRequest").stream()
            .filter(value -> run.get("id").equals(value.get("agentRunId"))).findFirst().orElseThrow();
        assertEquals("CLI_SESSION", request.get("requestKind"));
        assertEquals(true, map(request, "nativeReceipt").get("stageInputConsumed"));
        assertEquals(WorkflowDsl.digest(input, mapper), map(request, "nativeReceipt").get("stageInputDigest"));
        Map<String, Object> manifest = mapper.readValue(str(snapshot, "manifestJson"), new TypeReference<>() { });
        List<Map<String, Object>> files = objects(manifest.get("files"));
        assertEquals(95, files.stream().filter(file -> "LIB".equals(file.get("namespace"))).count());
        assertTrue(files.stream().anyMatch(file -> "RESOLUTION_METADATA".equals(file.get("role")) && "CAPTURED".equals(file.get("state"))));
        Map<String, Object> originalCoverage = map(manifest, "coverage");
        Map<String, Object> coverage = map(facts, "captureCoverage");
        assertEquals(Set.of("status", "enumerationComplete", "sourceSetComplete", "dependencyClosureComplete", "omissionCount", "reasons"), coverage.keySet());
        for (String field : List.of("status", "enumerationComplete", "sourceSetComplete", "dependencyClosureComplete", "omissionCount")) {
            assertEquals(originalCoverage.get(field), coverage.get(field), field);
        }
        assertEquals("PARTIAL", coverage.get("status"));
        assertEquals(false, coverage.get("dependencyClosureComplete"));
        assertTrue(files.stream().anyMatch(file -> "OMITTED".equals(file.get("state")) && "UNSUPPORTED_FILE_TYPE".equals(file.get("reason"))));
        assertEquals(List.of("DEPENDENCY_CLOSURE_UNPROVEN", "EXCLUDED_SENSITIVE", "UNSUPPORTED_FILE_TYPE"), coverage.get("reasons"));
        String serialized = mapper.writeValueAsString(facts);
        for (String marker : List.of(".env.omitted-marker", "module-marker.ts", "metadata-marker", "confidentialSourceMarker",
                "lib.es5.d.ts", "package.json", "claimDigest", "workspaceIdentity", "envelopeJson", "descriptorJson")) {
            assertFalse(serialized.contains(marker), marker);
        }
    }
}
