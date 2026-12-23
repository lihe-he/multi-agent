package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RepositoryIntegrationConflictsTest {
    private static final String LOCK = "{\"lockfileVersion\":3,\"packages\":{\"\":{\"name\":\"demo\"}}}";
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "{} {}", "{} trailing", "{\"dependencies\":{},\"dependencies\":{}}",
        "{\"dependencies\":{\"a\":\"1\",\"a\":\"2\"}}"})
    void malformedManifestCannotClaimCoverage(String content) throws Exception {
        assertInsufficient(inspect(content, LOCK), "package.json", "INVALID_JSON");
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{\"lockfileVersion\":3,\"packages\":{\"\":{}}} {}"})
    void malformedLockfileCannotClaimCoverage(String content) throws Exception {
        assertInsufficient(inspect("{}", content), "package-lock.json", "INVALID_JSON");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"dependencies\":null}", "{\"peerDependencies\":[]}", "{\"devDependencies\":{\"a\":42}}",
        "{\"optionalDependencies\":{\"a\":null}}", "{\"dependencies\":{\"\":\"1\"}}"})
    void invalidDependencyTypesAreNotTreatedAsAbsent(String content) throws Exception {
        assertInsufficient(inspect(content, LOCK), "package.json", "UNSUPPORTED_FORMAT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"lockfileVersion\":2,\"packages\":{\"\":{\"dependencies\":false}}}",
        "{\"lockfileVersion\":3,\"packages\":{\"\":{\"peerDependencies\":{\"b\":{}}}}}",
        "{\"lockfileVersion\":3.00000000000000001,\"packages\":{\"\":{\"name\":\"demo\"}}}"})
    void malformedLockfileFieldsDoNotHideConflicts(String lock) throws Exception {
        assertInsufficient(inspect("{}", lock), "package-lock.json", "UNSUPPORTED_FORMAT");
    }

    @Test
    void emptyRootPackageAndExplicitEmptyVersionStillDetectMissingDependency() throws Exception {
        Map<String, Object> result = inspect("{\"dependencies\":{\"alpha\":\"\"}}", "{\"lockfileVersion\":2,\"packages\":{\"\":{}}}");
        assertEquals("CHECKED", map(result, "coverage").get("status"));
        assertEquals(1, objects(result.get("warnings")).size());
        assertEquals("alpha", objects(result.get("warnings")).getFirst().get("packageName"));
    }

    private Map<String, Object> inspect(String manifest, String lock) throws Exception {
        Files.writeString(directory.resolve("package-lock.json"), lock);
        byte[] bytes = manifest.getBytes(StandardCharsets.UTF_8);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        WorkspaceRuntime runtime = new WorkspaceRuntime(new ObjectMapper(), directory.resolve("data").toString()) {
            @Override public byte[] checkpointBlobBytes(String id) {
                assertEquals(digest, id);
                return bytes;
            }
        };
        return RepositoryIntegrationConflicts.inspect(runtime, directory.toString(), List.of(obj(
            "path", "package.json", "afterExists", true, "afterBlob", digest, "afterSha256", digest)));
    }

    private void assertInsufficient(Map<String, Object> result, String path, String status) {
        Map<String, Object> coverage = map(result, "coverage");
        assertEquals("INSUFFICIENT_COVERAGE", coverage.get("status"));
        assertEquals(0, coverage.get("checkedPairs"));
        assertTrue(objects(result.get("warnings")).isEmpty());
        List<Map<String, Object>> issues = objects(coverage.get("issues"));
        assertEquals(1, issues.size());
        assertEquals(path, issues.getFirst().get("path"));
        assertEquals(status, issues.getFirst().get("status"));
    }
}
