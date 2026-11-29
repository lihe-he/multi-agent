package dev.agentworkbench;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 无进程单元测试覆盖配置拒绝及响应协议；真实 TypeScript 往返由 Supervisor 测试单独启用。
 */
class TypeScriptAnalysisLauncherTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private static final String SNAPSHOT = "sha256:" + "a".repeat(64);
    private static final String NODE_PIN = "b".repeat(64);

    @BeforeEach
    void canonicalizeTemporaryDirectory() throws Exception {
        directory = directory.toRealPath();
    }

    private TypeScriptAnalysisLauncher launcher() {
        return new TypeScriptAnalysisLauncher(mapper, null, Map.of());
    }

    private TypeScriptAnalysisLauncher.Configuration configuration(Path node, String nodePin, Path worker, Path compiler, Path libraries) {
        return new TypeScriptAnalysisLauncher.Configuration(node, nodePin, worker, TypeScriptAnalysisLauncher.WORKER_SHA256,
            compiler, TypeScriptAnalysisLauncher.COMPILER_SHA256, libraries, TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
    }

    private LanguageAnalysisSupervisor.CapturedRequest request() throws Exception {
        return captured(obj("schemaVersion", 1, "requestId", "fixture-request", "snapshotId", SNAPSHOT, "generationId", "fixture-generation",
            "libraryManifestSha256", TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256,
            "options", obj("strict", true, "target", "ES2022", "module", "ESNext", "jsx", "Preserve", "moduleResolution", "Bundler"),
            "query", obj("operation", "symbols", "name", "original", "limit", 100)));
    }

    private LanguageAnalysisSupervisor.CapturedRequest captured(Map<String, Object> input) throws Exception {
        return new LanguageAnalysisSupervisor.CapturedRequest("fixture-request", SNAPSHOT, "fixture-generation", mapper.writeValueAsBytes(input));
    }

    private Map<String, Object> failure(String status) {
        return obj("schemaVersion", 1, "requestId", "fixture-request", "snapshotId", SNAPSHOT, "generationId", "fixture-generation",
            "status", status, "semanticLevel", "NONE", "emptyMeaning", "NOT_EVALUATED", "reasons", List.of("FIXTURE_REASON"), "resultCount", 0, "groups", List.of());
    }

    private Map<String, Object> success() throws Exception {
        Map<String, Object> response = failure("OK");
        response.putAll(obj("semanticLevel", "CONFIRMED_BINDING", "emptyMeaning", "NO_MATCH_IN_COMPLETE_DECLARED_SCOPE", "reasons", List.of(),
            "engine", obj("name", "typescript", "version", "5.7.2", "sha256", TypeScriptAnalysisLauncher.COMPILER_SHA256,
                "libraryManifestSha256", TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256,
                "effectiveOptionsSha256", sha256("{\"jsx\":\"Preserve\",\"module\":\"ESNext\",\"moduleResolution\":\"Bundler\",\"strict\":true,\"target\":\"ES2022\"}".getBytes(StandardCharsets.UTF_8))),
            "operation", "symbols", "coverage", obj(), "diagnostics", List.of()));
        return response;
    }

    private IllegalArgumentException rejected(Map<String, Object> response, int exitCode) throws Exception {
        return assertThrows(IllegalArgumentException.class, () -> launcher().validate(mapper.writeValueAsBytes(response), exitCode, request()));
    }

    @Test
    void missingConfigurationIsExplicitlyUnavailableAndNeverSearchesAmbientPaths() throws Exception {
        Map<String, String> hostile = Map.of("PATH", directory.toString(), "NODE_PATH", directory.toString(), "ELECTRON_RUN_AS_NODE", "1",
            "WORKBENCH_ANALYSIS_TYPESCRIPT_NODE", directory.resolve("discovered-node.exe").toString());
        var launcher = new TypeScriptAnalysisLauncher(mapper, null, hostile);
        ApiException unavailable = assertThrows(ApiException.class, () -> launcher.prepare(directory));
        assertEquals(503, unavailable.status());
        assertEquals("LANGUAGE_ANALYSIS_UNAVAILABLE: MISSING_CONFIGURATION", unavailable.getMessage());
        try (var entries = Files.list(directory)) { assertEquals(0, entries.count()); }
    }

    @Test
    void allEightConfigurationValuesHaveExplicitPropertyAndEnvironmentNames() {
        Map<String, String> environment = new HashMap<>();
        environment.put("WORKBENCH_ANALYSIS_TYPESCRIPT_NODE", directory.resolve("node.exe").toString());
        environment.put("WORKBENCH_ANALYSIS_TYPESCRIPT_NODE_SHA256", NODE_PIN);
        environment.put("WORKBENCH_ANALYSIS_TYPESCRIPT_WORKER", directory.resolve("worker.cjs").toString());
        environment.put("WORKBENCH_ANALYSIS_TYPESCRIPT_WORKER_SHA256", TypeScriptAnalysisLauncher.WORKER_SHA256);
        environment.put("WORKBENCH_ANALYSIS_TYPESCRIPT_COMPILER", directory.resolve("typescript.js").toString());
        environment.put("WORKBENCH_ANALYSIS_TYPESCRIPT_COMPILER_SHA256", TypeScriptAnalysisLauncher.COMPILER_SHA256);
        environment.put("WORKBENCH_ANALYSIS_TYPESCRIPT_LIBRARY_DIRECTORY", directory.resolve("libraries").toString());
        environment.put("WORKBENCH_ANALYSIS_TYPESCRIPT_LIBRARY_MANIFEST_SHA256", TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
        var fromEnvironment = TypeScriptAnalysisLauncher.Configuration.from(key -> null, environment);
        assertEquals(configuration(directory.resolve("node.exe"), NODE_PIN, directory.resolve("worker.cjs"), directory.resolve("typescript.js"), directory.resolve("libraries")), fromEnvironment);
        Map<String, String> properties = new HashMap<>();
        properties.put("workbench.analysis.typescript.node", directory.resolve("explicit-node.exe").toString());
        properties.put("workbench.analysis.typescript.nodeSha256", "c".repeat(64));
        properties.put("workbench.analysis.typescript.worker", directory.resolve("explicit-worker.cjs").toString());
        properties.put("workbench.analysis.typescript.workerSha256", TypeScriptAnalysisLauncher.WORKER_SHA256);
        properties.put("workbench.analysis.typescript.compiler", directory.resolve("explicit-typescript.js").toString());
        properties.put("workbench.analysis.typescript.compilerSha256", TypeScriptAnalysisLauncher.COMPILER_SHA256);
        properties.put("workbench.analysis.typescript.libraryDirectory", directory.resolve("explicit-libraries").toString());
        properties.put("workbench.analysis.typescript.libraryManifestSha256", TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
        var fromProperties = TypeScriptAnalysisLauncher.Configuration.from(properties::get, environment);
        assertEquals(configuration(directory.resolve("explicit-node.exe"), "c".repeat(64), directory.resolve("explicit-worker.cjs"), directory.resolve("explicit-typescript.js"), directory.resolve("explicit-libraries")), fromProperties);
        properties.put("workbench.analysis.typescript.node", "");
        assertNull(TypeScriptAnalysisLauncher.Configuration.from(properties::get, environment).node(), "An explicitly blank property must not silently fall back to an environment value");
    }

    @Test
    void environmentIsAnAllowlistWithPrivateHomeAndTemporaryDirectories() {
        Map<String, String> hostile = new HashMap<>();
        for (String key : List.of("PATH", "NODE_OPTIONS", "NODE_PATH", "ELECTRON_RUN_AS_NODE", "WORKBENCH_TOKEN", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS",
            "AWS_SECRET_ACCESS_KEY", "OPENAI_API_KEY", "HTTPS_PROXY", "LD_PRELOAD", "DYLD_INSERT_LIBRARIES", "HOME", "USERPROFILE", "TMP", "TEMP", "TMPDIR")) hostile.put(key, "not-inherited");
        hostile.put("systemroot", "C:\\Windows"); hostile.put("WINDIR", "C:\\Windows"); hostile.put("SystemDrive", "C:");
        Path home = directory.resolve("home"), temporary = directory.resolve("tmp");
        Map<String, String> result = TypeScriptAnalysisLauncher.environment(home, temporary, hostile);
        assertEquals(Map.of("SystemRoot", "C:\\Windows", "WINDIR", "C:\\Windows", "SystemDrive", "C:", "HOME", home.toString(), "USERPROFILE", home.toString(),
            "TMP", temporary.toString(), "TEMP", temporary.toString(), "TMPDIR", temporary.toString()), result);
        assertThrows(UnsupportedOperationException.class, () -> result.put("NODE_OPTIONS", "--require bad.cjs"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "worker", "compiler", "libraries"})
    void missingAnyExplicitPathIsUnavailable(String missing) {
        var config = configuration("node".equals(missing) ? null : directory.resolve("node.exe"), NODE_PIN,
            "worker".equals(missing) ? null : directory.resolve("worker.cjs"), "compiler".equals(missing) ? null : directory.resolve("typescript.js"),
            "libraries".equals(missing) ? null : directory.resolve("libraries"));
        ApiException unavailable = assertThrows(ApiException.class, () -> new TypeScriptAnalysisLauncher(mapper, config).prepare(directory));
        assertEquals(503, unavailable.status()); assertTrue(unavailable.getMessage().endsWith("MISSING_CONFIGURATION"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"node", "worker", "compiler", "libraries"})
    void missingAnyIndependentPinIsUnavailable(String missing) {
        var config = new TypeScriptAnalysisLauncher.Configuration(directory.resolve("node.exe"), "node".equals(missing) ? "" : NODE_PIN,
            directory.resolve("worker.cjs"), "worker".equals(missing) ? null : TypeScriptAnalysisLauncher.WORKER_SHA256,
            directory.resolve("typescript.js"), "compiler".equals(missing) ? "" : TypeScriptAnalysisLauncher.COMPILER_SHA256,
            directory.resolve("libraries"), "libraries".equals(missing) ? null : TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
        ApiException unavailable = assertThrows(ApiException.class, () -> new TypeScriptAnalysisLauncher(mapper, config).prepare(directory));
        assertEquals(503, unavailable.status()); assertTrue(unavailable.getMessage().endsWith("MISSING_CONFIGURATION"));
    }

    @Test
    void independentlySuppliedPinsCannotRepinReviewedWorkerCompilerOrLibraries() {
        List<TypeScriptAnalysisLauncher.Configuration> untrusted = List.of(
            configuration(directory.resolve("node.exe"), "B".repeat(64), directory.resolve("worker.cjs"), directory.resolve("typescript.js"), directory.resolve("libraries")),
            new TypeScriptAnalysisLauncher.Configuration(directory.resolve("node.exe"), NODE_PIN, directory.resolve("worker.cjs"), "c".repeat(64), directory.resolve("typescript.js"), TypeScriptAnalysisLauncher.COMPILER_SHA256, directory.resolve("libraries"), TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256),
            new TypeScriptAnalysisLauncher.Configuration(directory.resolve("node.exe"), NODE_PIN, directory.resolve("worker.cjs"), TypeScriptAnalysisLauncher.WORKER_SHA256, directory.resolve("typescript.js"), "c".repeat(64), directory.resolve("libraries"), TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256),
            new TypeScriptAnalysisLauncher.Configuration(directory.resolve("node.exe"), NODE_PIN, directory.resolve("worker.cjs"), TypeScriptAnalysisLauncher.WORKER_SHA256, directory.resolve("typescript.js"), TypeScriptAnalysisLauncher.COMPILER_SHA256, directory.resolve("libraries"), "c".repeat(64)));
        for (var config : untrusted) {
            ApiException unavailable = assertThrows(ApiException.class, () -> new TypeScriptAnalysisLauncher(mapper, config).prepare(directory));
            assertEquals(503, unavailable.status()); assertTrue(unavailable.getMessage().endsWith("UNTRUSTED_PIN"));
        }
    }

    @Test
    void relativeRuntimePathIsRejectedBeforeAnyProcessCanStart() {
        var config = configuration(Path.of("node"), NODE_PIN, directory.resolve("worker.cjs"), directory.resolve("typescript.js"), directory.resolve("libraries"));
        ApiException unavailable = assertThrows(ApiException.class, () -> new TypeScriptAnalysisLauncher(mapper, config).prepare(directory));
        assertEquals(503, unavailable.status()); assertTrue(unavailable.getMessage().endsWith("ABSOLUTE_PATH_REQUIRED"));
    }

    @Test
    void actualNodeAndWorkerBytesMustMatchTheirPins() throws Exception {
        Path node = Files.writeString(directory.resolve("node.exe"), "fixture-runtime"), worker = Files.writeString(directory.resolve("worker.cjs"), "unreviewed-worker");
        Path compiler = Files.writeString(directory.resolve("typescript.js"), "placeholder"), libraries = Files.createDirectory(directory.resolve("libraries"));
        ApiException wrongNode = assertThrows(ApiException.class, () -> new TypeScriptAnalysisLauncher(mapper, configuration(node, NODE_PIN, worker, compiler, libraries)).prepare(directory));
        assertEquals(503, wrongNode.status()); assertTrue(wrongNode.getMessage().endsWith("ASSET_HASH_MISMATCH"), wrongNode.getMessage());
        ApiException wrongWorker = assertThrows(ApiException.class, () -> new TypeScriptAnalysisLauncher(mapper, configuration(node, sha256(Files.readAllBytes(node)), worker, compiler, libraries)).prepare(directory));
        assertEquals(503, wrongWorker.status()); assertTrue(wrongWorker.getMessage().endsWith("ASSET_HASH_MISMATCH"), wrongWorker.getMessage());
        assertFalse(Files.exists(directory.resolve("home"))); assertFalse(Files.exists(directory.resolve("tmp")));
    }

    @Test
    void packagedWorkerBytesMatchTheReviewedIndependentPin() throws Exception {
        try (var resource = getClass().getResourceAsStream("/symbols/typescript-worker.cjs")) {
            assertNotNull(resource);
            assertEquals(TypeScriptAnalysisLauncher.WORKER_SHA256, sha256(resource.readAllBytes()));
        }
    }

    @Test
    void actualCompilerBytesCannotBeRepinnedByTheRequest() throws Exception {
        Path node = Files.writeString(directory.resolve("node.exe"), "fixture-runtime");
        Path worker = directory.resolve("worker.cjs");
        try (var resource = getClass().getResourceAsStream("/symbols/typescript-worker.cjs")) { assertNotNull(resource); Files.write(worker, resource.readAllBytes()); }
        Path compiler = Files.writeString(directory.resolve("typescript.js"), "untrusted compiler bytes"), libraries = Files.createDirectory(directory.resolve("libraries"));
        ApiException unavailable = assertThrows(ApiException.class, () -> new TypeScriptAnalysisLauncher(mapper, configuration(node, sha256(Files.readAllBytes(node)), worker, compiler, libraries)).prepare(directory));
        assertEquals(503, unavailable.status()); assertTrue(unavailable.getMessage().endsWith("ASSET_HASH_MISMATCH"), unavailable.getMessage());
    }

    @Test
    void libraryCountAndEveryLibraryByteRemainIndependentlyPinned() throws Exception {
        Path libraries = Files.createDirectory(directory.resolve("libraries"));
        ApiException empty = assertThrows(ApiException.class, () -> launcher().verifyLibraryDistribution(libraries));
        assertEquals(503, empty.status()); assertTrue(empty.getMessage().endsWith("LIBRARY_COUNT_MISMATCH"), empty.getMessage());
        for (int index = 0; index < TypeScriptAnalysisLauncher.LIBRARY_COUNT; index++) Files.writeString(libraries.resolve("lib.fixture" + index + ".d.ts"), "declare const fixture" + index + ": number;\n");
        ApiException altered = assertThrows(ApiException.class, () -> launcher().verifyLibraryDistribution(libraries));
        assertEquals(503, altered.status()); assertTrue(altered.getMessage().endsWith("LIBRARY_MANIFEST_MISMATCH"), altered.getMessage());
        Files.writeString(libraries.resolve("lib.extra.d.ts"), "declare const extra: number;\n");
        ApiException extra = assertThrows(ApiException.class, () -> launcher().verifyLibraryDistribution(libraries));
        assertEquals(503, extra.status()); assertTrue(extra.getMessage().endsWith("LIBRARY_COUNT_MISMATCH"), extra.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"INVALID_REQUEST", "UNAVAILABLE", "LIMIT_REACHED", "FAILED"})
    void matchedFailureJsonIsConsumableOnlyWithExitOne(String status) throws Exception {
        Map<String, Object> response = failure(status);
        assertEquals(response, launcher().validate(mapper.writeValueAsBytes(response), 1, request()));
        assertTrue(rejected(response, 0).getMessage().contains("INVALID_FAILURE_SEMANTICS"));
        assertTrue(rejected(response, 2).getMessage().contains("INVALID_FAILURE_SEMANTICS"));
    }

    @Test
    void successOrPartialWithNonzeroExitCannotBeConsumedAsSuccess() throws Exception {
        Map<String, Object> response = success();
        assertTrue(rejected(response, 1).getMessage().contains("STATUS_EXIT_MISMATCH"));
        response.putAll(obj("status", "PARTIAL", "reasons", List.of("SOURCE_SET_INCOMPLETE"), "emptyMeaning", "UNKNOWN_COVERAGE"));
        assertTrue(rejected(response, 1).getMessage().contains("STATUS_EXIT_MISMATCH"));
        response.put("status", "SUCCESS");
        assertTrue(rejected(response, 0).getMessage().contains("STATUS_EXIT_MISMATCH"));
    }

    @Test
    void failureStatusCannotCarryResultsOrAssertSemanticSuccess() throws Exception {
        List<Consumer<Map<String, Object>>> mutations = List.of(
            response -> response.put("resultCount", 1), response -> response.put("groups", List.of(obj("forged", true))),
            response -> response.put("semanticLevel", "CONFIRMED_BINDING"), response -> response.put("emptyMeaning", "NO_MATCH_IN_COMPLETE_DECLARED_SCOPE"),
            response -> response.put("engine", obj("name", "typescript")), response -> response.put("reasons", List.of()),
            response -> response.put("reasons", List.of("Z_REASON", "A_REASON")), response -> response.put("reasons", List.of("REPEATED", "REPEATED")));
        for (var mutation : mutations) { Map<String, Object> response = failure("FAILED"); mutation.accept(response); rejected(response, 1); }
    }

    @ParameterizedTest
    @ValueSource(strings = {"requestId", "snapshotId", "generationId"})
    void responseIdentityMustMatchTheOriginalCapture(String field) throws Exception {
        Map<String, Object> response = failure("FAILED"); response.put(field, "other");
        assertTrue(rejected(response, 1).getMessage().contains("RESPONSE_IDENTITY_MISMATCH"));
    }

    @Test
    void responseMustBeOneStrictUtf8ObjectWithoutDuplicateOrTrailingMembers() throws Exception {
        var launcher = launcher(); byte[] valid = mapper.writeValueAsBytes(failure("FAILED"));
        String json = new String(valid, StandardCharsets.UTF_8);
        for (byte[] invalid : List.of(new byte[] {(byte) 0xc3, (byte) 0x28}, (json + " {}").getBytes(StandardCharsets.UTF_8), "[]".getBytes(StandardCharsets.UTF_8),
            (json.substring(0, json.length() - 1) + ",\"sta\\u0074us\":\"FAILED\"}").getBytes(StandardCharsets.UTF_8), new byte[1024 * 1024 + 1])) {
            assertThrows(Exception.class, () -> launcher.validate(invalid, 1, request()));
        }
        assertFalse(mapper.isEnabled(JsonParser.Feature.STRICT_DUPLICATE_DETECTION), "Launcher parsing must not mutate the application's mapper");
        assertEquals(failure("FAILED"), launcher.validate((json + "\n").getBytes(StandardCharsets.UTF_8), 1, request()));
    }

    @Test
    void unsupportedSchemaAndUnknownResponseFieldsAreRejected() throws Exception {
        Map<String, Object> response = failure("FAILED"); response.put("schemaVersion", 2);
        assertTrue(rejected(response, 1).getMessage().contains("INTEGER_OUT_OF_RANGE"));
        response = failure("FAILED"); response.put("unexpected", true); rejected(response, 1);
        response = failure("FAILED"); response.remove("groups"); rejected(response, 1);
    }

    @Test
    void statusReasonsAndEmptyMeaningCannotOverstateCoverage() throws Exception {
        Map<String, Object> response = success(); response.put("reasons", List.of("SOURCE_SET_INCOMPLETE"));
        assertTrue(rejected(response, 0).getMessage().contains("INVALID_STATUS_REASONS"));
        response = success(); response.put("status", "PARTIAL");
        assertTrue(rejected(response, 0).getMessage().contains("INVALID_STATUS_REASONS"));
        response = success(); response.putAll(obj("status", "PARTIAL", "reasons", List.of("SOURCE_SET_INCOMPLETE")));
        assertTrue(rejected(response, 0).getMessage().contains("INVALID_EMPTY_MEANING"));
        response = success(); response.put("resultCount", 1);
        assertTrue(rejected(response, 0).getMessage().contains("INVALID_EMPTY_MEANING"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"name", "version", "sha256", "libraryManifestSha256", "effectiveOptionsSha256"})
    void engineCompilerLibraryAndCanonicalOptionsIdentitiesMustMatch(String field) throws Exception {
        Map<String, Object> response = success(); map(response, "engine").put(field, "mismatch");
        String reason = "effectiveOptionsSha256".equals(field) ? "OPTIONS_IDENTITY_MISMATCH" : "ENGINE_IDENTITY_MISMATCH";
        assertTrue(rejected(response, 0).getMessage().contains(reason));
    }

    @Test
    void canonicalOptionHashDoesNotDependOnCapturedObjectMemberOrder() throws Exception {
        Map<String, Object> response = success();
        IllegalArgumentException failure = rejected(response, 0);
        assertTrue(failure.getMessage().contains("ARRAY_REQUIRED"), "The authored canonical options hash must pass before this deliberately incomplete protocol fixture reaches the missing files array");
        response.put("operation", "references");
        assertTrue(rejected(response, 0).getMessage().contains("OPERATION_MISMATCH"));
    }

    @Test
    void unsafeOrMalformedUnicodeOptionsCannotAcquireAValidOptionsIdentity() throws Exception {
        Map<String, Object> base = mapper.readValue(request().input(), new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        for (Object value : List.of(Long.MIN_VALUE, 9_007_199_254_740_992L, 1.5)) {
            map(base, "options").put("unsafe", value);
            var captured = captured(base); byte[] output = mapper.writeValueAsBytes(success());
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> launcher().validate(output, 0, captured));
            assertTrue(failure.getMessage().contains("UNSAFE_CANONICAL_NUMBER"));
        }
        String malformed = new String(request().input(), StandardCharsets.UTF_8).replace("\"strict\":true", "\"strict\":true,\"unsafe\":\"\\ud800\"");
        var captured = new LanguageAnalysisSupervisor.CapturedRequest("fixture-request", SNAPSHOT, "fixture-generation", malformed.getBytes(StandardCharsets.UTF_8));
        byte[] output = mapper.writeValueAsBytes(success());
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> launcher().validate(output, 0, captured));
        assertTrue(failure.getMessage().contains("INVALID_UNICODE"));
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
