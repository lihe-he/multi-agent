package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.AgentToolSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SourceAnalysisServiceTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void queriesHaveClosedHostDefaultsAndRealWireOperationNames() {
        var builder = new SourceAnalysisRequestBuilder(mapper, null);
        assertEquals(obj("operation", "symbols", "name", "Found", "limit", 100), builder.query(obj("query", obj("name", "Found"))));
        assertEquals(obj("operation", "definition", "path", "src/a.ts", "position", obj("line", 0, "character", 3), "limit", 100), builder.query(obj("query", obj("operation", "definition", "path", "src/a.ts", "position", obj("line", 0, "character", 3)))));
        assertEquals(true, builder.query(obj("query", obj("operation", "references", "path", "src/a.ts", "position", obj("line", 0, "character", 3)))).get("includeDeclaration"));
        assertEquals(false, builder.query(obj("query", obj("operation", "references", "path", "src/a.ts", "position", obj("line", 0, "character", 3), "includeDeclaration", false))).get("includeDeclaration"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"snapshotId", "actor", "options", "runtime", "sha256", "authority", "files", "scope", "workspace", "analysisViewId"})
    void callerCannotSupplyHostIdentity(String field) {
        var builder = new SourceAnalysisRequestBuilder(mapper, null);
        assertThrows(ApiException.class, () -> builder.query(obj("query", obj("name", "x"), field, "forged")));
        assertThrows(ApiException.class, () -> builder.query(obj("query", obj("name", "x", field, "forged"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "unsupported", "limit-zero", "limit-high", "limit-floating", "name-type", "position-extra", "negative-line", "include-type", "symbols-position", "definition-include", "query-string"})
    void invalidQueriesDoNotReachWireConstruction(String mode) {
        Map<String, Object> query = obj("name", "x");
        switch (mode) {
            case "empty" -> query.put("name", "");
            case "unsupported" -> query.put("operation", "rename");
            case "limit-zero" -> query.put("limit", 0);
            case "limit-high" -> query.put("limit", 501);
            case "limit-floating" -> query.put("limit", 2.0);
            case "name-type" -> query.put("name", List.of("x"));
            case "symbols-position" -> query.put("position", obj("line", 0, "character", 0));
            default -> {
                query = obj("operation", mode.equals("definition-include") ? "definition" : "references", "path", "src/a.ts", "position", obj("line", 0, "character", 0));
                if (mode.equals("position-extra")) map(query, "position").put("offset", 0);
                if (mode.equals("negative-line")) map(query, "position").put("line", -1);
                if (mode.equals("include-type") || mode.equals("definition-include")) query.put("includeDeclaration", "true");
            }
        }
        Map<String, Object> arguments = mode.equals("query-string") ? obj("query", "x") : obj("query", query);
        assertThrows(ApiException.class, () -> new SourceAnalysisRequestBuilder(mapper, null).query(arguments));
    }

    @Test
    void missingDependenciesAreDistinctFromAuthorizationAndStorageFailures() throws Exception {
        try (var fixture = new SourceAnalysisServiceFixture(directory)) {
            var service = new SourceAnalysisService(fixture.store, fixture.resolver, fixture.objects, null, null, null, mapper);
            ApiException absent = assertThrows(ApiException.class, () -> service.prepare(fixture.operationId));
            assertEquals(503, absent.status()); assertTrue(SourceAnalysisService.isAvailabilityFailure(absent));
            assertFalse(SourceAnalysisService.isAvailabilityFailure(new ApiException(503, "storage failure")));
            assertEquals(List.of(), fixture.sourceCaptureStates());
            fixture.claimLive.set(false);
            assertFalse(SourceAnalysisService.isAvailabilityFailure(assertThrows(ApiException.class, () -> service.prepare(fixture.operationId))));
            assertThrows(ApiException.class, () -> service.unavailable(fixture.operationId, "MISSING_CONFIGURATION"));
            synchronized (fixture.store) { assertThrows(ApiException.class, () -> service.prepare(fixture.operationId)); }
        }
    }

    @Test
    void explicitUnavailableStillRequiresSuccessfulCurrentOriginalRequestAndFrozenPermissions() throws Exception {
        try (var fixture = new SourceAnalysisServiceFixture(directory)) {
            var service = new SourceAnalysisService(fixture.store, fixture.resolver, fixture.objects, null, null, null, mapper);
            var prepared = service.unavailable(fixture.operationId, "MISSING_CONFIGURATION");
            assertThrows(ApiException.class, () -> prepared.nativeStageInputFacts(fixture.operationId));
            var current = new AtomicReference<>(""); var tools = prepared.wrap(null, current::get, () -> fail("Unavailable tool cannot release capacity or launch"));
            int physical = fixture.physicalCalls.get();
            synchronized (fixture.store) { assertEquals("UNAVAILABLE", prepared.stageInputFacts().get("state")); }
            assertEquals(physical, fixture.physicalCalls.get());
            assertEquals("source_symbols", str(map(tools.definitions().getFirst(), "function"), "name"));
            assertThrows(UnsupportedOperationException.class, () -> tools.permissions().put("capabilities", List.of("write")));
            assertThrows(UnsupportedOperationException.class, () -> ((List<?>) tools.permissions().get("capabilities")).clear());
            assertEquals("REJECTED", tools.invoke("source_symbols", obj("query", obj("name", "x"))).get("state"));
            assertEquals("REJECTED", tools.invoke("source_symbols", obj("query", obj("name", "x")), "unobserved", "tool-1").get("state"));
            String request = fixture.successfulRequest(); current.set(request); fixture.store.agentRunWaiting(fixture.runId, "WAITING_TOOL");
            assertEquals("UNAVAILABLE", tools.invoke("source_symbols", obj("query", obj("name", "x")), request, "tool-1").get("state"));
            Map<String, Object> record = fixture.store.get("modelRequest", request); record.put("requestKind", "CONTEXT_COMPACTION"); fixture.store.put("modelRequest", record);
            assertEquals("REJECTED", tools.invoke("source_symbols", obj("query", obj("name", "x")), request, "tool-1").get("state"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CODEX", "CLAUDE"})
    void defaultNativeModelExposesOnlyTheOriginalUnavailableReceiptAndRejectsApiTools(String engine) throws Exception {
        try (var fixture = new SourceAnalysisServiceFixture(directory, engine, "")) {
            var service = new SourceAnalysisService(fixture.store, fixture.resolver, fixture.objects, null, null, null, mapper);
            ApiException missing = assertThrows(ApiException.class, () -> service.prepare(fixture.operationId));
            assertTrue(SourceAnalysisService.isAvailabilityFailure(missing));
            var prepared = service.unavailable(fixture.operationId, "SOURCE_RUNTIME_NOT_CONFIGURED");
            int physicalCalls = fixture.physicalCalls.get();
            Map<String, Object> facts;
            synchronized (fixture.store) {
                facts = prepared.nativeStageInputFacts(fixture.operationId);
            }
            assertEquals(Set.of("schemaVersion", "state", "reason", "authorityDigest"), facts.keySet());
            assertEquals(2, facts.get("schemaVersion"));
            assertEquals("UNAVAILABLE", facts.get("state"));
            assertEquals("SOURCE_RUNTIME_NOT_CONFIGURED", facts.get("reason"));
            assertTrue(str(facts, "authorityDigest").matches("[a-f0-9]{64}"));
            assertEquals(physicalCalls, fixture.physicalCalls.get());
            assertThrows(ApiException.class, () -> prepared.nativeStageInputFacts("other-operation"));
            assertThrows(ApiException.class, () -> prepared.wrap(null, () -> "request", () -> { }));
            var invalid = service.unavailable(fixture.operationId, "UNTRUSTED_CONFIGURATION");
            assertThrows(ApiException.class, () -> invalid.nativeStageInputFacts(fixture.operationId));
            fixture.claimLive.set(false);
            assertThrows(ApiException.class, () -> prepared.nativeStageInputFacts(fixture.operationId));
            assertTrue(fixture.sourceCaptureStates().isEmpty());
        }
    }

    @Test
    void matchingOldPolicyStillCannotAuthorizeApiSource() throws Exception {
        try (var fixture = new SourceAnalysisServiceFixture(directory)) {
            var service = new SourceAnalysisService(fixture.store, fixture.resolver, fixture.objects, null, null, null, mapper);
            Map<String, Object> task = fixture.store.get("task", "task");
            Map<String, Object> root = fixture.store.get("taskExecution", str(task, "taskExecutionId"));
            Map<String, Object> action = fixture.store.get("dispatchAction", str(task, "dispatchActionId"));
            String oldPolicy = "1.1/0.2.0-alpha.75";
            task.put("policyVersion", oldPolicy);
            root.put("policyVersion", oldPolicy);
            map(action, "authorization").put("policyVersion", oldPolicy);
            fixture.store.put("task", task);
            fixture.store.put("taskExecution", root);
            fixture.store.put("dispatchAction", action);
            ApiException denied = assertThrows(ApiException.class, () -> service.prepare(fixture.operationId));
            assertFalse(SourceAnalysisService.isAvailabilityFailure(denied));
            assertThrows(ApiException.class, () -> service.unavailable(fixture.operationId, "SOURCE_RUNTIME_NOT_CONFIGURED"));
            assertTrue(fixture.sourceCaptureStates().isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"engine", "model", "callUnit", "agentDefinitionTrialId", "permissions", "state"})
    void nativeSourceRequiresOriginalActorAndReadSearchAtEveryConsumption(String field) throws Exception {
        try (var fixture = new SourceAnalysisServiceFixture(directory, "CODEX", "fixed-model")) {
            var service = new SourceAnalysisService(fixture.store, fixture.resolver, fixture.objects, null, null, null, mapper);
            var prepared = service.unavailable(fixture.operationId, "SOURCE_RUNTIME_NOT_CONFIGURED");
            Map<String, Object> run = fixture.store.get("agentRun", fixture.runId);
            switch (field) {
                case "engine" -> run.put("engine", "CLAUDE");
                case "model" -> run.put("model", "");
                case "callUnit" -> run.put("callUnit", "API_REQUEST");
                case "agentDefinitionTrialId" -> run.put("agentDefinitionTrialId", "other-trial");
                case "permissions" -> map(run, "permissions").put("capabilities", List.of("read"));
                case "state" -> run.put("state", "WAITING_TOOL");
                default -> throw new IllegalArgumentException(field);
            }
            fixture.store.put("agentRun", run);
            assertThrows(ApiException.class, () -> prepared.nativeStageInputFacts(fixture.operationId));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"taskId", "agentRunId", "workerLeaseId", "state", "requestKind", "supplier", "missing-tool", "unsafe-tool"})
    void unavailableCannotMaskForgedOrCrossInvocationModelSource(String field) throws Exception {
        try (var fixture = new SourceAnalysisServiceFixture(directory)) {
            var service = new SourceAnalysisService(fixture.store, fixture.resolver, fixture.objects, null, null, null, mapper);
            var prepared = service.unavailable(fixture.operationId, "MISSING_CONFIGURATION");
            String requestId = fixture.successfulRequest(); var current = new AtomicReference<>(requestId);
            String toolCallId = field.equals("missing-tool") ? "" : field.equals("unsafe-tool") ? "tool with spaces" : "tool-original";
            if (field.equals("supplier")) current.set("other-request");
            else if (!Set.of("missing-tool", "unsafe-tool").contains(field)) {
                Map<String, Object> request = fixture.store.get("modelRequest", requestId);
                request.put(field, field.equals("state") ? "DISPATCHING" : field.equals("requestKind") ? "CONTEXT_COMPACTION" : "other-owner"); fixture.store.put("modelRequest", request);
            }
            var tools = prepared.wrap(null, current::get, () -> fail("Rejected source must not release capacity"));
            assertEquals("REJECTED", tools.invoke("source_symbols", obj("query", obj("name", "x")), requestId, toolCallId).get("state"));
        }
    }

    @Test
    void delegateCapabilitiesAndBothNonSourceInvocationFormsAreTransparent() throws Exception {
        try (var fixture = new SourceAnalysisServiceFixture(directory)) {
            var service = new SourceAnalysisService(fixture.store, fixture.resolver, fixture.objects, null, null, null, mapper);
            var delegate = mock(AgentToolSession.class);
            var modelClosed = new AtomicInteger(); var toolClosed = new AtomicInteger();
            when(delegate.definitions()).thenReturn(List.of(obj("type", "function", "function", obj("name", "delegate_agent"))));
            var permissions = obj("capabilities", List.of("read", "delegate")); var inbox = List.of(obj("content", "message"));
            when(delegate.permissions()).thenReturn(permissions); when(delegate.inbox()).thenReturn(inbox);
            when(delegate.acquireModel()).thenReturn(modelClosed::incrementAndGet); when(delegate.acquireTool()).thenReturn(toolClosed::incrementAndGet);
            var arguments = obj("definitionId", "child"); var observation = obj("state", "ACKNOWLEDGED");
            when(delegate.invoke("delegate_agent", arguments)).thenReturn(observation); when(delegate.invoke("delegate_agent", arguments, "request", "tool")).thenReturn(observation);
            var tools = service.unavailable(fixture.operationId, "MISSING_CONFIGURATION").wrap(delegate, () -> "", () -> { });
            assertEquals(2, tools.definitions().size()); assertSame(permissions, tools.permissions()); assertSame(inbox, tools.inbox());
            tools.acquireModel().close(); tools.acquireTool().close(); assertEquals(1, modelClosed.get()); assertEquals(1, toolClosed.get());
            assertSame(observation, tools.invoke("delegate_agent", arguments)); assertSame(observation, tools.invoke("delegate_agent", arguments, "request", "tool"));
            tools.checkCurrent(); verify(delegate).checkCurrent();
        }
    }

    @Test
    void configuredAssetsAreLazyAndAssetFailureIsNotMissingConfiguration() throws Exception {
        try (var fixture = new SourceAnalysisServiceFixture(directory)) {
            Path nonexistent = directory.resolve("missing-asset").toAbsolutePath();
            var configuration = new TypeScriptAnalysisLauncher.Configuration(nonexistent, "a".repeat(64), nonexistent, TypeScriptAnalysisLauncher.WORKER_SHA256, nonexistent,
                TypeScriptAnalysisLauncher.COMPILER_SHA256, nonexistent, TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
            var supervisor = mock(LanguageAnalysisSupervisor.class);
            var service = SourceAnalysisService.fromConfiguration(fixture.store, fixture.resolver, fixture.objects, supervisor, mapper, configuration);
            assertEquals(0, fixture.physicalCalls.get());
            ApiException failure = assertThrows(ApiException.class, () -> service.prepare(fixture.operationId));
            assertFalse(SourceAnalysisService.isAvailabilityFailure(failure));
            assertEquals(List.of("REJECTED"), fixture.sourceCaptureStates());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"relative-library", "relative-node", "wrong-worker-pin", "wrong-library-pin"})
    void explicitConfigurationRejectsRelativePathsAndChangedPinsBeforeLibraryLoading(String variant) throws Exception {
        try (var fixture = new SourceAnalysisServiceFixture(directory)) {
            Path absolute = directory.resolve("unopened-fixed-asset").toAbsolutePath(), relative = Path.of("project-node-modules");
            var configuration = new TypeScriptAnalysisLauncher.Configuration(variant.equals("relative-node") ? relative : absolute, "a".repeat(64), absolute,
                variant.equals("wrong-worker-pin") ? "0".repeat(64) : TypeScriptAnalysisLauncher.WORKER_SHA256, absolute, TypeScriptAnalysisLauncher.COMPILER_SHA256,
                variant.equals("relative-library") ? relative : absolute, variant.equals("wrong-library-pin") ? "0".repeat(64) : TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
            var service = SourceAnalysisService.fromConfiguration(fixture.store, fixture.resolver, fixture.objects, mock(LanguageAnalysisSupervisor.class), mapper, configuration);
            var failure = assertThrows(ApiException.class, () -> service.prepare(fixture.operationId));
            assertFalse(SourceAnalysisService.isAvailabilityFailure(failure)); assertEquals("LANGUAGE_ANALYSIS_UNAVAILABLE: UNTRUSTED_CONFIGURATION", failure.getMessage());
            assertEquals(List.of("REJECTED"), fixture.sourceCaptureStates());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedCaptureIsExplicitlyAbandonedAndOriginalFailureIsPreserved(boolean cancelled) throws Exception {
        try (var fixture = new SourceAnalysisServiceFixture(directory)) {
            var capture = mock(SourceSnapshotCapture.class);
            RuntimeException original = cancelled ? new java.util.concurrent.CancellationException("capture cancelled") : new ApiException(403, "capture revoked");
            when(capture.capture(any(), anyString(), anyString())).thenThrow(original);
            var service = new SourceAnalysisService(fixture.store, fixture.resolver, fixture.objects, capture, mock(LanguageAnalysisSupervisor.class), new TypeScriptAnalysisLauncher(mapper, null), mapper);
            assertSame(original, assertThrows(RuntimeException.class, () -> service.prepare(fixture.operationId)));
            assertEquals(List.of("REJECTED"), fixture.sourceCaptureStates());
        }
    }
}
