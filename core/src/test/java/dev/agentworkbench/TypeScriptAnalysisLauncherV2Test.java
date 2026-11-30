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
 * 真实固定 worker 夹具覆盖 v2 的输入、三份 coverage 与角色/身份/UTF-16 回验，并保留 v1 原测试。
 */
class TypeScriptAnalysisLauncherV2Test {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    private TypeScriptAnalysisLauncher launcher() { return new TypeScriptAnalysisLauncher(mapper, null, Map.of()); }

    private ObjectNode fixture(String name, String kind) throws Exception {
        try (var input = getClass().getResourceAsStream("/symbols/launcher-v2/" + name + "." + kind + ".json")) {
            assertNotNull(input); return (ObjectNode) mapper.readTree(input);
        }
    }

    private LanguageAnalysisSupervisor.CapturedRequest captured(JsonNode input) throws Exception {
        return new LanguageAnalysisSupervisor.CapturedRequest(input.get("requestId").textValue(), input.get("snapshotId").textValue(), input.get("generationId").textValue(), mapper.writeValueAsBytes(input));
    }

    private void accepted(ObjectNode input, ObjectNode output) throws Exception {
        TypeScriptAnalysisLauncher launcher = launcher(); launcher.validateInput(captured(input));
        assertEquals(mapper.convertValue(output, Map.class), launcher.validate(mapper.writeValueAsBytes(output), 0, captured(input)));
    }

    private void rejected(ObjectNode input, ObjectNode output, int exit) throws Exception {
        byte[] bytes = mapper.writeValueAsBytes(output); var request = captured(input);
        assertThrows(Exception.class, () -> launcher().validate(bytes, exit, request));
    }

    private ObjectNode at(ObjectNode output) { return (ObjectNode) output.path("groups").get(0).path("definition").path("location"); }
    private ObjectNode source(ObjectNode input) { return (ObjectNode) input.path("files").get(0); }
    private ObjectNode analyzerFile(ObjectNode output) { return (ObjectNode) output.path("analyzerCoverage").path("files").get(0); }

    private ObjectNode failure(ObjectNode input) {
        ObjectNode response = mapper.createObjectNode();
        response.put("schemaVersion", 2);
        for (String key : new String[] {"requestId", "snapshotId", "analysisViewId", "generationId"}) response.set(key, input.get(key));
        response.put("status", "FAILED"); response.put("semanticLevel", "NONE"); response.put("emptyMeaning", "NOT_EVALUATED");
        response.putArray("reasons").add("WORKER_EXECUTION_FAILED"); response.put("resultCount", 0); response.putArray("groups"); return response;
    }

    @ParameterizedTest
    @ValueSource(strings = {"symbols", "references", "diagnostics", "lib-definition", "capture-partial", "option-relative", "metadata-integral", "dot-ts", "unicode-path"})
    void originalFrozenWorkerResponsesPassAllIndependentV2Checks(String name) throws Exception { accepted(fixture(name, "input"), fixture(name, "output")); }

    @Test
    void snapshotUuidAndViewDigestStayDistinctAndQueryIdentityDoesNotRebindTheView() throws Exception {
        ObjectNode input = fixture("symbols", "input"); TypeScriptAnalysisLauncher launcher = launcher();
        String view = launcher.analysisViewId(mapper.convertValue(input, Map.class)); assertEquals(input.path("analysisViewId").textValue(), view);
        input.put("requestId", "another-request"); input.put("generationId", "another-generation"); ((ObjectNode) input.get("query")).put("name", "different");
        assertEquals(view, launcher.analysisViewId(mapper.convertValue(input, Map.class)));
        input.put("snapshotId", "00000000-0000-0000-0000-000000000003"); assertNotEquals(view, launcher.analysisViewId(mapper.convertValue(input, Map.class)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"requestId", "snapshotId", "analysisViewId", "generationId"})
    void responseCannotSubstituteAnyOriginalIdentity(String key) throws Exception { ObjectNode input = fixture("symbols", "input"), output = fixture("symbols", "output"); output.put(key, "other"); rejected(input, output, 0); }

    @ParameterizedTest
    @ValueSource(strings = {"sha-uuid", "upper-uuid", "view-uuid", "view-forgery", "legacy-scope", "unknown-top", "unknown-file", "namespace", "metadata-kind", "content-version", "hash", "duplicate-source", "case-collision", "unsafe-path", "missing-lib", "coverage-count", "coverage-upgrade", "policy-gap", "options-plugin", "query-role", "timeout"})
    void invalidInputCannotAcquireAConsumableResponse(String mutation) throws Exception {
        ObjectNode input = fixture("symbols", "input"), output = fixture("symbols", "output"), file = source(input);
        switch (mutation) {
            case "sha-uuid" -> input.put("snapshotId", "sha256:" + "a".repeat(64));
            case "upper-uuid" -> input.put("snapshotId", "AAAAAAAA-0000-0000-0000-000000000001");
            case "view-uuid" -> input.put("analysisViewId", "00000000-0000-0000-0000-000000000002");
            case "view-forgery" -> input.put("analysisViewId", "sha256:" + "0".repeat(64));
            case "legacy-scope" -> input.putObject("scope").put("sourceSetDeclaredComplete", true);
            case "unknown-top" -> input.put("workspace", directory.toString());
            case "unknown-file" -> file.put("physicalPath", directory.toString());
            case "namespace" -> file.put("namespace", "LIB");
            case "metadata-kind" -> file.put("kind", "RESOLUTION_METADATA");
            case "content-version" -> file.put("version", "old-version");
            case "hash" -> file.put("sha256", "0".repeat(64));
            case "duplicate-source" -> ((ArrayNode) input.get("files")).add(file.deepCopy());
            case "case-collision" -> { ObjectNode other = file.deepCopy(); other.put("sourceId", "different-source"); other.put("path", "SRC/MAIN.ts"); ((ArrayNode) input.get("files")).add(other); }
            case "unsafe-path" -> file.put("path", "src/.git/main.ts");
            case "missing-lib" -> ((ArrayNode) input.get("files")).remove(2);
            case "coverage-count" -> ((ObjectNode) input.get("captureCoverage")).put("capturedCount", 1);
            case "coverage-upgrade" -> ((ObjectNode) input.get("captureCoverage")).put("enumerationComplete", false);
            case "policy-gap" -> { ObjectNode coverage = (ObjectNode) input.get("captureCoverage"); coverage.put("status", "PARTIAL"); coverage.put("dependencyClosureComplete", false); coverage.put("omissionCount", 1); coverage.withArray("gaps").addObject().put("path", "forged.ts").put("reason", "DEPENDENCY_CLOSURE_UNPROVEN").put("impact", "DEPENDENCY_CLOSURE"); }
            case "options-plugin" -> ((ObjectNode) input.get("options")).putArray("plugins").add("untrusted");
            case "query-role" -> { ObjectNode query = (ObjectNode) input.get("query"); query.remove("name"); query.put("operation", "definition"); query.put("path", "package.json"); query.putObject("position").put("line", 0).put("character", 0); }
            case "timeout" -> input.put("timeoutMs", 30_001);
            default -> fail(mutation);
        }
        rejected(input, output, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"capture-copy", "analyzer-count", "metadata-count", "analyzer-namespace", "analyzer-source", "analyzer-byte", "diagnostic-limit", "merged-status", "merged-source", "merged-closure", "merged-reasons", "missing-analyzer", "unknown-coverage"})
    void threeCoverageObjectsCannotBeAliasedOrOverstated(String mutation) throws Exception {
        ObjectNode input = fixture("symbols", "input"), output = fixture("symbols", "output");
        switch (mutation) {
            case "capture-copy" -> ((ObjectNode) output.get("captureCoverage")).put("scopeDigest", "0".repeat(64));
            case "analyzer-count" -> ((ObjectNode) output.get("analyzerCoverage")).put("sourceCount", 2);
            case "metadata-count" -> ((ObjectNode) output.get("analyzerCoverage")).put("capturedResolutionMetadataCount", 0);
            case "analyzer-namespace" -> analyzerFile(output).put("namespace", "LIB");
            case "analyzer-source" -> analyzerFile(output).put("sourceId", input.path("files").get(1).path("sourceId").textValue());
            case "analyzer-byte" -> analyzerFile(output).put("byteLength", 1);
            case "diagnostic-limit" -> ((ObjectNode) output.get("analyzerCoverage")).put("diagnosticLimitReached", true);
            case "merged-status" -> ((ObjectNode) output.get("coverage")).put("status", "PARTIAL");
            case "merged-source" -> ((ObjectNode) output.get("coverage")).put("sourceSetComplete", false);
            case "merged-closure" -> ((ObjectNode) output.get("coverage")).put("dependencyClosureComplete", false);
            case "merged-reasons" -> ((ObjectNode) output.get("coverage")).putArray("reasons").add("SOURCE_SET_INCOMPLETE");
            case "missing-analyzer" -> output.remove("analyzerCoverage");
            case "unknown-coverage" -> ((ObjectNode) output.get("analyzerCoverage")).put("complete", true);
            default -> fail(mutation);
        }
        rejected(input, output, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"namespace", "role", "metadata-source", "library-source", "source-id", "hash", "version", "path", "start", "range", "surrogate", "crlf", "symbol", "result-count"})
    void everyLocationRetainsItsOriginalRoleIdentityAndUtf16Span(String mutation) throws Exception {
        ObjectNode input = fixture("symbols", "input"), output = fixture("symbols", "output"), at = at(output);
        switch (mutation) {
            case "namespace" -> at.put("namespace", "LIB");
            case "role" -> at.put("kind", "LIB");
            case "metadata-source", "library-source" -> { JsonNode file = input.path("files").get("metadata-source".equals(mutation) ? 1 : 2); for (String key : new String[] {"sourceId", "namespace", "path", "kind", "sha256", "version"}) at.set(key, file.get(key)); }
            case "source-id" -> at.put("sourceId", "unregistered-source");
            case "hash" -> at.put("sha256", "0".repeat(64));
            case "version" -> at.put("version", "sha256:" + "0".repeat(64));
            case "path" -> at.put("path", "elsewhere.ts");
            case "start" -> at.put("start", at.path("start").intValue() + 1);
            case "range" -> ((ObjectNode) at.path("range").path("start")).put("character", 1);
            case "surrogate" -> { at.put("start", 4); at.put("length", 1); ((ObjectNode) at.path("range").path("start")).put("line", 0).put("character", 4); ((ObjectNode) at.path("range").path("end")).put("line", 0).put("character", 5); }
            case "crlf" -> ((ObjectNode) at.path("range").path("start")).put("line", 0).put("character", 6);
            case "symbol" -> ((ObjectNode) output.path("groups").get(0)).put("symbolId", "ts:" + "0".repeat(64));
            case "result-count" -> output.put("resultCount", 0);
            default -> fail(mutation);
        }
        rejected(input, output, 0);
    }

    @Test
    void policyPartialCannotBeUpgradedOrTurnedIntoConfirmedEmpty() throws Exception {
        ObjectNode input = fixture("capture-partial", "input"), output = fixture("capture-partial", "output");
        output.put("status", "OK"); output.putArray("reasons"); ((ObjectNode) output.get("coverage")).put("status", "COMPLETE").put("dependencyClosureComplete", true); ((ObjectNode) output.get("coverage")).putArray("reasons"); rejected(input, output, 0);
        output = fixture("capture-partial", "output"); output.put("resultCount", 0); output.putArray("groups"); output.put("emptyMeaning", "NO_MATCH_IN_COMPLETE_DECLARED_SCOPE"); rejected(input, output, 0);
    }

    @Test
    void compilerErrorCannotClaimCompleteSourceOrHideItsDiagnosticIdentity() throws Exception {
        ObjectNode input = fixture("diagnostics", "input"), output = fixture("diagnostics", "output");
        analyzerFile(output).put("state", "COMPLETE"); analyzerFile(output).putArray("reasons"); ((ObjectNode) output.get("analyzerCoverage")).put("completeSourceCount", 1); rejected(input, output, 0);
        output = fixture("diagnostics", "output"); ((ObjectNode) output.path("diagnostics").get(0)).put("namespace", "LIB"); rejected(input, output, 0);
    }

    @Test
    void referencesHonorDeclarationAndQuotaWithoutChangingThePinnedAnalysisView() throws Exception {
        ObjectNode input = fixture("references", "input"), output = fixture("references", "output");
        ((ObjectNode) input.get("query")).put("includeDeclaration", false); rejected(input, output, 0);
        input = fixture("references", "input"); ((ObjectNode) input.get("query")).put("limit", 1); rejected(input, output, 0);
        input = fixture("references", "input"); ArrayNode refs = (ArrayNode) output.path("groups").get(0).path("references"); refs.add(refs.get(0).deepCopy()); output.put("resultCount", 3); rejected(input, output, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "INVALID_REQUEST", "UNAVAILABLE", "LIMIT_REACHED"})
    void failureHasNoInventedCoverageOrSemanticResults(String status) throws Exception {
        ObjectNode input = fixture("symbols", "input"), response = failure(input); response.put("status", status); var captured = captured(input);
        assertEquals(mapper.convertValue(response, Map.class), launcher().validate(mapper.writeValueAsBytes(response), 1, captured));
        rejected(input, response, 0); response.putObject("analyzerCoverage"); rejected(input, response, 1);
        response = failure(input); response.put("semanticLevel", "CONFIRMED_BINDING"); rejected(input, response, 1);
        response = failure(input); response.put("resultCount", 1); rejected(input, response, 1);
    }

    @Test
    void explicitV2NeverFallsBackToV1AndStrictJsonOrByteQuotasRemainEnforced() throws Exception {
        ObjectNode input = fixture("symbols", "input"), output = failure(input); output.put("schemaVersion", 1); rejected(input, output, 1);
        var request = captured(input); byte[] valid = mapper.writeValueAsBytes(failure(input)); String json = new String(valid, StandardCharsets.UTF_8);
        for (byte[] invalid : new byte[][] { (json + " {}").getBytes(StandardCharsets.UTF_8), (json.substring(0, json.length() - 1) + ",\"status\":\"FAILED\"}").getBytes(StandardCharsets.UTF_8), new byte[] {(byte) 0xc3, 0x28}, new byte[1024 * 1024 + 1] }) assertThrows(Exception.class, () -> launcher().validate(invalid, 1, request));
        source(input).put("content", "x".repeat(2 * 1024 * 1024 + 1)); rejected(input, output, 1);
        input = fixture("symbols", "input"); ArrayNode files = (ArrayNode) input.get("files"); JsonNode repeated = files.get(0); while (files.size() <= 10_000) files.add(repeated); var excessive = captured(input); assertThrows(Exception.class, () -> launcher().validateInput(excessive));
    }

    @Test
    void actualNewWorkerAssetIsPinnedAndOldWorkerPinIsRefused() throws Exception {
        byte[] worker; try (var resource = getClass().getResourceAsStream("/symbols/typescript-worker.cjs")) { assertNotNull(resource); worker = resource.readAllBytes(); }
        assertEquals("43e5f4584bdfdbf1adfb293aaa0b4d32aec1fada7b6d4ed02b6e1a50e9b0b195", sha(worker)); assertEquals(TypeScriptAnalysisLauncher.WORKER_SHA256, sha(worker));
        var config = new TypeScriptAnalysisLauncher.Configuration(directory.resolve("node.exe"), "a".repeat(64), directory.resolve("worker.cjs"), "7b12599325efc982b6da84f091e09dd33a98b1931d905c0a6fbfb7e4e9c00a4a", directory.resolve("typescript.js"), TypeScriptAnalysisLauncher.COMPILER_SHA256, directory.resolve("lib"), TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
        assertTrue(assertThrows(ApiException.class, () -> new TypeScriptAnalysisLauncher(mapper, config).prepare(directory)).getMessage().contains("UNTRUSTED_PIN"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"fraction", "unicode", "depth"})
    void resolutionMetadataMustSatisfyTheWorkersIndependentStrictJsonRules(String mutation) throws Exception {
        ObjectNode input = fixture("symbols", "input"), metadata = (ObjectNode) input.path("files").get(1);
        String content = switch (mutation) { case "fraction" -> "{\"opaque\":0.5}"; case "unicode" -> "{\"opaque\":\"\\ud800\"}"; default -> "{\"a\":".repeat(33) + "0" + "}".repeat(33); };
        String hash = sha(content.getBytes(StandardCharsets.UTF_8)); metadata.put("content", content); metadata.put("sha256", hash); metadata.put("version", "sha256:" + hash);
        assertThrows(Exception.class, () -> launcher().analysisViewId(mapper.convertValue(input, Map.class)));
    }

    @Test
    void visibleLibraryDefinitionsCannotClaimThatNoLibrariesWereAnalyzed() throws Exception {
        ObjectNode input = fixture("lib-definition", "input"), output = fixture("lib-definition", "output");
        ((ObjectNode) output.get("analyzerCoverage")).put("loadedLibraryCount", 0); rejected(input, output, 0);
    }

    private static String sha(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
}
