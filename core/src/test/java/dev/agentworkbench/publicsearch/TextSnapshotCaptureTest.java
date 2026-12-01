package dev.agentworkbench.publicsearch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class TextSnapshotCaptureTest {
    @TempDir
    Path temporary;

    @Test
    void capturesStableSourcesAndDocumentsInRelativePathOrder() throws Exception {
        write("z/src.ts", "export const z = 1;\n");
        write("a/README.md", "# source\n");
        write("a/unknown.bin", "ignored");
        write("target/generated.ts", "ignored");
        TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture().capture(temporary);

        assertEquals("PARTIAL", snapshot.status());
        assertFalse(snapshot.coverage().sourceSetComplete());
        assertEquals(List.of("a/README.md", "a/unknown.bin", "target" , "z/src.ts"),
            snapshot.entries().stream().map(TextSnapshotCapture.Entry::relativePath).toList());
        assertEquals(List.of("a/README.md", "z/src.ts"), snapshot.capturedEntries().stream()
            .map(TextSnapshotCapture.Entry::relativePath).toList());
        assertEquals("DOCUMENT", snapshot.entries().get(0).role());
        assertEquals("UNSUPPORTED_TYPE", snapshot.entries().get(1).reason());
        assertEquals("BUILD_DIRECTORY_EXCLUDED", snapshot.entries().get(2).reason());
        assertTrue(snapshot.manifestDigest().matches("[0-9a-f]{64}"));
        assertTrue(snapshot.manifestJson().contains("OBSERVED_STABLE_CAPTURE"));
        assertWellFormedManifest(snapshot, 1);
    }

    @Test
    void scopedManifestIsOneCompleteJsonObjectBoundToItsDigest() throws Exception {
        write("src/main.ts", "export const main = 1;\n");
        TextSnapshotCapture.Scope scope = new TextSnapshotCapture.Scope() {
            @Override public String digest() { return "c".repeat(64); }
            @Override public boolean permits(String path) { return QueryPathScope.relative(path, false); }
            @Override public boolean mayDescend(String directory) { return QueryPathScope.relative(directory, true); }
        };
        JsonNode manifest = assertWellFormedManifest(new TextSnapshotCapture().capture(temporary, scope), 2);
        assertEquals("c".repeat(64), manifest.get("scopeDigest").asText());
        assertEquals("SCOPED_TEXT_CAPTURE_V1", manifest.get("capturePolicy").asText());
    }

    private static JsonNode assertWellFormedManifest(TextSnapshotCapture.Snapshot snapshot, int schemaVersion) throws Exception {
        JsonNode manifest = new ObjectMapper().readTree(snapshot.manifestJson());
        assertTrue(manifest.isObject());
        assertEquals(schemaVersion, manifest.get("schemaVersion").asInt());
        assertEquals("OBSERVED_STABLE_CAPTURE", manifest.get("policy").asText());
        assertEquals(snapshot.coverage().status(), manifest.get("coverage").get("status").asText());
        assertEquals(snapshot.entries().size(), manifest.get("entries").size());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(snapshot.manifestJson().getBytes(StandardCharsets.UTF_8))),
            snapshot.manifestDigest());
        return manifest;
    }

    @Test
    void excludesSensitiveAndHiddenPathsWithoutOpeningThem() throws Exception {
        write(".env", "private");
        write(".hidden/info.md", "private");
        write("nested/credentials.txt", "private");
        AtomicBoolean opened = new AtomicBoolean();
        TextSnapshotCapture capture = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override
            public void beforeRead(String relativePath) {
                opened.set(true);
            }
        });
        TextSnapshotCapture.Snapshot snapshot = capture.capture(temporary);

        assertFalse(opened.get());
        assertFalse(snapshot.coverage().sourceSetComplete());
        assertTrue(snapshot.entries().stream().allMatch(entry -> entry.state() == TextSnapshotCapture.State.OMITTED));
        assertTrue(snapshot.entries().stream().anyMatch(entry -> entry.reason().equals("SENSITIVE_EXCLUDED")));
    }

    @Test
    void rejectsInvalidUtf8AndNulBinaryContent() throws Exception {
        Files.createDirectories(temporary.resolve("src"));
        Files.write(temporary.resolve("src/bad.txt"), new byte[]{(byte) 0xc3, 0x28});
        Files.write(temporary.resolve("src/blob.txt"), new byte[]{'a', 0, 'b'});
        TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture().capture(temporary);

        assertEquals("INVALID_UTF8", entry(snapshot, "src/bad.txt").reason());
        assertEquals("BINARY_CONTENT", entry(snapshot, "src/blob.txt").reason());
        assertFalse(snapshot.coverage().sourceSetComplete());
    }

    @Test
    void appliesFileAndTotalByteLimitsWithoutReadingBeyondBound() throws Exception {
        write("a.txt", "12345");
        write("b.txt", "67890");
        TextSnapshotCapture.Limits limits = new TextSnapshotCapture.Limits(5, 7, 10, 10, 3, Duration.ofSeconds(2));
        TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture(limits).capture(temporary);

        assertEquals(5, entry(snapshot, "a.txt").byteLength());
        assertEquals("SNAPSHOT_BYTE_LIMIT", entry(snapshot, "b.txt").reason());
        assertEquals(5, snapshot.coverage().capturedBytes());
    }

    @Test
    void recordsReadFailuresAsIncompleteCoverage() throws Exception {
        write("src/unreadable.ts", "source\n");
        TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override
            public void beforeRead(String relativePath) throws IOException {
                if (relativePath.equals("src/unreadable.ts")) throw new IOException("simulated read denial");
            }
        }).capture(temporary);

        assertEquals("PARTIAL", snapshot.status());
        assertTrue(snapshot.coverage().enumerationComplete());
        assertFalse(snapshot.coverage().sourceSetComplete());
        assertEquals("READ_DENIED", entry(snapshot, "src/unreadable.ts").reason());
        assertEquals(TextSnapshotCapture.State.FAILED, entry(snapshot, "src/unreadable.ts").state());
    }

    @Test
    void recordsUnreadableDirectoryAsEnumerationGap() throws Exception {
        write("private-to-reader/value.ts", "source\n");
        TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override
            public void beforeDirectory(String relativePath) throws IOException {
                if (relativePath.equals("private-to-reader")) throw new IOException("simulated directory denial");
            }
        }).capture(temporary);

        assertEquals("PARTIAL", snapshot.status());
        assertFalse(snapshot.coverage().enumerationComplete());
        assertFalse(snapshot.coverage().sourceSetComplete());
        assertEquals("DIRECTORY_UNREADABLE", entry(snapshot, "private-to-reader").reason());
    }

    @Test
    void marksOversizedFilesAsOmittedAndIncomplete() throws Exception {
        write("large.txt", "123456");
        TextSnapshotCapture.Limits limits = new TextSnapshotCapture.Limits(5, 32, 10, 10, 3, Duration.ofSeconds(2));
        TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture(limits).capture(temporary);

        assertEquals("PARTIAL", snapshot.status());
        assertTrue(snapshot.coverage().enumerationComplete());
        assertFalse(snapshot.coverage().sourceSetComplete());
        assertEquals(TextSnapshotCapture.State.OMITTED, entry(snapshot, "large.txt").state());
        assertEquals("FILE_TOO_LARGE", entry(snapshot, "large.txt").reason());
    }

    @Test
    void marksFileThatGrowsPastTheReadLimitAsChanged() throws Exception {
        write("growing.txt", "12345");
        TextSnapshotCapture.Limits limits = new TextSnapshotCapture.Limits(5, 32, 10, 10, 3, Duration.ofSeconds(2));
        TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture(limits, new TextSnapshotCapture.Observation() {
            @Override
            public void beforeRead(String relativePath) throws IOException {
                if (relativePath.equals("growing.txt")) Files.writeString(temporary.resolve(relativePath), "123456");
            }
        }).capture(temporary);

        assertEquals("FAILED", snapshot.status());
        assertFalse(snapshot.coverage().sourceSetComplete());
        assertEquals("SOURCE_CHANGED_DURING_CAPTURE", entry(snapshot, "growing.txt").reason());
    }

    @Test
    void recordsFileMutationAsFailedCapture() throws Exception {
        write("src/value.ts", "stable\n");
        TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override
            public void afterRead(String relativePath) throws IOException {
                if (relativePath.equals("src/value.ts")) Files.writeString(temporary.resolve(relativePath), "changed\n");
            }
        }).capture(temporary);

        assertEquals("FAILED", snapshot.status());
        assertEquals(TextSnapshotCapture.State.FAILED, entry(snapshot, "src/value.ts").state());
        assertEquals("SOURCE_CHANGED_DURING_CAPTURE", entry(snapshot, "src/value.ts").reason());
        assertFalse(snapshot.coverage().sourceSetComplete());
    }

    @Test
    void recordsDirectoryAndDepthLimitsInCoverage() throws Exception {
        write("a/b/c/value.ts", "value\n");
        TextSnapshotCapture.Limits limits = new TextSnapshotCapture.Limits(1024, 4096, 10, 2, 1, Duration.ofSeconds(2));
        TextSnapshotCapture.Snapshot snapshot = new TextSnapshotCapture(limits).capture(temporary);

        assertEquals("PARTIAL", snapshot.status());
        assertFalse(snapshot.coverage().enumerationComplete());
        assertTrue(snapshot.gaps().contains("DEPTH_LIMIT") || snapshot.gaps().contains("DIRECTORY_LIMIT"));
    }

    @Test
    void manifestIsDeterministicForSameObservedTree() throws Exception {
        write("src/value.ts", "export const value = 1;\n");
        TextSnapshotCapture.Snapshot first = new TextSnapshotCapture().capture(temporary);
        TextSnapshotCapture.Snapshot second = new TextSnapshotCapture().capture(temporary);

        assertEquals("PREPARED", first.status());
        assertTrue(first.coverage().sourceSetComplete());
        assertEquals(first.manifestJson(), second.manifestJson());
        assertEquals(first.manifestDigest(), second.manifestDigest());
    }

    @Test
    void rejectsNonDirectoryRootAndInvalidLimits() {
        Path file = temporary.resolve("file.txt");
        assertDoesNotThrow(() -> Files.writeString(file, "value"));
        assertThrows(IllegalArgumentException.class, () -> new TextSnapshotCapture().capture(file));
        assertThrows(IllegalArgumentException.class, () -> new TextSnapshotCapture.Limits(0, 1, 1, 1, 1, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new TextSnapshotCapture.Limits(1, 1, 1, 1, 1, Duration.ZERO));
    }

    private void write(String relative, String content) throws IOException {
        Path path = temporary.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    private static TextSnapshotCapture.Entry entry(TextSnapshotCapture.Snapshot snapshot, String path) {
        return snapshot.entries().stream().filter(value -> value.relativePath().equals(path)).findFirst().orElseThrow();
    }
}
