package dev.agentworkbench.publicsearch;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.*;

class ScopedCaptureReviewRegressionTest {
    @TempDir Path directory;

    @BeforeEach
    void canonicalTemporaryRoot() throws Exception { directory = directory.toRealPath(); }

    @Test
    void outOfScopeSensitiveRegularFileDoesNotChangeProjection() throws Exception {
        write("src/A.java", "class A {}\n"); TaskQueryPolicy scope = policy("**/*.java");
        TextSnapshotCapture capture = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeRead(String path) { assertEquals("src/A.java", path); }
        });
        TextSnapshotCapture.Snapshot before = capture.capture(directory, scope);
        write(".env", "secret"); TextSnapshotCapture.Snapshot after = capture.capture(directory, scope);
        assertFalse(scope.permits(".env")); assertTrue(scope.mayDescend(".env"));
        assertEquals(before.entries().stream().map(TextSnapshotCapture.Entry::relativePath).toList(), after.entries().stream().map(TextSnapshotCapture.Entry::relativePath).toList());
        assertAll("an unrelated regular file must not change the authorized public projection",
            () -> assertEquals("PREPARED", before.status()), () -> assertEquals(before.status(), after.status()),
            () -> assertEquals(before.coverage(), after.coverage()), () -> assertEquals(before.gaps(), after.gaps()),
            () -> assertEquals(before.manifestJson(), after.manifestJson()), () -> assertEquals(before.manifestDigest(), after.manifestDigest()));
    }

    @Test
    void unreadableNecessaryAncestorIsNotComplete() throws Exception {
        write("src/deep/A.java", "class A {}\n"); TaskQueryPolicy scope = policy("src/deep/A.java");
        assertFalse(scope.permits("src")); assertTrue(scope.mayDescend("src"));
        TextSnapshotCapture.Snapshot result = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) throws IOException { if (path.equals("src")) throw new IOException("inaccessible authorized ancestor"); }
            @Override public void beforeRead(String path) { fail("ancestor failure must prevent content reads"); }
        }).capture(directory, scope);
        assertAll("a required subtree was not enumerated",
            () -> assertEquals("PARTIAL", result.status()), () -> assertFalse(result.coverage().enumerationComplete()),
            () -> assertFalse(result.coverage().sourceSetComplete()), () -> assertTrue(result.entries().isEmpty()),
            () -> assertEquals(List.of("READ_ATTRIBUTES_FAILED"), result.gaps()), () -> assertFalse(result.manifestJson().contains("src/deep")));
    }

    private static TaskQueryPolicy policy(String pattern) {
        Map<String, Object> contract = obj("id", "review-regression", "version", 1, "confirmed", true, "scope", List.of(pattern), "permissions", List.of("read", "search"));
        return TaskQueryPolicy.resolve(contract, obj("version", 1, "queryPermissions", TaskQueryPolicy.snapshot(contract, 1)));
    }

    private void write(String name, String value) throws IOException {
        Path file = directory.resolve(name); Files.createDirectories(file.getParent()); Files.writeString(file, value, StandardCharsets.UTF_8);
    }
}
