package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mockStatic;

class SelectedRequestDispatchTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void unavailableModelClientLeavesLocalWorkUsableAndRequestBudgetUnspent() throws Exception {
        Path data = directory.resolve("client-data");
        Path workspace = Files.createDirectory(directory.resolve("client-workspace"));
        var route = obj("engine", "API", "model", "fixture", "baseUrl", "http://127.0.0.1:1/v1");
        try (var store = new ExecutionStore(json, data.toString()); var clients = mockStatic(HttpClient.class)) {
            clients.when(HttpClient::newBuilder).thenThrow(new UncheckedIOException(new BindException("private address")));
            var runtime = new WorkspaceRuntime(json, data.toString());
            var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            Files.writeString(workspace.resolve("openapi.json"), "{}");
            assertArrayEquals(new byte[] { '{', '}' }, runtime.readIntegrationCompanion(workspace.toString(), "openapi.json", 10));
            clients.verifyNoInteractions();
            store.createTask(obj("id", "task", "projectId", "project", "routeSnapshot", route,
                "budget", obj("maxCalls", 5, "reserveCalls", 1, "usedCalls", 0, "usedDevelopmentCalls", 0, "usedReservedCalls", 0)));
            ApiModelRequestFixture.claim(store, "task");
            var resources = new ResourceManager();
            store.installModelRequestLeases(resources).recover();
            String run = str(store.queueAgentRun("task", obj("id", "analysis", "kind", "INVESTIGATE", "role", "lead"),
                workspace.toString(), "version", false), "id");
            store.beginOperation("task", "analysis", "MODEL", workspace.toString(), run);
            var observer = new RequestObservation(store, catalog, "task", run, false, () -> false, new AtomicBoolean(), () -> {}, null, 0);
            var result = runtime.run(route, "", workspace.toString(), "local task", true, List.of("**"), () -> false, ignored -> {}, observer);
            clients.verify(HttpClient::newBuilder);
            assertEquals("FAILED", result.get("status"));
            assertTrue(str(result, "output").contains("未发送"));
            assertFalse(result.toString().contains("private address"));
            assertEquals(0, num(map(store.get("task", "task"), "budget"), "usedCalls", -1));
            assertTrue(store.list("modelRequest").isEmpty());
            assertTrue(store.list("modelRequestLease").isEmpty());
            assertEquals(0, resources.activeModels());
        }
    }

    @Test
    void actualHttpBytesMatchDurableReceiptAndWithdrawalBetweenToolRoundsStopsBeforeNextBudget() throws Exception {
        var requests = new CopyOnWriteArrayList<String>();
        var active = new AtomicBoolean(true);
        var materializations = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                active.set(false);
                var tool = obj("id", "list-call", "type", "function", "function", obj("name", "list_files", "arguments", "{}"));
                byte[] body = json.writeValueAsBytes(obj("choices", List.of(obj("finish_reason", "tool_calls", "message", obj("role", "assistant", "tool_calls", List.of(tool))))));
                exchange.sendResponseHeaders(200, body.length); exchange.getResponseBody().write(body);
            }
        });
        server.start();
        String requestId;
        var data = directory.resolve("data"); var workspace = Files.createDirectory(directory.resolve("workspace"));
        try (var store = new ExecutionStore(json, data.toString())) {
            var runtime = new WorkspaceRuntime(json, data.toString());
            var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            var route = obj("engine", "API", "model", "local-fixture", "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            store.createTask(obj("id", "task", "projectId", "project", "evidence", List.of(), "routeSnapshot", route,
                "budget", obj("maxCalls", 5, "reserveCalls", 1, "usedCalls", 0, "usedDevelopmentCalls", 0, "usedReservedCalls", 0)));
            ApiModelRequestFixture.claim(store, "task");
            String run = str(store.queueAgentRun("task", obj("id", "analysis", "role", "lead", "kind", "DESIGN"), workspace.toString(), "version", false), "id");
            store.beginOperation("task", "analysis", "MODEL", workspace.toString(), run);
            String excerpt = "尚未发布的资料\n包含引号 \" 及 😀";
            var selected = obj("queryId", "example-query", "candidateId", "candidate", "excerptDigest", RetrievalLedger.digest(excerpt), "excerpt", excerpt);
            var observer = new RequestObservation(store, catalog, "task", run, false, () -> false, new AtomicBoolean(), () -> {}, null, 0, null, null, consume -> {
                materializations.incrementAndGet();
                if (!active.get()) throw new ApiException(409, "原资料已撤回");
                return consume.apply(List.of(selected));
            });
            assertThrows(ApiException.class, () -> observer.begin(Map.of()));
            var result = runtime.run(route, "", workspace.toString(), "original task", true, List.of("**"), () -> false, ignored -> {}, observer);
            assertEquals("WAITING_INPUT", result.get("status"), result.toString());
            assertTrue(str(result, "output").contains("重新检索")); assertTrue(str(result, "output").contains("先取消原任务"));
            assertEquals(1, requests.size()); assertEquals(2, materializations.get());
            assertEquals(1, num(map(store.get("task", "task"), "budget"), "usedCalls", -1));
            var persisted = store.list("modelRequest"); assertEquals(1, persisted.size());
            var receipt = persisted.getFirst(); requestId = str(receipt, "id");
            assertEquals("SUCCEEDED", receipt.get("state")); assertEquals(RetrievalLedger.digest(requests.getFirst()), receipt.get("inputDigest"));
            assertEquals(requests.getFirst().getBytes(StandardCharsets.UTF_8).length, num(receipt, "inputBytes", -1));
            var messages = json.readTree(requests.getFirst()).path("messages");
            Map<String, Object> binding = map(receipt, "retrievalContext");
            String content = messages.get(num(binding, "messageIndex", -1)).path("content").textValue();
            assertEquals(messages.size(), num(receipt, "messageCount", -1)); assertEquals(RetrievalLedger.digest(content), binding.get("messageDigest"));
            assertTrue(content.startsWith(SelectedRequestInput.PREFIX));
            assertEquals(excerpt, json.readTree(content.substring(SelectedRequestInput.PREFIX.length())).get(0).path("excerpt").textValue());
            assertEquals("original task", messages.get(2).path("content").textValue());
            assertEquals("candidate", objects(binding.get("items")).getFirst().get("candidateId"));
            assertFalse(binding.toString().contains(excerpt)); assertEquals("", receipt.get("inputPreview")); assertEquals(true, receipt.get("inputTruncated"));
        } finally { server.stop(0); }
        try (var store = new ExecutionStore(json, data.toString())) {
            assertEquals(RetrievalLedger.digest(requests.getFirst()), store.get("modelRequest", requestId).get("inputDigest"));
        }
    }

    @Test
    void selectionCannotTransmitRegisteredCredentialOrPushFirstRoundPastCompactionThreshold() throws Exception {
        String input = json.writeValueAsString(obj("model", "fixture", "messages", List.of(obj("role", "system", "content", "rule"), obj("role", "user", "content", "goal"))));
        String secret = "fixture-credential";
        var selected = List.of(obj("excerpt", secret, "excerptDigest", RetrievalLedger.digest(secret)));
        assertEquals(409, assertThrows(ApiException.class, () -> SelectedRequestInput.prepare(obj("round", 1, "inputPreview", input), selected, s -> s.replace(secret, "[REDACTED]"))).status());
        String large = input.replace("goal", "a".repeat(999_900));
        assertEquals(413, assertThrows(ApiException.class, () -> SelectedRequestInput.prepare(obj("round", 1, "inputPreview", large), selected, s -> s)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> SelectedRequestInput.prepare(obj("round", 1, "inputPreview", input), List.of(obj("excerpt", secret, "excerptDigest", RetrievalLedger.digest("other"))), s -> s)).status());
    }

    @Test
    void firstRoundAccepts999999WireBytesWithSupplementaryCharactersAndRejectsOneMoreByte() throws Exception {
        String goal = "任务𠮷";
        String excerpt = "资料𠮷";
        String base = json.writeValueAsString(obj("messages", List.of(obj("role", "system", "content", "rule"), obj("role", "user", "content", goal))));
        var selected = List.of(obj("excerpt", excerpt, "excerptDigest", RetrievalLedger.digest(excerpt)));
        var probe = SelectedRequestInput.prepare(obj("round", 1, "inputPreview", base), selected, s -> s);
        var empty = json.readTree(probe.wireInput()).path("messages");
        int wireBytes = json.writeValueAsString(empty).getBytes(StandardCharsets.UTF_8).length;
        int originalBytes = json.writeValueAsString(json.readTree(base).path("messages")).getBytes(StandardCharsets.UTF_8).length;
        assertEquals(wireBytes - originalBytes, probe.addedMessageBytes());
        String below = base.replace(goal, goal + "x".repeat(999_999 - wireBytes));
        var result = SelectedRequestInput.prepare(obj("round", 1, "inputPreview", below), selected, s -> s);
        assertEquals(999_999, json.writeValueAsString(json.readTree(result.wireInput()).path("messages")).getBytes(StandardCharsets.UTF_8).length);
        assertEquals(413, assertThrows(ApiException.class, () -> SelectedRequestInput.prepare(obj("round", 1, "inputPreview", below.replace(goal, goal + "x")), selected, s -> s)).status());
    }

    @Test
    void selectedBytesTriggerCompactionAndTheReceiptHashesTheSourcesActuallySent() throws Exception {
        var received = new CopyOnWriteArrayList<String>();
        var data = directory.resolve("selection-bytes"); var workspace = Files.createDirectory(directory.resolve("workspace"));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var store = new ExecutionStore(json, data.toString())) {
            var runtime = new WorkspaceRuntime(json, data.toString());
            var catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
            var route = obj("engine", "API", "model", "local-fixture", "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            store.createTask(obj("id", "task", "projectId", "project", "routeSnapshot", route,
                "budget", obj("maxCalls", 5, "reserveCalls", 1, "usedCalls", 0, "usedDevelopmentCalls", 0, "usedReservedCalls", 0)));
            ApiModelRequestFixture.claim(store, "task");
            String run = str(store.queueAgentRun("task", obj("id", "analysis", "kind", "INVESTIGATE", "role", "lead"), workspace.toString(), "version", false), "id");
            store.beginOperation("task", "analysis", "MODEL", workspace.toString(), run);
            String excerpt = "界".repeat(270) + "𠮷";
            var items = java.util.stream.IntStream.range(0, 8).mapToObj(i -> obj("candidateId", "candidate-" + i, "excerpt", excerpt, "excerptDigest", RetrievalLedger.digest(excerpt))).toList();
            var readCount = new AtomicInteger();
            var observer = new RequestObservation(store, catalog, "task", run, false, () -> false, new AtomicBoolean(), () -> {}, null, 0, null, null,
                consume -> { readCount.incrementAndGet(); return consume.apply(items); });
            server.createContext("/", exchange -> {
                try (exchange) {
                    String wire = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    received.add(wire);
                    var payload = json.readTree(wire);
                    Map<String, Object> message = obj("role", "assistant", "content", "done");
                    if (received.size() == 1) {
                        var goalMessages = ((com.fasterxml.jackson.databind.node.ArrayNode) payload.path("messages")).deepCopy();
                        goalMessages.remove(1);
                        var tool = obj("id", "list-call", "type", "function", "function", obj("name", "list_files", "arguments", "{}"));
                        message = obj("role", "assistant", "content", "z".repeat(997_000 - json.writeValueAsString(goalMessages).getBytes(StandardCharsets.UTF_8).length), "tool_calls", List.of(tool));
                    } else if (!payload.has("tools")) {
                        String source = str(store.list("modelRequest").stream().filter(r -> "SUCCEEDED".equals(str(r, "state"))).findFirst().orElseThrow(), "id");
                        var summary = obj("objective", "continue task", "requirements", List.of(obj("text", "use approved sources", "sourceRequestIds", List.of(source))));
                        for (String key : List.of("decisions", "completed", "active", "blocked", "failures", "unknowns", "unresolved", "nextSteps")) summary.put(key, List.of());
                        message.put("content", json.writeValueAsString(summary));
                    }
                    var body = json.writeValueAsBytes(obj("choices", List.of(obj("finish_reason", message.containsKey("tool_calls") ? "tool_calls" : "stop", "message", message))));
                    exchange.sendResponseHeaders(200, body.length); exchange.getResponseBody().write(body);
                }
            });
            server.start();
            var result = runtime.run(route, "", workspace.toString(), "initial goal", true, List.of("**"), () -> false, ignored -> {}, observer);
            assertEquals("SUCCEEDED", result.get("status"), result.toString()); assertEquals(3, received.size()); assertEquals(3, readCount.get());
            var receipts = store.list("modelRequest").stream().sorted(java.util.Comparator.comparingInt(r -> num(r, "sequence", -1))).toList();
            assertEquals(List.of("MODEL_RESPONSE", "CONTEXT_COMPACTION", "MODEL_RESPONSE"), receipts.stream().map(r -> r.get("requestKind")).toList());
            for (int i = 0; i < receipts.size(); i++) {
                assertEquals(RetrievalLedger.digest(received.get(i)), receipts.get(i).get("inputDigest"));
                var messages = json.readTree(received.get(i)).path("messages");
                assertEquals(1, java.util.stream.StreamSupport.stream(messages.spliterator(), false).filter(row -> row.path("content").asText().startsWith(SelectedRequestInput.PREFIX)).count());
            }
            var sources = ((com.fasterxml.jackson.databind.node.ArrayNode) json.readTree(received.get(1)).path("messages")).deepCopy();
            sources.remove(sources.size() - 1);
            var facts = map(receipts.get(1), "contextCompaction");
            assertEquals("APPLIED", facts.get("status")); assertEquals("BYTE_LIMIT", facts.get("trigger"));
            assertEquals(sources.size(), num(facts, "sourceMessageCount", -1)); assertEquals(RetrievalLedger.digest(json.writeValueAsString(sources)), facts.get("sourceDigest"));
            assertTrue(json.writeValueAsString(sources).getBytes(StandardCharsets.UTF_8).length >= 1_000_000);
            sources.remove(1); assertTrue(json.writeValueAsString(sources).getBytes(StandardCharsets.UTF_8).length < 1_000_000);
        } finally { server.stop(0); }
    }
}
