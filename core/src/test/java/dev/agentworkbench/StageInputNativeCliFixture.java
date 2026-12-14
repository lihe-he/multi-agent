package dev.agentworkbench;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 假原生 CLI，通过显式 MCP 配置读取阶段输入并生成文件成果。
 */
public final class StageInputNativeCliFixture {
    private static final String IDENTITY = "019ac0d5-486f-7aa2-9434-3c9f7b9ae0b2";

    private StageInputNativeCliFixture() { }

    public static void main(String[] arguments) throws Exception {
        String engine = arguments[0];
        Path evidence = Path.of(arguments[1]);
        List<String> cliArguments = List.of(arguments).subList(2, arguments.length);
        String prompt = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
        if ("CLAUDE_ENVIRONMENT".equals(engine)) {
            Files.writeString(evidence, "help=" + cliArguments.contains("--help")
                + " dirs=" + (System.getenv("CLAUDE_CODE_PLUGIN_DIRS") != null)
                + " seed=" + (System.getenv("CLAUDE_CODE_PLUGIN_SEED_DIR") != null)
                + " token=" + (System.getenv("WORKBENCH_STAGE_INPUT_TOKEN") != null) + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (!cliArguments.contains("--help")) {
                System.out.println("{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"session_id\":\"" + IDENTITY + "\",\"result\":\"fixture complete\"}");
                return;
            }
        }
        if (cliArguments.contains("--help")) {
            System.out.println("  -c, --config <key=value>\n      --disable <FEATURE>\n      --ignore-user-config\n      --ignore-rules");
            System.out.println("  --safe-mode\n  --mcp-config <configs...>\n  --strict-mcp-config\n  --restricted\n  --allowedTools, --allowed-tools <tools...>");
            return;
        }
        Files.writeString(evidence.resolveSibling(evidence.getFileName() + ".stdin"), prompt, StandardCharsets.UTF_8);

        String endpoint = endpoint(engine, cliArguments);
        String token = System.getenv("WORKBENCH_STAGE_INPUT_TOKEN");
        String config = configuration(engine, cliArguments);
        if (prompt.contains("[fixture wait for cancellation]")) {
            ProcessHandle process = ProcessHandle.current();
            Path ready = evidence.resolveSibling(evidence.getFileName() + ".tmp");
            Files.writeString(ready, process.pid() + "\n" + process.info().startInstant().orElseThrow(), StandardCharsets.UTF_8);
            Files.move(ready, evidence);
            new CountDownLatch(1).await();
            return;
        }
        List<String> methods = new ArrayList<>();
        invoke(endpoint, token, "initialize", "{\"protocolVersion\":\"2025-06-18\"}", methods);
        String tools = invoke(endpoint, token, "tools/list", "{}", methods);
        if (!tools.contains("stage_input") || tools.contains("read_file") || tools.contains("run_command")) {
            throw new IllegalStateException("Unexpected stage input tool list");
        }
        if (!prompt.contains("[fixture skip stage_input call]")) {
            String result = invoke(endpoint, token, "tools/call", "{\"name\":\"stage_input\",\"arguments\":{}}", methods);
            String goal = capture(result, "(stage-only-marker)");
            Files.writeString(Path.of("stage-result.txt"), goal, StandardCharsets.UTF_8);
        }
        Files.writeString(evidence, String.join("\n", cliArguments) + "\n---CONFIG---\n" + config + "\n---METHODS---\n" + String.join(",", methods), StandardCharsets.UTF_8);

        if ("CLAUDE".equals(engine)) {
            System.out.println("{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"session_id\":\"" + IDENTITY + "\",\"result\":\"fixture complete\"}");
        } else {
            System.out.println("{\"type\":\"thread.started\",\"thread_id\":\"" + IDENTITY + "\"}");
            System.out.println("{\"type\":\"turn.started\"}");
            System.out.println("{\"type\":\"item.completed\",\"item\":{\"id\":\"message-1\",\"type\":\"agent_message\",\"text\":\"fixture complete\"}}");
            System.out.println("{\"type\":\"turn.completed\",\"usage\":{\"input_tokens\":1,\"cached_input_tokens\":0,\"output_tokens\":1}}");
        }
    }

    private static String invoke(String endpoint, String token, String method, String params, List<String> methods) throws Exception {
        methods.add(method);
        String requestBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":" + params + "}";
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
            .timeout(Duration.ofSeconds(5))
            .header("Authorization", "Bearer " + token)
            .header("MCP-Protocol-Version", "2025-06-18")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(requestBody))
            .build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200 || response.body().contains("\"error\"")) {
            throw new IllegalStateException("Stage input request failed: " + method + " " + response.statusCode());
        }
        return response.body();
    }

    private static String endpoint(String engine, List<String> arguments) {
        if ("CODEX".equals(engine)) {
            for (String argument : arguments) {
                if (argument.startsWith("mcp_servers.workbench_stage.url=")) {
                    return argument.substring(argument.indexOf('=') + 1).replace("\"", "").replace("'", "");
                }
            }
            throw new IllegalArgumentException("Codex bridge URL is missing");
        }
        for (int index = 0; index + 1 < arguments.size(); index++) {
            if ("--mcp-config".equals(arguments.get(index))) {
                return capture(arguments.get(index + 1), "\"url\"\\s*:\\s*\"([^\"]+)\"");
            }
        }
        throw new IllegalArgumentException("Claude bridge config is missing");
    }

    private static String configuration(String engine, List<String> arguments) {
        if ("CODEX".equals(engine)) return String.join("\n", arguments);
        for (int index = 0; index + 1 < arguments.size(); index++) {
            if ("--mcp-config".equals(arguments.get(index))) return arguments.get(index + 1);
        }
        return "";
    }

    private static String capture(String text, String expression) {
        Matcher matcher = Pattern.compile(expression).matcher(text);
        if (!matcher.find()) throw new IllegalArgumentException("Expected fixture field is missing");
        return matcher.group(1);
    }
}
