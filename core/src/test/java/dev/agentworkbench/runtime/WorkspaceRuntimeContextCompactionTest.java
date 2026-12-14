package dev.agentworkbench.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceRuntimeContextCompactionTest {
    private final ObjectMapper json = new ObjectMapper();

    @TempDir
    Path temporary;

    @Test
    void compactsAfterNinetyNineCompletedToolTurnsAndAgainAfterTheNextNinetyNine() throws Exception {
        Path workspace = Files.createDirectories(temporary.resolve("workspace"));
        AtomicInteger normalResponses = new AtomicInteger();
        AtomicInteger compactionResponses = new AtomicInteger();
        List<Map<String, Object>> compactionInputs = new CopyOnWriteArrayList<>();
        List<Throwable> serverErrors = new CopyOnWriteArrayList<>();
        HttpServer server = fixtureServer(normalResponses, compactionResponses, compactionInputs, serverErrors, false);
        server.start();
        try {
            ObservedCalls observed = new ObservedCalls();
            Map<String, Object> result = runtime().run(route(server), "fixture-key", workspace.toString(), "Continue the local task", true,
                List.of("**"), () -> false, ignored -> {}, observed);

            assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertEquals(199, normalResponses.get());
            assertEquals(2, compactionResponses.get());
            assertTrue(serverErrors.isEmpty(), serverErrors.toString());
            assertEquals(201, observed.inputs.size());
            assertEquals(201, observed.outputs.size());
            assertEquals(201, ((Map<?, ?>) result.get("usage")).get("modelRequests"));
            assertEquals(List.of(99, 198), compactionInputs.stream().map(input -> ((Number) input.get("normalResponsesBeforeCompaction")).intValue()).toList());

            List<Map<String, Object>> compactionRequests = observed.inputs.stream()
                .filter(input -> "CONTEXT_COMPACTION".equals(input.get("requestKind"))).toList();
            assertEquals(2, compactionRequests.size());
            assertEquals(List.of(99, 198), compactionRequests.stream()
                .map(input -> ((Number) ((Map<?, ?>) input.get("contextCompaction")).get("turnEnd")).intValue()).toList());
            for (int index = 0; index < compactionRequests.size(); index++) {
                Map<String, Object> input = compactionRequests.get(index);
                assertEquals("TURN_LIMIT", ((Map<?, ?>) input.get("contextCompaction")).get("trigger"));
                assertEquals(index == 0 ? 99 : 198, ((List<?>) ((Map<?, ?>) input.get("contextCompaction")).get("sourceRequestIds")).size());
            }
            assertEquals(List.of("APPLIED", "APPLIED"), observed.compactions.stream().map(record -> record.state()).toList());
            assertEquals(List.of("request-100", "request-200"), observed.compactions.stream().map(record -> record.requestId()).toList());

            Map<String, Object> firstCompactionPayload = compactionInputs.getFirst();
            List<Map<String, Object>> firstMessages = messages(firstCompactionPayload);
            Map<String, Object> instruction = firstMessages.getLast();
            Map<String, Object> receipt = firstMessages.get(firstMessages.size() - 2);
            Map<String, Object> toolCall = firstMessages.get(firstMessages.size() - 3);
            assertEquals("user", instruction.get("role"));
            assertTrue(instruction.get("content").toString().startsWith("请将当前 AgentRun 对话"));
            assertEquals("tool", receipt.get("role"));
            assertEquals("list-call-99", receipt.get("tool_call_id"));
            assertEquals("assistant", toolCall.get("role"));
            assertEquals(99, firstMessages.stream().filter(message -> "tool".equals(message.get("role"))).count());
            assertFalse(observed.inputs.subList(0, 99).stream().anyMatch(input -> input.containsKey("requestKind")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void invalidSummaryFailsAfterTheNinetyNinthToolTurnWithoutAnotherOrdinaryRequest() throws Exception {
        Path workspace = Files.createDirectories(temporary.resolve("invalid-summary-workspace"));
        AtomicInteger normalResponses = new AtomicInteger();
        AtomicInteger compactionResponses = new AtomicInteger();
        List<Map<String, Object>> compactionInputs = new CopyOnWriteArrayList<>();
        List<Throwable> serverErrors = new CopyOnWriteArrayList<>();
        HttpServer server = fixtureServer(normalResponses, compactionResponses, compactionInputs, serverErrors, true);
        server.start();
        try {
            ObservedCalls observed = new ObservedCalls();
            Map<String, Object> result = runtime().run(route(server), "fixture-key", workspace.toString(), "Continue the local task", true,
                List.of("**"), () -> false, ignored -> {}, observed);

            assertEquals("FAILED", result.get("status"), result.toString());
            assertTrue(result.get("output").toString().contains("上下文压缩失败"));
            assertEquals(99, normalResponses.get());
            assertEquals(1, compactionResponses.get());
            assertTrue(serverErrors.isEmpty(), serverErrors.toString());
            assertEquals(100, observed.inputs.size());
            assertEquals(100, observed.outputs.size());
            assertEquals(100, ((Map<?, ?>) result.get("usage")).get("modelRequests"));
            assertEquals("CONTEXT_COMPACTION", observed.inputs.getLast().get("requestKind"));
            assertEquals("FAILED", observed.compactions.getFirst().state());
            assertEquals("request-100", observed.compactions.getFirst().requestId());
            assertTrue(observed.compactions.getFirst().details().get("reason").toString().contains("压缩摘要验证或应用失败"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void missingAndNonAssistantRolesFailProtocolValidationWithoutSuccessfulEvidence() throws Exception {
        List<Map<String, Object>> malformedMessages = List.of(Map.of("content", "Missing role"), Map.of("role", "user", "content", "Wrong role"));
        for (int index = 0; index < malformedMessages.size(); index++) {
            Path workspace = Files.createDirectories(temporary.resolve("invalid-role-workspace-" + index));
            AtomicInteger requests = new AtomicInteger();
            List<Throwable> serverErrors = new CopyOnWriteArrayList<>();
            Map<String, Object> responseMessage = malformedMessages.get(index);
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try {
                    exchange.getRequestBody().readAllBytes();
                    requests.incrementAndGet();
                    byte[] body = json.writeValueAsBytes(Map.of("id", "invalid-role-response", "model", "fixture-model",
                        "choices", List.of(Map.of("message", responseMessage, "finish_reason", "stop")),
                        "usage", Map.of("prompt_tokens", 1, "completion_tokens", 1)));
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } catch (Throwable error) {
                    serverErrors.add(error);
                } finally {
                    exchange.close();
                }
            });
            server.start();
            try {
                ObservedCalls observed = new ObservedCalls();
                Map<String, Object> result = runtime().run(route(server), "fixture-key", workspace.toString(), "Continue the local task", true,
                    List.of("**"), () -> false, ignored -> {}, observed);

                assertEquals("FAILED", result.get("status"), result.toString());
                assertEquals(1, requests.get());
                assertTrue(serverErrors.isEmpty(), serverErrors.toString());
                assertEquals(1, observed.inputs.size());
                assertEquals(1, observed.outputs.size());
                assertEquals("FAILED", observed.outputs.getFirst().get("state"));
                assertEquals("INVALID_RESPONSE", observed.outputs.getFirst().get("errorType"));
                assertTrue(observed.lastRequestId().isBlank());
                assertTrue(observed.compactions.isEmpty());
                assertEquals(1, ((Map<?, ?>) result.get("usage")).get("modelRequests"));
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void cancellationAtCompactionBeginStopsWithoutDispatchingAnotherHttpRequest() throws Exception {
        Path workspace = Files.createDirectories(temporary.resolve("cancel-compaction-workspace"));
        AtomicInteger normalResponses = new AtomicInteger();
        AtomicInteger compactionResponses = new AtomicInteger();
        AtomicBoolean cancelled = new AtomicBoolean();
        List<Map<String, Object>> compactionInputs = new CopyOnWriteArrayList<>();
        List<Throwable> serverErrors = new CopyOnWriteArrayList<>();
        HttpServer server = fixtureServer(normalResponses, compactionResponses, compactionInputs, serverErrors, false);
        server.start();
        try {
            ObservedCalls observed = new ObservedCalls(metadata -> {
                if (!"CONTEXT_COMPACTION".equals(metadata.get("requestKind"))) return true;
                cancelled.set(true);
                return false;
            });
            Map<String, Object> result = runtime().run(route(server), "fixture-key", workspace.toString(), "Continue the local task", true,
                List.of("**"), cancelled::get, ignored -> {}, observed);

            assertEquals("CANCELLED", result.get("status"), result.toString());
            assertTrue(cancelled.get());
            assertEquals(99, normalResponses.get());
            assertEquals(0, compactionResponses.get());
            assertTrue(compactionInputs.isEmpty());
            assertTrue(serverErrors.isEmpty(), serverErrors.toString());
            assertEquals(100, observed.beginAttempts.size());
            assertEquals("CONTEXT_COMPACTION", observed.beginAttempts.getLast().get("requestKind"));
            assertEquals(99, observed.inputs.size());
            assertEquals(99, observed.outputs.size());
            assertTrue(observed.compactions.isEmpty());
            assertEquals(99, ((Map<?, ?>) result.get("usage")).get("modelRequests"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void disconnectedCompactionRemainsUnknownWithoutAnotherOrdinaryRequest() throws Exception {
        Path workspace = Files.createDirectories(temporary.resolve("unknown-compaction-workspace"));
        AtomicInteger normalResponses = new AtomicInteger();
        AtomicInteger compactionResponses = new AtomicInteger();
        List<Map<String, Object>> compactionInputs = new CopyOnWriteArrayList<>();
        List<Throwable> serverErrors = new CopyOnWriteArrayList<>();
        HttpServer server = fixtureServer(normalResponses, compactionResponses, compactionInputs, serverErrors, false, true);
        server.start();
        try {
            ObservedCalls observed = new ObservedCalls();
            Map<String, Object> result = runtime().run(route(server), "fixture-key", workspace.toString(), "Continue the local task", true,
                List.of("**"), () -> false, ignored -> {}, observed);

            assertEquals("UNKNOWN", result.get("status"), result.toString());
            assertEquals(99, normalResponses.get());
            assertEquals(1, compactionResponses.get());
            assertEquals(1, compactionInputs.size());
            assertTrue(serverErrors.isEmpty(), serverErrors.toString());
            assertEquals(100, observed.inputs.size());
            assertEquals(100, observed.outputs.size());
            assertEquals("CONTEXT_COMPACTION", observed.inputs.getLast().get("requestKind"));
            assertEquals("UNKNOWN", observed.outputs.getLast().get("state"));
            assertEquals("UNKNOWN", observed.outputs.getLast().get("remoteOutcome"));
            assertTrue(observed.compactions.isEmpty());
            assertEquals(100, ((Map<?, ?>) result.get("usage")).get("modelRequests"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void exhaustedCompactionBudgetStopsWithoutDispatchingAnotherHttpRequest() throws Exception {
        Path workspace = Files.createDirectories(temporary.resolve("budget-compaction-workspace"));
        AtomicInteger normalResponses = new AtomicInteger();
        AtomicInteger compactionResponses = new AtomicInteger();
        List<Map<String, Object>> compactionInputs = new CopyOnWriteArrayList<>();
        List<Throwable> serverErrors = new CopyOnWriteArrayList<>();
        HttpServer server = fixtureServer(normalResponses, compactionResponses, compactionInputs, serverErrors, false);
        server.start();
        try {
            ObservedCalls observed = new ObservedCalls(metadata -> !"CONTEXT_COMPACTION".equals(metadata.get("requestKind")));
            Map<String, Object> result = runtime().run(route(server), "fixture-key", workspace.toString(), "Continue the local task", true,
                List.of("**"), () -> false, ignored -> {}, observed);

            assertEquals("FAILED", result.get("status"), result.toString());
            assertTrue(result.get("output").toString().contains("额度不足"));
            assertEquals(99, normalResponses.get());
            assertEquals(0, compactionResponses.get());
            assertTrue(compactionInputs.isEmpty());
            assertTrue(serverErrors.isEmpty(), serverErrors.toString());
            assertEquals(100, observed.beginAttempts.size());
            assertEquals("CONTEXT_COMPACTION", observed.beginAttempts.getLast().get("requestKind"));
            assertEquals(99, observed.inputs.size());
            assertEquals(99, observed.outputs.size());
            assertTrue(observed.compactions.isEmpty());
            assertEquals(99, ((Map<?, ?>) result.get("usage")).get("modelRequests"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void escapedReadFileAtByteLimitReachesTheModelIntactBeforeCompaction() throws Exception {
        Path workspace = Files.createDirectories(temporary.resolve("escaped-read-workspace"));
        String content = "\"".repeat(255_994) + "TAIL42";
        Files.writeString(workspace.resolve("review.txt"), content);
        Map<String, Object> read = Map.of("id", "read-review", "type", "function", "function",
            Map.of("name", "read_file", "arguments", "{\"path\":\"review.txt\"}"));
        List<Map<String, Object>> httpInputs = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                httpInputs.add(json.readValue(exchange.getRequestBody(), new TypeReference<>() { }));
                Map<String, Object> message = switch (httpInputs.size()) {
                    case 1 -> Map.of("role", "assistant", "tool_calls", List.of(read));
                    case 2 -> Map.of("role", "assistant", "content", json.writeValueAsString(validSummary("request-1")));
                    default -> Map.of("role", "assistant", "content", "Task completed");
                };
                byte[] body = json.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", message))));
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            ObservedCalls observed = new ObservedCalls();
            Map<String, Object> result = runtime().run(route(server), "fixture-key", workspace.toString(), "Review the complete file", true,
                List.of("**"), () -> false, ignored -> {}, observed);
            assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertEquals("CONTEXT_COMPACTION", observed.inputs.get(1).get("requestKind"));
            Map<String, Object> tool = messages(httpInputs.get(1)).get(3);
            assertEquals("read-review", tool.get("tool_call_id"));
            String receipt = tool.get("content").toString();
            assertTrue(receipt.contains("TAIL42"), "JSON escaping must not truncate the end of a confirmed read");
            assertEquals(content, json.readTree(receipt).path("content").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void inboxCrossingSoftLimitCompactsBeforeTheNextOrdinaryRequestAndPreservesPendingMessages() throws Exception {
        Path workspace = Files.createDirectories(temporary.resolve("inbox-byte-limit-workspace"));
        String oldResponseContent = "old-large-turn-" + "x".repeat(900_000);
        String pendingInboxContent = "pending-inbox-" + "p".repeat(150_000);
        AtomicInteger inboxReads = new AtomicInteger();
        AgentToolSession session = new AgentToolSession() {
            @Override public List<Map<String, Object>> definitions() { return List.of(); }
            @Override public AutoCloseable acquireModel() { return () -> {}; }
            @Override public Map<String, Object> invoke(String alias, Map<String, Object> arguments) { throw new AssertionError("No delegated alias is configured"); }
            @Override public Map<String, Object> permissions() { return Map.of("capabilities", List.of("read"), "readScopeLayers", List.of(List.of("**"))); }
            @Override public List<Map<String, Object>> inbox() {
                return inboxReads.incrementAndGet() == 2 ? List.of(Map.of("id", "pending-message-1", "content", pendingInboxContent)) : List.of();
            }
        };
        List<Map<String, Object>> httpInputs = new CopyOnWriteArrayList<>();
        List<String> httpOrder = new CopyOnWriteArrayList<>();
        List<Throwable> serverErrors = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Map<String, Object> incoming = json.readValue(exchange.getRequestBody(), new TypeReference<>() { });
                httpInputs.add(incoming);
                List<Map<String, Object>> incomingMessages = messages(incoming);
                boolean compaction = incomingMessages.getLast().get("content") instanceof String content && content.startsWith("请将当前 AgentRun 对话");
                httpOrder.add(compaction ? "CONTEXT_COMPACTION" : "MODEL_RESPONSE");
                Map<String, Object> responseMessage;
                if (httpInputs.size() == 1) {
                    responseMessage = new LinkedHashMap<>(toolResponse(1));
                    responseMessage.put("content", oldResponseContent);
                } else if (compaction) {
                    responseMessage = Map.of("role", "assistant", "content", json.writeValueAsString(validSummary("request-1")));
                } else {
                    responseMessage = Map.of("role", "assistant", "content", "Task completed");
                }
                byte[] body = json.writeValueAsBytes(Map.of("id", "inbox-response-" + httpInputs.size(), "model", "fixture-model",
                    "choices", List.of(Map.of("message", responseMessage, "finish_reason", httpInputs.size() == 1 ? "tool_calls" : "stop")),
                    "usage", Map.of("prompt_tokens", 1, "completion_tokens", 1)));
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (Throwable error) {
                serverErrors.add(error);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            ObservedCalls observed = new ObservedCalls(session);
            Map<String, Object> result = runtime().run(route(server), "fixture-key", workspace.toString(), "Continue the local task", true,
                List.of("**"), () -> false, ignored -> {}, observed);

            assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertTrue(serverErrors.isEmpty(), serverErrors.toString());
            assertEquals(List.of("MODEL_RESPONSE", "CONTEXT_COMPACTION", "MODEL_RESPONSE"), httpOrder);
            assertEquals(3, httpInputs.size());
            assertTrue(httpInputs.getFirst().containsKey("tools"));
            assertFalse(httpInputs.get(1).containsKey("tools"));
            assertTrue(httpInputs.get(2).containsKey("tools"));
            assertEquals(2, inboxReads.get());
            assertEquals(3, observed.inputs.size());
            assertEquals(3, observed.outputs.size());
            Map<?, ?> compaction = (Map<?, ?>) observed.inputs.get(1).get("contextCompaction");
            assertEquals("CONTEXT_COMPACTION", observed.inputs.get(1).get("requestKind"));
            assertEquals("BYTE_LIMIT", compaction.get("trigger"));
            assertEquals(List.of("request-1"), compaction.get("sourceRequestIds"));
            assertEquals(1, compaction.get("turnStart"));
            assertEquals(1, compaction.get("turnEnd"));
            assertEquals(1, compaction.get("turnsSincePrevious"));
            assertEquals(1, observed.compactions.size());
            CompactionRecord applied = observed.compactions.getFirst();
            assertEquals("request-2", applied.requestId());
            assertEquals("APPLIED", applied.state());
            assertEquals(0, applied.details().get("retainedTurns"));
            Map<String, Object> summary = json.readValue(applied.details().get("summary").toString(), new TypeReference<>() { });
            assertEquals(List.of("request-1"), ((Map<?, ?>) ((List<?>) summary.get("requirements")).getFirst()).get("sourceRequestIds"));
            List<Map<String, Object>> compactionMessages = messages(httpInputs.get(1));
            assertEquals("tool", compactionMessages.get(3).get("role"));
            assertEquals("list-call-1", compactionMessages.get(3).get("tool_call_id"));
            Map<String, Object> pendingMessage = compactionMessages.get(compactionMessages.size() - 2);
            assertEquals("user", pendingMessage.get("role"));
            assertTrue(pendingMessage.get("content").toString().contains(pendingInboxContent));
            assertTrue(ContextCompaction.messageBytes(json, compactionMessages.subList(0, compactionMessages.size() - 2)) < ContextCompaction.SOFT_LIMIT_BYTES);
            assertTrue(ContextCompaction.messageBytes(json, compactionMessages) >= ContextCompaction.SOFT_LIMIT_BYTES);
            List<Map<String, Object>> projected = messages(httpInputs.get(2));
            assertEquals(messages(httpInputs.getFirst()).getFirst(), projected.getFirst());
            assertEquals(messages(httpInputs.getFirst()).get(1), projected.get(1));
            assertEquals(pendingMessage, projected.getLast());
            assertFalse(projected.stream().anyMatch(message -> oldResponseContent.equals(message.get("content"))));
            assertFalse(projected.stream().anyMatch(message -> "tool".equals(message.get("role"))));
            assertEquals(4, projected.size());
            assertEquals(List.of("system", "user", "assistant", "user"), projected.stream().map(message -> message.get("role")).toList());
            assertTrue(projected.get(2).get("content").toString().startsWith(ContextCompaction.CHECKPOINT_PREFIX));
            assertTrue(ContextCompaction.messageBytes(json, projected) <= ContextCompaction.SOFT_LIMIT_BYTES);
            assertEquals(3, ((Map<?, ?>) result.get("usage")).get("modelRequests"));
            assertEquals(3L, ((Map<?, ?>) result.get("usage")).get("inputTokens"));
            assertEquals(3L, ((Map<?, ?>) result.get("usage")).get("outputTokens"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void oversizedInitialGoalWithoutSuccessfulSourcesFailsBeforeAnyRequest() throws Exception {
        Path workspace = Files.createDirectories(temporary.resolve("oversized-goal-workspace"));
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                requests.incrementAndGet();
                exchange.sendResponseHeaders(500, -1);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            ObservedCalls observed = new ObservedCalls();
            Map<String, Object> result = runtime().run(route(server), "fixture-key", workspace.toString(), "x".repeat(1_000_001), true,
                List.of("**"), () -> false, ignored -> {}, observed);

            assertEquals("FAILED", result.get("status"), result.toString());
            assertTrue(result.get("output").toString().contains("尚无可验证的成功模型请求来源"));
            assertEquals(0, requests.get());
            assertTrue(observed.beginAttempts.isEmpty());
            assertTrue(observed.inputs.isEmpty());
            assertTrue(observed.outputs.isEmpty());
            assertTrue(observed.compactions.isEmpty());
            assertEquals(0, ((Map<?, ?>) result.get("usage")).get("modelRequests"));
        } finally {
            server.stop(0);
        }
    }

    private HttpServer fixtureServer(AtomicInteger normalResponses, AtomicInteger compactionResponses,
                                     List<Map<String, Object>> compactionInputs, List<Throwable> errors, boolean invalidSummary) throws Exception {
        return fixtureServer(normalResponses, compactionResponses, compactionInputs, errors, invalidSummary, false);
    }

    private HttpServer fixtureServer(AtomicInteger normalResponses, AtomicInteger compactionResponses,
                                     List<Map<String, Object>> compactionInputs, List<Throwable> errors, boolean invalidSummary,
                                     boolean disconnectCompaction) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Map<String, Object> incoming = json.readValue(exchange.getRequestBody(), new TypeReference<>() { });
                List<Map<String, Object>> messages = messages(incoming);
                boolean compaction = messages.getLast().get("content") instanceof String content && content.startsWith("请将当前 AgentRun 对话");
                Map<String, Object> responseMessage;
                int index;
                if (compaction) {
                    index = compactionResponses.incrementAndGet();
                    Map<String, Object> recorded = new LinkedHashMap<>(incoming);
                    recorded.put("normalResponsesBeforeCompaction", normalResponses.get());
                    compactionInputs.add(recorded);
                    if (disconnectCompaction) return;
                    String content = invalidSummary ? "not a structured summary" : json.writeValueAsString(validSummary("request-" + normalResponses.get()));
                    responseMessage = Map.of("role", "assistant", "content", content);
                } else {
                    index = normalResponses.incrementAndGet();
                    responseMessage = index <= 198 ? toolResponse(index) : Map.of("role", "assistant", "content", "Task completed");
                }
                byte[] body = json.writeValueAsBytes(Map.of("id", "response-" + index, "model", "fixture-model",
                    "choices", List.of(Map.of("message", responseMessage, "finish_reason", compaction ? "stop" : "tool_calls")),
                    "usage", Map.of("prompt_tokens", 1, "completion_tokens", 1)));
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (Throwable error) {
                errors.add(error);
            } finally {
                exchange.close();
            }
        });
        return server;
    }

    private Map<String, Object> toolResponse(int turn) {
        String id = "list-call-" + turn;
        Map<String, Object> call = Map.of("id", id, "type", "function", "function",
            Map.of("name", "list_files", "arguments", "{\"path\":\".\"}"));
        return Map.of("role", "assistant", "content", "", "tool_calls", List.of(call));
    }

    private Map<String, Object> validSummary(String sourceRequestId) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("objective", "Continue the local task");
        for (String field : List.of("requirements", "decisions", "completed", "active", "blocked", "failures", "unknowns", "unresolved", "nextSteps")) summary.put(field, new ArrayList<>());
        summary.put("requirements", new ArrayList<>(List.of(Map.of("text", "Preserve the requested task", "sourceRequestIds", List.of(sourceRequestId)))));
        return summary;
    }

    private List<Map<String, Object>> messages(Map<String, Object> payload) {
        return (List<Map<String, Object>>) (List<?>) payload.get("messages");
    }

    private WorkspaceRuntime runtime() {
        return new WorkspaceRuntime(json, temporary.resolve("state").toString());
    }

    private Map<String, Object> route(HttpServer server) {
        return Map.of("engine", "API", "model", "fixture-model", "baseUrl",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "allowedCommands", List.of("echo changed"));
    }

    private record CompactionRecord(String requestId, String state, Map<String, Object> details) { }

    private static final class ObservedCalls implements ModelCallObserver {
        final List<Map<String, Object>> beginAttempts = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> inputs = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> outputs = new CopyOnWriteArrayList<>();
        final List<CompactionRecord> compactions = new CopyOnWriteArrayList<>();
        private final AtomicInteger sequence = new AtomicInteger();
        private final Predicate<Map<String, Object>> allowBegin;
        private final AgentToolSession session;
        private String activeRequestId = "";
        private volatile String lastCompletedRequestId = "";

        private ObservedCalls() {
            this(metadata -> true);
        }

        private ObservedCalls(Predicate<Map<String, Object>> allowBegin) {
            this(allowBegin, null);
        }

        private ObservedCalls(AgentToolSession session) {
            this(metadata -> true, session);
        }

        private ObservedCalls(Predicate<Map<String, Object>> allowBegin, AgentToolSession session) {
            this.allowBegin = allowBegin;
            this.session = session;
        }

        @Override public AgentToolSession tools() { return session; }

        @Override
        public synchronized boolean begin(Map<String, Object> metadata) {
            beginAttempts.add(new LinkedHashMap<>(metadata));
            if (!allowBegin.test(metadata)) return false;
            activeRequestId = "request-" + sequence.incrementAndGet();
            inputs.add(new LinkedHashMap<>(metadata));
            return true;
        }

        @Override
        public synchronized void end(Map<String, Object> observation) {
            outputs.add(new LinkedHashMap<>(observation));
            if ("SUCCEEDED".equals(observation.get("state"))) lastCompletedRequestId = activeRequestId;
            activeRequestId = "";
        }

        @Override
        public String lastRequestId() {
            return lastCompletedRequestId;
        }

        @Override
        public void contextCompactionFinished(String requestId, String state, Map<String, Object> details) {
            compactions.add(new CompactionRecord(requestId, state, new LinkedHashMap<>(details)));
        }
    }
}
