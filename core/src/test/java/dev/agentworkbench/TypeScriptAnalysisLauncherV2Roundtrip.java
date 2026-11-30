package dev.agentworkbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 显式运行的固定资产进程夹具；不使用本机 PATH 搜索，也不以跳过断言取得通过。
 */
class TypeScriptAnalysisLauncherV2Roundtrip {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private ObjectNode fixture(String name, String kind) throws Exception {
        try (var input = getClass().getResourceAsStream("/symbols/launcher-v2/" + name + "." + kind + ".json")) {
            assertNotNull(input); return (ObjectNode) mapper.readTree(input);
        }
    }
    private LanguageAnalysisSupervisor.CapturedRequest captured(JsonNode input) throws Exception {
        return new LanguageAnalysisSupervisor.CapturedRequest(input.get("requestId").textValue(), input.get("snapshotId").textValue(), input.get("generationId").textValue(), mapper.writeValueAsBytes(input));
    }
    @Test
    void realPinnedWorkerRoundtripPassesTheJavaV2Validator() throws Exception {
        Path node = Path.of(System.getProperty("workbench.launcher.test.node")), compiler = Path.of(System.getProperty("workbench.launcher.test.compiler")), worker = directory.resolve("worker.cjs");
        try (var resource = getClass().getResourceAsStream("/symbols/typescript-worker.cjs")) { assertNotNull(resource); Files.write(worker, resource.readAllBytes()); }
        var config = new TypeScriptAnalysisLauncher.Configuration(node, sha(Files.readAllBytes(node)), worker.toRealPath(), TypeScriptAnalysisLauncher.WORKER_SHA256, compiler, TypeScriptAnalysisLauncher.COMPILER_SHA256, compiler.getParent(), TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
        TypeScriptAnalysisLauncher launcher = new TypeScriptAnalysisLauncher(mapper, config);
        var request = captured(fixture("symbols", "input")); launcher.validateInput(request); var spec = launcher.prepare(directory.toRealPath());
        ProcessBuilder builder = new ProcessBuilder(spec.command()).directory(directory.toFile()); builder.environment().clear(); builder.environment().putAll(spec.environment()); Process process = builder.start();
        var stdout = CompletableFuture.supplyAsync(() -> { try { return process.getInputStream().readAllBytes(); } catch (Exception exception) { throw new RuntimeException(exception); } });
        var stderr = CompletableFuture.supplyAsync(() -> { try { return process.getErrorStream().readAllBytes(); } catch (Exception exception) { throw new RuntimeException(exception); } });
        var stdin = CompletableFuture.runAsync(() -> { try (var sink = process.getOutputStream()) { sink.write(request.input()); } catch (Exception exception) { throw new RuntimeException(exception); } });
        try { assertTrue(process.waitFor(35, TimeUnit.SECONDS), "Unchanged 35-second fixture deadline"); stdin.get(1, TimeUnit.SECONDS); assertEquals(0, process.exitValue()); assertEquals(0, stderr.get(1, TimeUnit.SECONDS).length); assertEquals("OK", launcher.validate(stdout.get(1, TimeUnit.SECONDS), process.exitValue(), request).get("status")); System.out.println("Actual pinned worker v2 roundtrip exit=" + process.exitValue() + ", pid=" + process.pid()); }
        finally { if (process.isAlive()) process.destroyForcibly(); }
    }

    private static String sha(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
}
