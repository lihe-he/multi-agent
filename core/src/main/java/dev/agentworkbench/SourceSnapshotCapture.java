package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.runtime.SourceCaptureFiles;
import dev.agentworkbench.runtime.SourceObjectStore;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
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
import java.util.UUID;
import java.util.function.Predicate;
import static dev.agentworkbench.Json.obj;

/**
 * 从宿主 envelope 捕获物理输入和对象描述；不产生授权，不登记数据库，也不从实时目录补漏消费。
 */
final class SourceSnapshotCapture {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> EXCLUDED_DIRECTORIES = Set.of("node_modules", "target", "dist", "build", ".idea", ".vscode", ".runtime", ".workbench", "__pycache__", ".gradle", "vendor");
    private final ExecutionStore store;
    private final SourceObjectStore objects;
    private final TrustedLibraries libraries;
    private final Limits limits;
    private final Observation observation;

    record Limits(int projectFiles, int fileBytes, long projectBytes, int directories, int depth) {
        Limits {
            if (projectFiles < 1 || projectFiles > SourceObjectStore.MAX_FILES - TypeScriptAnalysisLauncher.LIBRARY_COUNT
                || fileBytes < 1 || fileBytes > SourceObjectStore.MAX_FILE_BYTES || projectBytes < 1 || projectBytes > SourceObjectStore.MAX_SNAPSHOT_BYTES
                || directories < 1 || directories > 10_000 || depth < 1 || depth > 128) throw failure();
        }

        static Limits defaults() { return new Limits(9_905, SourceObjectStore.MAX_FILE_BYTES, SourceObjectStore.MAX_SNAPSHOT_BYTES, 10_000, 64); }
    }

    /**
     * 测试观测点只接已经授权的项目相对路径，不参与生产权限判定。
     */
    interface Observation {
        default void beforeList(String path) throws IOException { }
        default void beforeOpen(String path) throws IOException { }
        default void afterRead(String path) throws IOException { }
    }

    /**
     * 私有构造的完整标准库字节；固定分发校验成功前没有可供 capture 使用的实例。
     */
    static final class TrustedLibraries {
        private final List<Library> files;
        private final long byteLength;

        private TrustedLibraries(List<Library> files) {
            this.files = List.copyOf(files);
            this.byteLength = files.stream().mapToLong(value -> value.bytes.length).sum();
        }

        static TrustedLibraries load(Path hostDirectory) {
            try {
                Path root = Objects.requireNonNull(hostDirectory).toAbsolutePath().normalize();
                List<SourceCaptureFiles.Directory> pinned = SourceCaptureFiles.ancestors(root);
                new TypeScriptAnalysisLauncher(JSON, null).verifyLibraryDistribution(root);
                List<Path> paths;
                try (var entries = Files.list(root)) {
                    paths = entries.filter(path -> path.getFileName().toString().matches("lib\\.[a-z0-9.]+\\.d\\.ts")).sorted().toList();
                }
                if (paths.size() != TypeScriptAnalysisLauncher.LIBRARY_COUNT) throw failure();
                List<Library> files = new ArrayList<>(); List<Map<String, Object>> manifest = new ArrayList<>();
                for (Path path : paths) {
                    SourceCaptureFiles.verify(pinned);
                    SourceCaptureFiles.FileStamp before = SourceCaptureFiles.stamp(path);
                    if (before.size() < 1 || before.size() > SourceObjectStore.MAX_FILE_BYTES) throw failure();
                    byte[] bytes = SourceCaptureFiles.read(path, SourceObjectStore.MAX_FILE_BYTES);
                    if (bytes.length != before.size() || !before.equals(SourceCaptureFiles.stamp(path))) throw failure();
                    decode(bytes); SourceCaptureFiles.verify(pinned);
                    String name = path.getFileName().toString(), sha = hash(bytes);
                    files.add(new Library(name, bytes)); manifest.add(obj("path", name, "sha256", sha, "byteLength", bytes.length));
                }
                String wrapped = canonical(obj("items", manifest));
                String manifestJson = wrapped.substring(wrapped.indexOf(':') + 1, wrapped.length() - 1);
                if (!hash(manifestJson.getBytes(StandardCharsets.UTF_8)).equals(TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256)) throw failure();
                SourceCaptureFiles.verify(pinned);
                return new TrustedLibraries(files);
            } catch (Exception exception) { throw failure(); }
        }

        long byteLength() { return byteLength; }
        int size() { return files.size(); }
    }

    private static final class Library {
        private final String path;
        private final byte[] bytes;

        private Library(String path, byte[] bytes) { this.path = path; this.bytes = bytes.clone(); }
    }

    record Captured(String captureId, String snapshotId, String taskId, String authorityDigest,
                    String manifestJson, String coverageJson, String manifestDigest,
                    List<SourceObjectStore.ObjectReference> objects) {
        Captured { objects = List.copyOf(objects); }
    }

    SourceSnapshotCapture(ExecutionStore store, SourceObjectStore objects, TrustedLibraries libraries) {
        this(store, objects, libraries, Limits.defaults(), new Observation() { });
    }

    SourceSnapshotCapture(ExecutionStore store, SourceObjectStore objects, TrustedLibraries libraries, Limits limits, Observation observation) {
        this.store = Objects.requireNonNull(store); this.objects = Objects.requireNonNull(objects);
        this.libraries = Objects.requireNonNull(libraries); this.limits = Objects.requireNonNull(limits); this.observation = Objects.requireNonNull(observation);
    }

    /**
     * 对象先写和复验，返回独立 canonical manifest2；最终授权复查和 SQL 公布由宿主完成。
     */
    Captured capture(SourceAuthorityResolver.Envelope authority, String captureId, String snapshotId) {
        if (Thread.holdsLock(store)) throw failure();
        Objects.requireNonNull(authority); uuid(captureId); uuid(snapshotId);
        if (captureId.equals(snapshotId) || libraries.size() != TypeScriptAnalysisLauncher.LIBRARY_COUNT || libraries.byteLength() > SourceObjectStore.MAX_SNAPSHOT_BYTES) throw failure();
        Map<String, Object> fields = authority.fields(), workspaceIdentity = map(fields, "workspaceIdentity"), view = authority.view();
        if (!"ROOT_STAGE".equals(fields.get("actorKind")) || !"TASK_WORKSPACE".equals(authority.workspace().get("kind"))
            || !authority.taskId().equals(workspaceIdentity.get("taskId")) || !authority.taskId().equals(authority.workspace().get("taskId"))
            || !Long.valueOf(2).equals(number(view.get("protocolVersion"))) || !"typescript".equals(view.get("engine"))
            || !TypeScriptAnalysisLauncher.TYPESCRIPT_VERSION.equals(view.get("engineVersion"))
            || !TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256.equals(view.get("libraryManifestDigest"))) throw failure();
        Path root = Path.of(text(workspaceIdentity, "path"));
        if (!root.isAbsolute() || !root.normalize().equals(root)) throw failure();
        try {
            List<SourceCaptureFiles.Directory> pinned = SourceCaptureFiles.ancestors(root);
            SourceCaptureFiles.Directory rootIdentity = pinned.getLast();
            if (!rootIdentity.key().equals(text(workspaceIdentity, "fileKey"))) throw failure();
            SourceCaptureFiles.verify(pinned);
            try (SourceObjectStore.SnapshotWriter writer = objects.createGuardedSnapshot(snapshotId)) {
                Capture state = new Capture(new CaptureAccess(authority::permitsRead, relative -> mayTraverse(authority, relative), false), root, pinned, writer);
                for (Library library : libraries.files) state.addCaptured("LIB", library.path, "LIB", writer.put(library.bytes));
                state.walk(root, "", pinned, 0);
                state.gap("capture-policy", "DEPENDENCY_CLOSURE_UNPROVEN", "DEPENDENCY_CLOSURE");
                SourceCaptureFiles.verify(pinned);
                List<Map<String, Object>> lookups = new ArrayList<>();
                for (Map<String, Object> file : state.files) lookups.add(obj("namespace", file.get("namespace"), "path", file.get("path"), "role", file.get("role"),
                    "required", true, "status", "CAPTURED".equals(file.get("state")) ? "FOUND" : "OMITTED", "sourceId", file.get("sourceId")));
                long captured = state.files.stream().filter(file -> "CAPTURED".equals(file.get("state"))).count();
                long omitted = state.files.size() - captured;
                boolean sourceComplete = state.enumerationComplete && state.files.stream().noneMatch(file -> "PROJECT".equals(file.get("namespace")) && "OMITTED".equals(file.get("state")))
                    && state.gaps.stream().noneMatch(gap -> !"DEPENDENCY_CLOSURE".equals(gap.get("impact")));
                Map<String, Object> coverage = obj("schemaVersion", 1, "status", "PARTIAL", "universe", "EFFECTIVE_AUTHORIZED_SCOPE", "scopeDigest", authority.scopeDigest(),
                    "candidateCount", state.files.size(), "capturedCount", captured, "omissionCount", omitted + state.gaps.size(), "enumerationComplete", state.enumerationComplete,
                    "sourceSetComplete", sourceComplete, "dependencyClosureComplete", false, "gaps", state.gaps);
                Map<String, Object> manifest = obj("schemaVersion", 2, "captureId", captureId, "snapshotId", snapshotId, "taskId", authority.taskId(), "authorityDigest", authority.digest(),
                    "workspace", authority.workspace(), "scopeDigest", authority.scopeDigest(), "view", view, "files", state.files, "lookups", lookups, "coverage", coverage);
                String manifestJson = canonical(manifest), coverageJson = canonical(coverage);
                List<SourceObjectStore.ObjectReference> refs = writer.verifyAll();
                return new Captured(captureId, snapshotId, authority.taskId(), authority.digest(), manifestJson, coverageJson, hash(manifestJson.getBytes(StandardCharsets.UTF_8)), refs);
            }
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw failure(); }
    }

    /**
     * 已解析公共主体只提供本次查询的捕获范围；当前授权及 SQL 发布仍由公共 Registry 复查。
     */
    Captured capturePublic(QuerySubject resolved, String queryId, String captureId, String snapshotId) {
        if (Thread.holdsLock(store)) throw failure();
        PublicSymbolCaptureAccess access = PublicSymbolCaptureAccess.from(resolved, queryId);
        uuid(captureId); uuid(snapshotId);
        if (captureId.equals(snapshotId) || queryId.equals(captureId) || queryId.equals(snapshotId)
                || libraries.size() != TypeScriptAnalysisLauncher.LIBRARY_COUNT || libraries.byteLength() > SourceObjectStore.MAX_SNAPSHOT_BYTES) throw failure();
        Path root = access.root();
        try {
            List<SourceCaptureFiles.Directory> pinned = SourceCaptureFiles.ancestors(root);
            SourceCaptureFiles.Directory identity = pinned.getLast();
            SourceCaptureFiles.verify(pinned);
            try (SourceObjectStore.SnapshotWriter writer = objects.createGuardedSnapshot(snapshotId)) {
                Capture state = new Capture(new CaptureAccess(access::permits, access::mayDescend, true), root, pinned, writer);
                for (Library library : libraries.files) state.addCaptured("LIB", library.path, "LIB", writer.put(library.bytes));
                state.walk(root, "", pinned, 0);
                state.gap("capture-policy", "DEPENDENCY_CLOSURE_UNPROVEN", "DEPENDENCY_CLOSURE");
                SourceCaptureFiles.verify(pinned);
                List<Map<String, Object>> lookups = new ArrayList<>();
                for (Map<String, Object> file : state.files) lookups.add(obj("namespace", file.get("namespace"), "path", file.get("path"), "role", file.get("role"),
                    "required", true, "status", "CAPTURED".equals(file.get("state")) ? "FOUND" : "OMITTED", "sourceId", file.get("sourceId")));
                long captured = state.files.stream().filter(file -> "CAPTURED".equals(file.get("state"))).count();
                long omitted = state.files.size() - captured;
                boolean sourceComplete = state.enumerationComplete && state.files.stream().noneMatch(file -> "PROJECT".equals(file.get("namespace")) && "OMITTED".equals(file.get("state")))
                    && state.gaps.stream().noneMatch(gap -> !"DEPENDENCY_CLOSURE".equals(gap.get("impact")));
                Map<String, Object> coverage = obj("schemaVersion", 1, "status", "PARTIAL", "universe", "EFFECTIVE_AUTHORIZED_SCOPE", "scopeDigest", access.scopeDigest(),
                    "candidateCount", state.files.size(), "capturedCount", captured, "omissionCount", omitted + state.gaps.size(), "enumerationComplete", state.enumerationComplete,
                    "sourceSetComplete", sourceComplete, "dependencyClosureComplete", false, "gaps", state.gaps);
                Map<String, Object> manifest = access.manifest(captureId, snapshotId, identity);
                manifest.putAll(obj("files", state.files, "lookups", lookups, "coverage", coverage));
                String manifestJson = canonical(manifest), coverageJson = canonical(coverage);
                List<SourceObjectStore.ObjectReference> refs = writer.verifyAll();
                return new Captured(captureId, snapshotId, resolved.taskId(), resolved.authorityDigest(), manifestJson, coverageJson,
                    hash(manifestJson.getBytes(StandardCharsets.UTF_8)), refs);
            }
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw failure(); }
    }

    private record CaptureAccess(Predicate<String> permitsRead, Predicate<String> mayDescend, boolean scopeBeforeCounting) { }

    private final class Capture {
        private final CaptureAccess access;
        private final Path root;
        private final List<SourceCaptureFiles.Directory> rootDirectories;
        private final SourceObjectStore.SnapshotWriter writer;
        private final List<Map<String, Object>> files = new ArrayList<>(), gaps = new ArrayList<>();
        private final Map<String, Map<String, Object>> projectPaths = new LinkedHashMap<>();
        private final Set<String> gapKeys = new LinkedHashSet<>();
        private boolean enumerationComplete = true;
        private int projectFiles, directories;
        private long projectBytes;

        private Capture(CaptureAccess access, Path root, List<SourceCaptureFiles.Directory> rootDirectories, SourceObjectStore.SnapshotWriter writer) {
            this.access = access; this.root = root; this.rootDirectories = rootDirectories; this.writer = writer;
        }

        private void walk(Path directory, String relative, List<SourceCaptureFiles.Directory> ancestors, int depth) {
            if (++directories > limits.directories() || depth > limits.depth()) { incomplete(relative, "FILE_LIMIT"); return; }
            List<Path> children;
            try {
                SourceCaptureFiles.verify(ancestors); observation.beforeList(relative); children = children(directory);
            } catch (DirectoryLimitException exception) { incomplete(relative, "FILE_LIMIT"); return; }
            catch (Exception exception) { incomplete(relative, "DIRECTORY_UNREADABLE"); return; }
            for (Path child : children) {
                String name = root.relativize(child).toString().replace('\\', '/');
                if (gitPath(name)) continue;
                if (!path(name)) { incomplete("capture-path", "PATH_COLLISION"); continue; }
                if (!access.permitsRead().test(name) && !access.mayDescend().test(name)) continue;
                if (projectFiles >= limits.projectFiles()) { incomplete(relative, "FILE_LIMIT"); break; }
                try {
                    SourceCaptureFiles.verify(ancestors);
                    SourceCaptureFiles.Kind kind = SourceCaptureFiles.kind(child);
                    if (kind == SourceCaptureFiles.Kind.DIRECTORY) {
                        if (sensitive(name)) { incomplete(name, "EXCLUDED_SENSITIVE"); continue; }
                        if (EXCLUDED_DIRECTORIES.contains(child.getFileName().toString())) { incomplete(name, "UNSUPPORTED_FILE_TYPE"); continue; }
                        List<SourceCaptureFiles.Directory> nested = new ArrayList<>(ancestors); nested.add(SourceCaptureFiles.directory(child));
                        walk(child, name, List.copyOf(nested), depth + 1);
                    } else if (kind == SourceCaptureFiles.Kind.LINK) {
                        incomplete(name, "SYMLINK_OR_REPARSE");
                    } else if (access.permitsRead().test(name)) {
                        if (kind != SourceCaptureFiles.Kind.FILE) omit(name, role(name), "SPECIAL_FILE");
                        else captureFile(child, name, ancestors);
                    }
                } catch (SourceCaptureFiles.UnsafePathException exception) { incomplete(name, exception.hardLink() ? "UNSUPPORTED_FILE_TYPE" : "SYMLINK_OR_REPARSE"); }
                catch (Exception exception) { incomplete(name, "UNREADABLE"); }
            }
            try {
                SourceCaptureFiles.verify(ancestors);
                if (!children.equals(children(directory))) incomplete(relative, "CHANGED_DURING_CAPTURE");
            } catch (Exception exception) { incomplete(relative, "CHANGED_DURING_CAPTURE"); }
        }

        private List<Path> children(Path directory) throws IOException {
            List<Path> result = new ArrayList<>();
            try (var stream = Files.newDirectoryStream(directory)) {
                for (Path entry : stream) {
                    if (access.scopeBeforeCounting()) {
                        String name = root.relativize(entry).toString().replace('\\', '/');
                        if (gitPath(name) || !access.permitsRead().test(name) && !access.mayDescend().test(name)) continue;
                    }
                    result.add(entry);
                    if (result.size() > limits.projectFiles() + limits.directories()) throw new DirectoryLimitException();
                }
            } catch (DirectoryIteratorException exception) { throw new IOException("SOURCE_DIRECTORY_FAILED"); }
            result.sort(Comparator.comparing(path -> path.getFileName().toString()));
            return result;
        }

        private void captureFile(Path file, String name, List<SourceCaptureFiles.Directory> ancestors) {
            String role = role(name);
            if (sensitive(name)) { omit(name, role, "EXCLUDED_SENSITIVE"); return; }
            if (!supported(name)) { omit(name, role, "UNSUPPORTED_FILE_TYPE"); return; }
            if (projectPaths.containsKey(name.toLowerCase(Locale.ROOT))) { omit(name, role, "PATH_COLLISION"); return; }
            try {
                SourceCaptureFiles.FileStamp before = SourceCaptureFiles.stamp(file);
                if (before.size() > limits.fileBytes() || before.size() > limits.projectBytes() - projectBytes
                    || before.size() > SourceObjectStore.MAX_SNAPSHOT_BYTES - writer.capturedBytes()) { omit(name, role, "BYTE_LIMIT"); return; }
                SourceCaptureFiles.verify(ancestors); observation.beforeOpen(name);
                byte[] bytes = SourceCaptureFiles.read(file, limits.fileBytes()); observation.afterRead(name);
                try {
                    if (bytes.length != before.size() || !before.equals(SourceCaptureFiles.stamp(file))) { omit(name, role, "CHANGED_DURING_CAPTURE"); return; }
                } catch (IOException exception) { omit(name, role, "CHANGED_DURING_CAPTURE"); return; }
                SourceCaptureFiles.verify(ancestors); decode(bytes);
                addCaptured("PROJECT", name, role, writer.put(bytes)); projectBytes += bytes.length; projectFiles++;
            } catch (CharacterCodingException exception) { omit(name, role, "UNSUPPORTED_ENCODING"); }
            catch (SourceCaptureFiles.UnsafePathException exception) { omit(name, role, exception.hardLink() ? "UNSUPPORTED_FILE_TYPE" : "SYMLINK_OR_REPARSE"); }
            catch (SourceObjectStore.StorageException exception) { throw exception; }
            catch (Exception exception) { omit(name, role, "UNREADABLE"); }
        }

        private void addCaptured(String namespace, String name, String role, SourceObjectStore.ObjectReference ref) {
            Map<String, Object> row = obj("sourceId", sourceId(namespace, name), "namespace", namespace, "path", name, "role", role, "state", "CAPTURED",
                "byteLength", ref.byteLength(), "contentSha256", ref.contentSha256(), "objectId", ref.objectId(), "reason", null);
            files.add(row); if (namespace.equals("PROJECT")) projectPaths.put(name.toLowerCase(Locale.ROOT), row);
        }

        private void omit(String name, String role, String reason) {
            Map<String, Object> existing = projectPaths.get(name.toLowerCase(Locale.ROOT));
            if (existing != null) {
                existing.putAll(obj("state", "OMITTED", "byteLength", null, "contentSha256", null, "objectId", null, "reason", "PATH_COLLISION"));
                incomplete(name, "PATH_COLLISION"); return;
            }
            Map<String, Object> row = obj("sourceId", sourceId("PROJECT", name), "namespace", "PROJECT", "path", name, "role", role, "state", "OMITTED",
                "byteLength", null, "contentSha256", null, "objectId", null, "reason", reason);
            projectPaths.put(name.toLowerCase(Locale.ROOT), row); files.add(row); projectFiles++;
        }

        private void incomplete(String name, String reason) { enumerationComplete = false; gap(name.isEmpty() ? "capture-root" : name, reason, "BOTH"); }

        private void gap(String name, String reason, String impact) {
            if (gapKeys.add(name.toLowerCase(Locale.ROOT) + ":" + reason + ":" + impact)) {
                if (gaps.size() >= 9_999) throw failure();
                gaps.add(obj("path", name, "reason", reason, "impact", impact));
            }
        }
    }

    private static final class DirectoryLimitException extends IOException { }

    /**
     * 与 WorkspaceRuntime.sensitive 使用同一组件规则；原方法为 private，故不改变既有可见性。
     */
    static boolean sensitive(String name) {
        for (String part : name.replace('\\', '/').toLowerCase(Locale.ROOT).split("/")) {
            if (Set.of(".git", ".codex", ".claude", ".ssh", ".aws", ".env", "credentials", "auth.json", "id_rsa", "id_ed25519").contains(part)
                || part.startsWith(".env.") && !part.endsWith("example") || part.endsWith(".pem") || part.endsWith(".key")) return true;
        }
        return false;
    }

    private static boolean gitPath(String name) { return List.of(name.split("/", -1)).stream().anyMatch(part -> part.equalsIgnoreCase(".git")); }
    private static boolean supported(String name) { return name.endsWith(".ts") || name.endsWith(".tsx") || name.equals("package.json") || name.endsWith("/package.json"); }
    private static String role(String name) { return name.equals("package.json") || name.endsWith("/package.json") ? "RESOLUTION_METADATA" : "SOURCE"; }

    private static boolean mayTraverse(SourceAuthorityResolver.Envelope authority, String relative) {
        Object raw = map(authority.fields(), "scope").get("readScopeLayers");
        if (!(raw instanceof List<?> layers)) return false;
        for (Object layerValue : layers) {
            if (!(layerValue instanceof List<?> layer)) return false;
            boolean possible = false;
            for (Object item : layer) if (item instanceof String pattern) {
                String prefix = pattern.split("[\\*?\\[{]", 2)[0];
                if (pattern.equals("**") || pattern.equals(".") || prefix.isEmpty() || prefix.startsWith(relative + "/") || prefix.equals(relative)
                    || relative.startsWith(prefix) && pattern.indexOf('*') >= 0) possible = true;
            }
            if (!possible) return false;
        }
        return true;
    }

    private static boolean path(String name) {
        if (name.isBlank() || name.length() > 1024 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0 || name.startsWith("/") || name.chars().anyMatch(Character::isISOControl)) return false;
        for (String part : name.split("/", -1)) if (part.isEmpty() || part.equals(".") || part.equals("..") || part.equalsIgnoreCase(".git")) return false;
        for (int index = 0; index < name.length(); index++) if (Character.isSurrogate(name.charAt(index))) {
            if (!Character.isHighSurrogate(name.charAt(index)) || index + 1 == name.length() || !Character.isLowSurrogate(name.charAt(++index))) return false;
        }
        return true;
    }

    private static String decode(byte[] bytes) throws CharacterCodingException { return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString(); }
    private static String sourceId(String namespace, String name) { return UUID.nameUUIDFromBytes((namespace + "\u0000" + name).getBytes(StandardCharsets.UTF_8)).toString(); }
    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception exception) { throw failure(); }
    }
    private static String canonical(Object value) {
        try { return SourceSnapshotMetadata.canonicalJson(JSON.writeValueAsString(value)); }
        catch (Exception exception) { throw failure(); }
    }
    private static void uuid(String value) { try { if (!UUID.fromString(value).toString().equals(value)) throw failure(); } catch (RuntimeException exception) { throw failure(); } }
    private static Long number(Object value) { return value instanceof Integer || value instanceof Long ? ((Number) value).longValue() : null; }
    private static String text(Map<String, Object> value, String name) { if (!(value.get(name) instanceof String text) || text.isBlank()) throw failure(); return text; }
    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> value, String name) { if (!(value.get(name) instanceof Map<?, ?> result)) throw failure(); return (Map<String, Object>) result; }
    private static ApiException failure() { return new ApiException(409, "SOURCE_CAPTURE_REJECTED"); }
}
