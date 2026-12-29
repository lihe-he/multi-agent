package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VerificationChangesTest {
    @TempDir Path temporary;
    private WorkspaceRuntime runtime;

    @BeforeEach
    void setUp() {
        runtime = new WorkspaceRuntime(new ObjectMapper(), temporary.toString());
    }

    @ParameterizedTest
    @CsvSource({"app/src/test/java/Example.java,TEST", "internal/total_test.go,TEST", "app/ExampleTest.java,TEST",
        "app/test_total.py,TEST", "web/__tests__/index.ts,TEST", "web/total.spec.tsx,TEST", "spec/pay.rb,TEST",
        "subproject/pom.xml,BUILD", "build.gradle.kts,BUILD", "web/package.json,BUILD", "Makefile,BUILD",
        ".github/workflows/build.yml,CONFIG", "jest.config.cjs,CONFIG", "pytest.ini,CONFIG", "playwright.config.ts,CONFIG"})
    void deletedFilesRemainVisible(String path, String reason) {
        var report = compare(file(path, "original"), null);
        var entry = objects(report.report().get("files")).getFirst();
        assertEquals(path, entry.get("path"));
        assertEquals(List.of(reason), entry.get("reasons"));
        assertEquals(true, entry.get("beforeExists"));
        assertEquals(false, entry.get("afterExists"));
        assertEquals("", entry.get("afterSha256"));
    }

    @Test
    void commandPathsIncludeQuotedArgumentsAndWindowsSeparatorsWithoutMatchingSubstrings() {
        var files = List.of(file("tools/检查 文件.js", "new"), file("qa/suite.py", "new"), file("suite.py", "new"));
        var result = VerificationChanges.compare(runtime, List.of("node \".\\tools\\检查 文件.js\"", "python --input='./qa/suite.py'"),
            obj("files", List.of()), obj("files", files));
        var changes = objects(result.report().get("files"));
        assertEquals(List.of("qa/suite.py", "tools/检查 文件.js"), changes.stream().map(item -> str(item, "path")).toList());
        assertTrue(changes.stream().allMatch(item -> List.of("COMMAND").equals(item.get("reasons"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"assert price == 14", "assert.match(value, /hello/);", "assertEquals(14, price);", "expect(price).toBe(14)",
        "ASSERT_EQ(14, price);", "require.Equal(t, price, 14)", "assert_eq!(price, 14);"})
    void duplicateAssertionsAreCountedWhenOneIsRemovedFromAnOrdinaryFile(String assertion) {
        var result = compare(file("app.txt", assertion + "\r\n" + assertion), file("app.txt", "  " + assertion + "\n"));
        var change = objects(result.report().get("files")).getFirst();
        assertEquals(List.of("ASSERTION"), change.get("reasons"));
        assertEquals(1, change.get("removedAssertions"));
        assertEquals(0, change.get("addedAssertions"));
        assertEquals("REMOVE", result.excerpts().getFirst().get("kind"));
        assertEquals(assertion, result.excerpts().getFirst().get("text"));
    }

    @Test
    void movingAnUnchangedAssertionOrChangingImportsDoesNotRequestAnotherOpinion() {
        var report = compare(file("src/contest.js", "const dep = require('old');\nassert.ok(x);"),
            file("src/contest.js", "assert.ok(x);\nconst dep = require('new');"));
        assertFalse(report.required());
        assertTrue(report.approved(obj()));
        assertFalse(report.approved(obj("checkReviews", List.of())));
    }

    @Test
    void absentOrLargeContentIsNotTreatedAsScannedText() {
        var large = file("qa/verify.js", "x".repeat(RepositoryIntegrationFiles.MAX_TEXT_BYTES + 1));
        var limited = obj("path", "tests/fixture", "exists", true, "state", "LIMIT", "sha256", "large");
        var result = VerificationChanges.compare(runtime, List.of(), obj("files", List.of()), obj("files", List.of(large, limited)));
        assertEquals(2, result.report().get("unscannedFiles"));
        var changed = objects(result.report().get("files"));
        assertEquals(2, changed.size());
        assertTrue(changed.stream().allMatch(item -> Boolean.FALSE.equals(item.get("textCompared"))));
        assertTrue(result.excerpts().isEmpty());
    }

    @Test
    void executableAndEmptyFileChangesAreIncluded() {
        var before = file("build.sh", "");
        var after = file("build.sh", "");
        after.put("executable", true);
        assertTrue(compare(before, after).required());
        assertTrue(compare(null, before).required());
        assertFalse(compare(before, before).required());
    }

    @Test
    void approvalRequiresExactlyOneDecisionPerPathWithOriginalEvidence() {
        var result = VerificationChanges.compare(runtime, List.of(), obj("files", List.of()),
            obj("files", List.of(file("verify.mjs", "assert.ok(value);"), file("pom.xml", "build"))));
        var script = decision("verify.mjs");
        var build = decision("pom.xml");
        assertTrue(result.approved(obj("checkReviews", List.of(script, build))));
        assertFalse(result.approved(obj()));
        assertFalse(result.approved(obj("checkReviews", List.of(script))));
        assertFalse(result.approved(obj("checkReviews", List.of(script, script))));
        assertFalse(result.approved(obj("checkReviews", List.of(script, build, build))));
        assertFalse(result.approved(obj("checkReviews", List.of(script, decision("POM.xml")))));
        assertFalse(result.approved(obj("checkReviews", List.of(script, "approved"))));
        for (var invalid : obj("preserved", "true", "reason", " ", "evidence", 1, "other", false).entrySet()) {
            var broken = decision("pom.xml");
            broken.put(invalid.getKey(), invalid.getValue());
            assertFalse(result.approved(obj("checkReviews", List.of(script, broken))));
        }
        build.put("preserved", false);
        assertFalse(result.approved(obj("checkReviews", List.of(script, build))));
    }

    @Test
    void aStoredFileRequiresTheExactBlobAndUniquePath() {
        var changed = file("verify.mjs", "keep");
        changed.put("blob", file("other", "different").get("blob"));
        assertThrows(ApiException.class, () -> compare(null, changed));
        assertThrows(ApiException.class, () -> CheckpointChange.between(obj(), obj("files", List.of(changed, changed))));
    }

    private Map<String, Object> decision(String path) {
        return obj("path", path, "preserved", true, "reason", "保留已有检查", "evidence", "原命令与新增断言");
    }

    private Map<String, Object> file(String path, String text) {
        String digest = runtime.archiveIntegrationText(text.getBytes(StandardCharsets.UTF_8));
        return obj("path", path, "exists", true, "state", "STORED", "sha256", digest, "blob", digest, "executable", false);
    }

    private VerificationChanges compare(Map<String, Object> before, Map<String, Object> after) {
        return VerificationChanges.compare(runtime, List.of(), obj("files", before == null ? List.of() : List.of(before)),
            obj("files", after == null ? List.of() : List.of(after)));
    }
}
