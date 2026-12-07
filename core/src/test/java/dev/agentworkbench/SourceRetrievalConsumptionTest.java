package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.runtime.AgentToolSession;
import dev.agentworkbench.runtime.SourceToolMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class SourceRetrievalConsumptionTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    private record Producer(String id, Map<String, Object> message, Map<String, Object> arguments, String toolId) { }

    private final class Fixture implements AutoCloseable {
        final SourceAnalysisServiceFixture host;
        final WorkbenchCatalog catalog;
        final SourceAnalysisService.Prepared prepared;
        final RequestObservation observer;
        final AgentToolSession tools;
        final SourceRetrievalDiagnostics recorder;

        Fixture(boolean selected) throws Exception {
            host = new SourceAnalysisServiceFixture(directory);
            catalog = new WorkbenchCatalog(host.store, host.runtime, new PlanValidator());
            var service = new SourceAnalysisService(host.store, host.resolver, host.objects, null, null, null, json);
            service.configureDiagnostics(catalog);
            prepared = service.unavailable(host.operationId, "MISSING_CONFIGURATION");
            var current = new AtomicReference<RequestObservation>();
            tools = prepared.wrap(null, () -> current.get().lastRequestId(), () -> fail("Unavailable SOURCE cannot launch an analyzer"));
            RequestObservation.SelectionSource selections = selected ? consume -> {
                String excerpt = "本地选材😀";
                synchronized (catalog) { synchronized (host.store) {
                    return consume.apply(List.of(obj("queryId", "fixture-query", "candidateId", "fixture-candidate", "excerpt", excerpt,
                        "excerptDigest", RetrievalLedger.digest(excerpt))));
                } }
            } : null;
            observer = new RequestObservation(host.store, catalog, "task", host.runId, false, () -> false, new AtomicBoolean(),
                () -> host.store.agentRunWaiting(host.runId, "RUNNING"), tools, 0, null,
                ignored -> obj("source", prepared.stageInputFacts()), selections);
            current.set(observer);
            recorder = new SourceRetrievalDiagnostics(host.store, catalog);
        }

        Producer producer(String name, String toolId, String content) throws Exception {
            var arguments = obj("query", obj("name", name));
            var message = assistant(arguments, toolId, content);
            assertTrue(observer.begin(metadata(List.of(obj("role", "system", "content", "rule"), obj("role", "user", "content", "goal")))));
            observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "outputPreview", json.writeValueAsString(message)));
            return new Producer(observer.lastRequestId(), message, arguments, toolId);
        }

        Map<String, Object> invoke(Producer producer) {
            host.store.agentRunWaiting(host.runId, "WAITING_TOOL");
            return tools.invoke("source_symbols", producer.arguments(), producer.id(), producer.toolId());
        }

        Map<String, Object> beginSynthetic(Producer producer) {
            var query = new SourceAnalysisRequestBuilder(json, null).query(producer.arguments());
            return recorder.begin(host.resolver.resolve(host.operationId), null, null, query, producer.arguments(), producer.id(), producer.toolId(),
                () -> prepared.stageInputFacts());
        }

        List<Map<String, Object>> messages(Producer producer, Map<String, Object> envelope) {
            return new ArrayList<>(List.of(obj("role", "system", "content", "rule"), obj("role", "user", "content", "goal"), producer.message(),
                obj("role", "tool", "tool_call_id", producer.toolId(), "content", map(envelope, SourceToolMessage.DELIVERY).get("content"))));
        }

        Map<String, Object> binding(Map<String, Object> envelope, int index) {
            var delivery = map(envelope, SourceToolMessage.DELIVERY);
            return obj("diagnosticId", delivery.get("diagnosticId"), "producerModelRequestId", delivery.get("producerModelRequestId"),
                "toolCallId", delivery.get("toolCallId"), "messageIndex", index);
        }

        int used() { return num(map(host.store.get("task", "task"), "budget"), "usedCalls", -1); }

        @Override public void close() throws Exception { host.close(); }
    }

    private Map<String, Object> assistant(Map<String, Object> arguments, String toolId, String content) throws Exception {
        return obj("role", "assistant", "content", content, "tool_calls", List.of(obj("id", toolId, "type", "function",
            "function", obj("name", "source_symbols", "arguments", json.writeValueAsString(arguments)))));
    }

    private Map<String, Object> metadata(List<Map<String, Object>> messages) throws Exception {
        String input = json.writeValueAsString(obj("model", "fixture", "messages", messages));
        return obj("inputPreview", input, "inputDigest", RetrievalLedger.digest(input), "inputBytes", input.getBytes(StandardCharsets.UTF_8).length,
            "messageCount", messages.size(), "round", 2);
    }

    @Test
    void unavailableQueryHasOneDiagnosticAndCommitDoesNotClaimRemoteReceipt() throws Exception {
        try (var fixture = new Fixture(false)) {
            var producer = fixture.producer("needle", "same-call", "");
            var envelope = fixture.invoke(producer);
            assertEquals("UNAVAILABLE", envelope.get("state"));
            assertEquals(envelope, fixture.invoke(producer));
            assertEquals(1, fixture.used());
            var records = fixture.host.store.retrievalDiagnosticCalls(fixture.host.runId);
            assertEquals(1, records.size());
            var record = records.getFirst();
            assertEquals("COMPLETED", record.get("status")); assertEquals("NOT_EVALUATED", record.get("queryStatus"));
            assertEquals("STATUS_ONLY", record.get("presentation")); assertEquals(List.of("MISSING_CONFIGURATION"), record.get("reasons"));
            var readAuthorization = map(record, "readAuthorization");
            assertEquals(java.util.Set.of("repositoryBindingId", "bindingVersion", "executionNodeId", "nodeVersion", "scope", "scopeDigest"), readAuthorization.keySet());
            var authority = fixture.host.resolver.resolve(fixture.host.operationId);
            for (String field : List.of("repositoryBindingId", "bindingVersion", "executionNodeId", "nodeVersion")) assertEquals(String.valueOf(map(authority.fields(), "references").get(field)), String.valueOf(readAuthorization.get(field)));
            assertEquals(map(authority.fields(), "scope"), readAuthorization.get("scope")); assertEquals(authority.scopeDigest(), readAuthorization.get("scopeDigest"));
            assertFalse(json.writeValueAsString(readAuthorization).contains(fixture.host.workspace.toString()));
            assertEquals(4, objects(map(record, "capabilities").get("items")).size());
            assertTrue(objects(map(record, "capabilities").get("items")).stream().allMatch(c -> "UNAVAILABLE".equals(c.get("state"))));
            var metadata = metadata(fixture.messages(producer, envelope));
            metadata.put("sourceToolBindings", List.of(fixture.binding(envelope, 3)));
            assertTrue(fixture.observer.begin(metadata));
            assertEquals(2, fixture.used());
            var request = fixture.host.store.list("modelRequest").stream().filter(r -> "DISPATCHING".equals(r.get("state"))).findFirst().orElseThrow();
            var consumed = objects(request.get("toolRetrievalContext"));
            assertEquals(1, consumed.size()); assertEquals(record.get("id"), consumed.getFirst().get("diagnosticId"));
            assertEquals(false, consumed.getFirst().get("omitted")); assertEquals(3, consumed.getFirst().get("messageIndex"));
            assertFalse(request.containsKey("sourceToolBindings")); assertFalse(request.containsKey("remoteOutcome"));
            fixture.observer.end(obj("state", "UNKNOWN", "remoteOutcome", "UNKNOWN"));
            assertEquals(consumed, fixture.host.store.get("modelRequest", str(request, "id")).get("toolRetrievalContext"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"content", "assistant-group", "producer", "tool-id", "run", "index", "fractional-index", "authority", "malformed", "duplicate", "unknown"})
    void forgedPositionOrProducerCannotCreateConsumptionOrChargeBudget(String mutation) throws Exception {
        try (var fixture = new Fixture(false)) {
            var producer = fixture.producer("needle", "original-call", "");
            var envelope = fixture.invoke(producer);
            var messages = fixture.messages(producer, envelope);
            var binding = fixture.binding(envelope, 3);
            Object bindings = List.of(binding);
            switch (mutation) {
                case "content" -> messages.get(3).put("content", "{}");
                case "assistant-group" -> messages.get(2).put("content", "different producer");
                case "producer" -> binding.put("producerModelRequestId", "other-request");
                case "tool-id" -> messages.get(3).put("tool_call_id", "another-call");
                case "index" -> binding.put("messageIndex", Integer.MAX_VALUE);
                case "fractional-index" -> binding.put("messageIndex", 3.5);
                case "malformed" -> bindings = List.of("forged");
                case "duplicate" -> bindings = List.of(binding, binding);
                default -> {
                    var row = fixture.host.store.retrievalDiagnosticCalls(fixture.host.runId).getFirst();
                    row.put(mutation.equals("run") ? "agentRunId" : mutation.equals("authority") ? "authorityDigest" : "status",
                        mutation.equals("unknown") ? "UNKNOWN" : "other-identity");
                    fixture.host.store.put("retrievalDiagnostic", row);
                }
            }
            var metadata = metadata(messages); metadata.put("sourceToolBindings", bindings);
            assertThrows(ApiException.class, () -> fixture.observer.begin(metadata));
            assertEquals(1, fixture.used()); assertEquals(1, fixture.host.store.list("modelRequest").size());
        }
    }

    @Test
    void reusedProviderToolIdIsPairedWithItsOwnSuccessfulAssistantGroup() throws Exception {
        try (var fixture = new Fixture(false)) {
            var first = fixture.producer("first", "reused-call", "first producer");
            var firstEnvelope = fixture.invoke(first);
            var second = fixture.producer("second", "reused-call", "second producer");
            var secondEnvelope = fixture.invoke(second);
            var messages = fixture.messages(first, firstEnvelope);
            messages.add(second.message());
            messages.add(obj("role", "tool", "tool_call_id", second.toolId(), "content", map(secondEnvelope, SourceToolMessage.DELIVERY).get("content")));
            var bindings = List.of(fixture.binding(firstEnvelope, 3), fixture.binding(secondEnvelope, 5));
            var source = fixture.prepared.stageInputFacts();
            var facts = SourceRetrievalDiagnostics.bind(fixture.host.store, fixture.catalog, "task", fixture.host.runId,
                str(metadata(messages), "inputPreview"), bindings, 0, source);
            assertEquals(2, facts.size()); assertNotEquals(facts.getFirst().get("diagnosticId"), facts.getLast().get("diagnosticId"));
            var swapped = List.of(fixture.binding(secondEnvelope, 3), fixture.binding(firstEnvelope, 5));
            assertThrows(ApiException.class, () -> SourceRetrievalDiagnostics.bind(fixture.host.store, fixture.catalog, "task", fixture.host.runId,
                str(metadata(messages), "inputPreview"), swapped, 0, source));
        }
    }

    @Test
    void siblingSourceToolsRemainAttributableAfterTheRunEntersWaitingTool() throws Exception {
        try (var fixture = new Fixture(false)) {
            var firstArguments = obj("query", obj("name", "first"));
            var secondArguments = obj("query", obj("name", "second"));
            var firstMessage = assistant(firstArguments, "first-call", "");
            var calls = new ArrayList<>(objects(firstMessage.get("tool_calls")));
            calls.add(objects(assistant(secondArguments, "second-call", "").get("tool_calls")).getFirst());
            firstMessage.put("tool_calls", calls);
            assertTrue(fixture.observer.begin(metadata(List.of(obj("role", "system", "content", "rule"), obj("role", "user", "content", "goal")))));
            fixture.observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "outputPreview", json.writeValueAsString(firstMessage)));
            String producerId = fixture.observer.lastRequestId();
            var first = new Producer(producerId, firstMessage, firstArguments, "first-call");
            var second = new Producer(producerId, firstMessage, secondArguments, "second-call");
            var firstEnvelope = fixture.invoke(first); var secondEnvelope = fixture.invoke(second);
            assertEquals("WAITING_TOOL", fixture.host.store.get("agentRun", fixture.host.runId).get("state"));
            var messages = fixture.messages(first, firstEnvelope);
            messages.add(obj("role", "tool", "tool_call_id", second.toolId(), "content", map(secondEnvelope, SourceToolMessage.DELIVERY).get("content")));
            var metadata = metadata(messages); metadata.put("sourceToolBindings", List.of(fixture.binding(firstEnvelope, 3), fixture.binding(secondEnvelope, 4)));
            assertTrue(fixture.observer.begin(metadata));
            var receipt = fixture.host.store.list("modelRequest").stream().filter(row -> "DISPATCHING".equals(row.get("state"))).findFirst().orElseThrow();
            assertEquals(2, objects(receipt.get("toolRetrievalContext")).size()); assertEquals(2, fixture.used());
            assertEquals(2, fixture.host.store.retrievalDiagnosticCalls(fixture.host.runId).size());
            fixture.observer.end(obj("state", "UNKNOWN", "remoteOutcome", "UNKNOWN"));
        }
    }

    @Test
    void producerProofUsesCompleteMessageAndQueryIsRedactedBeforePersistence() throws Exception {
        try (var fixture = new Fixture(false)) {
            String secret = "fixture-key-\"quoted\\凭据";
            fixture.catalog.saveRoute(obj("id", "secret-route", "name", "secret route", "engine", "API", "model", "fixture", "baseUrl", "http://127.0.0.1:1", "apiKey", secret));
            var producer = fixture.producer(secret, "original-call", "x".repeat(7_000) + secret);
            var request = fixture.host.store.get("modelRequest", producer.id());
            assertEquals(SourceRetrievalDiagnostics.canonicalDigest(producer.message()), request.get("assistantMessageDigest"));
            assertEquals(true, request.get("outputTruncated")); assertTrue(str(request, "outputPreview").length() <= 6_000);
            var envelope = fixture.invoke(producer);
            assertTrue(envelope.containsKey(SourceToolMessage.DELIVERY));
            var row = fixture.host.store.retrievalDiagnosticCalls(fixture.host.runId).getFirst();
            assertEquals(true, row.get("queryRedacted")); assertEquals("[REDACTED]", map(row, "query").get("name"));
            assertFalse(json.writeValueAsString(row).contains(secret));
            assertNotEquals(SourceRetrievalDiagnostics.canonicalDigest(row.get("query")), row.get("queryDigest"));
        }
    }

    @Test
    void candidateProjectionOmitsSymbolTextAndCompilerMessagesWhileContentDigestMatchesDelivery() throws Exception {
        try (var fixture = new Fixture(false)) {
            var producer = fixture.producer("needle", "original-call", "");
            var initial = fixture.beginSynthetic(producer);
            var observation = analysis("SOURCE_NAME_NOT_FOR_DIAGNOSTICS", "COMPILER_MESSAGE_NOT_FOR_DIAGNOSTICS");
            var envelope = fixture.recorder.finish(initial, observation, fixture.host.resolver.resolve(fixture.host.operationId));
            var row = fixture.host.store.retrievalDiagnosticCalls(fixture.host.runId).getFirst();
            String serialized = json.writeValueAsString(row);
            assertFalse(serialized.contains("SOURCE_NAME_NOT_FOR_DIAGNOSTICS")); assertFalse(serialized.contains("COMPILER_MESSAGE_NOT_FOR_DIAGNOSTICS"));
            assertFalse(serialized.contains("containerName")); assertFalse(row.containsKey("content")); assertFalse(row.containsKey("analysis"));
            var candidate = objects(row.get("candidates")).getFirst();
            assertEquals("src/a.ts", candidate.get("path")); assertEquals("DEFINITION", candidate.get("role"));
            assertTrue(str(candidate, "candidateId").matches("[0-9a-f]{64}"));
            String content = str(map(envelope, SourceToolMessage.DELIVERY), "content");
            assertEquals(json.writeValueAsString(observation), content); assertEquals(RetrievalLedger.digest(content), row.get("messageDigest"));
            assertEquals(content.getBytes(StandardCharsets.UTF_8).length, num(row, "messageBytes", -1));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"LIMIT", "CREDENTIAL", "ESCAPED_CREDENTIAL", "UNKNOWN", "CANCELLED"})
    void omissionAndNoMessageArePreservedWithoutClaimingFullResultConsumption(String mode) throws Exception {
        try (var fixture = new Fixture(false)) {
            String secret = mode.equals("ESCAPED_CREDENTIAL") ? "source-\"quoted\\凭据" : "private-source-credential";
            fixture.catalog.saveRoute(obj("id", "secret-route", "name", "secret route", "engine", "API", "model", "fixture", "baseUrl", "http://127.0.0.1:1", "apiKey", secret));
            var producer = fixture.producer("needle", "original-call", "");
            var initial = fixture.beginSynthetic(producer);
            var observation = analysis(mode.equals("LIMIT") ? "z".repeat(512_001) : mode.contains("CREDENTIAL") ? secret : "private-name", "private-diagnostic");
            if (List.of("UNKNOWN", "CANCELLED").contains(mode)) observation.put("state", mode);
            var envelope = fixture.recorder.finish(initial, observation, fixture.host.resolver.resolve(fixture.host.operationId));
            var row = fixture.host.store.retrievalDiagnosticCalls(fixture.host.runId).getFirst();
            assertFalse(json.writeValueAsString(row).contains(secret));
            if (List.of("UNKNOWN", "CANCELLED").contains(mode)) {
                assertEquals("UNKNOWN", row.get("status")); assertEquals("NO_MESSAGE", row.get("presentation"));
                assertFalse(row.containsKey("messageDigest")); assertFalse(envelope.containsKey(SourceToolMessage.DELIVERY));
            } else {
                assertEquals("RESULT_OMITTED", row.get("presentation"));
                String content = str(map(envelope, SourceToolMessage.DELIVERY), "content");
                assertTrue(json.readTree(content).path("analysisOmitted").asBoolean()); assertFalse(json.readTree(content).has("analysis"));
                var metadata = metadata(fixture.messages(producer, envelope)); metadata.put("sourceToolBindings", List.of(fixture.binding(envelope, 3)));
                assertTrue(fixture.observer.begin(metadata));
                var receipt = fixture.host.store.list("modelRequest").stream().filter(r -> "DISPATCHING".equals(r.get("state"))).findFirst().orElseThrow();
                assertEquals(true, objects(receipt.get("toolRetrievalContext")).getFirst().get("omitted"));
                fixture.observer.end(obj("state", "UNKNOWN", "remoteOutcome", "UNKNOWN"));
            }
        }
    }

    @Test
    void noSubsequentRequestAndBudgetDenialDoNotInventConsumption() throws Exception {
        try (var fixture = new Fixture(false)) {
            var producer = fixture.producer("needle", "original-call", "");
            var envelope = fixture.invoke(producer);
            assertTrue(fixture.host.store.list("modelRequest").stream().noneMatch(row -> row.containsKey("toolRetrievalContext")));
            var denied = new RequestObservation(fixture.host.store, fixture.catalog, "task", fixture.host.runId, false, () -> false, new AtomicBoolean(),
                () -> {}, fixture.tools, 1, null, ignored -> obj("source", fixture.prepared.stageInputFacts()));
            var metadata = metadata(fixture.messages(producer, envelope)); metadata.put("sourceToolBindings", List.of(fixture.binding(envelope, 3)));
            assertFalse(denied.begin(metadata)); assertEquals(1, fixture.used());
            assertEquals(1, fixture.host.store.list("modelRequest").size());
        }
    }

    @Test
    void newlyRegisteredEscapedCredentialStopsPreparedMessageBeforeTheNextBudget() throws Exception {
        try (var fixture = new Fixture(false)) {
            String secret = "late-\"quoted\\凭据";
            var producer = fixture.producer("needle", "original-call", "");
            var initial = fixture.beginSynthetic(producer);
            var envelope = fixture.recorder.finish(initial, analysis(secret, "diagnostic"), fixture.host.resolver.resolve(fixture.host.operationId));
            fixture.catalog.saveRoute(obj("id", "late-secret-route", "name", "secret route", "engine", "API", "model", "fixture", "baseUrl", "http://127.0.0.1:1", "apiKey", secret));
            var metadata = metadata(fixture.messages(producer, envelope)); metadata.put("sourceToolBindings", List.of(fixture.binding(envelope, 3)));
            assertThrows(ApiException.class, () -> fixture.observer.begin(metadata));
            assertEquals(1, fixture.used()); assertEquals(1, fixture.host.store.list("modelRequest").size());
        }
    }

    @Test
    void invalidClosedQueryRecordsRejectionWithoutPersistingItsUntrustedFields() throws Exception {
        try (var fixture = new Fixture(false)) {
            var arguments = obj("query", obj("operation", "rename", "untrusted", "DO_NOT_STORE_INVALID_ARGUMENT"));
            var message = assistant(arguments, "invalid-call", "");
            assertTrue(fixture.observer.begin(metadata(List.of(obj("role", "system", "content", "rule"), obj("role", "user", "content", "goal")))));
            fixture.observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "outputPreview", json.writeValueAsString(message)));
            var producer = new Producer(fixture.observer.lastRequestId(), message, arguments, "invalid-call");
            var envelope = fixture.invoke(producer);
            assertEquals("REJECTED", envelope.get("state")); assertTrue(envelope.containsKey(SourceToolMessage.DELIVERY));
            var row = fixture.host.store.retrievalDiagnosticCalls(fixture.host.runId).getFirst();
            assertEquals("FAILED", row.get("status")); assertEquals("NOT_EVALUATED", row.get("queryStatus")); assertEquals(Map.of(), row.get("query"));
            assertFalse(json.writeValueAsString(row).contains("DO_NOT_STORE_INVALID_ARGUMENT")); assertEquals(1, fixture.used());
        }
    }

    @Test
    void missingProducerMessageCannotBeReplacedByWorkerSuppliedProof() throws Exception {
        try (var fixture = new Fixture(false)) {
            assertTrue(fixture.observer.begin(metadata(List.of(obj("role", "system", "content", "rule"), obj("role", "user", "content", "goal")))));
            fixture.observer.end(obj("state", "SUCCEEDED", "remoteOutcome", "RESPONSE_RECEIVED", "outputPreview", "legacy plain receipt", "assistantMessageDigest", "a".repeat(64),
                "toolCallSources", List.of(obj("toolCallId", "forged-call", "toolName", "source_symbols", "argumentsDigest", "b".repeat(64)))));
            var request = fixture.host.store.get("modelRequest", fixture.observer.lastRequestId());
            assertFalse(request.containsKey("assistantMessageDigest")); assertFalse(request.containsKey("toolCallSources"));
            var producer = new Producer(fixture.observer.lastRequestId(), Map.of(), obj("query", obj("name", "needle")), "forged-call");
            assertEquals("REJECTED", fixture.invoke(producer).get("state"));
            assertTrue(fixture.host.store.retrievalDiagnosticCalls(fixture.host.runId).isEmpty()); assertEquals(1, fixture.used());
        }
    }

    @Test
    void failedDiagnosticCommitDeliversNoToolBodyAndLeavesPreparedRecordForRecovery() throws Exception {
        try (var fixture = new Fixture(false)) {
            var producer = fixture.producer("needle", "original-call", "");
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + fixture.host.data.resolve("workbench.sqlite")); var statement = connection.createStatement()) {
                statement.execute("CREATE TRIGGER reject_source_finish BEFORE UPDATE ON entities WHEN NEW.kind='retrievalDiagnostic' BEGIN SELECT RAISE(ABORT,'fixture'); END");
            }
            var result = fixture.invoke(producer);
            assertEquals("UNKNOWN", result.get("state")); assertFalse(result.containsKey(SourceToolMessage.DELIVERY));
            assertFalse(fixture.host.store.healthy());
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + fixture.host.data.resolve("workbench.sqlite")); var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT body FROM entities WHERE kind='retrievalDiagnostic'")) {
                assertTrue(rows.next()); var row = json.readTree(rows.getString(1)); assertEquals("PREPARED", row.path("status").asText());
                assertFalse(row.has("messageDigest")); assertFalse(rows.next());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actualHttpConsumesExactCoreStringWithSelectedMessageIndexShift(boolean selected) throws Exception {
        var requests = new CopyOnWriteArrayList<String>();
        var failures = new CopyOnWriteArrayList<Throwable>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                Map<String, Object> message = requests.size() == 1 ? assistant(obj("query", obj("name", "needle")), "source-call", "") : obj("role", "assistant", "content", "done");
                byte[] body = json.writeValueAsBytes(obj("choices", List.of(obj("finish_reason", requests.size() == 1 ? "tool_calls" : "stop", "message", message))));
                exchange.sendResponseHeaders(200, body.length); exchange.getResponseBody().write(body);
            } catch (Throwable failure) { failures.add(failure); }
        });
        server.start();
        try (var fixture = new Fixture(selected)) {
            var route = obj("engine", "API", "model", "fixture", "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            var result = fixture.host.runtime.run(route, "", fixture.host.workspace.toString(), "goal", true, List.of("src/**"), () -> false, ignored -> {}, fixture.observer);
            assertTrue(failures.isEmpty(), failures.toString()); assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertEquals(2, requests.size()); assertEquals(2, fixture.used());
            var receipt = fixture.host.store.list("modelRequest").stream().filter(row -> row.containsKey("toolRetrievalContext")).findFirst().orElseThrow();
            var context = objects(receipt.get("toolRetrievalContext")).getFirst();
            assertEquals(selected ? 4 : 3, context.get("messageIndex"));
            var message = json.readTree(requests.get(1)).path("messages").get(num(context, "messageIndex", -1));
            assertEquals(RetrievalLedger.digest(message.path("content").textValue()), context.get("messageDigest"));
            assertEquals(RetrievalLedger.digest(requests.get(1)), receipt.get("inputDigest"));
            assertEquals("SUCCEEDED", receipt.get("state")); assertEquals("RESPONSE_RECEIVED", receipt.get("remoteOutcome"));
            assertTrue(requests.stream().noneMatch(wire -> wire.contains(SourceToolMessage.DELIVERY) || wire.contains("sourceToolBindings") || wire.contains("toolRetrievalContext")));
            if (selected) assertTrue(receipt.containsKey("retrievalContext"));
        } finally { server.stop(0); }
    }

    @Test
    void compactionRecordsOriginalToolOnlyInRequestsThatStillContainIt() throws Exception {
        var requests = new CopyOnWriteArrayList<String>();
        var failures = new CopyOnWriteArrayList<Throwable>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var fixture = new Fixture(false)) {
            server.createContext("/", exchange -> {
                try (exchange) {
                    String wire = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    requests.add(wire);
                    Map<String, Object> message;
                    if (requests.size() == 1) message = assistant(obj("query", obj("name", "needle")), "source-call", "z".repeat(1_001_000));
                    else if (!json.readTree(wire).has("tools")) {
                        String source = str(fixture.host.store.list("modelRequest").stream().filter(row -> "SUCCEEDED".equals(row.get("state"))).findFirst().orElseThrow(), "id");
                        var summary = obj("objective", "continue task");
                        for (String field : List.of("requirements", "decisions", "completed", "active", "blocked", "failures", "unknowns", "unresolved", "nextSteps")) summary.put(field, List.of());
                        summary.put("completed", List.of(obj("text", "Observed query status", "sourceRequestIds", List.of(source))));
                        message = obj("role", "assistant", "content", json.writeValueAsString(summary));
                    } else message = obj("role", "assistant", "content", "done");
                    byte[] body = json.writeValueAsBytes(obj("choices", List.of(obj("finish_reason", message.containsKey("tool_calls") ? "tool_calls" : "stop", "message", message))));
                    exchange.sendResponseHeaders(200, body.length); exchange.getResponseBody().write(body);
                } catch (Throwable failure) { failures.add(failure); }
            });
            server.start();
            var route = obj("engine", "API", "model", "fixture", "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            var result = fixture.host.runtime.run(route, "", fixture.host.workspace.toString(), "goal", true, List.of("src/**"), () -> false, ignored -> {}, fixture.observer);
            assertTrue(failures.isEmpty(), failures.toString()); assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertEquals(3, requests.size()); assertEquals(3, fixture.used());
            var receipts = fixture.host.store.list("modelRequest").stream().sorted(java.util.Comparator.comparingInt(row -> num(row, "sequence", -1))).toList();
            assertEquals(List.of("MODEL_RESPONSE", "CONTEXT_COMPACTION", "MODEL_RESPONSE"), receipts.stream().map(row -> row.get("requestKind")).toList());
            assertFalse(receipts.getFirst().containsKey("toolRetrievalContext"));
            assertEquals(1, objects(receipts.get(1).get("toolRetrievalContext")).size());
            assertEquals("APPLIED", map(receipts.get(1), "contextCompaction").get("status"));
            assertFalse(receipts.getLast().containsKey("toolRetrievalContext"));
            assertTrue(requests.get(1).contains("source-call")); assertFalse(requests.getLast().contains("source-call"));
            assertFalse(json.readTree(requests.getLast()).path("messages").toString().contains("z".repeat(100)));
            for (int index = 0; index < receipts.size(); index++) assertEquals(RetrievalLedger.digest(requests.get(index)), receipts.get(index).get("inputDigest"));
        } finally { server.stop(0); }
    }

    private Map<String, Object> analysis(String symbolName, String compilerMessage) {
        var location = obj("sourceId", "source-a", "namespace", "PROJECT", "path", "src/a.ts", "version", "sha256:" + "a".repeat(64),
            "sha256", "a".repeat(64), "range", obj("start", obj("line", 0, "character", 0), "end", obj("line", 0, "character", 1)),
            "start", 0, "length", 1, "kind", "SOURCE");
        return obj("state", "ACKNOWLEDGED", "analysis", obj("status", "PARTIAL", "semanticLevel", "CONFIRMED_BINDING", "emptyMeaning", "NOT_EMPTY",
            "reasons", List.of("SOURCE_SET_INCOMPLETE"), "resultCount", 1, "captureCoverage", obj("status", "PARTIAL"),
            "analyzerCoverage", obj("sourceCount", 1), "coverage", obj("status", "PARTIAL"), "diagnostics", List.of(obj("message", compilerMessage)),
            "groups", List.of(obj("groupId", "tsg:" + "b".repeat(64), "symbolId", "ts:" + "c".repeat(64),
                "definition", obj("name", symbolName, "containerName", "PRIVATE_CONTAINER", "location", location), "references", List.of()))));
    }
}
