package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.strings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 官方 CLI 和本地协议夹具共用同一份 Workflow、文件交接要求、API 核对和根验收。
 */
abstract class WorkflowNativeStageInputFixture extends NativeStageInputFixture {
    private static final String RULE = "Preserve the original order of both workflow artifact lines.";
    private static final String ACCEPTANCE = "The isolated workflow must pass its root checks.";
    private static final String VERIFY = """
        import assert from 'node:assert/strict';
        import {readFileSync} from 'node:fs';
        const text = readFileSync('source.txt', 'utf8');
        if (text === 'base\\n') console.log('workflow baseline verified');
        else {
            assert.match(text, /^codex-([a-f0-9-]{36})\\nclaude-\\1\\n$/);
            console.log('workflow implementation verified');
        }
        """;
    final String goal = "Produce the authorized workflow artifact for " + UUID.randomUUID();
    final UUID marker = UUID.nameUUIDFromBytes(goal.getBytes(StandardCharsets.UTF_8));
    final String firstLine = "codex-" + marker + "\n";
    private final String artifact = firstLine + "claude-" + marker + "\n";
    Map<String, Object> root;
    Map<String, Object> codex;
    Map<String, Object> claude;

    void openWorkflowFixture(Path directory) throws Exception {
        openFixture(directory, VERIFY, RULE);
        server.createContext("/v1/chat/completions", this::respond);
        root = post("/api/routes", obj("name", "Workflow API", "engine", "API", "provider", "fixture",
            "model", "fixture", "baseUrl", origin + "/v1", "enabled", true));
    }

    String approveWorkflow() throws Exception {
        Map<String, Object> version = publishWorkflow();
        Map<String, Object> task = createDraft(confirmedSelection(version, ""));
        String taskId = str(task, "id");
        post("/api/tasks/" + taskId + "/approve", obj());
        return taskId;
    }

    Map<String, Object> publishWorkflow() throws Exception {
        List<Map<String, Object>> nodes = List.of(
            node("codex", List.of(), List.of("goal"), true),
            node("claude", List.of("codex"), List.of("codex:result"), true),
            node("inspect", List.of("claude"), List.of("codex:result", "claude:result"), false));
        Map<String, Object> published = post("/api/workflows", obj("name", "Two native implementations and API verification",
            "projectId", project.get("id"), "dsl", WorkflowDslTest.graph(nodes)));
        return map(published, "version");
    }

    Map<String, Map<String, Object>> assertSuccessfulWorkflow(String taskId) throws Exception {
        Map<String, Object> finished = awaitTask(taskId, Set.of("AWAITING_ACCEPTANCE"));
        assertTrue(serverFailures.isEmpty(), serverFailures.toString());
        assertEquals("LOCAL_PROCESS", engine.workerIdentity().get("deployment"));
        assertNotEquals(ProcessHandle.current().pid(), ((Number) engine.workerIdentity().get("pid")).longValue());

        Map<String, Map<String, Object>> attempts = store.list("workflowNodeAttempt").stream()
            .collect(Collectors.toMap(attempt -> str(attempt, "nodeId"), attempt -> attempt));
        assertEquals(Set.of("codex", "claude", "inspect"), attempts.keySet());
        assertEquals(3, attempts.values().stream().map(attempt -> attempt.get("workspace")).distinct().count());
        Map<String, Object> first = attempts.get("codex"), second = attempts.get("claude"), check = attempts.get("inspect");
        assertEquals(obj("goal", goal), first.get("inputs"));
        assertHandoffs(second, List.of(first));
        assertHandoffs(check, List.of(first, second));
        assertEquals(firstLine, Files.readString(Path.of(str(first, "workspace"), "source.txt")));
        assertEquals(artifact, Files.readString(Path.of(str(second, "workspace"), "source.txt")));
        assertEquals(artifact, Files.readString(Path.of(str(check, "workspace"), "source.txt")));

        Map<String, Map<String, Object>> observations = cliObservations().stream()
            .collect(Collectors.toMap(item -> str(item, "engine"), item -> item));
        assertEquals(Set.of("CODEX", "CLAUDE"), observations.keySet());
        assertEquals(observations.get("CODEX").get("stdin"), observations.get("CLAUDE").get("stdin"));
        assertNotEquals(observations.get("CODEX").get("endpoint"), observations.get("CLAUDE").get("endpoint"));
        assertNativeNode(first, codex, observations.get("CODEX"));
        assertNativeNode(second, claude, observations.get("CLAUDE"));
        assertFalse(mapper.writeValueAsString(observations.get("CLAUDE").get("snapshot")).contains(goal));
        assertEquals("SUCCEEDED", check.get("state"));
        assertEquals("API verified both implementations and handoffs", store.get("evidence", str(check, "evidenceId")).get("output"));
        assertEquals(2, requests(check).size());
        for (Map<String, Object> request : requests(check)) {
            assertEquals("SUCCEEDED", request.get("state"));
            assertEquals("API_REQUEST", request.get("unit"));
            assertEquals(root.get("id"), request.get("routeId"));
        }
        assertRootGates(finished, 5);
        assertRevokedAndNoPublishedToken(taskId);
        assertEquals("COMPLETED", post("/api/tasks/" + taskId + "/accept", obj()).get("state"));
        return attempts;
    }

    Map<String, Object> createDraft(Map<String, Object> selection) throws Exception {
        Map<String, Object> task = post("/api/tasks", obj("projectId", project.get("id"), "routeId", root.get("id"), "workflow", selection,
            "title", "Mixed workflow", "goal", goal, "mode", "LEAD", "budget", obj("maxCalls", 16, "reserveCalls", 4),
            "contract", obj("scope", List.of("**"), "commands", List.of("node verify.mjs"), "acceptance", List.of(ACCEPTANCE))));
        assertEquals("DRAFT", task.get("state"));
        return task;
    }

    Map<String, Object> versionReference(Map<String, Object> version) {
        return obj("definitionId", version.get("definitionId"), "version", version.get("version"), "digest", version.get("digest"));
    }

    Map<String, Object> confirmedSelection(Map<String, Object> version, String taskId) throws Exception {
        Map<String, Object> selection = versionReference(version);
        selection.put("nodeRouteIds", obj("codex", codex.get("id"), "claude", claude.get("id")));
        Map<String, Object> preview = taskId.isBlank()
            ? post("/api/workflows/readiness", obj("projectId", project.get("id"), "routeId", root.get("id"), "selection", selection))
            : post("/api/tasks/" + taskId + "/workflow-readiness", selection);
        assertEquals(List.of(), preview.get("blockers"));
        assertEquals(List.of("CODEX", "CLAUDE", "API"), objects(preview.get("nodes")).stream().map(node -> map(node, "route").get("engine")).toList());
        assertTrue(str(preview, "nodeRouteDigest").matches("[0-9a-f]{64}"));
        Map<String, Object> versions = obj();
        for (Map<String, Object> extra : objects(preview.get("extraRoutes"))) versions.put(str(extra, "id"), extra.get("version"));
        assertEquals(obj(str(codex, "id"), codex.get("version"), str(claude, "id"), claude.get("version")), versions);
        selection.putAll(obj("rootRouteVersion", root.get("version"), "allowedRouteVersions", versions, "nodeRouteDigest", preview.get("nodeRouteDigest")));
        return selection;
    }

    private Map<String, Object> node(String id, List<String> dependencies, List<String> inputs, boolean implementation) {
        String role = implementation ? "developer" : "researcher";
        List<String> permissions = implementation ? List.of("read", "search", "write") : List.of("read");
        Map<String, Object> actor = catalog.saveAgentDefinition(obj("id", "workflow-" + id, "name", "Workflow " + id, "role", role,
            "instructions", "Retain fixed evidence at " + id, "capabilities", permissions, "scope", List.of("**"), "enabled", true, "maxCalls", 3));
        assertTrue(str(actor, "routeId").isBlank());
        Map<String, Object> node = WorkflowDslTest.node(id, dependencies);
        node.putAll(obj("kind", implementation ? "IMPLEMENT" : "INVESTIGATE", "role", role, "goal", "Complete the isolated node " + id,
            "definitionId", actor.get("id"), "definitionVersion", actor.get("version"), "scope", List.of("**"), "permissions", permissions,
            "inputs", inputs, "maxCalls", 3, "timeoutSeconds", 120));
        return node;
    }

    private void assertHandoffs(Map<String, Object> attempt, List<Map<String, Object>> ancestors) {
        assertEquals(ancestors.stream().map(source -> source.get("nodeId")).toList(), attempt.get("ancestorNodeIds"));
        List<Map<String, Object>> receipts = objects(attempt.get("inputReceipts"));
        assertEquals(ancestors.size(), receipts.size());
        Map<String, Object> expected = obj();
        for (int index = 0; index < ancestors.size(); index++) {
            Map<String, Object> ancestor = ancestors.get(index);
            assertEquals(ancestor.get("id"), receipts.get(index).get("sourceAttemptId"));
            assertEquals(ancestor.get("evidenceId"), receipts.get(index).get("sourceEvidenceId"));
            String nodeId = str(ancestor, "nodeId");
            expected.put(nodeId + ":result", obj("sourceNodeId", nodeId, "sourceAttemptId", ancestor.get("id"), "agentRunId", ancestor.get("agentRunId"),
                "evidenceId", ancestor.get("evidenceId"), "version", ancestor.get("resultVersion"), "output", nodeId + "-evidence-" + marker, "outputTruncated", false));
        }
        assertEquals(expected, attempt.get("inputs"));
        Map<String, Object> operation = store.get("operation", str(attempt, "inputOperationId"));
        assertEquals("ACKNOWLEDGED", operation.get("state"));
        assertEquals(expected, operation.get("inputs"));
        assertEquals(receipts, operation.get("inputReceipts"));
    }

    private void assertNativeNode(Map<String, Object> attempt, Map<String, Object> route, Map<String, Object> observation) throws Exception {
        assertEquals("SUCCEEDED", attempt.get("state"));
        assertEquals("INTEGRATED", attempt.get("integrationState"));
        Map<String, Object> projection = map(observation, "snapshot"), identity = map(projection, "identity");
        assertEquals(attempt.get("id"), identity.get("workflowNodeAttemptId"));
        assertEquals(attempt.get("agentRunId"), identity.get("agentRunId"));
        assertEquals(attempt.get("workflowRunId"), identity.get("workflowRunId"));
        assertEquals(attempt.get("inputVersion"), identity.get("inputVersion"));
        assertEquals(attempt.get("nodeId"), map(projection, "node").get("id"));
        assertEquals(attempt.get("inputs"), projection.get("inputs"));
        assertEquals("Retain fixed evidence at " + attempt.get("nodeId"), map(projection, "actor").get("instructions"));
        assertEquals(attempt.get("permissions"), projection.get("permissions"));
        Map<String, Object> permissions = map(projection, "permissions");
        assertEquals(List.of("read", "search", "write"), permissions.get("capabilities"));
        assertTrue(AgentPermissions.unrestricted(permissions, "read"));
        assertTrue(AgentPermissions.unrestricted(permissions, "write"));
        assertEquals(List.of(RULE), objects(projection.get("projectRules")).stream().map(rule -> rule.get("content")).toList());
        String stdin = str(observation, "stdin");
        assertTrue(stdin.contains("stage_input"));
        for (String hidden : List.of(goal, RULE, ACCEPTANCE, "native-root-context-evidence", marker.toString(), "Complete the isolated node", "Retain fixed evidence")) {
            assertFalse(stdin.contains(hidden));
            assertFalse(observation.get("arguments").toString().contains(hidden));
        }
        assertFalse(projection.toString().contains("native-root-context-evidence"));
        assertFalse(projection.toString().contains(ACCEPTANCE));
        assertEquals(false, observation.get("tokenInArguments"));
        Map<String, Object> claim = registry.identities.get(handleIndex(str(observation, "endpoint")));
        Map<String, Object> evidence = store.get("evidence", str(attempt, "evidenceId"));
        assertEquals(List.of("source.txt"), evidence.get("changedPaths"));
        assertEquals("PASSED", evidence.get("status"));
        assertEquals(1, requests(attempt).size());
        Map<String, Object> request = requests(attempt).getFirst();
        assertEquals(route.get("id"), request.get("routeId"));
        assertEquals(route.get("version"), request.get("routeVersion"));
        assertEquals(route.get("engine"), request.get("engine"));
        assertEquals("CLI_SESSION", request.get("requestKind"));
        assertEquals("SUCCEEDED", request.get("state"));
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(stdin.getBytes(StandardCharsets.UTF_8))), request.get("inputDigest"));
        assertEquals(engine.workerIdentity().get("id"), claim.get("workerId"));
        assertEquals(attempt.get("id"), claim.get("workflowNodeAttemptId"));
        assertEquals(attempt.get("ancestorNodeIds"), strings(claim.get("workflowAncestorNodeIds")));
        assertEquals(evidence.get("operationId"), claim.get("operationId"));
        assertEquals(evidence.get("workerLeaseId"), claim.get("id"));
        assertEquals(request.get("workerLeaseId"), claim.get("id"));
        String digest = WorkflowDsl.digest(projection, mapper);
        assertEquals(digest, claim.get("stageInputDigest"));
        Map<String, Object> receipt = map(request, "nativeReceipt");
        assertEquals("SUCCEEDED", receipt.get("executionState"));
        for (Map<String, Object> recorded : List.of(evidence, receipt)) {
            assertEquals(true, recorded.get("stageInputRequired"));
            assertEquals(true, recorded.get("stageInputConsumed"));
            assertEquals(digest, recorded.get("stageInputDigest"));
        }
    }

    List<Map<String, Object>> requests(Map<String, Object> attempt) {
        return store.list("modelRequest").stream().filter(request -> attempt.get("id").equals(request.get("workflowNodeAttemptId"))).toList();
    }

    void assertRootGates(Map<String, Object> task, int expectedCalls) throws IOException {
        assertEquals(artifact, Files.readString(Path.of(str(task, "workspace"), "source.txt")));
        assertEquals("base\n", Files.readString(source.resolve("source.txt")));
        assertEquals("PASSED", map(task, "verification").get("status"));
        assertEquals("APPROVED", map(task, "review").get("status"));
        assertEquals(task.get("version"), map(task, "verification").get("version"));
        assertEquals(task.get("version"), map(task, "review").get("version"));
        Map<String, Object> review = store.list("evidence").stream().filter(item -> "REVIEW".equals(item.get("kind"))).findFirst().orElseThrow();
        assertEquals(true, review.get("independent"));
        assertNotEquals(task.get("workspace"), review.get("reviewWorkspace"));
        assertEquals(artifact, Files.readString(Path.of(str(review, "reviewWorkspace"), "source.txt")));
        assertEquals(root.get("id"), store.get("agentRun", str(review, "agentRunId")).get("routeId"));
        assertEquals(expectedCalls, num(map(task, "budget"), "usedCalls", -1));
    }

    private void respond(HttpExchange exchange) throws IOException {
        try {
            Map<String, Object> body = mapper.readValue(exchange.getRequestBody(), new TypeReference<>() { });
            List<Map<String, Object>> messages = objects(body.get("messages"));
            String prompt = messages.stream().filter(message -> Set.of("system", "user").contains(str(message, "role")))
                .map(message -> str(message, "content")).collect(Collectors.joining("\n"));
            Map<String, Object> answer;
            if (prompt.contains("阶段 kind=REVIEW")) {
                assertTrue(prompt.contains("workflow implementation verified"));
                assertTrue(prompt.contains(firstLine.strip()));
                assertTrue(prompt.contains("claude-" + marker));
                answer = obj("role", "assistant", "content", "{\"approved\":true,\"issues\":[]}");
            } else {
                assertTrue(prompt.contains("\n节点：inspect\n"));
                assertTrue(prompt.contains("codex-evidence-" + marker));
                assertTrue(prompt.contains("claude-evidence-" + marker));
                assertFalse(prompt.contains(goal));
                List<Map<String, Object>> results = messages.stream().filter(item -> "tool".equals(item.get("role"))).toList();
                if (results.isEmpty()) {
                    Map<String, Object> function = obj("name", "read_file", "arguments", "{\"path\":\"source.txt\"}");
                    answer = obj("role", "assistant", "content", null, "tool_calls", List.of(obj("id", "inspect-source", "type", "function", "function", function)));
                } else {
                    assertEquals(1, results.size());
                    assertEquals(artifact, mapper.readTree(str(results.getFirst(), "content")).path("content").asText());
                    answer = obj("role", "assistant", "content", "API verified both implementations and handoffs");
                }
            }
            byte[] response = mapper.writeValueAsBytes(obj("id", "mixed-workflow-response", "model", "fixture", "choices",
                List.of(obj("message", answer, "finish_reason", answer.containsKey("tool_calls") ? "tool_calls" : "stop")),
                "usage", obj("prompt_tokens", 10, "completion_tokens", 5)));
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        } catch (Exception | AssertionError failure) {
            serverFailures.add(failure.toString());
            exchange.sendResponseHeaders(500, -1);
        } finally { exchange.close(); }
    }
}
