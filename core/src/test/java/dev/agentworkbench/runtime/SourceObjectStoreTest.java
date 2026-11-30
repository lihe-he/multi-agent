package dev.agentworkbench.runtime;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SourceObjectStoreTest {
    private Path temporary;
    private Path data;
    private SourceObjectStore store;

    @BeforeEach
    void fixture() throws Exception {
        Path target = Path.of("target").toAbsolutePath().normalize();
        Files.createDirectories(target);
        temporary = Files.createTempDirectory(target, "source-object-evidence-");
        data = Files.createDirectory(temporary.resolve("data"));
        store = new SourceObjectStore(data);
    }

    @Test
    void immutableObjectsUseOnlySnapshotUuidAndHashAndSurviveWorkspaceChanges() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path source = workspace.resolve("example.ts");
        byte[] original = "export const 答案 = 42;\n".getBytes(StandardCharsets.UTF_8);
        Files.write(source, original);
        String snapshot = id();
        SourceObjectStore.ObjectReference reference;
        try (var writer = store.createSnapshot(snapshot)) {
            reference = writer.put(Files.readAllBytes(source));
            assertEquals(List.of(reference), writer.verifyAll());
            assertEquals(original.length, writer.capturedBytes());
            assertEquals(1, writer.capturedFiles());
        }
        Files.writeString(source, "workspace changed after capture");
        assertArrayEquals(original, store.readVerified(snapshot, reference.contentSha256(), reference.byteLength()));
        assertTrue(Files.isRegularFile(object(snapshot, reference.contentSha256()), LinkOption.NOFOLLOW_LINKS));
        assertEquals("sha256:" + hash(original), reference.objectId());
        assertEquals(1, countObjects(snapshot));
    }

    @Test
    void emptyObjectAndDefensiveReadCopiesAreVerified() throws Exception {
        String snapshot = id();
        try (var writer = store.createSnapshot(snapshot)) {
            var empty = writer.put(new byte[0]);
            assertArrayEquals(new byte[0], store.readVerified(snapshot, empty.contentSha256(), 0));
            byte[] input = {1, 2, 3};
            var reference = writer.put(input);
            input[0] = 99;
            byte[] first = store.readVerified(snapshot, reference.contentSha256(), reference.byteLength());
            first[1] = 99;
            assertArrayEquals(new byte[] {1, 2, 3}, store.readVerified(snapshot, reference.contentSha256(), 3));
        }
    }

    @Test
    void snapshotIsolationNeverReusesAnotherSnapshotsObject() throws Exception {
        byte[] bytes = "same captured bytes".getBytes(StandardCharsets.UTF_8);
        String first = id(), second = id();
        try (var a = store.createSnapshot(first); var b = store.createSnapshot(second)) {
            var reference = a.put(bytes);
            b.put(bytes);
            assertFalse(Files.isSameFile(object(first, reference.contentSha256()), object(second, reference.contentSha256())));
            Files.write(object(first, reference.contentSha256()), "tamper captured txt".getBytes(StandardCharsets.UTF_8));
            assertUnavailable(() -> store.readVerified(first, reference.contentSha256(), bytes.length));
            assertArrayEquals(bytes, store.readVerified(second, reference.contentSha256(), bytes.length));
            assertEquals(1, b.verifyAll().size());
        }
    }

    @Test
    void duplicateContentCountsEveryLogicalCaptureAgainstTotalBudget() throws Exception {
        byte[] maximum = new byte[SourceObjectStore.MAX_FILE_BYTES];
        Arrays.fill(maximum, (byte) 7);
        String snapshot = id();
        try (var writer = store.createSnapshot(snapshot)) {
            for (int index = 0; index < 8; index++) writer.put(maximum);
            assertEquals(SourceObjectStore.MAX_SNAPSHOT_BYTES, writer.capturedBytes());
            assertEquals(8, writer.capturedFiles());
            assertEquals(1, countObjects(snapshot));
            assertEquals(SourceObjectStore.Reason.LIMIT_EXCEEDED,
                assertThrows(SourceObjectStore.StorageException.class, () -> writer.put(new byte[1])).reason());
            assertEquals(1, writer.verifyAll().size());
            assertEquals(8, writer.capturedFiles());
        }
    }

    @Test
    void oversizeSingleFileAndNullAreRejectedBeforeAnyObjectWrite() throws Exception {
        String snapshot = id();
        try (var writer = store.createSnapshot(snapshot)) {
            assertEquals(SourceObjectStore.Reason.LIMIT_EXCEEDED, assertThrows(SourceObjectStore.StorageException.class,
                () -> writer.put(new byte[SourceObjectStore.MAX_FILE_BYTES + 1])).reason());
            assertEquals(SourceObjectStore.Reason.INVALID_INPUT,
                assertThrows(SourceObjectStore.StorageException.class, () -> writer.put(null)).reason());
            assertEquals(0, countObjects(snapshot));
            assertEquals(0, writer.capturedBytes());
            assertEquals(0, writer.capturedFiles());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "../elsewhere", "00000000-0000-0000-0000-00000000000X", "1-1-1-1-1", "FFFFFFFF-FFFF-FFFF-FFFF-FFFFFFFFFFFF", "C:/secret"})
    void noncanonicalSnapshotUuidNeverBecomesAPath(String value) throws Exception {
        assertEquals(SourceObjectStore.Reason.INVALID_INPUT,
            assertThrows(SourceObjectStore.StorageException.class, () -> store.createSnapshot(value)).reason());
        assertEquals(SourceObjectStore.Reason.INVALID_INPUT,
            assertThrows(SourceObjectStore.StorageException.class, () -> store.readVerified(value, "0".repeat(64), 0)).reason());
        try (var directories = Files.list(data.resolve("source-snapshots"))) { assertEquals(0, directories.count()); }
    }

    @Test
    void nullUuidHashAndInvalidLengthsFailWithoutFilesystemAccess() {
        assertEquals(SourceObjectStore.Reason.INVALID_INPUT,
            assertThrows(SourceObjectStore.StorageException.class, () -> store.createSnapshot(null)).reason());
        for (String value : Arrays.asList(null, "", "A".repeat(64), "0".repeat(63), "../secret", "sha256:" + "0".repeat(64))) {
            assertEquals(SourceObjectStore.Reason.INVALID_INPUT,
                assertThrows(SourceObjectStore.StorageException.class, () -> store.readVerified(id(), value, 0)).reason());
        }
        for (long length : new long[] {-1, SourceObjectStore.MAX_FILE_BYTES + 1L, Long.MAX_VALUE}) {
            assertEquals(SourceObjectStore.Reason.INVALID_INPUT,
                assertThrows(SourceObjectStore.StorageException.class, () -> store.readVerified(id(), "0".repeat(64), length)).reason());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SAME_LENGTH", "TRUNCATED", "EXTENDED"})
    void tamperTruncationAndExtraBytesAreRejected(String mutation) throws Exception {
        byte[] original = "original-source-secret".getBytes(StandardCharsets.UTF_8);
        String snapshot = id();
        try (var writer = store.createSnapshot(snapshot)) {
            var reference = writer.put(original);
            Path path = object(snapshot, reference.contentSha256());
            byte[] changed = switch (mutation) {
                case "TRUNCATED" -> Arrays.copyOf(original, original.length - 1);
                case "EXTENDED" -> Arrays.copyOf(original, original.length + 1);
                default -> new byte[original.length];
            };
            Files.write(path, changed, StandardOpenOption.TRUNCATE_EXISTING);
            assertUnavailable(() -> store.readVerified(snapshot, reference.contentSha256(), original.length));
            assertUnavailable(writer::verifyAll);
            assertEquals(SourceObjectStore.Reason.WRITER_CLOSED,
                assertThrows(SourceObjectStore.StorageException.class, () -> writer.put(original)).reason());
        }
    }

    @Test
    void missingObjectAndWrongLengthOrDigestNeverFallBackToWorkspace() throws Exception {
        byte[] bytes = {1, 2, 3};
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Files.write(workspace.resolve(hash(bytes)), bytes);
        String snapshot = id();
        try (var writer = store.createSnapshot(snapshot)) {
            var reference = writer.put(bytes);
            assertUnavailable(() -> store.readVerified(snapshot, reference.contentSha256(), 2));
            assertUnavailable(() -> store.readVerified(snapshot, "0".repeat(64), 3));
            Files.delete(object(snapshot, reference.contentSha256()));
            assertUnavailable(() -> store.readVerified(snapshot, reference.contentSha256(), 3));
        }
    }

    @Test
    void unknownPreexistingObjectIsNotSilentlyAdoptedOrOverwritten() throws Exception {
        byte[] bytes = "candidate bytes".getBytes(StandardCharsets.UTF_8);
        String snapshot = id();
        try (var writer = store.createSnapshot(snapshot)) {
            Path path = object(snapshot, hash(bytes));
            Files.write(path, bytes);
            assertUnavailable(() -> writer.put(bytes));
            assertArrayEquals(bytes, Files.readAllBytes(path));
            assertEquals(0, writer.capturedFiles());
        }
    }

    @Test
    void existingSnapshotCannotBeReopenedAndCloseDisablesWriter() {
        String snapshot = id();
        var writer = store.createSnapshot(snapshot);
        assertUnavailable(() -> store.createSnapshot(snapshot));
        writer.close();
        assertEquals(SourceObjectStore.Reason.WRITER_CLOSED,
            assertThrows(SourceObjectStore.StorageException.class, () -> writer.put(new byte[0])).reason());
        assertEquals(SourceObjectStore.Reason.WRITER_CLOSED,
            assertThrows(SourceObjectStore.StorageException.class, writer::verifyAll).reason());
    }

    @Test
    void directoryAtLeafIsNotARegularObject() throws Exception {
        String snapshot = id();
        try (var writer = store.createSnapshot(snapshot)) {
            var reference = writer.put(new byte[] {42});
            Path path = object(snapshot, reference.contentSha256());
            Files.delete(path);
            Files.createDirectory(path);
            assertUnavailable(() -> store.readVerified(snapshot, reference.contentSha256(), 1));
        }
    }

    @Test
    void replacingPinnedObjectDirectoryFailsClosedForWriter() throws Exception {
        String snapshot = id();
        try (var writer = store.createSnapshot(snapshot)) {
            var reference = writer.put(new byte[] {42});
            Path objects = object(snapshot, reference.contentSha256()).getParent();
            Files.move(objects, objects.resolveSibling("original-objects"));
            Files.createDirectory(objects);
            assertUnavailable(writer::verifyAll);
        }
    }

    @Test
    void replacingPinnedDataRootFailsClosedEvenForValidCopiedBytes() throws Exception {
        String snapshot = id();
        var writer = store.createSnapshot(snapshot);
        var reference = writer.put(new byte[] {42});
        Path originalData = data.resolveSibling("original-data");
        Files.move(data, originalData);
        Files.createDirectories(data.resolve("source-snapshots").resolve(snapshot).resolve("objects"));
        Files.copy(originalData.resolve("source-snapshots").resolve(snapshot).resolve("objects").resolve(reference.contentSha256()),
            object(snapshot, reference.contentSha256()));
        assertUnavailable(() -> store.readVerified(snapshot, reference.contentSha256(), 1));
        assertUnavailable(writer::verifyAll);
    }

    @Test
    void leafSymlinkIsRejectedWhenPlatformCanCreateOne() throws Exception {
        String snapshot = id();
        try (var writer = store.createSnapshot(snapshot)) {
            var reference = writer.put(new byte[] {42});
            Path object = object(snapshot, reference.contentSha256());
            Path outside = temporary.resolve("outside-object");
            Files.move(object, outside);
            try { Files.createSymbolicLink(object, outside); }
            catch (UnsupportedOperationException unavailable) { assumeTrue(false, "symbolic-link creation unsupported on this host"); }
            catch (FileSystemException unavailable) { assumeTrue(false, "symbolic-link creation unavailable: " + unavailable.getReason()); }
            assertUnavailable(() -> store.readVerified(snapshot, reference.contentSha256(), 1));
            assertUnavailable(writer::verifyAll);
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsJunctionInObjectAncestorIsRejected() throws Exception {
        String snapshot = id();
        try (var writer = store.createSnapshot(snapshot)) {
            var reference = writer.put(new byte[] {42});
            Path objects = object(snapshot, reference.contentSha256()).getParent();
            Path saved = objects.resolveSibling("original-objects");
            Files.move(objects, saved);
            junction(objects, saved);
            assertUnavailable(() -> store.readVerified(snapshot, reference.contentSha256(), 1));
            assertUnavailable(writer::verifyAll);
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsJunctionDataRootIsRejectedByConstructor() throws Exception {
        Path linked = temporary.resolve("linked-data");
        junction(linked, data);
        assertUnavailable(() -> new SourceObjectStore(linked));
    }

    @Test
    void failuresHaveNoSourceSecretsPathsOrRawCauses() throws Exception {
        String secret = "synthetic-do-not-leak-token-84f8a5";
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        String snapshot = id();
        try (var writer = store.createSnapshot(snapshot)) {
            var reference = writer.put(bytes);
            Files.writeString(object(snapshot, reference.contentSha256()), secret + " corrupt");
            var exception = assertUnavailable(() -> store.readVerified(snapshot, reference.contentSha256(), bytes.length));
            StringWriter output = new StringWriter();
            exception.printStackTrace(new PrintWriter(output));
            assertFalse(output.toString().contains(secret));
            assertFalse(output.toString().contains(temporary.toString()));
            assertFalse(output.toString().contains(reference.contentSha256()));
            assertNull(exception.getCause());
            assertEquals(0, exception.getSuppressed().length);
        }
    }

    private Path object(String snapshot, String hash) { return data.resolve("source-snapshots").resolve(snapshot).resolve("objects").resolve(hash); }

    private long countObjects(String snapshot) throws Exception {
        try (var files = Files.list(data.resolve("source-snapshots").resolve(snapshot).resolve("objects"))) { return files.count(); }
    }

    private void junction(Path link, Path target) throws Exception {
        Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString()).redirectErrorStream(true).start();
        byte[] output = process.getInputStream().readAllBytes();
        assertEquals(0, process.waitFor(), "junction fixture must be created");
        assertTrue(output.length > 0);
        assertTrue(Files.exists(link, LinkOption.NOFOLLOW_LINKS));
    }

    private SourceObjectStore.StorageException assertUnavailable(org.junit.jupiter.api.function.Executable executable) {
        var exception = assertThrows(SourceObjectStore.StorageException.class, executable);
        assertEquals(SourceObjectStore.Reason.CORRUPT_OR_UNAVAILABLE, exception.reason());
        return exception;
    }

    private String id() { return UUID.randomUUID().toString(); }

    private String hash(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
}
