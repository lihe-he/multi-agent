package dev.agentworkbench;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 显式固定 TypeScript 资产并校验单请求响应；进程监管不构成操作系统沙箱或 SOURCE 授权。
 */
public final class TypeScriptAnalysisLauncher implements LanguageAnalysisSupervisor.Launcher {
    public static final String TYPESCRIPT_VERSION = "5.7.2";
    public static final String COMPILER_SHA256 = "9e2becd9f76b5b1048ff907b824c61cc164efcfbe1e3b34681c20b9adc912d3a";
    public static final String WORKER_SHA256 = "43e5f4584bdfdbf1adfb293aaa0b4d32aec1fada7b6d4ed02b6e1a50e9b0b195";
    public static final String LIBRARY_MANIFEST_SHA256 = "b3db88f6ecaa17dd7766c30326204777f4e1bdc69255e289abd44b1a45d8d9ac";
    public static final int LIBRARY_COUNT = 95;
    private static final int MIB = 1024 * 1024;
    private static final Pattern HASH = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern LIBRARY = Pattern.compile("lib\\.[a-z0-9.]+\\.d\\.ts");
    private static final Pattern REASON = Pattern.compile("[A-Z][A-Z0-9_]{0,127}");
    private static final Set<String> COMMON_FIELDS = Set.of("schemaVersion", "requestId", "snapshotId", "generationId", "status", "semanticLevel", "emptyMeaning", "reasons", "resultCount", "groups");
    private static final Set<String> FAILURE_STATUSES = Set.of("INVALID_REQUEST", "UNAVAILABLE", "LIMIT_REACHED", "FAILED");
    private final ObjectMapper mapper;
    private final Configuration configuration;
    private final Map<String, String> parentEnvironment;

    /**
     * 所有路径与摘要来自受信配置，不搜索 PATH、项目运行时、Electron 或 node_modules。
     */
    public record Configuration(Path node, String nodeSha256, Path worker, String workerSha256,
                                Path compiler, String compilerSha256, Path libraryDirectory, String libraryManifestSha256) {
        public static Configuration fromSystem() {
            return from(System::getProperty, System.getenv());
        }

        static Configuration from(Function<String, String> properties, Map<String, String> environment) {
            try {
                return new Configuration(path(setting(properties, environment, "node", "NODE")), setting(properties, environment, "nodeSha256", "NODE_SHA256"),
                    path(setting(properties, environment, "worker", "WORKER")), setting(properties, environment, "workerSha256", "WORKER_SHA256"),
                    path(setting(properties, environment, "compiler", "COMPILER")), setting(properties, environment, "compilerSha256", "COMPILER_SHA256"),
                    path(setting(properties, environment, "libraryDirectory", "LIBRARY_DIRECTORY")), setting(properties, environment, "libraryManifestSha256", "LIBRARY_MANIFEST_SHA256"));
            } catch (RuntimeException exception) { throw unavailable("INVALID_CONFIGURATION"); }
        }

        private static String setting(Function<String, String> properties, Map<String, String> environment, String property, String variable) {
            String explicit = properties.apply("workbench.analysis.typescript." + property);
            return explicit == null ? environment.getOrDefault("WORKBENCH_ANALYSIS_TYPESCRIPT_" + variable, "") : explicit;
        }

        private static Path path(String value) { return value == null || value.isBlank() ? null : Path.of(value); }
    }

    public TypeScriptAnalysisLauncher(ObjectMapper mapper, Configuration configuration) {
        this(mapper, configuration, System.getenv());
    }

    TypeScriptAnalysisLauncher(ObjectMapper mapper, Configuration configuration, Map<String, String> parentEnvironment) {
        this.mapper = Objects.requireNonNull(mapper).copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.configuration = configuration;
        this.parentEnvironment = Map.copyOf(parentEnvironment);
    }

    @Override
    public LanguageAnalysisSupervisor.LaunchSpec prepare(Path directory) throws Exception {
        requireConfiguration();
        try {
            Path node = verifiedPath(configuration.node(), false), worker = verifiedPath(configuration.worker(), false);
            Path compiler = verifiedPath(configuration.compiler(), false), libraries = verifiedPath(configuration.libraryDirectory(), true);
            fingerprint(node, configuration.nodeSha256(), 256L * MIB);
            fingerprint(worker, WORKER_SHA256, MIB);
            fingerprint(compiler, COMPILER_SHA256, 16L * MIB);
            verifyLibraryDistribution(libraries);
            Path working = verifiedPath(directory, true);
            Path home = Files.createDirectory(working.resolve("home")), temporary = Files.createDirectory(working.resolve("tmp"));
            Map<String, Object> identity = new LinkedHashMap<>();
            identity.putAll(Map.of("launcher", "PINNED_TYPESCRIPT", "engineName", "typescript", "engineVersion", TYPESCRIPT_VERSION,
                "node", node.toString(), "nodeSha256", configuration.nodeSha256(), "worker", worker.toString(), "workerSha256", WORKER_SHA256));
            identity.putAll(Map.of("compiler", compiler.toString(), "compilerSha256", COMPILER_SHA256, "libraryDirectory", libraries.toString(),
                "libraryManifestSha256", LIBRARY_MANIFEST_SHA256, "libraryCount", LIBRARY_COUNT));
            return new LanguageAnalysisSupervisor.LaunchSpec(List.of(node.toString(), "--max-old-space-size=512", worker.toString(),
                "--typescript", compiler.toString(), "--sha256", COMPILER_SHA256, "--library-sha256", LIBRARY_MANIFEST_SHA256),
                environment(home, temporary, parentEnvironment), Map.copyOf(identity));
        } catch (ApiException exception) { throw exception; }
        catch (IOException | SecurityException exception) { throw unavailable("TRUSTED_ASSET_UNREADABLE"); }
    }

    private void requireConfiguration() {
        if (configuration == null || configuration.node() == null || configuration.worker() == null || configuration.compiler() == null
            || configuration.libraryDirectory() == null || configuration.nodeSha256() == null || configuration.workerSha256() == null
            || configuration.compilerSha256() == null || configuration.libraryManifestSha256() == null
            || configuration.nodeSha256().isBlank() || configuration.workerSha256().isBlank() || configuration.compilerSha256().isBlank()
            || configuration.libraryManifestSha256().isBlank()) throw unavailable("MISSING_CONFIGURATION");
        if (!HASH.matcher(configuration.nodeSha256()).matches() || !WORKER_SHA256.equals(configuration.workerSha256())
            || !COMPILER_SHA256.equals(configuration.compilerSha256()) || !LIBRARY_MANIFEST_SHA256.equals(configuration.libraryManifestSha256())) throw unavailable("UNTRUSTED_PIN");
    }

    /**
     * 标准库按文件名排序并固定每个原始文件的摘要与字节长度，不自动接受重新生成的 pin。
     */
    void verifyLibraryDistribution(Path directory) throws Exception {
        Path libraries = verifiedPath(directory, true);
        List<Path> paths;
        try (var entries = Files.list(libraries)) {
            paths = entries.filter(path -> LIBRARY.matcher(path.getFileName().toString()).matches()).sorted().toList();
        }
        if (paths.size() != LIBRARY_COUNT) throw unavailable("LIBRARY_COUNT_MISMATCH");
        List<Map<String, Object>> manifest = new ArrayList<>(); long libraryBytes = 0;
        for (Path path : paths) {
            Fingerprint asset = fingerprint(verifiedPath(path, false), null, 2L * MIB);
            libraryBytes += asset.byteLength();
            if (libraryBytes > 16L * MIB) throw unavailable("LIBRARY_BYTE_LIMIT");
            manifest.add(Map.of("path", path.getFileName().toString(), "sha256", asset.sha256(), "byteLength", asset.byteLength()));
        }
        if (!LIBRARY_MANIFEST_SHA256.equals(digest(canonical(mapper.valueToTree(manifest)).getBytes(StandardCharsets.UTF_8)))) throw unavailable("LIBRARY_MANIFEST_MISMATCH");
    }

    /**
     * 仅保留必要系统路径，并把主目录与临时目录固定在本次私有工作目录。
     */
    static Map<String, String> environment(Path home, Path temporary, Map<String, String> parent) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String name : List.of("SystemRoot", "WINDIR", "SystemDrive")) {
            parent.entrySet().stream().filter(entry -> name.equalsIgnoreCase(entry.getKey())).findFirst()
                .filter(entry -> !entry.getValue().isBlank()).ifPresent(entry -> result.put(name, entry.getValue()));
        }
        result.put("HOME", home.toString()); result.put("USERPROFILE", home.toString());
        result.put("TMP", temporary.toString()); result.put("TEMP", temporary.toString()); result.put("TMPDIR", temporary.toString());
        return Map.copyOf(result);
    }

    private static Path verifiedPath(Path path, boolean directory) throws IOException {
        if (path == null || !path.isAbsolute()) throw unavailable("ABSOLUTE_PATH_REQUIRED");
        Path normalized = path.normalize();
        for (Path cursor = normalized; cursor != null; cursor = cursor.getParent()) {
            BasicFileAttributes attributes = Files.readAttributes(cursor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || (cursor.equals(normalized) ? directory ? !attributes.isDirectory() : !attributes.isRegularFile() : !attributes.isDirectory())) throw unavailable("LINK_OR_ASSET_TYPE_REJECTED");
        }
        Path real = normalized.toRealPath();
        if (!real.equals(normalized)) throw unavailable("ASSET_PATH_CHANGED");
        return real;
    }

    private record Fingerprint(String sha256, long byteLength) {}

    /**
     * 读取前后核对可观察的文件身份；这不能消除校验结束到进程启动之间的替换竞态。
     */
    private static Fingerprint fingerprint(Path path, String pin, long maximum) throws Exception {
        BasicFileAttributes before = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || before.size() < 1 || before.size() > maximum) throw unavailable("ASSET_BYTE_LIMIT");
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        long length = 0;
        try (var input = Files.newByteChannel(path, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
            ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
            for (int count; (count = input.read(buffer)) != -1;) {
                length += count;
                if (length > maximum) throw unavailable("ASSET_BYTE_LIMIT");
                buffer.flip(); hash.update(buffer); buffer.clear();
            }
        }
        BasicFileAttributes after = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!after.isRegularFile() || length != before.size() || before.size() != after.size()
            || !before.lastModifiedTime().equals(after.lastModifiedTime()) || !Objects.equals(before.fileKey(), after.fileKey())) throw unavailable("ASSET_CHANGED_DURING_READ");
        String actual = HexFormat.of().formatHex(hash.digest());
        if (pin != null && !pin.equals(actual)) throw unavailable("ASSET_HASH_MISMATCH");
        return new Fingerprint(actual, length);
    }

    @Override
    public Map<String, Object> validate(byte[] stdout, int exitCode, LanguageAnalysisSupervisor.CapturedRequest request) throws Exception {
        JsonNode inputProtocol = parse(request.input(), 32 * MIB);
        if (integer(inputProtocol, "schemaVersion", 1, 2) == 2) return new TypeScriptAnalysisProtocolV2(mapper).validate(stdout, exitCode, request);
        JsonNode response = parse(stdout, MIB);
        for (String name : List.of("requestId", "snapshotId", "generationId")) {
            String expected = switch (name) { case "requestId" -> request.requestId(); case "snapshotId" -> request.snapshotId(); default -> request.generationId(); };
            require(expected.equals(text(response, name)), "RESPONSE_IDENTITY_MISMATCH");
        }
        require(integer(response, "schemaVersion", 1, 1) == 1, "UNSUPPORTED_PROTOCOL");
        String status = text(response, "status");
        List<String> reasons = reasons(response.get("reasons"));
        JsonNode groups = array(response, "groups");
        int count = integer(response, "resultCount", 0, 500);
        if (FAILURE_STATUSES.contains(status)) {
            fields(response, COMMON_FIELDS);
            require(exitCode == 1 && "NONE".equals(text(response, "semanticLevel")) && "NOT_EVALUATED".equals(text(response, "emptyMeaning"))
                && count == 0 && groups.isEmpty() && !reasons.isEmpty(), "INVALID_FAILURE_SEMANTICS");
        } else {
            require(Set.of("OK", "PARTIAL").contains(status) && exitCode == 0, "STATUS_EXIT_MISMATCH");
            Set<String> allowed = new HashSet<>(COMMON_FIELDS); allowed.addAll(Set.of("engine", "operation", "coverage", "diagnostics")); fields(response, allowed);
            require("CONFIRMED_BINDING".equals(text(response, "semanticLevel")), "INVALID_SEMANTIC_LEVEL");
            require("OK".equals(status) ? reasons.isEmpty() : !reasons.isEmpty(), "INVALID_STATUS_REASONS");
            String empty = count > 0 ? "NOT_EMPTY" : "OK".equals(status) ? "NO_MATCH_IN_COMPLETE_DECLARED_SCOPE" : "UNKNOWN_COVERAGE";
            require(empty.equals(text(response, "emptyMeaning")), "INVALID_EMPTY_MEANING");
            validateSuccess(response, request, groups, count, status);
        }
        return mapper.convertValue(response, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
    }

    /**
     * v2 在启动前核对全部捕获投影；v1 继续采用原回执校验，不静默转换协议。
     */
    void validateInput(LanguageAnalysisSupervisor.CapturedRequest request) throws Exception {
        JsonNode input = parse(request.input(), 32 * MIB);
        if (integer(input, "schemaVersion", 1, 2) == 2) new TypeScriptAnalysisProtocolV2(mapper).validateInput(request);
    }

    /**
     * 从已核验捕获投影派生独立分析视图；不将 UUID 或 digest 当读取授权。
     */
    String analysisViewId(Map<String, Object> wire) throws Exception {
        return new TypeScriptAnalysisProtocolV2(mapper).analysisViewId(wire);
    }

    private void validateSuccess(JsonNode response, LanguageAnalysisSupervisor.CapturedRequest request, JsonNode groups, int count, String status) throws Exception {
        JsonNode input = parse(request.input(), 32 * MIB), options = input.get("options"), engine = response.get("engine");
        require(request.requestId().equals(text(input, "requestId")) && request.snapshotId().equals(text(input, "snapshotId"))
            && request.generationId().equals(text(input, "generationId")), "CAPTURE_IDENTITY_MISMATCH");
        fields(engine, Set.of("name", "version", "sha256", "libraryManifestSha256", "effectiveOptionsSha256"));
        require("typescript".equals(text(engine, "name")) && TYPESCRIPT_VERSION.equals(text(engine, "version")) && COMPILER_SHA256.equals(text(engine, "sha256"))
            && LIBRARY_MANIFEST_SHA256.equals(text(engine, "libraryManifestSha256")) && LIBRARY_MANIFEST_SHA256.equals(text(input, "libraryManifestSha256")), "ENGINE_IDENTITY_MISMATCH");
        require(options != null && options.isObject() && digest(canonical(options).getBytes(StandardCharsets.UTF_8)).equals(text(engine, "effectiveOptionsSha256")), "OPTIONS_IDENTITY_MISMATCH");
        JsonNode query = input.get("query"); String operation = text(query, "operation");
        require(Set.of("symbols", "definition", "references").contains(operation) && operation.equals(text(response, "operation")), "OPERATION_MISMATCH");
        int limit = integer(query, "limit", 1, 500);
        require(count <= limit && groups.size() <= limit && array(response, "diagnostics").size() <= 256, "RESULT_LIMIT_MISMATCH");
        Map<String, Source> sources = capturedSources(input);
        Set<String> complete = validateCoverage(response.get("coverage"), sources, status);
        JsonNode scope = input.get("scope");
        if ("OK".equals(status)) require(bool(scope, "sourceSetDeclaredComplete") && bool(scope, "dependencyClosureComplete"), "INCOMPLETE_SCOPE_REPORTED_OK");
        Set<String> groupIds = new HashSet<>(); int actualCount = 0;
        for (JsonNode group : groups) {
            fields(group, Set.of("groupId", "symbolId", "definition", "references"));
            String groupId = text(group, "groupId");
            require(groupId.matches("tsg:[a-f0-9]{64}") && groupIds.add(groupId), "INVALID_GROUP_IDENTITY");
            JsonNode definition = group.get("definition");
            Set<String> definitionFields = new HashSet<>(Set.of("name", "kind", "containerName", "containerKind", "location"));
            if ("symbols".equals(operation)) { definitionFields.addAll(Set.of("matchKind", "isCaseSensitive")); text(definition, "matchKind"); bool(definition, "isCaseSensitive"); }
            fields(definition, definitionFields);
            text(definition, "name"); text(definition, "containerKind");
            JsonNode at = definition.get("location"); validateLocation(at, sources, complete);
            Map<String, Object> identity = Map.of("generationId", request.generationId(), "sourceId", text(at, "sourceId"), "sha256", text(at, "sha256"),
                "start", integer(at, "start", 0, 2 * MIB), "length", integer(at, "length", 1, 2 * MIB), "kind", text(definition, "kind"), "containerName", text(definition, "containerName"));
            require(("ts:" + digest(canonical(mapper.valueToTree(identity)).getBytes(StandardCharsets.UTF_8))).equals(text(group, "symbolId")), "SYMBOL_IDENTITY_MISMATCH");
            JsonNode references = array(group, "references");
            require("references".equals(operation) || references.isEmpty(), "UNEXPECTED_REFERENCES");
            Set<String> seen = new HashSet<>();
            for (JsonNode reference : references) {
                fields(reference, Set.of("location", "role", "isWriteAccess", "isInString", "engineIsDefinition"));
                JsonNode location = reference.get("location"); validateLocation(location, sources, complete);
                String role = text(reference, "role");
                require(Set.of("REFERENCE", "DEFINITION").contains(role) && (bool(query, "includeDeclaration") || !"DEFINITION".equals(role)), "INVALID_REFERENCE_ROLE");
                bool(reference, "isWriteAccess"); bool(reference, "isInString");
                require(reference.get("engineIsDefinition").isNull() || reference.get("engineIsDefinition").isBoolean(), "INVALID_REFERENCE_FLAG");
                require(seen.add(text(location, "sourceId") + ":" + location.get("start") + ":" + location.get("length") + ":" + role), "DUPLICATE_REFERENCE");
                require(++actualCount <= limit, "RESULT_LIMIT_MISMATCH");
            }
            if (!"references".equals(operation)) actualCount++;
        }
        require(actualCount == count, "RESULT_COUNT_MISMATCH");
    }

    private Map<String, Source> capturedSources(JsonNode input) throws Exception {
        Map<String, Source> result = new HashMap<>(); List<Map<String, Object>> libraries = new ArrayList<>();
        JsonNode files = array(input, "files"); require(files.size() <= 10_000, "CAPTURE_FILE_LIMIT");
        long bytes = 0;
        for (JsonNode file : files) {
            String id = text(file, "sourceId"), content = text(file, "content"), kind = text(file, "kind");
            int length = content.getBytes(StandardCharsets.UTF_8).length; bytes += length;
            require(length <= 2 * MIB && bytes <= 16L * MIB && Set.of("SOURCE", "LIB").contains(kind), "INVALID_CAPTURE");
            Source source = new Source(text(file, "path"), kind, text(file, "sha256"), text(file, "version"), content, length);
            require(source.sha256.equals(digest(content.getBytes(StandardCharsets.UTF_8))) && result.putIfAbsent(id, source) == null, "INVALID_CAPTURE_IDENTITY");
            if ("LIB".equals(kind)) libraries.add(Map.of("path", source.path, "sha256", source.sha256, "byteLength", length));
        }
        libraries.sort(java.util.Comparator.comparing(row -> (String) row.get("path")));
        require(libraries.size() == LIBRARY_COUNT && LIBRARY_MANIFEST_SHA256.equals(digest(canonical(mapper.valueToTree(libraries)).getBytes(StandardCharsets.UTF_8))), "CAPTURE_LIBRARY_MISMATCH");
        return result;
    }

    private Set<String> validateCoverage(JsonNode coverage, Map<String, Source> sources, String status) {
        fields(coverage, Set.of("sourceCount", "completeSourceCount", "files", "loadedLibraryCount", "capturedLibraryCount", "diagnosticLimitReached"));
        int sourceCount = (int) sources.values().stream().filter(source -> "SOURCE".equals(source.kind)).count();
        require(integer(coverage, "sourceCount", 0, 10_000) == sourceCount && integer(coverage, "capturedLibraryCount", LIBRARY_COUNT, LIBRARY_COUNT) == LIBRARY_COUNT
            && !bool(coverage, "diagnosticLimitReached"), "COVERAGE_COUNT_MISMATCH");
        integer(coverage, "loadedLibraryCount", 0, LIBRARY_COUNT);
        JsonNode files = array(coverage, "files"); require(files.size() == sourceCount, "COVERAGE_FILE_MISMATCH");
        Set<String> seen = new HashSet<>(), complete = new HashSet<>();
        for (JsonNode file : files) {
            fields(file, Set.of("sourceId", "path", "sha256", "version", "byteLength", "state", "reasons"));
            String id = text(file, "sourceId"); Source source = sources.get(id);
            require(source != null && "SOURCE".equals(source.kind) && seen.add(id) && source.path.equals(text(file, "path"))
                && source.sha256.equals(text(file, "sha256")) && source.version.equals(text(file, "version"))
                && integer(file, "byteLength", 0, 2 * MIB) == source.byteLength, "COVERAGE_SOURCE_MISMATCH");
            String state = text(file, "state"); List<String> reasons = reasons(file.get("reasons"));
            require(Set.of("COMPLETE", "FAILED").contains(state) && ("COMPLETE".equals(state) ? reasons.isEmpty() : !reasons.isEmpty()), "INVALID_COVERAGE_STATE");
            if ("COMPLETE".equals(state)) complete.add(id);
        }
        require(integer(coverage, "completeSourceCount", 0, sourceCount) == complete.size() && (!"OK".equals(status) || complete.size() == sourceCount), "INCOMPLETE_COVERAGE_REPORTED_OK");
        return complete;
    }

    private void validateLocation(JsonNode location, Map<String, Source> sources, Set<String> complete) {
        fields(location, Set.of("sourceId", "path", "kind", "sha256", "version", "range", "start", "length"));
        String id = text(location, "sourceId"); Source source = sources.get(id);
        require(source != null && source.path.equals(text(location, "path")) && source.kind.equals(text(location, "kind"))
            && source.sha256.equals(text(location, "sha256")) && source.version.equals(text(location, "version"))
            && (!"SOURCE".equals(source.kind) || complete.contains(id)), "LOCATION_SOURCE_MISMATCH");
        int start = integer(location, "start", 0, source.content.length()), length = integer(location, "length", 1, source.content.length());
        require(start + length <= source.content.length(), "LOCATION_RANGE_MISMATCH");
        JsonNode range = location.get("range"); fields(range, Set.of("start", "end"));
        source.position(range.get("start"), start); source.position(range.get("end"), start + length);
    }

    private static final class Source {
        final String path, kind, sha256, version, content;
        final int byteLength;
        int[] starts, ends;
        Source(String path, String kind, String sha256, String version, String content, int byteLength) {
            this.path = path; this.kind = kind; this.sha256 = sha256; this.version = version; this.content = content; this.byteLength = byteLength;
        }
        void position(JsonNode position, int offset) {
            fields(position, Set.of("line", "character"));
            require(!(offset > 0 && offset < content.length() && Character.isHighSurrogate(content.charAt(offset - 1)) && Character.isLowSurrogate(content.charAt(offset))), "LOCATION_SPLITS_SURROGATE");
            if (starts == null) {
                int lines = 1;
                for (int i = 0; i < content.length(); i++) if (lineEnding(content.charAt(i))) { lines++; if (content.charAt(i) == '\r' && i + 1 < content.length() && content.charAt(i + 1) == '\n') i++; }
                starts = new int[lines]; ends = new int[lines]; int line = 0;
                for (int i = 0; i < content.length(); i++) if (lineEnding(content.charAt(i))) {
                    ends[line] = i; if (content.charAt(i) == '\r' && i + 1 < content.length() && content.charAt(i + 1) == '\n') i++;
                    starts[++line] = i + 1;
                }
                ends[line] = content.length();
            }
            int found = Arrays.binarySearch(starts, offset), line = found >= 0 ? found : -found - 2;
            require(offset <= ends[line] && integer(position, "line", 0, starts.length - 1) == line
                && integer(position, "character", 0, ends[line] - starts[line]) == offset - starts[line], "LOCATION_RANGE_MISMATCH");
        }
        private static boolean lineEnding(char value) { return value == '\r' || value == '\n' || value == '\u2028' || value == '\u2029'; }
    }

    private JsonNode parse(byte[] bytes, int maximum) throws Exception {
        require(bytes != null && bytes.length > 0 && bytes.length <= maximum, "JSON_BYTE_LIMIT");
        String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        JsonNode value = mapper.readTree(text); require(value != null && value.isObject(), "JSON_OBJECT_REQUIRED"); return value;
    }

    /**
     * 对齐 worker 的递归键排序与安全整数规则，选项摘要不依赖输入对象的成员顺序。
     */
    private String canonical(JsonNode value) throws IOException {
        require(value != null, "INVALID_CANONICAL_VALUE");
        if (value.isObject()) {
            Map<String, JsonNode> sorted = new TreeMap<>(); value.fields().forEachRemaining(entry -> sorted.put(entry.getKey(), entry.getValue()));
            List<String> fields = new ArrayList<>();
            for (var entry : sorted.entrySet()) { unicode(entry.getKey()); fields.add(mapper.writeValueAsString(entry.getKey()) + ":" + canonical(entry.getValue())); }
            return "{" + String.join(",", fields) + "}";
        }
        if (value.isArray()) { List<String> items = new ArrayList<>(); for (JsonNode item : value) items.add(canonical(item)); return "[" + String.join(",", items) + "]"; }
        if (value.isTextual()) { unicode(value.textValue()); return mapper.writeValueAsString(value.textValue()); }
        require(value.isNull() || value.isBoolean() || value.isIntegralNumber() && value.canConvertToLong()
            && value.longValue() >= -9_007_199_254_740_991L && value.longValue() <= 9_007_199_254_740_991L, "UNSAFE_CANONICAL_NUMBER");
        return value.toString();
    }

    private static void fields(JsonNode value, Set<String> fields) {
        require(value != null && value.isObject() && value.size() == fields.size(), "UNKNOWN_OR_MISSING_RESPONSE_FIELD");
        value.fieldNames().forEachRemaining(name -> require(fields.contains(name), "UNKNOWN_OR_MISSING_RESPONSE_FIELD"));
    }
    private static JsonNode array(JsonNode parent, String name) { JsonNode value = parent == null ? null : parent.get(name); require(value != null && value.isArray(), "ARRAY_REQUIRED"); return value; }
    private static String text(JsonNode parent, String name) { JsonNode value = parent == null ? null : parent.get(name); require(value != null && value.isTextual(), "STRING_REQUIRED"); unicode(value.textValue()); return value.textValue(); }
    private static boolean bool(JsonNode parent, String name) { JsonNode value = parent == null ? null : parent.get(name); require(value != null && value.isBoolean(), "BOOLEAN_REQUIRED"); return value.booleanValue(); }
    private static int integer(JsonNode parent, String name, int minimum, int maximum) {
        JsonNode value = parent == null ? null : parent.get(name);
        require(value != null && value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= minimum && value.intValue() <= maximum, "INTEGER_OUT_OF_RANGE"); return value.intValue();
    }
    private static List<String> reasons(JsonNode reasons) {
        require(reasons != null && reasons.isArray() && reasons.size() <= 256, "INVALID_REASONS");
        List<String> result = new ArrayList<>(); String previous = "";
        for (JsonNode reason : reasons) {
            require(reason.isTextual() && REASON.matcher(reason.textValue()).matches() && previous.compareTo(reason.textValue()) < 0, "INVALID_REASONS");
            previous = reason.textValue(); result.add(previous);
        }
        return result;
    }
    private static void unicode(String value) {
        for (int i = 0; i < value.length(); i++) {
            char unit = value.charAt(i);
            if (Character.isHighSurrogate(unit)) require(++i < value.length() && Character.isLowSurrogate(value.charAt(i)), "INVALID_UNICODE");
            else require(!Character.isLowSurrogate(unit), "INVALID_UNICODE");
        }
    }
    private static String digest(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    private static void require(boolean condition, String reason) { if (!condition) throw new IllegalArgumentException("TYPESCRIPT_RESPONSE_REJECTED: " + reason); }
    private static ApiException unavailable(String reason) { return new ApiException(503, "LANGUAGE_ANALYSIS_UNAVAILABLE: " + reason); }
}
