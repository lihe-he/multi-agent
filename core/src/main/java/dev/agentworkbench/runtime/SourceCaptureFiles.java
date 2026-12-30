package dev.agentworkbench.runtime;

import com.sun.jna.Memory;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef.DWORD;
import com.sun.jna.platform.win32.WinNT;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * SOURCE 捕获的无跟随路径与稳定身份窄桥；检查和打开不是跨调用的目录句柄沙箱。
 */
public final class SourceCaptureFiles {
    private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");

    private SourceCaptureFiles() { }

    public enum Kind { DIRECTORY, FILE, LINK, SPECIAL }

    /**
     * 固定分类不包含原始路径；硬链接另行分类，不能声称它是重解析点。
     */
    public static final class UnsafePathException extends IOException {
        private final boolean hardLink;

        private UnsafePathException(boolean hardLink) {
            super(hardLink ? "SOURCE_HARD_LINK" : "SOURCE_LINK_OR_REPARSE");
            this.hardLink = hardLink;
        }

        public boolean hardLink() { return hardLink; }
    }

    public record Directory(Path path, String key, String nativeKey) { }
    public record FileStamp(String key, String nativeKey, long size, FileTime modified, FileTime created) { }

    public static Kind kind(Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink()) return Kind.LINK;
        if (WINDOWS && attrs.isOther() && nativeReparse(path)) return Kind.LINK;
        if (attrs.isOther()) return Kind.SPECIAL;
        if (attrs.isDirectory()) return Kind.DIRECTORY;
        return attrs.isRegularFile() ? Kind.FILE : Kind.SPECIAL;
    }

    /**
     * 即使 NIO 提供 fileKey，Windows 仍核对原生 reparse 标志与文件编号。
     */
    public static Directory directory(Path path) throws IOException {
        if (kind(path) != Kind.DIRECTORY) throw new UnsafePathException(false);
        requireCanonical(path);
        return directoryIdentity(path);
    }

    public static List<Directory> ancestors(Path directory) throws IOException {
        Path absolute = directory.toAbsolutePath().normalize(), current = absolute.getRoot();
        if (current == null) throw new IOException("SOURCE_ROOT_REQUIRED");
        List<Directory> result = new ArrayList<>();
        result.add(directory(current));
        for (Path part : current.relativize(absolute)) {
            current = current.resolve(part);
            result.add(directory(current));
        }
        return List.copyOf(result);
    }

    public static void verify(List<Directory> pinned) throws IOException {
        if (pinned.isEmpty()) return;
        if (!completeAncestors(pinned)) {
            for (Directory original : pinned) if (!original.equals(directory(original.path()))) throw new IOException("SOURCE_DIRECTORY_CHANGED");
            return;
        }
        Path leaf = pinned.getLast().path();
        // 完整祖先链的末端在核验前后解析一次；每级仍分别核对无跟随属性和原生身份。
        requireCanonical(leaf);
        for (Directory original : pinned) if (!original.equals(directoryIdentity(original.path()))) throw new IOException("SOURCE_DIRECTORY_CHANGED");
        requireCanonical(leaf);
    }

    private static boolean completeAncestors(List<Directory> pinned) {
        Path first = pinned.getFirst().path();
        if (!first.equals(first.getRoot())) return false;
        for (int index = 1; index < pinned.size(); index++) {
            if (!pinned.get(index - 1).path().equals(pinned.get(index).path().getParent())) return false;
        }
        return true;
    }

    private static void requireCanonical(Path path) throws IOException {
        if (!path.toRealPath().equals(path.toAbsolutePath().normalize())) throw new UnsafePathException(false);
    }

    private static Directory directoryIdentity(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink() || attributes.isOther()) throw new UnsafePathException(false);
        String nativeKey = WINDOWS ? nativeIdentity(path, true) : null;
        String key;
        if (attributes.fileKey() != null) key = "NIO:" + attributes.fileKey();
        else if (WINDOWS) key = "WINDOWS:" + nativeKey;
        else throw new IOException("SOURCE_DIRECTORY_ID_UNAVAILABLE");
        return new Directory(path, key, WINDOWS ? nativeKey : key);
    }

    public static FileStamp stamp(Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink()) throw new UnsafePathException(false);
        if (!attrs.isRegularFile() || attrs.isOther()) throw new IOException("SOURCE_NOT_REGULAR");
        if (!path.toRealPath().equals(path)) throw new UnsafePathException(false);
        String key = WorkspaceFileIdentity.key(path), nativeKey = WINDOWS ? nativeIdentity(path, false) : key;
        if (!WINDOWS && Files.getFileStore(path).supportsFileAttributeView("unix")) {
            Object links = Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
            if (!(links instanceof Number count) || count.longValue() != 1) throw new UnsafePathException(true);
        }
        return new FileStamp(key, nativeKey, attrs.size(), attrs.lastModifiedTime(), attrs.creationTime());
    }

    /**
     * 有界循环读到 EOF，多一个字节用于识别读取中的扩展，不允许静默截断。
     */
    public static byte[] read(Path path, int maximum) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(maximum + 1);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            int zeros = 0;
            while (buffer.hasRemaining()) {
                int count = channel.read(buffer);
                if (count < 0) break;
                if (count == 0 && ++zeros > 16) throw new IOException("SOURCE_READ_NO_PROGRESS");
                if (count > 0) zeros = 0;
            }
        }
        return Arrays.copyOf(buffer.array(), buffer.position());
    }

    /**
     * NIO 可将目录联接归为 other，仍需无跟随读取原生重解析标志。
     */
    private static boolean nativeReparse(Path path) throws IOException {
        Kernel32 api = Kernel32.INSTANCE;
        WinNT.HANDLE handle = nativeOpen(path, true);
        try (Memory attrs = new Memory(8)) {
            if (!api.GetFileInformationByHandleEx(handle, WinBase.FileAttributeTagInfo, attrs, new DWORD(attrs.size()))) throw new IOException("SOURCE_NATIVE_ATTRIBUTES_FAILED");
            return (attrs.getInt(0) & WinNT.FILE_ATTRIBUTE_REPARSE_POINT) != 0;
        } finally {
            if (!api.CloseHandle(handle)) throw new IOException("SOURCE_NATIVE_CLOSE_FAILED");
        }
    }

    private static WinNT.HANDLE nativeOpen(Path path, boolean directory) throws IOException {
        Kernel32 api = Kernel32.INSTANCE;
        String supplied = path.toAbsolutePath().normalize().toString();
        String nativePath = supplied.startsWith("\\\\?\\") ? supplied
            : supplied.startsWith("\\\\") ? "\\\\?\\UNC\\" + supplied.substring(2) : "\\\\?\\" + supplied;
        WinNT.HANDLE handle = api.CreateFile(nativePath, WinNT.FILE_READ_ATTRIBUTES,
            WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE | WinNT.FILE_SHARE_DELETE, null, WinNT.OPEN_EXISTING,
            WinNT.FILE_FLAG_OPEN_REPARSE_POINT | (directory ? WinNT.FILE_FLAG_BACKUP_SEMANTICS : 0), null);
        if (handle == null || WinBase.INVALID_HANDLE_VALUE.equals(handle)) throw new IOException("SOURCE_NATIVE_OPEN_FAILED");
        return handle;
    }

    private static String nativeIdentity(Path path, boolean directory) throws IOException {
        Kernel32 api = Kernel32.INSTANCE;
        WinNT.HANDLE handle = nativeOpen(path, directory);
        try (Memory attrs = new Memory(8); Memory identity = new Memory(24); Memory standard = new Memory(24)) {
            if (!api.GetFileInformationByHandleEx(handle, WinBase.FileAttributeTagInfo, attrs, new DWORD(attrs.size()))) throw new IOException("SOURCE_NATIVE_ATTRIBUTES_FAILED");
            int flags = attrs.getInt(0);
            if ((flags & WinNT.FILE_ATTRIBUTE_REPARSE_POINT) != 0) throw new UnsafePathException(false);
            if (((flags & WinNT.FILE_ATTRIBUTE_DIRECTORY) != 0) != directory) throw new IOException("SOURCE_NATIVE_TYPE_CHANGED");
            if (!directory) {
                if (!api.GetFileInformationByHandleEx(handle, WinBase.FileStandardInfo, standard, new DWORD(standard.size()))) throw new IOException("SOURCE_NATIVE_LINK_COUNT_FAILED");
                if (standard.getInt(16) != 1) throw new UnsafePathException(true);
            }
            if (!api.GetFileInformationByHandleEx(handle, WinBase.FileIdInfo, identity, new DWORD(identity.size()))) throw new IOException("SOURCE_NATIVE_ID_FAILED");
            byte[] id = identity.getByteArray(8, 16);
            if (Arrays.equals(id, new byte[16])) throw new IOException("SOURCE_NATIVE_ID_EMPTY");
            return Long.toUnsignedString(identity.getLong(0), 16) + ":" + HexFormat.of().formatHex(id);
        } finally {
            if (!api.CloseHandle(handle)) throw new IOException("SOURCE_NATIVE_CLOSE_FAILED");
        }
    }
}
