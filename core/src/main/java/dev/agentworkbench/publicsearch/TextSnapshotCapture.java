package dev.agentworkbench.publicsearch;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Captures a bounded, ordered text view of one repository directory.
 *
 * <p>The capture is an observed stable read, rather than an operating-system
 * snapshot. Callers must publish it only after their own authorization and
 * persistence checks.</p>
 */
public final class TextSnapshotCapture {
    public static final int DEFAULT_MAX_FILE_BYTES = 2 * 1024 * 1024;
    public static final long DEFAULT_MAX_TOTAL_BYTES = 16L * 1024 * 1024;
    public static final int DEFAULT_MAX_SOURCES = 10_000;
    public static final int DEFAULT_MAX_DIRECTORIES = 10_000;
    public static final int DEFAULT_MAX_DEPTH = 64;
    public static final Duration DEFAULT_MAX_DURATION = Duration.ofSeconds(10);

    /**
     * 宿主提供的不可变范围；祖先遍历判断不授予文件读取或路径披露权限。
     */
    public interface Scope {
        boolean permits(String relativePath);
        boolean mayDescend(String relativeDirectory);
        String digest();
    }

    private static final Set<String> BUILD_DIRECTORIES = Set.of(
        "node_modules", "target", "dist", "build", "out", "coverage", ".runtime", ".workbench",
        ".idea", ".vscode", "__pycache__", ".gradle", "vendor"
    );
    private static final Set<String> SENSITIVE_NAMES = Set.of(
        ".git", ".codex", ".claude", ".ssh", ".aws", "credentials", "auth.json", "id_rsa", "id_ed25519"
    );
    private static final Set<String> SOURCE_EXTENSIONS = Set.of(
        "c", "cc", "cpp", "cxx", "cs", "go", "h", "hpp", "java", "js", "jsx", "kt", "kts",
        "php", "py", "rb", "rs", "scala", "sh", "swift", "ts", "tsx", "vue"
    );
    private static final Set<String> DOCUMENT_EXTENSIONS = Set.of(
        "adoc", "json", "md", "properties", "rst", "toml", "txt", "xml", "yaml", "yml"
    );

    /**
     * Limits are checked before each directory operation and each bounded file read.
     */
    public record Limits(int maxFileBytes, long maxTotalBytes, int maxSources, int maxDirectories,
                         int maxDepth, Duration maxDuration) {
        public Limits {
            if (maxFileBytes < 1 || maxFileBytes > DEFAULT_MAX_FILE_BYTES) throw invalid("maxFileBytes");
            if (maxTotalBytes < 1 || maxTotalBytes > DEFAULT_MAX_TOTAL_BYTES) throw invalid("maxTotalBytes");
            if (maxSources < 1 || maxSources > DEFAULT_MAX_SOURCES) throw invalid("maxSources");
            if (maxDirectories < 1 || maxDirectories > DEFAULT_MAX_DIRECTORIES) throw invalid("maxDirectories");
            if (maxDepth < 0 || maxDepth > DEFAULT_MAX_DEPTH) throw invalid("maxDepth");
            if (maxDuration == null || maxDuration.isZero() || maxDuration.isNegative()) throw invalid("maxDuration");
        }

        /**
         * Returns the conservative product defaults from the query design.
         */
        public static Limits defaults() {
            return new Limits(DEFAULT_MAX_FILE_BYTES, DEFAULT_MAX_TOTAL_BYTES, DEFAULT_MAX_SOURCES,
                DEFAULT_MAX_DIRECTORIES, DEFAULT_MAX_DEPTH, DEFAULT_MAX_DURATION);
        }

        private static IllegalArgumentException invalid(String name) {
            return new IllegalArgumentException(name + " is outside the supported capture range");
        }
    }

    /**
     * Hooks let tests observe a read without changing capture policy or authorization.
     */
    public interface Observation {
        default void beforeDirectory(String relativePath) throws IOException { }

        default void beforeAttributes(String relativePath) throws IOException { }

        default void beforeRead(String relativePath) throws IOException { }

        default void afterRead(String relativePath) throws IOException { }
    }

    /**
     * Stable per-path result. Captured content is retained so a caller can copy it
     * into its own immutable object store after authorization checks.
     */
    public record Entry(String relativePath, String role, State state, String reason, String fileKey,
                        long byteLength, long modifiedMillis, String contentSha256, byte[] content) {
        public Entry {
            relativePath = requirePath(relativePath);
            role = Objects.requireNonNull(role);
            state = Objects.requireNonNull(state);
            reason = reason == null ? "" : reason;
            fileKey = fileKey == null ? "" : fileKey;
            contentSha256 = contentSha256 == null ? "" : contentSha256;
            if (byteLength < 0) throw new IllegalArgumentException("byteLength must not be negative");
            content = content == null ? new byte[0] : content.clone();
            if (state == State.CAPTURED && content.length != byteLength) throw new IllegalArgumentException("captured length mismatch");
            if (state != State.CAPTURED && content.length != 0) throw new IllegalArgumentException("omitted content must be empty");
        }

        @Override
        public byte[] content() {
            return content.clone();
        }

        public boolean captured() {
            return state == State.CAPTURED;
        }
    }

    public enum State { CAPTURED, OMITTED, FAILED }

    /**
     * Coverage is explicit about enumeration and source completeness; null is not
     * used for counts that were observed by this bounded capture.
     */
    public record Coverage(String status, boolean enumerationComplete, boolean sourceSetComplete,
                           int candidateCount, int capturedCount, int omittedCount, int failedCount,
                           long capturedBytes, Map<String, Integer> reasonCounts) {
        public Coverage {
            status = Objects.requireNonNull(status);
            reasonCounts = Map.copyOf(new TreeMap<>(reasonCounts));
        }
    }

    /**
     * Immutable capture result. The manifest digest covers the sorted manifest,
     * including each omission and policy reason.
     */
    public record Snapshot(Path root, String status, List<Entry> entries, List<String> gaps,
                           Coverage coverage, String manifestJson, String manifestDigest) {
        public Snapshot {
            root = Objects.requireNonNull(root);
            entries = List.copyOf(entries);
            gaps = List.copyOf(gaps);
            coverage = Objects.requireNonNull(coverage);
            manifestJson = Objects.requireNonNull(manifestJson);
            manifestDigest = requireDigest(manifestDigest);
        }

        public List<Entry> capturedEntries() {
            return entries.stream().filter(Entry::captured).toList();
        }
    }

    private final Limits limits;
    private final Observation observation;

    public TextSnapshotCapture() {
        this(Limits.defaults(), new Observation() { });
    }

    public TextSnapshotCapture(Limits limits) {
        this(limits, new Observation() { });
    }

    public TextSnapshotCapture(Limits limits, Observation observation) {
        this.limits = Objects.requireNonNull(limits);
        this.observation = Objects.requireNonNull(observation);
    }

    /**
     * Captures the supplied directory in stable relative-path order.
     *
     * <p>No caller supplied path outside the returned root is followed. A changed
     * file or directory causes a FAILED result and is never silently retried.</p>
     */
    public Snapshot capture(Path suppliedRoot) {
        Objects.requireNonNull(suppliedRoot, "root");
        final Path root;
        try {
            root = suppliedRoot.toAbsolutePath().normalize().toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("root is not a directory");
        } catch (IOException exception) {
            throw new IllegalArgumentException("capture root is not an accessible directory", exception);
        }
        Collector collector = new Collector(root, limits, observation);
        collector.walk(root, "", 0);
        return collector.snapshot();
    }

    /**
     * 范围在属性、正文与可见诊断之前生效；调用方仍须重验当前主体及发布权限。
     */
    public Snapshot capture(Path suppliedRoot, Scope scope) {
        Objects.requireNonNull(suppliedRoot, "root");
        Objects.requireNonNull(scope, "scope");
        String scopeDigest = requireDigest(scope.digest());
        final Path root;
        try {
            root = suppliedRoot.toAbsolutePath().normalize().toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("root is not a directory");
        } catch (IOException exception) {
            throw new IllegalArgumentException("capture root is not an accessible directory", exception);
        }
        Collector collector = new Collector(root, limits, observation, scope, scopeDigest);
        collector.walk(root, "", 0);
        return collector.snapshot();
    }

    private static final class Collector {
        private final Path root;
        private final Limits limits;
        private final Observation observation;
        private final Scope scope;
        private final String scopeDigest;
        private final List<Entry> entries = new ArrayList<>();
        private final List<String> gaps = new ArrayList<>();
        private final Map<String, Integer> reasons = new LinkedHashMap<>();
        private final Set<String> seenPaths = new LinkedHashSet<>();
        private final long deadline;
        private boolean enumerationComplete = true;
        private boolean sourceSetComplete = true;
        private boolean changed;
        private int directories;
        private long capturedBytes;

        private Collector(Path root, Limits limits, Observation observation) {
            this(root, limits, observation, null, "");
        }

        private Collector(Path root, Limits limits, Observation observation, Scope scope, String scopeDigest) {
            this.root = root;
            this.limits = limits;
            this.observation = observation;
            this.scope = scope;
            this.scopeDigest = scopeDigest;
            long durationNanos;
            try {
                durationNanos = Math.addExact(System.nanoTime(), limits.maxDuration().toNanos());
            } catch (ArithmeticException exception) {
                durationNanos = Long.MAX_VALUE;
            }
            this.deadline = durationNanos;
        }

        private void walk(Path directory, String relative, int depth) {
            if (scope != null) {
                walkScoped(directory, relative, depth);
                return;
            }
            if (expired()) {
                stop("ENUMERATION_TIME_LIMIT");
                return;
            }
            if (++directories > limits.maxDirectories()) {
                stop("DIRECTORY_LIMIT");
                return;
            }
            if (depth > limits.maxDepth()) {
                omitDirectory(relative, "DEPTH_LIMIT");
                stop("DEPTH_LIMIT");
                return;
            }
            final Stamp before;
            final List<Path> children;
            try {
                before = stamp(directory);
                observation.beforeDirectory(relative);
                try (var stream = Files.list(directory)) {
                    children = stream.sorted(Comparator.comparing(path -> root.relativize(path).toString())).toList();
                }
            } catch (Exception exception) {
                fail(relative, "DIRECTORY_UNREADABLE");
                return;
            }
            for (Path child : children) {
                    if (expired()) {
                        stop("ENUMERATION_TIME_LIMIT");
                        break;
                    }
                    String childRelative = root.relativize(child).toString().replace('\\', '/');
                    if (!safeRelative(childRelative)) {
                        addGap("UNSAFE_RELATIVE_PATH");
                        sourceSetComplete = false;
                        continue;
                    }
                    if (seenPaths.contains(childRelative)) {
                        omit(childRelative, "UNKNOWN", "PATH_COLLISION");
                        continue;
                    }
                    BasicFileAttributes attributes;
                    try {
                        attributes = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    } catch (IOException exception) {
                        fail(childRelative, "READ_ATTRIBUTES_FAILED");
                        continue;
                    }
                    String leaf = child.getFileName().toString();
                    if (attributes.isSymbolicLink()) {
                        omit(childRelative, "LINK", "SYMLINK_OR_REPARSE");
                    } else if (attributes.isDirectory()) {
                        if (excludedDirectory(leaf)) {
                            omitDirectory(childRelative, sensitive(leaf) ? "SENSITIVE_EXCLUDED" : "BUILD_DIRECTORY_EXCLUDED");
                        } else {
                            walk(child, childRelative, depth + 1);
                        }
                    } else if (attributes.isRegularFile()) {
                        captureFile(child, childRelative);
                    } else {
                        omit(childRelative, "SPECIAL", "SPECIAL_FILE");
                    }
                    if (changed || !enumerationComplete) break;
            }
            try {
                if (!before.equals(stamp(directory))) fail(relative, "SOURCE_CHANGED_DURING_CAPTURE");
            } catch (IOException exception) {
                fail(relative, "SOURCE_CHANGED_DURING_CAPTURE");
            }
        }

        private void captureFile(Path file, String relative) {
            if (scope != null) {
                if (!QueryPathScope.relative(relative, false) || !scope.permits(relative)) return;
                if (sensitive(relative)) { scopedGap("SENSITIVE_EXCLUDED", false); return; }
            }
            String role = role(relative);
            if (sensitive(relative)) {
                omit(relative, role, "SENSITIVE_EXCLUDED");
                return;
            }
            if (!supported(relative)) {
                omit(relative, role, "UNSUPPORTED_TYPE");
                return;
            }
            if ((scope == null ? entries.stream().filter(entry -> entry.state() != State.FAILED && !entry.role().equals("DIRECTORY")).count() : entries.size()) >= limits.maxSources()) {
                omit(relative, role, "FILE_COUNT_LIMIT");
                stop("UNENUMERATED_REMAINDER");
                return;
            }
            Stamp before;
            try {
                before = fileStamp(file, relative);
            } catch (IOException exception) {
                fail(relative, "READ_ATTRIBUTES_FAILED");
                return;
            }
            if (before.size > limits.maxFileBytes()) {
                omit(relative, role, "FILE_TOO_LARGE");
                return;
            }
            if (before.size > limits.maxTotalBytes() - capturedBytes) {
                omit(relative, role, "SNAPSHOT_BYTE_LIMIT");
                sourceSetComplete = false;
                return;
            }
            byte[] bytes;
            try {
                observation.beforeRead(relative);
                bytes = readBounded(file, limits.maxFileBytes());
                observation.afterRead(relative);
            } catch (IOException exception) {
                if ("FILE_TOO_LARGE".equals(exception.getMessage())) {
                    changed = true;
                    sourceSetComplete = false;
                    fail(relative, "SOURCE_CHANGED_DURING_CAPTURE");
                    stop("SOURCE_CHANGED_DURING_CAPTURE");
                } else {
                    fail(relative, reason(exception, "READ_DENIED"));
                }
                return;
            }
            try {
                decode(bytes);
            } catch (CharacterCodingException exception) {
                omit(relative, role, "INVALID_UTF8");
                return;
            }
            try {
                Stamp after = fileStamp(file, relative);
                if (!before.equals(after) || bytes.length != before.size) {
                    changed = true;
                    sourceSetComplete = false;
                    fail(relative, "SOURCE_CHANGED_DURING_CAPTURE");
                    stop("SOURCE_CHANGED_DURING_CAPTURE");
                    return;
                }
                if (containsNul(bytes)) {
                    omit(relative, role, "BINARY_CONTENT");
                    return;
                }
            } catch (IOException exception) {
                changed = true;
                sourceSetComplete = false;
                fail(relative, "SOURCE_CHANGED_DURING_CAPTURE");
                stop("SOURCE_CHANGED_DURING_CAPTURE");
                return;
            }
            String digest = digest(bytes);
            entries.add(new Entry(relative, role, State.CAPTURED, "", before.key, bytes.length,
                before.modifiedMillis, digest, bytes));
            seenPaths.add(relative);
            capturedBytes += bytes.length;
        }

        private Snapshot snapshot() {
            entries.sort(Comparator.comparing(Entry::relativePath));
            String status = changed ? "FAILED" : enumerationComplete && sourceSetComplete ? "PREPARED" : "PARTIAL";
            int captured = (int) entries.stream().filter(entry -> entry.state() == State.CAPTURED).count();
            int omitted = (int) entries.stream().filter(entry -> entry.state() == State.OMITTED).count();
            int failed = (int) entries.stream().filter(entry -> entry.state() == State.FAILED).count();
            Coverage coverage = new Coverage(status, enumerationComplete, sourceSetComplete, entries.size(), captured,
                omitted, failed, capturedBytes, reasons);
            String manifest = manifest(entries, gaps, coverage);
            if (scope != null) {
                manifest = "{\"schemaVersion\":2,\"universe\":\"DECLARED_AUTHORIZED_TEXT_SOURCES\",\"scopeDigest\":" + json(scopeDigest)
                    + ",\"capturePolicy\":\"SCOPED_TEXT_CAPTURE_V1\"," + manifest.substring("{\"schemaVersion\":1,".length());
            }
            return new Snapshot(root, status, entries, gaps, coverage, manifest, digest(manifest.getBytes(StandardCharsets.UTF_8)));
        }

        /**
         * 目录只比较身份和授权成员投影，不把无关子项导致的目录 mtime 变化当作源码变化。
         */
        private void walkScoped(Path directory, String relative, int depth) {
            if (!QueryPathScope.relative(relative, true) || !scope.mayDescend(relative)) return;
            if (expired()) { stop("ENUMERATION_TIME_LIMIT"); return; }
            if (++directories > limits.maxDirectories()) { stop("DIRECTORY_LIMIT"); return; }
            if (depth > limits.maxDepth()) { scopedGap("DEPTH_LIMIT", true); return; }
            ScopedProjection before;
            try { before = projectDirectory(directory, relative); }
            catch (ScopeLimit exception) { stop(exception.reason); return; }
            catch (IOException | RuntimeException exception) { scopedGap("DIRECTORY_UNREADABLE", true); return; }
            for (ScopedChild child : before.children()) {
                if (expired()) { stop("ENUMERATION_TIME_LIMIT"); break; }
                switch (child.kind()) {
                    case "DIRECTORY" -> walkScoped(child.path(), child.relative(), depth + 1);
                    case "FILE" -> captureFile(child.path(), child.relative());
                    case "FAILED_ATTRIBUTES" -> fail(child.relative(), "READ_ATTRIBUTES_FAILED");
                    case "LINK" -> omit(child.relative(), "LINK", "SYMLINK_OR_REPARSE");
                    case "SPECIAL" -> omit(child.relative(), "SPECIAL", "SPECIAL_FILE");
                    case "GAP" -> scopedGap(child.reason(), child.enumerationGap());
                    default -> throw new IllegalStateException("scoped capture child kind is invalid");
                }
                if (changed || !enumerationComplete) break;
            }
            if (changed || !enumerationComplete) return;
            try {
                if (!before.equals(projectDirectory(directory, relative))) scopedChanged();
            } catch (ScopeLimit exception) { stop(exception.reason); }
            catch (IOException | RuntimeException exception) { scopedChanged(); }
        }

        private ScopedProjection projectDirectory(Path directory, String relative) throws IOException {
            observation.beforeDirectory(relative);
            observation.beforeAttributes(relative);
            String identity = dev.agentworkbench.runtime.SourceWorkspaceIdentity.directoryKey(directory);
            Map<String, ScopedChild> children = new TreeMap<>();
            try (var stream = Files.newDirectoryStream(directory)) {
                for (Path child : stream) {
                    if (expired()) throw new ScopeLimit("ENUMERATION_TIME_LIMIT");
                    String name = root.relativize(child).toString().replace('\\', '/');
                    if (!QueryPathScope.relative(name, false)) continue;
                    boolean permitted = scope.permits(name), ancestor = scope.mayDescend(name);
                    if (!permitted && !ancestor) continue;
                    if (permitted && sensitive(name)) {
                        anonymous(children, "SENSITIVE_EXCLUDED");
                        continue;
                    }
                    BasicFileAttributes attributes = null;
                    try {
                        observation.beforeAttributes(name);
                        attributes = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (attributes.isSymbolicLink() || attributes.isOther()) {
                            if (ancestor) anonymous(children, "UNFOLLOWED_ANCESTOR", true);
                            else if (permitted) children.put(name, new ScopedChild(child, name, "LINK", "", ""));
                        } else if (attributes.isDirectory()) {
                            if (!ancestor) continue;
                            if (sensitive(name)) anonymous(children, "SENSITIVE_EXCLUDED");
                            else if (excludedDirectory(child.getFileName().toString())) anonymous(children, "BUILD_DIRECTORY_EXCLUDED");
                            else {
                                String key = dev.agentworkbench.runtime.SourceWorkspaceIdentity.directoryKey(child);
                                children.put(name, new ScopedChild(child, name, "DIRECTORY", key, ""));
                            }
                        } else if (attributes.isRegularFile()) {
                            if (permitted) children.put(name, new ScopedChild(child, name, "FILE", dev.agentworkbench.runtime.SourceWorkspaceIdentity.regularFileKey(child), ""));
                        } else if (permitted) children.put(name, new ScopedChild(child, name, "SPECIAL", "", ""));
                    } catch (IOException | RuntimeException exception) {
                        if (ancestor && unavailableChildMayBeDirectory(stream, child)) {
                            anonymous(children, Files.isSymbolicLink(child) ? "UNFOLLOWED_ANCESTOR" : "READ_ATTRIBUTES_FAILED", true);
                        } else if (permitted) children.put(name, new ScopedChild(child, name, "FAILED_ATTRIBUTES", "", ""));
                    }
                    if (children.size() > limits.maxSources() + limits.maxDirectories()) throw new ScopeLimit("ENUMERATION_ENTRY_LIMIT");
                }
            }
            return new ScopedProjection(identity, List.copyOf(children.values()));
        }

        private static boolean unavailableChildMayBeDirectory(java.nio.file.DirectoryStream<Path> parent, Path child) {
            try {
                BasicFileAttributes attributes = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                return attributes.isDirectory() || attributes.isSymbolicLink() || attributes.isOther();
            } catch (IOException | SecurityException exception) { }
            if (parent instanceof java.nio.file.SecureDirectoryStream<Path> secureParent) {
                try (var ignored = secureParent.newDirectoryStream(child.getFileName(), LinkOption.NOFOLLOW_LINKS)) {
                    return true;
                } catch (java.nio.file.NotDirectoryException exception) {
                    return false;
                } catch (IOException | SecurityException exception) {
                    return false;
                }
            }
            try {
                return Files.isSymbolicLink(child) || Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS);
            } catch (SecurityException exception) {
                return false;
            }
        }

        private static void anonymous(Map<String, ScopedChild> children, String reason) {
            anonymous(children, reason, false);
        }

        /**
         * 必要祖先未枚举的事实随匿名缺口保存；聚合不能把已确认的不完整标记降回完整。
         */
        private static void anonymous(Map<String, ScopedChild> children, String reason, boolean enumerationGap) {
            String key = "\u0000" + reason;
            ScopedChild previous = children.get(key);
            children.put(key, new ScopedChild(null, "", "GAP", "", reason, enumerationGap || previous != null && previous.enumerationGap()));
        }

        private Stamp fileStamp(Path file, String relative) throws IOException {
            if (scope == null) return stamp(file);
            observation.beforeAttributes(relative);
            BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.isSymbolicLink() || attributes.isOther()) throw new IOException("SYMLINK_OR_REPARSE");
            return new Stamp(dev.agentworkbench.runtime.SourceWorkspaceIdentity.regularFileKey(file), attributes.size(), attributes.lastModifiedTime().toMillis());
        }

        private void scopedGap(String reason, boolean enumerationGap) {
            sourceSetComplete = false;
            if (enumerationGap) enumerationComplete = false;
            if (!gaps.contains(reason)) addGap(reason);
        }

        private void scopedChanged() {
            changed = true;
            stop("SOURCE_CHANGED_DURING_CAPTURE");
        }

        private record ScopedChild(Path path, String relative, String kind, String identity, String reason, boolean enumerationGap) {
            private ScopedChild(Path path, String relative, String kind, String identity, String reason) { this(path, relative, kind, identity, reason, false); }
        }
        private record ScopedProjection(String identity, List<ScopedChild> children) { }

        private static final class ScopeLimit extends IOException {
            private final String reason;
            private ScopeLimit(String reason) { this.reason = reason; }
        }

        private void stop(String reason) {
            enumerationComplete = false;
            sourceSetComplete = false;
            addGap(reason);
        }

        private void fail(String relative, String reason) {
            if (relative == null || relative.isBlank()) relative = "capture-root";
            if (seenPaths.add(relative)) entries.add(new Entry(relative, "UNKNOWN", State.FAILED, reason, "", 0, 0, "", new byte[0]));
            count(reason);
            sourceSetComplete = false;
            if (reason.equals("DIRECTORY_UNREADABLE")) enumerationComplete = false;
            if (reason.equals("SOURCE_CHANGED_DURING_CAPTURE")) {
                changed = true;
                enumerationComplete = false;
                sourceSetComplete = false;
            }
        }

        private void omit(String relative, String role, String reason) {
            if (relative == null || relative.isBlank()) return;
            sourceSetComplete = false;
            if (seenPaths.contains(relative)) {
                count(reason);
                return;
            }
            seenPaths.add(relative);
            entries.add(new Entry(relative, role, State.OMITTED, reason, "", 0, 0, "", new byte[0]));
            count(reason);
        }

        private void omitDirectory(String relative, String reason) {
            omit(relative, "DIRECTORY", reason);
        }

        private void count(String reason) {
            reasons.merge(reason, 1, Integer::sum);
        }

        private void addGap(String reason) {
            if (!gaps.contains(reason)) gaps.add(reason);
            count(reason);
        }

        private boolean expired() {
            return System.nanoTime() > deadline;
        }
    }

    private record Stamp(String key, long size, long modifiedMillis) { }

    private static Stamp stamp(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink()) throw new IOException("SYMLINK_OR_REPARSE");
        Object fileKey = attributes.fileKey();
        String key = fileKey == null ? path.toAbsolutePath().normalize().toString() : fileKey.toString();
        return new Stamp(key, attributes.size(), attributes.lastModifiedTime().toMillis());
    }

    private static byte[] readBounded(Path path, int maxBytes) throws IOException {
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
             var output = new ByteArrayOutputStream(Math.min(maxBytes, 64 * 1024))) {
            byte[] buffer = new byte[Math.min(64 * 1024, maxBytes + 1)];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                output.write(buffer, 0, count);
                if (output.size() > maxBytes) throw new IOException("FILE_TOO_LARGE");
            }
            return output.toByteArray();
        }
    }

    private static String reason(IOException exception, String fallback) {
        return "FILE_TOO_LARGE".equals(exception.getMessage()) ? "FILE_TOO_LARGE" : fallback;
    }

    private static String role(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return DOCUMENT_EXTENSIONS.stream().anyMatch(extension -> lower.endsWith("." + extension)) ? "DOCUMENT" : "SOURCE";
    }

    private static boolean supported(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        if (dot < 0 || dot + 1 >= lower.length()) return false;
        return SOURCE_EXTENSIONS.contains(lower.substring(dot + 1)) || DOCUMENT_EXTENSIONS.contains(lower.substring(dot + 1));
    }

    private static boolean excludedDirectory(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith(".") || BUILD_DIRECTORIES.contains(lower) || sensitive(name);
    }

    private static boolean sensitive(String path) {
        for (String part : path.replace('\\', '/').toLowerCase(Locale.ROOT).split("/")) {
            if (SENSITIVE_NAMES.contains(part) || part.startsWith("credentials.") || part.startsWith(".env") || part.endsWith(".pem") || part.endsWith(".key")) return true;
        }
        return false;
    }

    private static boolean safeRelative(String path) {
        if (path.isBlank() || path.startsWith("/") || path.contains("\\") || path.indexOf(':') >= 0) return false;
        for (String part : path.split("/", -1)) if (part.isBlank() || part.equals(".") || part.equals("..")) return false;
        return true;
    }

    private static boolean containsNul(byte[] bytes) {
        for (byte value : bytes) if (value == 0) return true;
        return false;
    }

    private static String decode(byte[] bytes) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }

    private static String manifest(List<Entry> entries, List<String> gaps, Coverage coverage) {
        StringBuilder builder = new StringBuilder("{\"schemaVersion\":1,\"entries\":[");
        for (int index = 0; index < entries.size(); index++) {
            if (index > 0) builder.append(',');
            Entry entry = entries.get(index);
            builder.append("{\"path\":").append(json(entry.relativePath())).append(",\"role\":").append(json(entry.role()))
                .append(",\"state\":").append(json(entry.state().name())).append(",\"reason\":").append(json(entry.reason()))
                .append(",\"fileKey\":").append(json(entry.fileKey())).append(",\"byteLength\":").append(entry.byteLength())
                .append(",\"modifiedMillis\":").append(entry.modifiedMillis()).append(",\"contentSha256\":").append(json(entry.contentSha256())).append('}');
        }
        builder.append("],\"gaps\":[");
        for (int index = 0; index < gaps.size(); index++) {
            if (index > 0) builder.append(',');
            builder.append(json(gaps.get(index)));
        }
        builder.append("],\"coverage\":{\"status\":").append(json(coverage.status()))
            .append(",\"enumerationComplete\":").append(coverage.enumerationComplete())
            .append(",\"sourceSetComplete\":").append(coverage.sourceSetComplete())
            .append(",\"candidateCount\":").append(coverage.candidateCount())
            .append(",\"capturedCount\":").append(coverage.capturedCount())
            .append(",\"omittedCount\":").append(coverage.omittedCount())
            .append(",\"failedCount\":").append(coverage.failedCount())
            .append(",\"capturedBytes\":").append(coverage.capturedBytes())
            .append(",\"reasonCounts\":{");
        int reasonIndex = 0;
        for (Map.Entry<String, Integer> reason : coverage.reasonCounts().entrySet()) {
            if (reasonIndex++ > 0) builder.append(',');
            builder.append(json(reason.getKey())).append(':').append(reason.getValue());
        }
        builder.append("}},\"policy\":\"OBSERVED_STABLE_CAPTURE\"}");
        return builder.toString();
    }

    private static String json(String value) {
        StringBuilder result = new StringBuilder("\"");
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                case '\b' -> result.append("\\b");
                case '\f' -> result.append("\\f");
                case '\n' -> result.append("\\n");
                case '\r' -> result.append("\\r");
                case '\t' -> result.append("\\t");
                default -> {
                    if (character < 0x20) result.append(String.format("\\u%04x", (int) character));
                    else result.append(character);
                }
            }
        }
        return result.append('"').toString();
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    private static String requirePath(String path) {
        if (!safeRelative(path)) throw new IllegalArgumentException("relative path is invalid");
        return path;
    }

    private static String requireDigest(String digest) {
        if (digest == null || !digest.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("manifest digest is invalid");
        return digest;
    }
}
