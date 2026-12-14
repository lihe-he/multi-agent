package dev.agentworkbench.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 补充核查延续原对话和压缩计数，只保留原范围内的读取检索能力。
 */
class WorkspaceRuntimeReflectionContinuationTest {
    @TempDir Path temporary;
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void reflectionAfterNinetyEightResponsesKeepsOriginalMessagesAndCompactsAtNinetyNine() throws Exception {
        Path workspace = Files.createDirectories(temporary.resolve("workspace"));
        Files.writeString(workspace.resolve("fact.txt"), "verified-origin\n");
        List<Map<String, Object>> payloads = new CopyOnWriteArrayList<>();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        AtomicInteger normalResponses = new AtomicInteger();
        AtomicInteger compactions = new AtomicInteger();
        HttpServer server = server(payloads, errors, payload -> {
            if (isCompaction(payload)) {
                compactions.incrementAndGet();
                assertEquals(99, normalResponses.get());
                return assistant(json.writeValueAsString(summary("request-98")));
            }
            int turn = normalResponses.incrementAndGet();
            if (turn <= 97) return toolMessage("list-" + turn, "list_files", "{\"path\":\".\"}");
            if (turn == 98) return assistant("Initial conclusion [NEEDS_EVIDENCE]");
            if (turn == 99) return toolMessage("read-original", "read_file", "{\"path\":\"fact.txt\"}");
            return assistant("Verified against fact.txt");
        });
        server.start();
        try {
            ObservedCalls observer = new ObservedCalls(false, null);
            Map<String, Object> result = runtime().run(route(server), "fixture-key", workspace.toString(), "Keep the complete original goal", false,
                List.of("**"), () -> false, ignored -> { }, observer);

            assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertEquals(100, normalResponses.get());
            assertEquals(1, compactions.get());
            assertEquals(List.of("request-98", "request-101"), observer.completionSources);
            assertEquals(101, observer.inputs.size());
            assertEquals(101, ((Map<?, ?>) result.get("usage")).get("modelRequests"));
            assertEquals(101L, ((Map<?, ?>) result.get("usage")).get("inputTokens"));
            assertEquals(1, observer.compactionRecords.size());
            Map<?, ?> compaction = (Map<?, ?>) observer.inputs.get(99).get("contextCompaction");
            assertEquals(99, compaction.get("turnEnd"));
            assertEquals(99, compaction.get("turnsSincePrevious"));
            assertEquals(99, ((List<?>) compaction.get("sourceRequestIds")).size());
            assertTrue(((List<?>) compaction.get("sourceRequestIds")).contains("request-98"));
            assertEquals("APPLIED", observer.compactionRecords.getFirst().get("state"));
            assertEquals("request-100", observer.compactionRecords.getFirst().get("requestId"));

            List<Map<String, Object>> beforeReflection = messages(payloads.get(98));
            assertEquals(messages(payloads.getFirst()).getFirst(), beforeReflection.getFirst());
            assertEquals(messages(payloads.getFirst()).get(1), beforeReflection.get(1));
            assertEquals("Initial conclusion [NEEDS_EVIDENCE]", beforeReflection.get(beforeReflection.size() - 2).get("content"));
            assertTrue(beforeReflection.getLast().get("content").toString().contains("Read the original fact"));
            assertEquals(Set.of("list_files", "read_file", "inspect_file", "search_files"), toolNames(payloads.get(98)));
            List<Map<String, Object>> compactionMessages = messages(payloads.get(99));
            assertEquals("tool", compactionMessages.get(compactionMessages.size() - 2).get("role"));
            assertTrue(compactionMessages.get(compactionMessages.size() - 2).get("content").toString().contains("verified-origin"));
            List<Map<String, Object>> finalInput = messages(payloads.getLast());
            assertEquals(messages(payloads.getFirst()).getFirst(), finalInput.getFirst());
            assertEquals(messages(payloads.getFirst()).get(1), finalInput.get(1));
            assertTrue(finalInput.stream().anyMatch(message -> message.get("content").toString().contains("verified-origin")));
            assertTrue(errors.isEmpty(), errors.toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reflectionRejectsForgedFormerWriteDelegateMcpAndOutOfScopeRead() throws Exception {
        Path workspace = Files.createDirectories(temporary.resolve("restricted"));
        Files.writeString(workspace.resolve("allowed.txt"), "allowed-fact\n");
        Files.writeString(workspace.resolve("outside.txt"), "outside-fact\n");
        AtomicInteger delegated = new AtomicInteger();
        AtomicInteger invokedMcp = new AtomicInteger();
        AtomicInteger requestCount = new AtomicInteger();
        List<Map<String, Object>> payloads = new CopyOnWriteArrayList<>();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        AgentToolSession session = new AgentToolSession() {
            @Override public List<Map<String, Object>> definitions() { return List.of(Map.of("type", "function", "function", Map.of("name", "team_delegate", "parameters", Map.of("type", "object")))); }
            @Override public Map<String, Object> permissions() { return Map.of("capabilities", List.of("read", "search", "write", "delegate", "mcp"), "readScopeLayers", List.of(List.of("allowed.txt")), "writeScopeLayers", List.of(List.of("**"))); }
            @Override public AutoCloseable acquireModel() { return () -> { }; }
            @Override public Map<String, Object> invoke(String alias, Map<String, Object> arguments) { delegated.incrementAndGet(); return Map.of("state", "SUCCEEDED"); }
        };
        HttpServer server = server(payloads, errors, payload -> {
            if (requestCount.incrementAndGet() == 1) return assistant("Initial [NEEDS_EVIDENCE]");
            if (requestCount.get() == 2) {
                assertEquals(Set.of("list_files", "read_file", "inspect_file", "search_files"), toolNames(payload));
                return Map.of("role", "assistant", "content", "", "tool_calls", List.of(
                    tool("forged-write", "write_file", "{\"path\":\"new.txt\",\"content\":\"bad\",\"expectedVersion\":\"ABSENT\"}"),
                    tool("forged-delegate", "team_delegate", "{}"), tool("forged-mcp", "mcp_test", "{}"),
                    tool("outside", "read_file", "{\"path\":\"outside.txt\"}"),
                    tool("allowed", "read_file", "{\"path\":\"allowed.txt\"}")));
            }
            return assistant("Read only verified fact");
        });
        server.start();
        try {
            ObservedCalls observer = new ObservedCalls(false, session);
            Map<String, Object> result = runtime().runWithMcp(route(server), "fixture-key", workspace.toString(), "Verify in scope", false,
                List.of("**"), () -> false, ignored -> { }, observer, List.of(Map.of("alias", "mcp_test", "name", "external")), alias -> {
                    invokedMcp.incrementAndGet(); return Map.of("state", "SUCCEEDED");
                });
            assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertEquals(0, delegated.get());
            assertEquals(0, invokedMcp.get());
            assertFalse(Files.exists(workspace.resolve("new.txt")));
            List<Map<String, Object>> receipts = messages(payloads.getLast()).stream().filter(message -> "tool".equals(message.get("role"))).toList();
            assertEquals(5, receipts.size());
            for (int index = 0; index < 4; index++) assertTrue(receipts.get(index).get("content").toString().contains("error"));
            assertTrue(receipts.getLast().get("content").toString().contains("allowed-fact"));
            assertFalse(receipts.stream().anyMatch(receipt -> receipt.get("content").toString().contains("outside-fact")));
            assertTrue(errors.isEmpty(), errors.toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void delegationBatchCanWaitAndAdoptBeforeReadOnlyReflection() throws Exception {
        Path workspace = Files.createDirectories(temporary.resolve("delegation"));
        List<Map<String, Object>> payloads = new CopyOnWriteArrayList<>();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        List<String> invoked = new ArrayList<>();
        AgentToolSession session = new AgentToolSession() {
            @Override public List<Map<String, Object>> definitions() {
                String name = switch (invoked.size()) {
                    case 0 -> "delegate_agent";
                    case 2 -> "adopt_agent_changes";
                    default -> "wait_agent";
                };
                return List.of(Map.of("type", "function", "function", Map.of("name", name, "parameters", Map.of("type", "object"))));
            }
            @Override public Map<String, Object> permissions() { return Map.of("capabilities", List.of("read", "write", "delegate")); }
            @Override public AutoCloseable acquireModel() { return () -> { }; }
            @Override public Map<String, Object> invoke(String alias, Map<String, Object> arguments) {
                invoked.add(alias);
                return Map.of("state", "ACKNOWLEDGED");
            }
        };
        HttpServer server = server(payloads, errors, payload -> switch (payloads.size()) {
            case 1 -> Map.of("role", "assistant", "tool_calls", List.of(
                tool("delegate", "delegate_agent", "{}"),
                tool("wait", "wait_agent", "{\"subtaskId\":\"child\"}"),
                tool("adopt", "adopt_agent_changes", "{\"subtaskId\":\"child\"}")));
            case 2 -> assistant("Review the adopted result");
            case 3 -> toolMessage("hidden", "wait_agent", "{\"subtaskId\":\"child\"}");
            default -> assistant("Verified");
        });
        server.start();
        try {
            Map<String, Object> result = runtime().run(route(server), "fixture-key", workspace.toString(), "Delegate and verify", false,
                List.of("**"), () -> false, ignored -> { }, new ObservedCalls(false, session));
            assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertEquals(List.of("delegate_agent", "wait_agent", "adopt_agent_changes"), invoked);
            assertTrue(toolNames(payloads.getFirst()).contains("delegate_agent"));
            assertFalse(toolNames(payloads.getFirst()).contains("wait_agent"));
            assertTrue(toolNames(payloads.get(1)).contains("wait_agent"));
            assertFalse(toolNames(payloads.get(1)).contains("delegate_agent"));
            assertFalse(toolNames(payloads.get(2)).contains("wait_agent"));
            Map<String, Object> rejected = messages(payloads.getLast()).getLast();
            assertEquals("hidden", rejected.get("tool_call_id"));
            assertEquals("REJECTED", json.readTree(rejected.get("content").toString()).path("state").asText());
            assertTrue(errors.isEmpty(), errors.toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void secondFollowupDecisionFailsWithoutIssuingAnotherRequest() throws Exception {
        Path workspace = Files.createDirectories(temporary.resolve("single-pass"));
        List<Map<String, Object>> payloads = new CopyOnWriteArrayList<>();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        HttpServer server = server(payloads, errors, payload -> assistant("Still needs review"));
        server.start();
        try {
            ObservedCalls observer = new ObservedCalls(true, null);
            Map<String, Object> result = runtime().run(route(server), "fixture-key", workspace.toString(), "Single reflection", true,
                List.of("**"), () -> false, ignored -> { }, observer);
            assertEquals("FAILED", result.get("status"));
            assertTrue(result.get("output").toString().contains("一次"));
            assertEquals(2, payloads.size());
            assertEquals(2, observer.completionSources.size());
            assertTrue(errors.isEmpty(), errors.toString());
        } finally {
            server.stop(0);
        }
    }

    private HttpServer server(List<Map<String, Object>> payloads, List<Throwable> errors, Response response) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Map<String, Object> payload = json.readValue(exchange.getRequestBody(), new TypeReference<>() { });
                payloads.add(payload);
                byte[] body = json.writeValueAsBytes(Map.of("id", "response-" + payloads.size(), "model", "fixture-model", "choices", List.of(Map.of("message", response.message(payload), "finish_reason", "stop")), "usage", Map.of("prompt_tokens", 1, "completion_tokens", 1)));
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

    @FunctionalInterface
    private interface Response {
        Map<String, Object> message(Map<String, Object> payload) throws Exception;
    }

    private WorkspaceRuntime runtime() { return new WorkspaceRuntime(json, temporary.resolve("state").toString()); }
    private Map<String, Object> route(HttpServer server) { return Map.of("engine", "API", "model", "fixture-model", "baseUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"); }
    private Map<String, Object> assistant(String content) { return Map.of("role", "assistant", "content", content); }
    private Map<String, Object> toolMessage(String id, String name, String arguments) { return Map.of("role", "assistant", "content", "", "tool_calls", List.of(tool(id, name, arguments))); }
    private Map<String, Object> tool(String id, String name, String arguments) { return Map.of("id", id, "type", "function", "function", Map.of("name", name, "arguments", arguments)); }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> messages(Map<String, Object> payload) { return (List<Map<String, Object>>) payload.get("messages"); }

    private boolean isCompaction(Map<String, Object> payload) { return messages(payload).getLast().get("content").toString().startsWith("请将当前 AgentRun 对话"); }

    private Set<String> toolNames(Map<String, Object> payload) {
        Set<String> names = new LinkedHashSet<>();
        for (Object value : (List<?>) payload.get("tools")) names.add(((Map<?, ?>) ((Map<?, ?>) value).get("function")).get("name").toString());
        return names;
    }

    private Map<String, Object> summary(String source) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("objective", "Keep the complete original goal");
        for (String field : List.of("requirements", "decisions", "completed", "active", "blocked", "failures", "unknowns", "unresolved", "nextSteps")) summary.put(field, List.of());
        summary.put("requirements", List.of(Map.of("text", "Preserve original evidence", "sourceRequestIds", List.of(source))));
        return summary;
    }

    private static final class ObservedCalls implements ModelCallObserver {
        private final List<Map<String, Object>> inputs = new ArrayList<>();
        private final List<Map<String, Object>> compactionRecords = new ArrayList<>();
        private final List<String> completionSources = new ArrayList<>();
        private final boolean repeat;
        private final AgentToolSession session;
        private String currentId = "";
        private String receiptId = "";

        private ObservedCalls(boolean repeat, AgentToolSession session) { this.repeat = repeat; this.session = session; }
        @Override public AgentToolSession tools() { return session; }
        @Override public boolean hasCompletionCheck() { return true; }
        @Override public boolean begin(Map<String, Object> metadata) { inputs.add(new LinkedHashMap<>(metadata)); currentId = "request-" + inputs.size(); receiptId = ""; return true; }
        @Override public void end(Map<String, Object> observation) { if ("SUCCEEDED".equals(observation.get("state"))) receiptId = currentId; }
        @Override public String lastRequestId() { return receiptId; }
        @Override public Map<String, Object> completionCheck(String output) {
            assertFalse(receiptId.isBlank());
            completionSources.add(receiptId);
            return completionSources.size() == 1 || repeat ? Map.of("followupPrompt", "Read the original fact and preserve its evidence") : Map.of();
        }
        @Override public void contextCompactionFinished(String requestId, String state, Map<String, Object> details) { compactionRecords.add(Map.of("requestId", requestId, "state", state, "details", details)); }
    }
}
