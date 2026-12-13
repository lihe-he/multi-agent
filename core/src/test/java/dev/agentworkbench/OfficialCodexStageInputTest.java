package dev.agentworkbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.agentworkbench.runtime.ModelCallObserver;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 官方 Codex 的本地协议验收，显式指定二进制后才运行，无需供应商凭据。
 */
@EnabledIfSystemProperty(named = "workbench.codex.executable", matches = ".+")
@Timeout(150)
class OfficialCodexStageInputTest {
    private static final boolean WINDOWS = System.getProperty("os.name").toLowerCase().contains("win");
    private static final String SOURCE_COMMIT = "68bee04c62461278e97c4b88a9b04770aaa8539b";
    private static final int PROCESS_SAMPLE_LIMIT = 48;
    private static final int PROCESS_SAMPLE_PROCESS_LIMIT = 32;
    private static final long PROCESS_SAMPLE_INTERVAL_NANOS = Duration.ofSeconds(2).toNanos();
    private final ObjectMapper json = new ObjectMapper();
    @TempDir Path temporary;

    @Test
    void officialCodexConsumesStageInputAndWritesItsValueThroughTheShell() throws Exception {
        Path executable = Path.of(System.getProperty("workbench.codex.executable")).toAbsolutePath().normalize();
        Path project = temporary.resolve("workspace");
        Path cliHome = temporary.resolve("codex-home");
        Path userHome = temporary.resolve("user-home");
        Path cliTemp = project.resolve("cli-temp");
        boolean diagnostics = Boolean.getBoolean("workbench.codex.diagnostics");
        String marker = "stage-" + UUID.randomUUID();
        String inputDigest = sha256(json.writeValueAsBytes(Map.of("goal", marker)));
        String token = "stage_" + "a".repeat(43);
        AtomicBoolean consumed = new AtomicBoolean();
        AtomicInteger providerCalls = new AtomicInteger();
        AtomicReference<String> fixtureFailure = new AtomicReference<>("");
        AtomicReference<String> shellOutput = new AtomicReference<>("");
        List<String> methods = new CopyOnWriteArrayList<>();
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        List<Map<String, Object>> processTimeline = new CopyOnWriteArrayList<>();
        AtomicLong nextProcessSample = new AtomicLong();
        HttpServer server = null;
        Map<String, Object> result = new LinkedHashMap<>();
        String version = "";
        String executableHash = "";
        String executionFailure = "";
        String testOutcome = "FAILED";
        List<Map<String, Object>> observations = new ArrayList<>();
        try {
            Files.createDirectory(project);
            Files.createDirectory(cliHome);
            Files.createDirectory(userHome);
            Files.createDirectory(cliTemp);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/mcp/stage-input/official-codex", exchange -> {
                try {
                    stageInput(exchange, token, marker, consumed, methods);
                } catch (Exception exception) {
                    fixtureFailure.compareAndSet("", exception.toString());
                    send(exchange, 500, "application/json", "{}");
                } finally {
                    exchange.close();
                }
            });
            server.createContext("/v1/responses", exchange -> {
                try {
                    JsonNode request = json.readTree(exchange.getRequestBody());
                    requests.add(request);
                    int sequence = providerCalls.incrementAndGet();
                    send(exchange, 200, "text/event-stream", responseEvents(sequence, request, project, shellOutput, fixtureFailure));
                } catch (Exception exception) {
                    fixtureFailure.compareAndSet("", exception.toString());
                    send(exchange, 500, "application/json", "{}");
                } finally {
                    exchange.close();
                }
            });
            server.start();
            try (InputStream binary = Files.newInputStream(executable)) {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                byte[] buffer = new byte[65536];
                for (int read; (read = binary.read(buffer)) >= 0;) digest.update(buffer, 0, read);
                executableHash = HexFormat.of().formatHex(digest.digest());
            }
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            Path launcher = launcher(executable, cliHome, userHome, cliTemp, origin + "/v1", diagnostics);
            Process versionProcess = new ProcessBuilder(executable.toString(), "--version").start();
            if (!versionProcess.waitFor(10, TimeUnit.SECONDS)) {
                versionProcess.destroyForcibly();
                throw new IOException("official version probe timed out");
            }
            version = new String(versionProcess.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            assertEquals(0, versionProcess.exitValue(), "official version probe failed");
            ModelCallObserver observer = new ModelCallObserver() {
                @Override public boolean begin(Map<String, Object> metadata) { return true; }
                @Override public void end(Map<String, Object> observation) { observations.add(observation); }
                @Override public Map<String, Object> stageInputReceipt() {
                    return Map.of("consumed", consumed.get(), "stageInputDigest", inputDigest);
                }
            };
            long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
            WorkspaceRuntime runtime = new WorkspaceRuntime(json, temporary.resolve("runtime-state").toString());
            result = runtime.runWithMcp(Map.of("engine", "CODEX", "executable", launcher.toString(), "model", "gpt-5.1-codex"), "",
                project.toString(), "Read the current stage input, then write its goal to stage-result.txt using the shell.",
                false, List.of("**"), () -> {
                    long now = System.nanoTime();
                    if (diagnostics && now >= nextProcessSample.get()) {
                        nextProcessSample.set(now + PROCESS_SAMPLE_INTERVAL_NANOS);
                        recordProcesses(processTimeline);
                    }
                    return now >= deadline;
                }, ignored -> {}, observer,
                List.of(), alias -> Map.of("state", "REJECTED"),
                Map.of("endpoint", origin + "/api/mcp/stage-input/official-codex", "token", token));
            assertEquals("", fixtureFailure.get(), "the local protocol fixture failed");
            assertEquals("SUCCEEDED", result.get("status"), result.toString());
            assertEquals(3, providerCalls.get(), "MCP, shell, and final completion each require a local response");
            assertTrue(consumed.get(), "the official MCP client must call the stage_input tool");
            assertTrue(methods.containsAll(List.of("initialize", "tools/list", "tools/call")), methods.toString());
            assertTrue(requests.getFirst().toString().contains("Read the current stage input"), "the CLI launcher must forward the original stdin prompt");
            assertFalse(requests.getFirst().toString().contains(marker), "stage-only data must be absent from the initial model request");
            assertTrue(requests.get(1).toString().contains(marker), "the MCP response must reach the next model request");
            assertEquals(marker, Files.readString(project.resolve("stage-result.txt"), StandardCharsets.UTF_8));
            assertTrue(Boolean.TRUE.equals(result.get("stageInputConsumed")), result.toString());
            assertEquals(inputDigest, result.get("stageInputDigest"));
            assertEquals("SUCCEEDED", observations.getFirst().get("state"));
            assertFalse(result.toString().contains(token), "the invocation result must exclude the bridge bearer");
            testOutcome = "PASSED";
        } catch (Exception | AssertionError failure) {
            executionFailure = bounded(failure.toString(), token);
            throw failure;
        } finally {
            if (server != null) server.stop(0);
            if (diagnostics) recordProcesses(processTimeline);
            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("recordedAt", Instant.now().toString());
            evidence.put("platform", System.getProperty("os.name"));
            evidence.put("executable", executable.toString());
            evidence.put("version", version);
            evidence.put("executableSha256", executableHash);
            evidence.put("executionFailure", executionFailure);
            evidence.put("testOutcome", testOutcome);
            evidence.put("referenceSourceCommit", SOURCE_COMMIT);
            evidence.put("referenceSourceVersion", "0.177.1");
            evidence.put("provider", "LOCAL_DETERMINISTIC_RESPONSES");
            evidence.put("providerBinding", "TEST_FORWARDING_LAUNCHER");
            evidence.put("strictOsSandboxValidated", false);
            evidence.put("windowsSandbox", windowsSandboxEvidence(cliHome, token));
            evidence.put("temporaryEnvironment", Map.of("TEMP", cliTemp.toString(), "TMP", cliTemp.toString(), "TMPDIR", cliTemp.toString()));
            evidence.put("diagnostics", Map.of("enabled", diagnostics, "processSampleLimit", PROCESS_SAMPLE_LIMIT,
                "processesPerSampleLimit", PROCESS_SAMPLE_PROCESS_LIMIT,
                "sampleIntervalMillis", TimeUnit.NANOSECONDS.toMillis(PROCESS_SAMPLE_INTERVAL_NANOS),
                "processTimeline", processTimeline));
            evidence.put("mcpMethods", methods);
            evidence.put("stageInputConsumed", consumed.get());
            evidence.put("providerRequests", providerCalls.get());
            evidence.put("fixtureFailure", fixtureFailure.get());
            evidence.put("shellFunctionOutput", bounded(shellOutput.get(), token));
            evidence.put("status", result.getOrDefault("status", "NOT_RETURNED"));
            evidence.put("nativeReceipt", result.getOrDefault("nativeReceipt", Map.of()));
            evidence.put("stdout", bounded(result.get("stdout"), token));
            evidence.put("stderr", bounded(result.get("stderr"), token));
            evidence.put("stageResultExists", Files.isRegularFile(project.resolve("stage-result.txt")));
            Path evidencePath = Path.of("target", "official-codex-stage-input-evidence.json");
            Files.createDirectories(evidencePath.toAbsolutePath().getParent());
            Files.writeString(evidencePath, json.writerWithDefaultPrettyPrinter().writeValueAsString(evidence), StandardCharsets.UTF_8);
        }
    }

    private void stageInput(HttpExchange exchange, String token, String marker, AtomicBoolean consumed, List<String> methods) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            send(exchange, 405, "application/json", "{}");
            return;
        }
        if (!("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            send(exchange, 403, "application/json", "{}");
            return;
        }
        JsonNode request = json.readTree(exchange.getRequestBody());
        String method = request.path("method").asText();
        methods.add(method);
        if (!request.has("id")) {
            exchange.sendResponseHeaders(202, -1);
            return;
        }
        Object result = switch (method) {
            case "initialize" -> Map.of("protocolVersion", "2025-06-18", "capabilities", Map.of("tools", Map.of()),
                "serverInfo", Map.of("name", "workbench-stage-input-fixture", "version", "1.0"));
            case "tools/list" -> Map.of("tools", List.of(Map.of("name", "stage_input", "description", "Read the current stage input.",
                "inputSchema", Map.of("type", "object", "properties", Map.of(), "additionalProperties", false),
                "annotations", Map.of("readOnlyHint", true))));
            case "tools/call" -> {
                if (!"stage_input".equals(request.path("params").path("name").asText())
                    || !request.path("params").path("arguments").isObject() || request.path("params").path("arguments").size() != 0) {
                    throw new IOException("invalid stage_input tool request");
                }
                consumed.set(true);
                yield Map.of("content", List.of(Map.of("type", "text", "text", json.writeValueAsString(Map.of("goal", marker)))), "isError", false);
            }
            case "ping" -> Map.of();
            default -> throw new IOException("unsupported MCP method " + method);
        };
        send(exchange, 200, "application/json", json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", request.get("id"), "result", result)));
    }

    private String responseEvents(int sequence, JsonNode request, Path project, AtomicReference<String> shellOutput,
                                  AtomicReference<String> fixtureFailure) throws IOException {
        Map<String, Object> item;
        if (sequence == 1) {
            Map<String, Object> call = stageToolCall(request.path("tools"));
            item = new LinkedHashMap<>(call);
            item.put("type", "function_call");
            item.put("call_id", "stage-read");
            item.put("arguments", "{}");
        } else if (sequence == 2) {
            String marker = stageGoal(request);
            String command = WINDOWS
                ? "if (Test-Path Env:WORKBENCH_STAGE_INPUT_TOKEN) { throw 'stage token inherited by shell' }; [System.IO.File]::WriteAllText('stage-result.txt', '" + marker + "')"
                : "test -z \"${WORKBENCH_STAGE_INPUT_TOKEN+x}\" && printf '%s' '" + marker + "' > stage-result.txt";
            item = Map.of("type", "function_call", "call_id", "stage-write", "name", "exec_command", "arguments",
                json.writeValueAsString(Map.of("cmd", command, "login", false)));
        } else if (sequence == 3) {
            String output = functionOutput(request, "stage-write");
            shellOutput.set(output);
            boolean wroteFile = Files.isRegularFile(project.resolve("stage-result.txt"));
            if (!wroteFile) fixtureFailure.compareAndSet("", "official shell did not create stage-result.txt");
            item = Map.of("type", "message", "role", "assistant", "id", "stage-complete",
                "content", List.of(Map.of("type", "output_text", "text", wroteFile
                    ? "Stage input written to stage-result.txt." : "The shell could not create stage-result.txt.")));
        } else {
            throw new IOException("unexpected model request " + sequence);
        }
        String responseId = "stage-response-" + sequence;
        return event(Map.of("type", "response.created", "response", Map.of("id", responseId)))
            + event(Map.of("type", "response.output_item.done", "item", item))
            + event(Map.of("type", "response.completed", "response", Map.of("id", responseId,
                "usage", Map.of("input_tokens", 1, "output_tokens", 1, "total_tokens", 2))));
    }

    private Map<String, Object> stageToolCall(JsonNode tools) throws IOException {
        for (JsonNode tool : tools) {
            if ("namespace".equals(tool.path("type").asText())) {
                for (JsonNode function : tool.path("tools")) {
                    if ("stage_input".equals(function.path("name").asText())) {
                        return Map.of("namespace", tool.path("name").asText(), "name", "stage_input");
                    }
                }
            }
            if (tool.path("name").asText().endsWith("stage_input")) return Map.of("name", tool.path("name").asText());
        }
        throw new IOException("the first model request did not advertise stage_input");
    }

    private String stageGoal(JsonNode request) throws IOException {
        for (JsonNode item : request.path("input")) {
            if ("function_call_output".equals(item.path("type").asText()) && "stage-read".equals(item.path("call_id").asText())) {
                String output = item.path("output").isTextual() ? item.path("output").asText() : item.path("output").toString();
                Matcher marker = Pattern.compile("stage-[a-f0-9-]{36}").matcher(output);
                if (marker.find()) return marker.group();
            }
        }
        throw new IOException("stage_input result did not reach the second model request");
    }

    private String functionOutput(JsonNode request, String callId) throws IOException {
        for (JsonNode item : request.path("input")) {
            if ("function_call_output".equals(item.path("type").asText()) && callId.equals(item.path("call_id").asText())) {
                return item.path("output").isTextual() ? item.path("output").asText() : item.path("output").toString();
            }
        }
        throw new IOException("tool output did not reach the provider for " + callId);
    }

    private Path launcher(Path executable, Path cliHome, Path userHome, Path cliTemp, String providerUrl, boolean diagnostics) throws IOException {
        List<String> options = new ArrayList<>(List.of("--skip-git-repo-check", "-c", "model_provider='workbench_fixture'", "-c",
            "model_providers.workbench_fixture={name='Workbench fixture',base_url='" + providerUrl
                + "',wire_api='responses',requires_openai_auth=false,supports_websockets=false}",
            "-c", "features.enable_request_compression=false", "-c", "features.shell_snapshot_v2=false",
            "-c", "features.code_mode=false", "-c", "features.code_mode_only=false", "-c", "features.non_prefixed_mcp_tool_names=false",
            "-c", "feedback.enabled=false", "-c", "check_for_update_on_startup=false"));
        if (WINDOWS) options.addAll(List.of("-c", "windows.sandbox='unelevated'", "-c", "sandbox_workspace_write.exclude_tmpdir_env_var=true",
            "-c", "sandbox_workspace_write.exclude_slash_tmp=true"));
        Path launcher = temporary.resolve(WINDOWS ? "official-codex.ps1" : "official-codex.sh");
        StringBuilder script = new StringBuilder();
        List<String> clearedVariables = List.of("OPENAI_API_KEY", "CODEX_API_KEY", "CODEX_ACCESS_TOKEN", "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY",
            "SBX_DEBUG", "RUST_LOG");
        if (WINDOWS) {
            script.append("\uFEFF$ErrorActionPreference = 'Stop'\n");
            for (String variable : clearedVariables) script.append("Remove-Item -LiteralPath Env:").append(variable).append(" -ErrorAction SilentlyContinue\n");
            script.append("Get-ChildItem -LiteralPath Env: | Where-Object { $_.Name -like 'CODEX_*' } | ForEach-Object { Remove-Item -LiteralPath ('Env:' + $_.Name) }\n")
                .append("$env:CODEX_POWERSHELL_PATH = Join-Path $env:SystemRoot 'System32\\WindowsPowerShell\\v1.0\\powershell.exe'\n")
                .append("$env:CODEX_HOME = ").append(powerShellString(cliHome.toString())).append('\n')
                .append("$env:HOME = ").append(powerShellString(userHome.toString())).append('\n')
                .append("$env:USERPROFILE = ").append(powerShellString(userHome.toString())).append('\n')
                .append("$env:TEMP = ").append(powerShellString(cliTemp.toString())).append('\n')
                .append("$env:TMP = ").append(powerShellString(cliTemp.toString())).append('\n')
                .append("$env:TMPDIR = ").append(powerShellString(cliTemp.toString())).append('\n');
            if (diagnostics) script.append("$env:SBX_DEBUG = '1'\n$env:RUST_LOG = 'debug'\n");
            script.append("$forwarded = @($args | Select-Object -Skip 1)\n& ").append(powerShellString(executable.toString())).append(" exec");
            for (String option : options) script.append(' ').append(powerShellString(option));
            script.append(" @forwarded\nexit $LASTEXITCODE\n");
        } else {
            script.append("#!/bin/sh\nunset ").append(String.join(" ", clearedVariables)).append("\nexport CODEX_HOME=").append(shellString(cliHome.toString()))
                .append(" HOME=").append(shellString(userHome.toString()))
                .append(" TEMP=").append(shellString(cliTemp.toString()))
                .append(" TMP=").append(shellString(cliTemp.toString()))
                .append(" TMPDIR=").append(shellString(cliTemp.toString())).append('\n');
            if (diagnostics) script.append("export SBX_DEBUG=1 RUST_LOG=debug\n");
            script.append("shift\nexec ").append(shellString(executable.toString())).append(" exec");
            for (String option : options) script.append(' ').append(shellString(option));
            script.append(" \"$@\"\n");
        }
        Files.writeString(launcher, script, StandardCharsets.UTF_8);
        if (!WINDOWS) Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwx------"));
        return launcher;
    }

    private synchronized void recordProcesses(List<Map<String, Object>> timeline) {
        if (timeline.size() >= PROCESS_SAMPLE_LIMIT) return;
        Map<String, Object> sample = new LinkedHashMap<>();
        sample.put("recordedAt", Instant.now().toString());
        List<Map<String, Object>> processes = new ArrayList<>();
        try (var descendants = ProcessHandle.current().descendants()) {
            for (ProcessHandle process : descendants.limit(PROCESS_SAMPLE_PROCESS_LIMIT).toList()) {
                ProcessHandle.Info info = process.info();
                processes.add(Map.of("pid", process.pid(), "parentPid", process.parent().map(ProcessHandle::pid).orElse(-1L),
                    "alive", process.isAlive(), "command", info.command().orElse(""),
                    "startedAt", info.startInstant().map(Instant::toString).orElse("")));
            }
        } catch (RuntimeException failure) {
            sample.put("diagnosticReadFailure", failure.getClass().getSimpleName());
        }
        sample.put("processes", processes);
        timeline.add(sample);
    }

    private Map<String, Object> windowsSandboxEvidence(Path cliHome, String token) {
        if (!WINDOWS) return Map.of("applicable", false);
        Map<String, Object> evidence = new LinkedHashMap<>(Map.of("applicable", true, "configuredMode", "unelevated",
            "approvalPolicyOverride", "UNSET", "sourceDefaultApprovalPolicy", "on-request"));
        List<Map<String, Object>> logs = new ArrayList<>();
        List<String> selections = new ArrayList<>();
        Path directory = cliHome.resolve(".sandbox");
        if (Files.isDirectory(directory)) {
            try (var files = Files.list(directory)) {
                for (Path file : files.filter(path -> path.getFileName().toString().startsWith("sandbox.")
                    && path.getFileName().toString().endsWith(".log")).sorted().limit(2).toList()) {
                    String text;
                    try (InputStream input = Files.newInputStream(file)) {
                        text = bounded(new String(input.readNBytes(16000), StandardCharsets.UTF_8), token);
                    }
                    logs.add(Map.of("name", file.getFileName().toString(), "content", text));
                    text.lines().filter(line -> line.contains("Windows sandbox selection:")).forEach(selections::add);
                }
            } catch (IOException failure) {
                evidence.put("diagnosticReadFailure", bounded(failure.toString(), token));
            }
        }
        evidence.put("observedSelectionLines", selections);
        evidence.put("diagnosticLogs", logs);
        return evidence;
    }

    private String event(Map<String, Object> value) throws IOException {
        return "event: " + value.get("type") + "\ndata: " + json.writeValueAsString(value) + "\n\n";
    }

    private static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static String powerShellString(String value) { return "'" + value.replace("'", "''") + "'"; }
    private static String shellString(String value) { return "'" + value.replace("'", "'\\''") + "'"; }
    private static String bounded(Object value, String token) {
        String text = value == null ? "" : value.toString().replace(token, "[REDACTED]");
        return text.substring(0, Math.min(text.length(), 16000));
    }
    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
