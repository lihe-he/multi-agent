package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static dev.agentworkbench.Json.*;

/**
 * 普通根任务的原生 CLI 夹具，只从 MCP 阶段投影读取业务输入。
 */
public final class NativeRootStageInputCliFixture {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SESSION_ID = "019ac0d5-486f-7aa2-9434-3c9f7b9ae0b2";

    private NativeRootStageInputCliFixture() { }

    public static void main(String[] arguments) throws Exception {
        String engine = arguments[0], mode = arguments[2];
        Path evidenceDirectory = Path.of(arguments[1]);
        List<String> cliArguments = List.of(arguments).subList(3, arguments.length);
        if (cliArguments.contains("--help")) {
            System.out.println("--ignore-user-config --ignore-rules --safe-mode --config --disable --mcp-config --strict-mcp-config --restricted --allowedTools");
            return;
        }
        String stdin = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
        String endpoint = endpoint(engine, cliArguments), token = System.getenv("WORKBENCH_STAGE_INPUT_TOKEN");
        if (token == null || token.isBlank()) throw new IllegalStateException("The stage input environment token is missing");
        Map<String, Object> observation = obj("engine", engine, "mode", mode, "stdin", stdin, "arguments", cliArguments,
            "workingDirectory", Path.of("").toRealPath().toString(), "endpoint", endpoint,
            "tokenPresent", true, "tokenInArguments", String.join("\n", cliArguments).contains(token));
        List<String> methods = new ArrayList<>();
        invoke(endpoint, token, "initialize", obj("protocolVersion", "2025-06-18"), methods);
        Map<String, Object> advertised = invoke(endpoint, token, "tools/list", obj(), methods);
        List<Map<String, Object>> definitions = objects(map(advertised, "result").get("tools"));
        if (definitions.size() != 1 || !"stage_input".equals(str(definitions.getFirst(), "name"))) {
            throw new IllegalStateException("The bridge must advertise only stage_input");
        }
        String output = "Native root stage completed";
        if ("WORKFLOW_WAIT".equals(mode)) {
            ProcessHandle process = ProcessHandle.current();
            Path pending = evidenceDirectory.resolve("waiting.tmp");
            Files.writeString(pending, process.pid() + "\n" + process.info().startInstant().orElseThrow());
            Files.move(pending, evidenceDirectory.resolve("waiting.ready"));
            new CountDownLatch(1).await(60, TimeUnit.SECONDS);
            throw new IllegalStateException("The workflow did not cancel the pending CLI session");
        }
        if ("WORKFLOW".equals(mode) || "WORKFLOW_NEEDS_EVIDENCE".equals(mode)) {
            Map<String, Object> snapshot = stageInput(endpoint, token, methods);
            observation.put("snapshot", snapshot);
            output = implementNode(engine, map(snapshot, "inputs"));
            if ("WORKFLOW_NEEDS_EVIDENCE".equals(mode) && !Files.isRegularFile(evidenceDirectory.resolve("confirmed"))) {
                output = "[NEEDS_EVIDENCE] Missing independent confirmation of " + output;
            }
            observation.put("stageInputAfterWrite", stageInput(endpoint, token, methods));
        } else if (!"SKIP".equals(mode)) {
            Map<String, Object> snapshot = stageInput(endpoint, token, methods);
            observation.put("snapshot", snapshot);
            String prompt = str(snapshot, "prompt"), kind = str(map(snapshot, "identity"), "kind");
            String marker = capture(prompt, "(native-root-goal-[a-f0-9-]{36})");
            boolean sourceRepair = "SOURCE_REPAIR".equals(mode);
            if (sourceRepair && "DESIGN".equals(kind)) {
                output = "design-view=" + str(map(snapshot, "source"), "analysisViewId");
            }
            if (List.of("IMPLEMENT", "REPAIR").contains(kind)) {
                Files.writeString(Path.of("source.txt"), marker + "\n", StandardCharsets.UTF_8);
                if ("SOURCE".equals(mode) || sourceRepair) {
                    Map<String, Object> source = map(snapshot, "source");
                    if (!"PREPARED".equals(source.get("state"))) throw new IllegalStateException("Expected a registered SOURCE view");
                    String receipt = str(source, "analysisViewId") + "\n" + source.get("projectSourceCount") + "\n";
                    String file = sourceRepair && "REPAIR".equals(kind) ? "source-repair-view.txt" : "source-view.txt";
                    Files.writeString(Path.of(file), receipt, StandardCharsets.UTF_8);
                }
                if (sourceRepair) {
                    if ("IMPLEMENT".equals(kind)) {
                        Files.writeString(Path.of("calculation.ts"), "export const privateImplementationValue = 2;\n");
                        Files.writeString(Path.of("component.tsx"), "export const privateComponent = () => <span />;\n");
                    } else {
                        Files.writeString(Path.of("calculation.ts"), "export const privateRepairValue = 3;\n");
                    }
                }
                observation.put("stageInputAfterWrite", stageInput(endpoint, token, methods));
            }
            if ("REVIEW".equals(kind)) {
                if (!Files.readString(Path.of("source.txt"), StandardCharsets.UTF_8).equals(marker + "\n")) {
                    throw new IllegalStateException("The independent review copy does not contain the implementation result");
                }
                Path firstReview = evidenceDirectory.resolve("first-review-rejected");
                if (("REPAIR".equals(mode) || sourceRepair) && !Files.exists(firstReview)) {
                    Files.writeString(firstReview, "Original review rejected once", StandardCharsets.UTF_8);
                    output = JSON.writeValueAsString(obj("approved", false, "issues", List.of(obj("title", "Native fixture requires one repair",
                        "severity", "blocking", "evidence", "native-root-review-blocker"))));
                } else output = JSON.writeValueAsString(obj("approved", true, "issues", List.of()));
            }
        }
        observation.put("methods", methods);
        observation.put("output", output);
        Files.writeString(evidenceDirectory.resolve("cli-" + UUID.randomUUID() + ".json"), JSON.writeValueAsString(observation), StandardCharsets.UTF_8);
        if ("MISSING_TERMINAL".equals(mode)) {
            if ("CODEX".equals(engine)) {
                System.out.println(JSON.writeValueAsString(obj("type", "thread.started", "thread_id", SESSION_ID)));
            } else {
                System.out.println("{\"type\":\"result\",");
            }
            return;
        }
        emit(engine, output);
    }

    /**
     * 首个节点从根目标派生标记，后继节点必须同时取得声明的交接证据和对应文件。
     */
    private static String implementNode(String engine, Map<String, Object> inputs) throws Exception {
        Path source = Path.of("source.txt");
        String original = Files.readString(source);
        if ("CODEX".equals(engine)) {
            String goal = str(inputs, "goal");
            if (goal.isBlank() || !"base\n".equals(original)) throw new IllegalStateException("Missing declared goal or clean baseline");
            UUID marker = UUID.nameUUIDFromBytes(goal.getBytes(StandardCharsets.UTF_8));
            Files.writeString(source, "codex-" + marker + "\n");
            return "codex-evidence-" + marker;
        }
        String handoff = str(map(inputs, "codex:result"), "output");
        String marker = capture(handoff, "^codex-evidence-([a-f0-9-]{36})$");
        if (!original.equals("codex-" + marker + "\n")) throw new IllegalStateException("Codex evidence does not match the prepared file");
        Files.writeString(source, original + "claude-" + marker + "\n");
        return "claude-evidence-" + marker;
    }

    private static Map<String, Object> stageInput(String endpoint, String token, List<String> methods) throws Exception {
        Map<String, Object> response = invoke(endpoint, token, "tools/call", obj("name", "stage_input", "arguments", obj()), methods);
        Map<String, Object> result = map(response, "result");
        return JSON.readValue(str(objects(result.get("content")).getFirst(), "text"), new TypeReference<>() { });
    }

    private static Map<String, Object> invoke(String endpoint, String token, String method, Map<String, Object> params, List<String> methods) throws Exception {
        methods.add(method);
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer " + token).header("MCP-Protocol-Version", "2025-06-18")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(obj("jsonrpc", "2.0", "id", methods.size(), "method", method, "params", params))))
            .build();
        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) throw new IllegalStateException("Stage input HTTP request failed for " + method + " with " + response.statusCode());
        Map<String, Object> body = JSON.readValue(response.body(), new TypeReference<>() { });
        if (body.containsKey("error")) throw new IllegalStateException("Stage input JSON-RPC failed for " + method);
        return body;
    }

    private static String endpoint(String engine, List<String> arguments) {
        if ("CODEX".equals(engine)) {
            for (String argument : arguments) if (argument.startsWith("mcp_servers.workbench_stage.url=")) {
                return argument.substring(argument.indexOf('=') + 1).replace("\"", "").replace("'", "");
            }
        } else for (int index = 0; index + 1 < arguments.size(); index++) if ("--mcp-config".equals(arguments.get(index))) {
            return capture(arguments.get(index + 1), "\"url\"\\s*:\\s*\"([^\"]+)\"");
        }
        throw new IllegalArgumentException("The native stage input endpoint is missing");
    }

    private static String capture(String text, String expression) {
        Matcher matcher = Pattern.compile(expression).matcher(text);
        if (!matcher.find()) throw new IllegalArgumentException("The native fixture input is missing a required field");
        return matcher.group(1);
    }

    private static void emit(String engine, String output) throws Exception {
        if ("CLAUDE".equals(engine)) {
            System.out.println(JSON.writeValueAsString(obj("type", "result", "subtype", "success", "is_error", false, "session_id", SESSION_ID, "result", output)));
        } else {
            System.out.println(JSON.writeValueAsString(obj("type", "thread.started", "thread_id", SESSION_ID)));
            System.out.println(JSON.writeValueAsString(obj("type", "turn.started")));
            System.out.println(JSON.writeValueAsString(obj("type", "item.completed", "item", obj("id", "root-message", "type", "agent_message", "text", output))));
            System.out.println(JSON.writeValueAsString(obj("type", "turn.completed", "usage", obj("input_tokens", 1, "cached_input_tokens", 0, "output_tokens", 1))));
        }
    }
}
