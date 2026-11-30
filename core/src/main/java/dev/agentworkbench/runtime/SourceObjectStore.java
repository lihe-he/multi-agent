package dev.agentworkbench.runtime;

import com.sun.jna.Memory;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef.DWORD;
import com.sun.jna.platform.win32.WinNT;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * SOURCE 对象库候选；宿主提供 data root，CaptureService 负责数据库授权及发布引用。
 * 身份和摘要参数不构成 actor 权限；本类不访问 workspace，也不提供敌意目录的完整沙箱。
 */
public final class SourceObjectStore {
    public static final int MAX_FILE_BYTES = 2 * 1024 * 1024;
    public static final long MAX_SNAPSHOT_BYTES = 16L * 1024 * 1024;
    public static final int MAX_FILES = 10_000;
    private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");
    private final Path snapshots;
    private final Directories base;

    /**
     * data root 必须已存在且由宿主选择；不接受捕获请求提供的对象路径。
     */
    public SourceObjectStore(Path trustedDataRoot) {
        if (trustedDataRoot == null) throw failure(Reason.INVALID_INPUT);
        try {
            Path data = trustedDataRoot.toAbsolutePath().normalize();
            Directories root = directories(data);
            snapshots = data.resolve("source-snapshots");
            createDirectoryIfMissing(root, snapshots);
            base = directories(snapshots);
            root.verify();
        } catch (IOException | RuntimeException exception) { throw sanitized(exception); }
    }

    /**
     * 每个 UUID 只创建一个新写入器；遗留或已发布目录不能被覆盖、重开写入或自动接管。
     */
    public synchronized SnapshotWriter createSnapshot(String snapshotId) {
        return reserveSnapshot(snapshotId, false);
    }

    /**
     * 显式捕获写入器在 Windows 持有目录身份守卫；关闭前不允许祖先被重命名或删除。
     */
    public synchronized SnapshotWriter createGuardedSnapshot(String snapshotId) {
        return reserveSnapshot(snapshotId, WINDOWS);
    }

    private SnapshotWriter reserveSnapshot(String snapshotId, boolean guarded) {
        uuid(snapshotId);
        NativeDirectoryGuard guard = null;
        try {
            base.verify();
            Path snapshot = snapshots.resolve(snapshotId);
            Files.createDirectory(snapshot);
            base.verify();
            Directories reserved = directories(snapshot);
            Path objects = snapshot.resolve("objects");
            reserved.verify();
            Files.createDirectory(objects);
            forceDirectory(snapshot);
            forceDirectory(snapshots);
            reserved.verify();
            Directories pinned = directories(objects);
            if (guarded) guard = NativeDirectoryGuard.acquire(pinned);
            base.verify();
            return new SnapshotWriter(snapshotId, objects, pinned, guard);
        } catch (IOException | RuntimeException exception) {
            closeAfterFailure(guard, exception);
            throw sanitized(exception);
        }
    }

    /**
     * 仅消费调用方从已授权且可消费的数据库快照取得的 UUID、摘要和长度；每次完整回验。
     */
    public byte[] readVerified(String snapshotId, String contentSha256, long byteLength) {
        uuid(snapshotId); digest(contentSha256); length(byteLength);
        try {
            base.verify();
            Path objects = snapshots.resolve(snapshotId).resolve("objects");
            Directories pinned = directories(objects);
            byte[] bytes = readObject(pinned::verify, objects.resolve(contentSha256), contentSha256, byteLength);
            base.verify();
            return bytes;
        } catch (IOException | RuntimeException exception) { throw sanitized(exception); }
    }

    /**
     * 同一已授权快照的一批读取共享目录守卫；每项仍从对象文件重新读取并核对摘要与长度。
     */
    public ReadSession openReadSession(String snapshotId) {
        uuid(snapshotId);
        NativeDirectoryGuard guard = null;
        try {
            base.verify();
            Path objects = snapshots.resolve(snapshotId).resolve("objects");
            Directories pinned = directories(objects);
            if (WINDOWS) guard = NativeDirectoryGuard.acquire(pinned);
            base.verify();
            return new ReadSession(objects, pinned, guard);
        } catch (IOException | RuntimeException exception) {
            closeAfterFailure(guard, exception);
            throw sanitized(exception);
        }
    }

    /**
     * 目录句柄仅固定路径身份，不缓存已核验正文；守卫关闭失败也不能交付成功批次。
     */
    public final class ReadSession implements AutoCloseable {
        private final Path objects;
        private final Directories pinned;
        private final NativeDirectoryGuard guard;
        private boolean closed;

        private ReadSession(Path objects, Directories pinned, NativeDirectoryGuard guard) {
            this.objects = objects; this.pinned = pinned; this.guard = guard;
        }

        public synchronized byte[] readVerified(String contentSha256, long byteLength) {
            if (closed) throw failure(Reason.READER_CLOSED);
            digest(contentSha256); length(byteLength);
            try {
                if (guard == null) base.verify();
                byte[] bytes = readObject(this::verifyDirectories, objects.resolve(contentSha256), contentSha256, byteLength);
                if (guard == null) base.verify();
                return bytes;
            } catch (IOException | RuntimeException exception) {
                closed = true;
                closeAfterFailure(guard, exception);
                throw sanitized(exception);
            }
        }

        private void verifyDirectories() throws IOException {
            if (guard == null) pinned.verify(); else guard.verify();
        }

        @Override public synchronized void close() {
            closed = true;
            if (guard != null) {
                try { guard.close(); }
                catch (IOException | RuntimeException exception) { throw sanitized(exception); }
            }
        }
    }

    /**
     * 引用不包含源码正文、workspace 路径或物理对象路径。
     */
    public record ObjectReference(String objectId, String contentSha256, long byteLength) { }

    public enum Reason { INVALID_INPUT, LIMIT_EXCEEDED, CORRUPT_OR_UNAVAILABLE, WRITER_CLOSED, READER_CLOSED }

    /**
     * 对外失败仅给固定分类，不携带底层路径、源码或原异常链。
     */
    public static final class StorageException extends RuntimeException {
        private final Reason reason;

        private StorageException(Reason reason) {
            super("SOURCE object store: " + reason.name());
            this.reason = reason;
        }

        public Reason reason() { return reason; }
    }

    /**
     * 单次捕获独占的写入范围；重复内容只在本写入器内复用，逻辑引用仍逐项计入配额。
     */
    public final class SnapshotWriter implements AutoCloseable {
        private final String snapshotId;
        private final Path objects;
        private final Directories pinned;
        private final NativeDirectoryGuard guard;
        private final Map<String, ObjectReference> written = new LinkedHashMap<>();
        private long capturedBytes;
        private int capturedFiles;
        private boolean closed;

        private SnapshotWriter(String snapshotId, Path objects, Directories pinned, NativeDirectoryGuard guard) {
            this.snapshotId = snapshotId;
            this.objects = objects;
            this.pinned = pinned;
            this.guard = guard;
        }

        /**
         * 拷贝调用方字节后计算摘要，CREATE_NEW 完整写入、force，并独立回读再交付引用。
         */
        public synchronized ObjectReference put(byte[] supplied) {
            requireOpen();
            if (supplied == null) throw failure(Reason.INVALID_INPUT);
            if (supplied.length > MAX_FILE_BYTES || capturedFiles >= MAX_FILES
                    || supplied.length > MAX_SNAPSHOT_BYTES - capturedBytes) throw failure(Reason.LIMIT_EXCEEDED);
            byte[] bytes = supplied.clone();
            String hash = hash(bytes);
            try {
                verifyDirectories();
                Path path = objects.resolve(hash);
                ObjectReference previous = written.get(hash);
                if (previous == null) {
                    try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                        verifyDirectories();
                        ByteBuffer buffer = ByteBuffer.wrap(bytes);
                        int zeroWrites = 0;
                        while (buffer.hasRemaining()) {
                            int count = channel.write(buffer);
                            if (count == 0 && ++zeroWrites > 16) throw new IOException();
                            if (count > 0) zeroWrites = 0;
                        }
                        channel.force(true);
                        if (channel.size() != bytes.length) throw new IOException();
                        verifyDirectories();
                    }
                    forceDirectory(objects);
                }
                byte[] verified = readObject(this::verifyDirectories, path, hash, bytes.length);
                if (!Arrays.equals(bytes, verified)) throw new IOException();
                ObjectReference reference = new ObjectReference("sha256:" + hash, hash, bytes.length);
                written.putIfAbsent(hash, reference);
                capturedBytes += bytes.length;
                capturedFiles++;
                return reference;
            } catch (IOException | RuntimeException exception) {
                closed = true;
                throw sanitized(exception);
            }
        }

        /**
         * 数据库公布 manifest 前再次核对本捕获全部唯一对象；结果不构成数据库提交回执。
         */
        public synchronized List<ObjectReference> verifyAll() {
            requireOpen();
            try {
                verifyDirectories();
                for (ObjectReference reference : written.values()) {
                    readObject(this::verifyDirectories, objects.resolve(reference.contentSha256()), reference.contentSha256(), reference.byteLength());
                }
                verifyDirectories();
                return List.copyOf(written.values());
            } catch (IOException | RuntimeException exception) {
                closed = true;
                throw sanitized(exception);
            }
        }

        public String snapshotId() { return snapshotId; }
        public synchronized long capturedBytes() { return capturedBytes; }
        public synchronized int capturedFiles() { return capturedFiles; }

        /**
         * 关闭后不再写入；未登记及失败对象保留为孤立候选，由未来独立回收协议处理。
         */
        @Override
        public synchronized void close() {
            closed = true;
            if (guard != null) {
                try { guard.close(); }
                catch (IOException | RuntimeException exception) { throw sanitized(exception); }
            }
        }

        private void verifyDirectories() throws IOException {
            if (guard == null) pinned.verify(); else guard.verify();
        }

        private void requireOpen() { if (closed) throw failure(Reason.WRITER_CLOSED); }
    }

    @FunctionalInterface
    private interface DirectoryVerification { void verify() throws IOException; }

    private byte[] readObject(DirectoryVerification pinned, Path path, String expectedHash, long expectedLength) throws IOException {
        pinned.verify();
        FileStamp before = fileStamp(path);
        if (before.length() != expectedLength) throw new IOException();
        ByteBuffer buffer = ByteBuffer.allocate((int) expectedLength + 1);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            pinned.verify();
            if (channel.size() != expectedLength) throw new IOException();
            int zeroReads = 0;
            while (buffer.hasRemaining()) {
                int count = channel.read(buffer);
                if (count < 0) break;
                if (count == 0 && ++zeroReads > 16) throw new IOException();
                if (count > 0) zeroReads = 0;
            }
            if (channel.size() != expectedLength) throw new IOException();
            pinned.verify();
        }
        if (buffer.position() != expectedLength || !before.equals(fileStamp(path))) throw new IOException();
        byte[] bytes = Arrays.copyOf(buffer.array(), buffer.position());
        if (!hash(bytes).equals(expectedHash)) throw new IOException();
        pinned.verify();
        return bytes;
    }

    private FileStamp fileStamp(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.isOther()
                || !path.toRealPath().equals(path)) throw new IOException();
        String key, nativeKey;
        if (WINDOWS) { nativeKey = windowsIdentity(path, false); key = windowsKey(attributes, nativeKey); }
        else { key = WorkspaceFileIdentity.key(path); nativeKey = key; }
        return new FileStamp(key, nativeKey, attributes.size(), attributes.lastModifiedTime(), attributes.creationTime());
    }

    private record FileStamp(String key, String nativeKey, long length, FileTime modified, FileTime created) { }
    private record DirectoryStamp(Path path, String key, String nativeKey) { }

    private static final class Directories {
        private final List<DirectoryStamp> entries;

        private Directories(List<DirectoryStamp> entries) { this.entries = List.copyOf(entries); }

        private void verify() throws IOException {
            for (DirectoryStamp entry : entries) {
                if (!entry.equals(directoryStamp(entry.path()))) throw new IOException();
            }
        }
    }

    private static Directories directories(Path directory) throws IOException {
        Path absolute = directory.toAbsolutePath().normalize();
        List<DirectoryStamp> entries = new ArrayList<>();
        Path current = absolute.getRoot();
        if (current == null) throw new IOException();
        entries.add(directoryStamp(current));
        for (Path component : current.relativize(absolute)) {
            current = current.resolve(component);
            entries.add(directoryStamp(current));
        }
        Directories pinned = new Directories(entries);
        pinned.verify();
        return pinned;
    }

    private static DirectoryStamp directoryStamp(Path directory) throws IOException {
        if (!WINDOWS) {
            String key = WorkspaceFileIdentity.directoryKey(directory);
            return new DirectoryStamp(directory, key, key);
        }
        BasicFileAttributes attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink() || attributes.isOther()
                || !directory.toRealPath().equals(directory.toAbsolutePath().normalize())) throw new IOException();
        String nativeKey = windowsIdentity(directory, true);
        return new DirectoryStamp(directory, windowsKey(attributes, nativeKey), nativeKey);
    }

    private static String windowsKey(BasicFileAttributes attributes, String nativeKey) {
        return attributes.fileKey() == null ? "WINDOWS:" + nativeKey : "NIO:" + attributes.fileKey();
    }

    /**
     * 禁止祖先重命名和删除，同时在原核验点重查句柄的 reparse、类型与原生编号。
     * 属性访问不受共享模式完全限制，因此不声称消除了原位修改或并发 ABA 窗口。
     */
    private static final class NativeDirectoryGuard implements AutoCloseable {
        private final List<GuardedDirectory> entries = new ArrayList<>();
        private boolean closed;

        private static NativeDirectoryGuard acquire(Directories pinned) throws IOException {
            NativeDirectoryGuard guard = new NativeDirectoryGuard();
            try {
                for (DirectoryStamp entry : pinned.entries) {
                    WinNT.HANDLE handle = windowsOpen(entry.path(), true, WinNT.FILE_SHARE_READ,
                        WinNT.FILE_LIST_DIRECTORY | WinNT.FILE_READ_ATTRIBUTES);
                    guard.entries.add(new GuardedDirectory(entry.nativeKey(), handle));
                    if (!entry.nativeKey().equals(windowsIdentity(handle, true))) throw new IOException();
                }
                pinned.verify();
                guard.verify();
                return guard;
            } catch (IOException | RuntimeException exception) {
                closeAfterFailure(guard, exception);
                throw exception;
            }
        }

        private synchronized void verify() throws IOException {
            if (closed) throw new IOException();
            for (GuardedDirectory entry : entries) if (!entry.nativeKey().equals(windowsIdentity(entry.handle(), true))) throw new IOException();
        }

        @Override public synchronized void close() throws IOException {
            if (closed) return;
            IOException failure = null;
            try { verify(); }
            catch (IOException exception) { failure = exception; }
            finally {
                closed = true;
                for (int index = entries.size() - 1; index >= 0; index--) {
                    if (!Kernel32.INSTANCE.CloseHandle(entries.get(index).handle())) {
                        IOException exception = new IOException();
                        if (failure == null) failure = exception; else failure.addSuppressed(exception);
                    }
                }
            }
            if (failure != null) throw failure;
        }
    }

    private record GuardedDirectory(String nativeKey, WinNT.HANDLE handle) { }

    private static void closeAfterFailure(NativeDirectoryGuard guard, Exception failure) {
        if (guard == null) return;
        try { guard.close(); }
        catch (IOException | RuntimeException closing) { failure.addSuppressed(closing); }
    }

    private static void createDirectoryIfMissing(Directories parent, Path directory) throws IOException {
        parent.verify();
        try { Files.createDirectory(directory); }
        catch (FileAlreadyExistsException existing) { directoryStamp(directory); }
        parent.verify();
        directoryStamp(directory);
        forceDirectory(directory.getParent());
    }

    /**
     * 补充原生重解析检查，即使 NIO 提供 fileKey 也不跳过；句柄不构成跨操作路径锁。
     */
    private static String windowsIdentity(Path path, boolean directory) throws IOException {
        Kernel32 api = Kernel32.INSTANCE;
        WinNT.HANDLE handle = windowsOpen(path, directory, WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE | WinNT.FILE_SHARE_DELETE);
        try { return windowsIdentity(handle, directory); }
        finally { if (!api.CloseHandle(handle)) throw new IOException(); }
    }

    private static WinNT.HANDLE windowsOpen(Path path, boolean directory, int share) throws IOException {
        return windowsOpen(path, directory, share, WinNT.FILE_READ_ATTRIBUTES);
    }

    private static WinNT.HANDLE windowsOpen(Path path, boolean directory, int share, int access) throws IOException {
        Kernel32 api = Kernel32.INSTANCE;
        String supplied = path.toAbsolutePath().normalize().toString();
        String nativePath = supplied.startsWith("\\\\?\\") ? supplied
            : supplied.startsWith("\\\\") ? "\\\\?\\UNC\\" + supplied.substring(2) : "\\\\?\\" + supplied;
        WinNT.HANDLE handle = api.CreateFile(nativePath, access,
            share,
            null, WinNT.OPEN_EXISTING,
            WinNT.FILE_FLAG_OPEN_REPARSE_POINT | (directory ? WinNT.FILE_FLAG_BACKUP_SEMANTICS : 0), null);
        if (handle == null || WinBase.INVALID_HANDLE_VALUE.equals(handle)) throw new IOException();
        return handle;
    }

    private static String windowsIdentity(WinNT.HANDLE handle, boolean directory) throws IOException {
        Kernel32 api = Kernel32.INSTANCE;
        try (Memory attributes = new Memory(8); Memory identity = new Memory(24)) {
            if (!api.GetFileInformationByHandleEx(handle, WinBase.FileAttributeTagInfo, attributes, new DWORD(attributes.size()))) throw new IOException();
            int flags = attributes.getInt(0);
            if ((flags & WinNT.FILE_ATTRIBUTE_REPARSE_POINT) != 0
                    || ((flags & WinNT.FILE_ATTRIBUTE_DIRECTORY) != 0) != directory) throw new IOException();
            if (!api.GetFileInformationByHandleEx(handle, WinBase.FileIdInfo, identity, new DWORD(identity.size()))) throw new IOException();
            byte[] identifier = identity.getByteArray(8, 16);
            if (Arrays.equals(identifier, new byte[16])) throw new IOException();
            return Long.toUnsignedString(identity.getLong(0), 16) + ":" + HexFormat.of().formatHex(identifier);
        }
    }

    /**
     * Windows 无目录 force 回执，不能据此宣称掉电原子发布；数据库登记必须另外完成。
     */
    private static void forceDirectory(Path directory) throws IOException {
        if (!WINDOWS) {
            try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            }
        }
    }

    private static void uuid(String value) {
        try {
            if (value == null || !UUID.fromString(value).toString().equals(value)) throw failure(Reason.INVALID_INPUT);
        } catch (IllegalArgumentException exception) { throw failure(Reason.INVALID_INPUT); }
    }

    private static void digest(String value) {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw failure(Reason.INVALID_INPUT);
    }

    private static void length(long value) {
        if (value < 0 || value > MAX_FILE_BYTES) throw failure(Reason.INVALID_INPUT);
    }

    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException exception) { throw failure(Reason.CORRUPT_OR_UNAVAILABLE); }
    }

    private static StorageException sanitized(Exception exception) {
        return exception instanceof StorageException storage ? storage : failure(Reason.CORRUPT_OR_UNAVAILABLE);
    }

    private static StorageException failure(Reason reason) { return new StorageException(reason); }
}
