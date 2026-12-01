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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.*;

class ScopedSensitiveCaptureTest {
    @TempDir Path directory;

    @BeforeEach
    void canonicalTemporaryRoot() throws Exception { directory = directory.toRealPath(); }

    @Test
    void authorizedSensitiveRegularFileRetainsAnonymousPartialCoverage() throws Exception {
        write("credentials.txt", "private"); TaskQueryPolicy scope = policy("credentials.txt");
        assertTrue(scope.permits("credentials.txt"));
        TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) { assertFalse(path.equals("credentials.txt")); }
            @Override public void beforeRead(String path) { fail("sensitive content must not be read"); }
        }).capture(directory, scope);
        assertEquals("PARTIAL", snapshot.status()); assertFalse(snapshot.coverage().sourceSetComplete());
        assertTrue(snapshot.entries().isEmpty()); assertEquals(List.of("SENSITIVE_EXCLUDED"), snapshot.gaps());
        assertFalse(snapshot.manifestJson().contains("credentials.txt")); assertFalse(snapshot.manifestJson().contains("private"));
    }

    @Test
    void sensitiveRealDirectoryCanHideAuthorizedDescendantsAndMustRemainPartial() throws Exception {
        write("src/A.java", "class A {}\n"); write(".env/Hidden.java", "class Hidden {}\n"); TaskQueryPolicy scope = policy("**/*.java");
        assertFalse(scope.permits(".env")); assertTrue(scope.mayDescend(".env")); assertTrue(scope.permits(".env/Hidden.java"));
        TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeDirectory(String path) { assertFalse(path.equals(".env")); }
            @Override public void beforeRead(String path) { assertEquals("src/A.java", path); }
        }).capture(directory, scope);
        assertEquals("PARTIAL", snapshot.status()); assertFalse(snapshot.coverage().sourceSetComplete());
        assertEquals(List.of("src/A.java"), snapshot.entries().stream().map(TextSnapshotCapture.Entry::relativePath).toList());
        assertTrue(snapshot.gaps().contains("SENSITIVE_EXCLUDED")); assertEquals(1, snapshot.coverage().reasonCounts().get("SENSITIVE_EXCLUDED"));
        assertFalse(snapshot.manifestJson().contains(".env")); assertFalse(snapshot.manifestJson().contains("Hidden.java"));
    }

    @Test
    void addingAndDeletingUnrelatedSensitiveFilesDuringCaptureDoesNotChangeManifest() throws Exception {
        write("src/A.java", "class A {}\n"); TaskQueryPolicy scope = policy("**/*.java");
        TextSnapshotCapture.Snapshot baseline = new TextSnapshotCapture().capture(directory, scope); AtomicBoolean changed = new AtomicBoolean();
        TextSnapshotCapture.Snapshot during = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void afterRead(String path) throws IOException {
                if (changed.compareAndSet(false, true)) { write(".env", "private"); write("auth.json", "private"); write("src/credentials.txt", "private"); }
            }
            @Override public void beforeRead(String path) { assertEquals("src/A.java", path); }
        }).capture(directory, scope);
        assertTrue(changed.get()); assertEquals("PREPARED", during.status()); assertEquals(baseline.coverage(), during.coverage());
        assertEquals(baseline.manifestJson(), during.manifestJson()); assertEquals(baseline.manifestDigest(), during.manifestDigest());
        Files.delete(directory.resolve(".env")); Files.delete(directory.resolve("auth.json")); Files.delete(directory.resolve("src/credentials.txt"));
        assertEquals(baseline.manifestDigest(), new TextSnapshotCapture().capture(directory, scope).manifestDigest());
    }

    @Test
    void unreadablePermittedPossibleDirectoryStillMakesEnumerationIncomplete() throws Exception {
        write("src/deep/A.java", "class A {}\n"); TaskQueryPolicy scope = policy("src/**");
        assertTrue(scope.permits("src/deep")); assertTrue(scope.mayDescend("src/deep"));
        TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) throws IOException { if (path.equals("src/deep")) throw new IOException("ancestor metadata unavailable"); }
            @Override public void beforeRead(String path) { fail("the required directory was not enumerated"); }
        }).capture(directory, scope);
        assertEquals("PARTIAL", snapshot.status()); assertFalse(snapshot.coverage().enumerationComplete()); assertFalse(snapshot.coverage().sourceSetComplete());
        assertTrue(snapshot.entries().isEmpty()); assertEquals(List.of("READ_ATTRIBUTES_FAILED"), snapshot.gaps());
        assertFalse(snapshot.manifestJson().contains("src/deep")); assertFalse(snapshot.manifestJson().contains("metadata unavailable"));
    }

    @Test
    void exactFileAttributeFailureIsVisibleWithoutInventingAnUnenumeratedSubtree() throws Exception {
        write("src/A.java", "class A {}\n"); TaskQueryPolicy scope = policy("src/A.java"); assertFalse(scope.mayDescend("src/A.java"));
        TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) throws IOException { if (path.equals("src/A.java")) throw new IOException("file metadata unavailable"); }
        }).capture(directory, scope);
        assertEquals("PARTIAL", snapshot.status()); assertTrue(snapshot.coverage().enumerationComplete()); assertFalse(snapshot.coverage().sourceSetComplete());
        assertEquals(1, snapshot.coverage().failedCount()); assertEquals("src/A.java", snapshot.entries().getFirst().relativePath());
        assertEquals("READ_ATTRIBUTES_FAILED", snapshot.entries().getFirst().reason()); assertTrue(snapshot.gaps().isEmpty());
    }

    @Test
    void unfollowedNecessaryAncestorCannotClaimEnumerationIsComplete() throws Exception {
        Path target = Files.createDirectories(directory.resolve("real/deep")).getParent(); write("real/deep/A.java", "class A {}\n");
        Path link = directory.resolve("src"); createDirectoryLink(link, target);
        try {
            TaskQueryPolicy scope = policy("src/deep/A.java"); assertFalse(scope.permits("src")); assertTrue(scope.mayDescend("src"));
            TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
                @Override public void beforeRead(String path) { fail("an unfollowed ancestor must not expose content"); }
            }).capture(directory, scope);
            assertEquals("PARTIAL", snapshot.status()); assertFalse(snapshot.coverage().enumerationComplete()); assertFalse(snapshot.coverage().sourceSetComplete());
            assertTrue(snapshot.entries().isEmpty()); assertTrue(snapshot.gaps().contains("UNFOLLOWED_ANCESTOR") || snapshot.gaps().contains("READ_ATTRIBUTES_FAILED"));
            assertFalse(snapshot.manifestJson().contains("src/deep")); assertFalse(snapshot.manifestJson().contains("A.java"));
        } finally { Files.deleteIfExists(link); }
    }

    private static void createDirectoryLink(Path link, Path target) throws Exception {
        if (!System.getProperty("os.name", "").startsWith("Windows")) { Files.createSymbolicLink(link, target); return; }
        Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString()).redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally { if (process.isAlive()) { process.destroyForcibly(); assertTrue(process.waitFor(5, TimeUnit.SECONDS)); } }
    }

    private static TaskQueryPolicy policy(String pattern) {
        Map<String, Object> contract = obj("id", "sensitive-scope", "version", 1, "confirmed", true, "scope", List.of(pattern), "permissions", List.of("read", "search"));
        return TaskQueryPolicy.resolve(contract, obj("version", 1, "queryPermissions", TaskQueryPolicy.snapshot(contract, 1)));
    }

    private void write(String name, String value) throws IOException {
        Path file = directory.resolve(name); Files.createDirectories(file.getParent()); Files.writeString(file, value, StandardCharsets.UTF_8);
    }
}
