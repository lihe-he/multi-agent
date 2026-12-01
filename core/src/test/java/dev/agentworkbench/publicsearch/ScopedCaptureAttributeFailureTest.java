package dev.agentworkbench.publicsearch;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.*;

class ScopedCaptureAttributeFailureTest {
    @TempDir Path directory;

    @BeforeEach
    void canonicalTemporaryRoot() throws Exception { directory = directory.toRealPath(); }

    @Test
    void ordinaryUnpermittedFileAttributeFailuresDoNotChangeProjection() throws Exception {
        write("src/A.java", "class A {}\n");
        var scope = policy("**/*.java");
        var before = new TextSnapshotCapture().capture(directory, scope);
        write(".env", "private\n");
        write("notes.txt", "private\n");
        AtomicBoolean envObserved = new AtomicBoolean();
        AtomicBoolean noteObserved = new AtomicBoolean();

        var after = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) throws IOException {
                if (path.equals(".env")) { envObserved.set(true); throw new IOException("hidden file attributes"); }
                if (path.equals("notes.txt")) { noteObserved.set(true); throw new IOException("hidden file attributes"); }
            }
        }).capture(directory, scope);

        assertTrue(envObserved.get());
        assertTrue(noteObserved.get());
        assertFalse(scope.permits(".env"));
        assertFalse(scope.permits("notes.txt"));
        assertTrue(scope.mayDescend(".env"));
        assertEquals("PREPARED", after.status());
        assertTrue(after.coverage().enumerationComplete());
        assertTrue(after.coverage().sourceSetComplete());
        assertEquals(List.of(), after.gaps());
        assertTrue(after.coverage().reasonCounts().isEmpty());
        assertEquals(List.of("src/A.java"), after.entries().stream().map(TextSnapshotCapture.Entry::relativePath).toList());
        assertEquals(before.coverage(), after.coverage());
        assertEquals(before.manifestJson(), after.manifestJson());
        assertEquals(before.manifestDigest(), after.manifestDigest());
        assertFalse(after.manifestJson().contains(".env"));
        assertFalse(after.manifestJson().contains("notes.txt"));
    }

    @Test
    void accessDeniedOnAnUnpermittedRegularFileDoesNotChangeProjection() throws Exception {
        write("src/A.java", "class A {}\n");
        var scope = policy("**/*.java");
        var before = new TextSnapshotCapture().capture(directory, scope);
        write(".env", "private\n");
        var after = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) throws IOException {
                if (path.equals(".env")) throw new AccessDeniedException(path);
            }
        }).capture(directory, scope);

        assertEquals("PREPARED", after.status());
        assertTrue(after.coverage().enumerationComplete());
        assertTrue(after.coverage().sourceSetComplete());
        assertTrue(after.gaps().isEmpty());
        assertTrue(after.coverage().reasonCounts().isEmpty());
        assertEquals(before.coverage(), after.coverage());
        assertEquals(before.manifestJson(), after.manifestJson());
        assertEquals(before.manifestDigest(), after.manifestDigest());
    }

    @Test
    void secondNoFollowAttributeFailureMasksAnUnpermittedFileRemovedDuringClassification() throws Exception {
        write("src/A.java", "class A {}\n");
        var scope = policy("**/*.java");
        var before = new TextSnapshotCapture().capture(directory, scope);
        write(".env", "private\n");
        var after = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) throws IOException {
                if (path.equals(".env")) {
                    Files.delete(directory.resolve(path));
                    throw new AccessDeniedException(path);
                }
            }
        }).capture(directory, scope);

        assertEquals("PREPARED", after.status());
        assertTrue(after.coverage().enumerationComplete());
        assertTrue(after.coverage().sourceSetComplete());
        assertEquals(before.coverage(), after.coverage());
        assertEquals(before.manifestDigest(), after.manifestDigest());
        assertFalse(after.manifestJson().contains(".env"));
    }

    @Test
    void necessaryActualDirectoryAttributeFailureIsAnAnonymousEnumerationGap() throws Exception {
        write("src/deep/A.java", "class A {}\n");
        var result = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) throws IOException {
                if (path.equals("src")) throw new IOException("hidden ancestor attributes");
            }
        }).capture(directory, policy("src/deep/A.java"));

        assertEquals("PARTIAL", result.status());
        assertFalse(result.coverage().enumerationComplete());
        assertFalse(result.coverage().sourceSetComplete());
        assertEquals(List.of("READ_ATTRIBUTES_FAILED"), result.gaps());
        assertTrue(result.entries().isEmpty());
        assertFalse(result.manifestJson().contains("src"));
        assertFalse(result.manifestJson().contains("hidden ancestor"));
    }

    @Test
    void exactAuthorizedFileAttributeFailureRemainsVisibleAsFailedEntry() throws Exception {
        write("src/A.java", "class A {}\n");
        var result = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) throws IOException {
                if (path.equals("src/A.java")) throw new IOException("authorized file attributes");
            }
        }).capture(directory, policy("src/A.java"));

        assertEquals("PARTIAL", result.status());
        assertTrue(result.coverage().enumerationComplete());
        assertFalse(result.coverage().sourceSetComplete());
        assertEquals(1, result.coverage().failedCount());
        assertEquals("src/A.java", result.entries().getFirst().relativePath());
        assertEquals(TextSnapshotCapture.State.FAILED, result.entries().getFirst().state());
        assertEquals("READ_ATTRIBUTES_FAILED", result.entries().getFirst().reason());
    }

    @Test
    void necessaryDirectoryLinkAttributeFailureCannotClaimEnumerationComplete() throws Exception {
        Files.createDirectories(directory.resolve("real/deep"));
        write("real/deep/A.java", "class A {}\n");
        Path link = directory.resolve("src");
        createDirectoryLink(link, directory.resolve("real"));
        try {
            var result = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
                @Override public void beforeAttributes(String path) throws IOException {
                    if (path.equals("src")) throw new IOException("hidden link attributes");
                }
                @Override public void beforeRead(String path) { fail("linked ancestor content must not be read"); }
            }).capture(directory, policy("src/deep/A.java"));

            assertEquals("PARTIAL", result.status());
            assertFalse(result.coverage().enumerationComplete());
            assertTrue(result.entries().isEmpty());
            assertTrue(result.gaps().contains("UNFOLLOWED_ANCESTOR") || result.gaps().contains("READ_ATTRIBUTES_FAILED"));
            assertFalse(result.manifestJson().contains("src/deep"));
        } finally {
            Files.deleteIfExists(link);
        }
    }

    @Test
    void genericCaptureStillReportsOutOfScopeAttributeFailure() throws Exception {
        write("plain.txt", "content\n");
        AtomicBoolean attributesObserved = new AtomicBoolean();
        var result = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) { attributesObserved.set(true); }
        }).capture(directory);

        assertFalse(attributesObserved.get());
        assertEquals("PREPARED", result.status());
        assertTrue(result.coverage().sourceSetComplete());
        assertEquals("plain.txt", result.entries().getFirst().relativePath());
        assertEquals(TextSnapshotCapture.State.CAPTURED, result.entries().getFirst().state());
    }

    @Test
    void independentProbeConfirmsAllThreeClassificationBoundaries() throws Exception {
        Revision03ScopedCaptureProbe.verify(directory.resolve("independent-probe"));
    }

    private static TaskQueryPolicy policy(String... patterns) {
        Map<String, Object> contract = obj("id", "scope-attribute-failure", "version", 1, "confirmed", true,
            "scope", List.of(patterns), "permissions", List.of("read", "search"));
        return TaskQueryPolicy.resolve(contract, obj("version", 1,
            "queryPermissions", TaskQueryPolicy.snapshot(contract, 1)));
    }

    private static void createDirectoryLink(Path link, Path target) throws Exception {
        if (!System.getProperty("os.name", "").startsWith("Windows")) {
            Files.createSymbolicLink(link, target);
            return;
        }
        Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString())
            .redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    private void write(String path, String text) throws IOException {
        Path file = directory.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }
}
