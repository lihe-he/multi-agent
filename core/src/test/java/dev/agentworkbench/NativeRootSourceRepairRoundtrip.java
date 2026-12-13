package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import dev.agentworkbench.runtime.SourceObjectStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 流水线设计与实现读取各自的原始源码。审查退回后的修复阶段应取得实现阶段修改和新增的文件。
 */
@ExtendWith(CheckpointFailureEvidence.class)
class NativeRootSourceRepairRoundtrip extends NativeStageInputFixture {
    private static final String BASE = "export const privateBaseValue = 1;\n";
    private static final String IMPLEMENTED = "export const privateImplementationValue = 2;\n";
    private static final String COMPONENT = "export const privateComponent = () => <span />;\n";
    private static final String REPAIRED = "export const privateRepairValue = 3;\n";
    private static final String VERIFY = """
        import assert from 'node:assert/strict';
        import {existsSync, readFileSync} from 'node:fs';
        const source = readFileSync('calculation.ts', 'utf8');
        if (readFileSync('source.txt', 'utf8') === 'base\\n') {
            assert.match(source, /privateBaseValue/);
        } else {
            assert.match(readFileSync('source-view.txt', 'utf8'), /^sha256:[a-f0-9]{64}\\n1\\n$/);
            assert.match(readFileSync('component.tsx', 'utf8'), /privateComponent/);
            if (existsSync('source-repair-view.txt')) {
                assert.match(readFileSync('source-repair-view.txt', 'utf8'), /^sha256:[a-f0-9]{64}\\n2\\n$/);
                assert.match(source, /privateRepairValue/);
            } else {
                assert.match(source, /privateImplementationValue/);
            }
        }
        """;
    @TempDir Path directory;

    @Override
    void prepareProjectFiles() throws Exception {
        Files.writeString(source.resolve("calculation.ts"), BASE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CODEX", "CLAUDE"})
    void pipelineRepairCapturesImplementedSourcesAndKeepsEachStageInputFixed(String cliEngine) throws Exception {
        openRootFixture(directory, VERIFY, true);
        Path executable = launcher(cliEngine, "SOURCE_REPAIR");
        Map<String, Object> route = post("/api/routes", obj("name", "Native pipeline fixture", "engine", cliEngine,
            "executable", executable.toString(), "enabled", true));
        String marker = "native-root-goal-" + UUID.randomUUID();
        Map<String, Object> task = post("/api/tasks", obj("projectId", project.get("id"), "routeId", route.get("id"),
            "mode", "PIPELINE", "title", "Native repair source capture", "goal", "Record the stage views for " + marker,
            "contract", obj("scope", List.of("**"), "commands", List.of("node verify.mjs"), "acceptance", List.of("Verify both views")),
            "budget", obj("maxCalls", 16, "reserveCalls", 5), "collaboration", obj("enabled", false)));
        String taskId = str(task, "id");
        post("/api/tasks/" + taskId + "/approve", obj());
        Map<String, Object> finished = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"), 360);
        assertEquals("LOCAL_PROCESS", engine.workerIdentity().get("deployment"));
        assertEquals(1, finished.get("repairRounds"));
        assertEquals("PASSED", map(finished, "verification").get("status"));
        assertEquals("APPROVED", map(finished, "review").get("status"));
        assertEquals(5, map(finished, "budget").get("usedCalls"));
        assertEquals(5, store.list("modelRequest").size());
        assertTrue(store.list("retrievalDiagnostic").isEmpty());

        List<Map<String, Object>> observations = cliObservations();
        assertEquals(5, observations.size());
        Map<String, Map<String, Object>> stages = new HashMap<>();
        Set<String> snapshots = new HashSet<>();
        Set<String> views = new HashSet<>();
        for (Map<String, Object> observation : observations) {
            Map<String, Object> input = map(observation, "snapshot");
            Map<String, Object> identity = map(input, "identity");
            String kind = str(identity, "kind");
            assertEquals(cliEngine, identity.get("engine"));
            assertFalse(str(observation, "stdin").contains(marker));
            assertStageReceipt(finished, observation, input);
            if ("REVIEW".equals(kind)) {
                assertEquals(Set.of("identity", "prompt"), input.keySet());
                assertNotEquals(finished.get("workspace"), observation.get("workingDirectory"));
                continue;
            }
            assertEquals(Set.of("identity", "prompt", "source"), input.keySet());
            Map<String, Object> facts = map(input, "source");
            assertTrue(snapshots.add(str(facts, "snapshotId")));
            assertTrue(views.add(str(facts, "analysisViewId")));
            assertFalse(str(observation, "stdin").contains(str(facts, "analysisViewId")));
            assertEquals("DESIGN".equals(kind), identity.get("readOnly"));
            if (!"DESIGN".equals(kind)) assertEquals(input, observation.get("stageInputAfterWrite"));
            stages.put(kind, input);
        }
        assertEquals(Set.of("DESIGN", "IMPLEMENT", "REPAIR"), stages.keySet());
        assertEquals(3, snapshots.size());
        Map<String, Object> design = stages.get("DESIGN");
        Map<String, Object> implementation = stages.get("IMPLEMENT");
        Map<String, Object> repair = stages.get("REPAIR");
        assertTrue(str(implementation, "prompt").contains("design-view=" + str(map(design, "source"), "analysisViewId")));
        assertTrue(str(repair, "prompt").contains("native-root-review-blocker"));
        assertEquals(map(design, "identity").get("inputVersion"), map(implementation, "identity").get("inputVersion"));
        assertNotEquals(map(implementation, "identity").get("inputVersion"), map(repair, "identity").get("inputVersion"));
        assertNotEquals(map(repair, "identity").get("inputVersion"), finished.get("version"));
        assertRegisteredSources(design, Map.of("calculation.ts", BASE));
        assertRegisteredSources(implementation, Map.of("calculation.ts", BASE));
        assertRegisteredSources(repair, Map.of("calculation.ts", IMPLEMENTED, "component.tsx", COMPONENT));
        Path work = Path.of(str(finished, "workspace"));
        assertEquals(str(map(implementation, "source"), "analysisViewId") + "\n1\n", Files.readString(work.resolve("source-view.txt")));
        assertEquals(str(map(repair, "source"), "analysisViewId") + "\n2\n", Files.readString(work.resolve("source-repair-view.txt")));
        assertEquals(REPAIRED, Files.readString(work.resolve("calculation.ts")));
        assertEquals(COMPONENT, Files.readString(work.resolve("component.tsx")));
        assertEquals(BASE, Files.readString(source.resolve("calculation.ts")));
        assertFalse(Files.exists(source.resolve("component.tsx")));
        assertTrue(serverFailures.isEmpty(), serverFailures.toString());
        assertRevokedAndNoPublishedToken(taskId);
    }

    private void assertStageReceipt(Map<String, Object> task, Map<String, Object> observation, Map<String, Object> input) {
        String runId = str(map(input, "identity"), "agentRunId");
        Map<String, Object> request = store.list("modelRequest").stream()
            .filter(item -> runId.equals(item.get("agentRunId"))).findFirst().orElseThrow();
        Map<String, Object> evidence = objects(task.get("evidence")).stream()
            .filter(item -> runId.equals(item.get("agentRunId"))).findFirst().orElseThrow();
        String digest = WorkflowDsl.digest(input, mapper);
        assertEquals("CLI_SESSION", request.get("requestKind"));
        assertEquals("SUCCEEDED", request.get("state"));
        assertEquals(true, map(request, "nativeReceipt").get("stageInputConsumed"));
        assertEquals(digest, map(request, "nativeReceipt").get("stageInputDigest"));
        assertEquals(digest, evidence.get("stageInputDigest"));
        assertEquals(digest, registry.identities.get(handleIndex(str(observation, "endpoint"))).get("stageInputDigest"));
    }

    /**
     * 用原操作、快照清单、视图描述和校验过的对象字节核对每份源码，避免误用修复后的现场。
     */
    private void assertRegisteredSources(Map<String, Object> input, Map<String, String> expected) throws Exception {
        Map<String, Object> facts = map(input, "source");
        Map<String, Object> identity = map(input, "identity");
        String snapshotId = str(facts, "snapshotId");
        Map<String, Object> snapshot = store.sourceSnapshot(snapshotId);
        Map<String, Object> binding = store.sourceSnapshotAuthority(snapshotId);
        Map<String, Object> view = store.sourceAnalysisView(str(facts, "analysisViewId"));
        Map<String, Object> run = store.get("agentRun", str(identity, "agentRunId"));
        assertEquals("PREPARED", facts.get("state"));
        assertEquals("PREPARED", snapshot.get("state"));
        assertEquals(expected.size(), facts.get("projectSourceCount"));
        assertEquals(run.get("operationId"), binding.get("operationId"));
        assertEquals(run.get("inputVersion"), identity.get("inputVersion"));
        assertEquals(binding.get("authorityDigest"), facts.get("authorityDigest"));
        assertEquals(snapshot.get("manifestDigest"), facts.get("manifestDigest"));
        assertEquals(snapshotId, view.get("snapshotId"));
        assertEquals("sha256:" + SourceSnapshotMetadata.digest(str(view, "descriptorJson")), facts.get("analysisViewId"));
        Map<String, Object> manifest = mapper.readValue(str(snapshot, "manifestJson"), new TypeReference<>() { });
        Map<String, Object> descriptor = mapper.readValue(str(view, "descriptorJson"), new TypeReference<>() { });
        List<Map<String, Object>> captured = objects(manifest.get("files")).stream()
            .filter(file -> "PROJECT".equals(file.get("namespace")) && "SOURCE".equals(file.get("role")) && "CAPTURED".equals(file.get("state"))).toList();
        assertEquals(expected.size(), captured.size());
        SourceObjectStore storage = new SourceObjectStore(store.directory().toRealPath());
        for (Map<String, Object> file : captured) {
            String name = str(file, "path");
            assertTrue(expected.containsKey(name));
            String digest = SourceSnapshotMetadata.digest(expected.get(name));
            assertEquals(digest, file.get("contentSha256"));
            assertArrayEquals(expected.get(name).getBytes(StandardCharsets.UTF_8), storage.readVerified(snapshotId, digest, num(file, "byteLength", -1)));
            assertTrue(objects(descriptor.get("files")).stream().anyMatch(entry -> name.equals(entry.get("path"))
                && file.get("sourceId").equals(entry.get("sourceId")) && digest.equals(entry.get("sha256"))));
        }
        String serialized = mapper.writeValueAsString(facts);
        for (String marker : List.of("calculation.ts", "component.tsx", "privateBaseValue", "privateImplementationValue", "privateComponent",
                "privateRepairValue", "claimDigest", "descriptorJson", "workspaceIdentity", "envelopeJson")) {
            assertFalse(serialized.contains(marker), marker);
        }
    }
}
