package dev.agentworkbench.runtime;

import com.sun.jna.Memory;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef.DWORD;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.ptr.IntByReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 实际对象与 Windows 原生守卫边界；保留原对象库测试文件及其全部原断言。
 */
class SourceObjectStoreReadSessionTest {
    @TempDir Path temporary;
    private Path data;
    private SourceObjectStore store;

    @BeforeEach
    void prepare() throws Exception {
        temporary = temporary.toRealPath(); data = Files.createDirectory(temporary.resolve("data")); store = new SourceObjectStore(data);
    }

    @Test
    void guardedWriterCreatesRealObjectsAndBatchReadsFreshBytes() throws Exception {
        byte[] original = "actual guarded bytes".getBytes(StandardCharsets.UTF_8);
        String snapshot = id(); SourceObjectStore.ObjectReference reference;
        try (var writer = store.createGuardedSnapshot(snapshot)) {
            reference = writer.put(original); assertEquals(1, writer.verifyAll().size());
            assertEquals(original.length, writer.capturedBytes()); assertEquals(1, writer.capturedFiles());
        }
        try (var reader = store.openReadSession(snapshot)) {
            byte[] first = reader.readVerified(reference.contentSha256(), reference.byteLength());
            assertArrayEquals(original, first); first[0] = 0;
            assertArrayEquals(original, reader.readVerified(reference.contentSha256(), reference.byteLength()));
        }
        try (var paths = Files.list(objects(snapshot))) { assertEquals(1, paths.count()); }
    }

    @Test
    void batchDoesNotCacheAnEarlierVerifiedObject() throws Exception {
        byte[] original = "first real object".getBytes(StandardCharsets.UTF_8);
        String snapshot = id(); SourceObjectStore.ObjectReference reference = put(snapshot, original);
        try (var reader = store.openReadSession(snapshot)) {
            assertArrayEquals(original, reader.readVerified(reference.contentSha256(), reference.byteLength()));
            Files.write(object(snapshot, reference), new byte[original.length], StandardOpenOption.TRUNCATE_EXISTING);
            unavailable(() -> reader.readVerified(reference.contentSha256(), reference.byteLength()));
            assertEquals(SourceObjectStore.Reason.READER_CLOSED, assertThrows(SourceObjectStore.StorageException.class,
                () -> reader.readVerified(reference.contentSha256(), reference.byteLength())).reason());
        }
    }

    @Test
    void batchRejectsWrongLengthWrongDigestAndMissingObject() throws Exception {
        byte[] original = {1, 2, 3}; String snapshot = id(); SourceObjectStore.ObjectReference reference = put(snapshot, original);
        try (var reader = store.openReadSession(snapshot)) { unavailable(() -> reader.readVerified(reference.contentSha256(), 2)); }
        try (var reader = store.openReadSession(snapshot)) { unavailable(() -> reader.readVerified("0".repeat(64), 3)); }
        Files.delete(object(snapshot, reference));
        try (var reader = store.openReadSession(snapshot)) { unavailable(() -> reader.readVerified(reference.contentSha256(), 3)); }
    }

    @Test
    void closingReadSessionFencesFurtherReads() throws Exception {
        String snapshot = id(); SourceObjectStore.ObjectReference reference = put(snapshot, new byte[] {42});
        var reader = store.openReadSession(snapshot); reader.close(); reader.close();
        assertEquals(SourceObjectStore.Reason.READER_CLOSED, assertThrows(SourceObjectStore.StorageException.class,
            () -> reader.readVerified(reference.contentSha256(), reference.byteLength())).reason());
    }

    @Test
    void independentReadSessionsCanVerifyTheSameObject() throws Exception {
        String snapshot = id(); SourceObjectStore.ObjectReference reference = put(snapshot, new byte[] {42});
        try (var first = store.openReadSession(snapshot); var second = store.openReadSession(snapshot)) {
            assertArrayEquals(new byte[] {42}, first.readVerified(reference.contentSha256(), 1));
            assertArrayEquals(new byte[] {42}, second.readVerified(reference.contentSha256(), 1));
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void posixSessionRetainsOriginalAncestorReplacementChecks() throws Exception {
        String snapshot = id(); SourceObjectStore.ObjectReference reference = put(snapshot, new byte[] {42});
        try (var reader = store.openReadSession(snapshot)) {
            Path objects = objects(snapshot), moved = objects.resolveSibling("old-objects");
            Files.move(objects, moved); Files.createDirectory(objects);
            Files.copy(moved.resolve(reference.contentSha256()), object(snapshot, reference));
            unavailable(() -> reader.readVerified(reference.contentSha256(), 1));
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void readGuardBlocksAncestorRenameAndReleasesAllHandlesOnClose() throws Exception {
        String snapshot = id(); SourceObjectStore.ObjectReference reference = put(snapshot, new byte[] {42});
        Path objects = objects(snapshot), moved = objects.resolveSibling("renamed-objects");
        try (var reader = store.openReadSession(snapshot)) {
            assertThrows(FileSystemException.class, () -> Files.move(objects, moved));
            assertThrows(FileSystemException.class, () -> Files.move(data, data.resolveSibling("renamed-data")));
            assertArrayEquals(new byte[] {42}, reader.readVerified(reference.contentSha256(), 1));
        }
        Files.move(objects, moved); Files.move(moved, objects);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void guardedWriterBlocksRenameWhileStillAllowingCreateAndForce() throws Exception {
        String snapshot = id(); Path objects = objects(snapshot), moved = objects.resolveSibling("renamed-objects");
        try (var writer = store.createGuardedSnapshot(snapshot)) {
            assertThrows(FileSystemException.class, () -> Files.move(objects, moved));
            writer.put(new byte[] {1}); writer.put(new byte[] {2}); assertEquals(2, writer.verifyAll().size());
        }
        Files.move(objects, moved); Files.move(moved, objects);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void existingJunctionCannotBecomeABatchReadRoot() throws Exception {
        String snapshot = id(); put(snapshot, new byte[] {42});
        Path objects = objects(snapshot), saved = objects.resolveSibling("saved-objects"); Files.move(objects, saved); junction(objects, saved);
        try { unavailable(() -> store.openReadSession(snapshot)); }
        finally { Files.delete(objects); }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void attributeAccessIsNotMistakenForExclusiveWriteProtection() throws Exception {
        String snapshot = id(); put(snapshot, new byte[] {42});
        try (var reader = store.openReadSession(snapshot)) {
            WinNT.HANDLE attributes = open(objects(snapshot), WinNT.FILE_WRITE_ATTRIBUTES);
            assertValid(attributes, "FILE_WRITE_ATTRIBUTES remains possible despite share-write exclusion");
            assertTrue(Kernel32.INSTANCE.CloseHandle(attributes));
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void actualInPlaceReparseChangeIsRejectedAtTheNextOriginalVerificationPoint() throws Exception {
        Path outside = Files.createDirectory(temporary.resolve("outside"));
        Path donor = temporary.resolve("donor-junction"); junction(donor, outside);
        byte[] reparse;
        WinNT.HANDLE donorHandle = open(donor, WinNT.FILE_READ_ATTRIBUTES); assertValid(donorHandle, "read actual junction payload");
        try (Memory payload = new Memory(16 * 1024)) {
            IntByReference returned = new IntByReference();
            assertTrue(Kernel32.INSTANCE.DeviceIoControl(donorHandle, 0x000900A8, null, 0, payload, (int) payload.size(), returned, null), "FSCTL_GET_REPARSE_POINT error=" + Kernel32.INSTANCE.GetLastError());
            reparse = payload.getByteArray(0, returned.getValue());
        } finally { assertTrue(Kernel32.INSTANCE.CloseHandle(donorHandle)); Files.delete(donor); }
        String snapshot = id(); var writer = store.createGuardedSnapshot(snapshot); boolean installed = false;
        try {
            WinNT.HANDLE attributes = open(objects(snapshot), WinNT.FILE_WRITE_ATTRIBUTES); assertValid(attributes, "open empty guarded directory attributes");
            try (Memory payload = new Memory(reparse.length)) {
                payload.write(0, reparse, 0, reparse.length); IntByReference returned = new IntByReference();
                installed = Kernel32.INSTANCE.DeviceIoControl(attributes, 0x000900A4, payload, reparse.length, null, 0, returned, null);
                assertTrue(installed, "FSCTL_SET_REPARSE_POINT actual error=" + Kernel32.INSTANCE.GetLastError());
            } finally { assertTrue(Kernel32.INSTANCE.CloseHandle(attributes)); }
            unavailable(() -> writer.put(new byte[] {42}));
            assertFalse(Files.exists(outside.resolve(sha(new byte[] {42}))), "Guard recheck must reject before writing through the changed ancestor");
            unavailable(writer::close);
        } finally {
            try { writer.close(); } finally { if (installed) Files.delete(objects(snapshot)); }
        }
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void closeFailureStillClosesEveryOtherNativeGuardAndFencesWriter() throws Exception {
        String snapshot = id(); var writer = store.createGuardedSnapshot(snapshot); writer.put(new byte[] {42});
        List<WinNT.HANDLE> handles = handles(writer); assertTrue(handles.size() > 3);
        assertTrue(Kernel32.INSTANCE.CloseHandle(handles.getLast()));
        unavailable(writer::close);
        for (WinNT.HANDLE handle : handles) {
            try (Memory attributes = new Memory(8)) {
                assertFalse(Kernel32.INSTANCE.GetFileInformationByHandleEx(handle, WinBase.FileAttributeTagInfo, attributes, new DWORD(attributes.size())), "Every original guard handle must have been closed");
            }
        }
        assertEquals(SourceObjectStore.Reason.WRITER_CLOSED, assertThrows(SourceObjectStore.StorageException.class, () -> writer.put(new byte[] {42})).reason());
        Path objects = objects(snapshot), moved = objects.resolveSibling("closed-objects"); Files.move(objects, moved); Files.move(moved, objects);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void partialGuardAcquisitionFailureClosesEarlierAncestors() throws Exception {
        String snapshot = id(); put(snapshot, new byte[] {42});
        WinNT.HANDLE writing = open(objects(snapshot), WinNT.FILE_WRITE_DATA); assertValid(writing, "Controlled directory write-access conflict");
        try { unavailable(() -> store.openReadSession(snapshot)); }
        finally { assertTrue(Kernel32.INSTANCE.CloseHandle(writing)); }
        Path moved = data.resolveSibling("released-data"); Files.move(data, moved); Files.move(moved, data);
    }

    private SourceObjectStore.ObjectReference put(String snapshot, byte[] bytes) {
        try (var writer = store.createSnapshot(snapshot)) { return writer.put(bytes); }
    }
    private Path objects(String snapshot) { return data.resolve("source-snapshots").resolve(snapshot).resolve("objects"); }
    private Path object(String snapshot, SourceObjectStore.ObjectReference reference) { return objects(snapshot).resolve(reference.contentSha256()); }
    private static String id() { return UUID.randomUUID().toString(); }
    private static String sha(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    private static void unavailable(org.junit.jupiter.api.function.Executable action) {
        assertEquals(SourceObjectStore.Reason.CORRUPT_OR_UNAVAILABLE, assertThrows(SourceObjectStore.StorageException.class, action).reason());
    }
    private static void junction(Path link, Path target) throws Exception {
        Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8); assertEquals(0, process.waitFor(), output);
    }
    private static WinNT.HANDLE open(Path path, int access) {
        String value = path.toAbsolutePath().normalize().toString(); String nativePath = value.startsWith("\\\\") ? "\\\\?\\UNC\\" + value.substring(2) : "\\\\?\\" + value;
        return Kernel32.INSTANCE.CreateFile(nativePath, access, WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE | WinNT.FILE_SHARE_DELETE, null,
            WinNT.OPEN_EXISTING, WinNT.FILE_FLAG_OPEN_REPARSE_POINT | WinNT.FILE_FLAG_BACKUP_SEMANTICS, null);
    }
    private static void assertValid(WinNT.HANDLE handle, String reason) { assertTrue(handle != null && !WinBase.INVALID_HANDLE_VALUE.equals(handle), reason + "; error=" + Kernel32.INSTANCE.GetLastError()); }
    private static List<WinNT.HANDLE> handles(Object writer) throws Exception {
        Field guardField = writer.getClass().getDeclaredField("guard"); guardField.setAccessible(true); Object guard = guardField.get(writer);
        Field entriesField = guard.getClass().getDeclaredField("entries"); entriesField.setAccessible(true);
        List<WinNT.HANDLE> result = new ArrayList<>();
        for (Object entry : (List<?>) entriesField.get(guard)) { Method handle = entry.getClass().getDeclaredMethod("handle"); handle.setAccessible(true); result.add((WinNT.HANDLE) handle.invoke(entry)); }
        return result;
    }
}
