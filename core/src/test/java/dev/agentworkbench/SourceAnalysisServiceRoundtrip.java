package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 显式真实固定 worker 往返；模型回执由账本夹具建立，不冒称 Engine HTTP 端到端。
 */
class SourceAnalysisServiceRoundtrip {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void capturedRegisteredViewReachesPinnedWorkerAndKeepsCoverageAndOriginalInvocation() throws Exception {
        try (var fixture = new SourceAnalysisServiceFixture(directory)) {
            Path node = Path.of(System.getProperty("workbench.launcher.test.node")).toRealPath();
            Path compiler = Path.of(System.getProperty("workbench.launcher.test.compiler")).toRealPath();
            Path worker = directory.resolve("pinned-worker.cjs");
            try (var resource = getClass().getResourceAsStream("/symbols/typescript-worker.cjs")) { assertNotNull(resource); Files.write(worker, resource.readAllBytes()); }
            var configuration = new TypeScriptAnalysisLauncher.Configuration(node, sha(Files.readAllBytes(node)), worker.toRealPath(), TypeScriptAnalysisLauncher.WORKER_SHA256,
                compiler, TypeScriptAnalysisLauncher.COMPILER_SHA256, compiler.getParent(), TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
            var resources = new ResourceManager();
            try (var supervisor = new LanguageAnalysisSupervisor(fixture.store, fixture.nodes, new ManagedProcessLedger(fixture.store), resources, mapper)) {
                var service = SourceAnalysisService.fromConfiguration(fixture.store, fixture.resolver, fixture.objects, supervisor, mapper, configuration);
                Path source = fixture.workspace.resolve("src/value.ts"); Files.createDirectories(source.getParent()); Files.writeString(source, "export const capturedValue = 1;\n");
                var prepared = service.prepare(fixture.operationId);
                int physical = fixture.physicalCalls.get(); Map<String, Object> facts;
                synchronized (fixture.store) { facts = prepared.stageInputFacts(); }
                assertEquals(physical, fixture.physicalCalls.get()); assertEquals("PREPARED", facts.get("state"));
                assertFalse(facts.toString().contains(fixture.workspace.toString())); assertFalse(facts.toString().contains("capturedValue"));
                String snapshot = str(facts, "snapshotId"), view = str(facts, "analysisViewId");
                var manifest = mapper.readValue(str(fixture.store.sourceSnapshot(snapshot), "manifestJson"), new TypeReference<Map<String, Object>>() { });
                assertEquals(96, objects(manifest.get("files")).size());
                Files.writeString(source, "export const changedLiveValue = 2;\n");
                String request = fixture.successfulRequest(); var currentRequest = new AtomicReference<>(request); var releases = new AtomicInteger();
                fixture.store.agentRunWaiting(fixture.runId, "WAITING_TOOL");
                var tools = prepared.wrap(null, currentRequest::get, () -> { assertFalse(Thread.holdsLock(fixture.store)); releases.incrementAndGet(); });
                var query = obj("query", obj("name", "capturedValue"));
                Map<String, Object> result = tools.invoke("source_symbols", query, request, "tool-original");
                assertEquals("ACKNOWLEDGED", result.get("state"), result.toString());
                Map<String, Object> analysis = map(result, "analysis"), supervisorReceipt = map(result, "supervisor");
                assertEquals("PARTIAL", analysis.get("status")); assertEquals("RESPONSE_RECEIVED", supervisorReceipt.get("outcome"));
                assertEquals("STOP_CONFIRMED_OBSERVED", supervisorReceipt.get("cleanup"));
                assertEquals(view, analysis.get("analysisViewId")); assertEquals(snapshot, analysis.get("snapshotId"));
                assertTrue(num(analysis, "resultCount", 0) > 0); assertTrue(analysis.containsKey("captureCoverage") && analysis.containsKey("analyzerCoverage") && analysis.containsKey("coverage"));
                assertEquals(false, map(analysis, "coverage").get("dependencyClosureComplete"));
                assertEquals(manifest.get("coverage"), analysis.get("captureCoverage")); assertEquals(1, releases.get());
                List<Map<String, Object>> sessions = fixture.store.list("processSession").stream().filter(session -> "LANGUAGE_ANALYSIS".equals(session.get("type"))).toList();
                assertEquals(1, sessions.size());
                Map<String, Object> host = map(map(sessions.getFirst(), "analysisIdentity"), "hostSource");
                assertEquals(fixture.operationId, host.get("operationId")); assertEquals(fixture.runId, host.get("agentRunId")); assertEquals(request, host.get("modelRequestId")); assertEquals("tool-original", host.get("toolCallId")); assertEquals(view, host.get("analysisViewId"));
                assertEquals(result, tools.invoke("source_symbols", query, request, "tool-original")); assertEquals(1, releases.get());
                assertEquals("REJECTED", tools.invoke("source_symbols", obj("query", obj("name", "changedLiveValue")), request, "tool-original").get("state"));
                String next = fixture.successfulRequest(); currentRequest.set(next);
                assertEquals("REJECTED", tools.invoke("source_symbols", query, next, "tool-original").get("state")); assertEquals(1, releases.get());
                fixture.store.put("processSession", obj("id", "prior-source-invocation", "type", "LANGUAGE_ANALYSIS", "state", "CLOSED", "analysisIdentity", obj("hostSource", obj("operationId", fixture.operationId, "toolCallId", "persisted-original"))));
                assertEquals("REJECTED", tools.invoke("source_symbols", query, next, "persisted-original").get("state")); assertEquals(1, releases.get());
                fixture.claimLive.set(false);
                assertEquals("REJECTED", tools.invoke("source_symbols", query, next, "after-revocation").get("state")); assertEquals(1, releases.get());
                fixture.claimLive.set(true);
                Map<String, Object> sourceFile = objects(manifest.get("files")).stream().filter(file -> "PROJECT".equals(file.get("namespace"))).findFirst().orElseThrow();
                Files.writeString(fixture.data.resolve("source-snapshots").resolve(snapshot).resolve("objects").resolve(str(sourceFile, "contentSha256")), "corrupt");
                assertNotEquals("ACKNOWLEDGED", tools.invoke("source_symbols", query, next, "after-corruption").get("state")); assertEquals(1, releases.get());
                assertEquals(1, fixture.store.list("processSession").stream().filter(session -> session.containsKey("pid") && "LANGUAGE_ANALYSIS".equals(session.get("type"))).count());
                assertEquals(0, resources.snapshot().getOrDefault("process", 0));
                System.out.println("Actual SOURCE service pinned worker pid=" + sessions.getFirst().get("pid") + ", state=" + sessions.getFirst().get("state") + ", status=" + analysis.get("status"));
            }
        }
    }

    private static String sha(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
}
