package dev.agentworkbench;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 私有 SOURCE v1 元数据契约；身份摘要、LIB 角色和对象引用本身不授予读取权限或分发信任。
 */
final class SourceSnapshotMetadata {
    private static final int MAX_JSON_BYTES = 1024 * 1024;
    private static final int MAX_FILES = 10_000;
    private static final long MAX_FILE_BYTES = 2L * 1024 * 1024;
    private static final long MAX_TOTAL_BYTES = 16L * 1024 * 1024;
    private static final Set<String> ROLES = Set.of("SOURCE", "RESOLUTION_METADATA", "LIB");
    private static final Set<String> FILE_OMISSION_REASONS = Set.of("FILE_LIMIT", "BYTE_LIMIT", "UNSUPPORTED_FILE_TYPE", "EXCLUDED_SENSITIVE",
        "CHANGED_DURING_CAPTURE", "SYMLINK_OR_REPARSE", "SPECIAL_FILE", "UNSUPPORTED_ENCODING", "UNREADABLE", "PATH_COLLISION");
    private static final Set<String> GAP_REASONS = Set.of("DIRECTORY_UNREADABLE", "ENUMERATION_FAILED", "FILE_LIMIT", "BYTE_LIMIT",
        "UNSUPPORTED_FILE_TYPE", "EXCLUDED_SENSITIVE", "CHANGED_DURING_CAPTURE", "SYMLINK_OR_REPARSE", "SPECIAL_FILE",
        "UNSUPPORTED_ENCODING", "UNREADABLE", "PATH_COLLISION");
    private static final ObjectMapper MAPPER = new ObjectMapper(JsonFactory.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32).maxStringLength(MAX_JSON_BYTES).build())
        .build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private SourceSnapshotMetadata() { }

    record Validated(String manifestJson, String coverageJson, String manifestDigest) { }

    private record FileIdentity(String sourceId, String path, String namespace, String role, boolean captured) { }

    private record Files(Map<String, FileIdentity> byId, Map<String, FileIdentity> byPathRole, int capturedCount, int omittedCount, boolean sourceOmitted) { }

    /**
     * 规范化并交叉核对登记参数、manifest、coverage 和确切 UTF-8 摘要，不读取任何对象。
     */
    static Validated validate(String captureId, String taskId, String authorityDigest, String snapshotId,
                              String manifestJson, String coverageJson, String manifestDigest) {
        uuid(captureId); uuid(snapshotId); identifier(taskId); sha256(authorityDigest); sha256(manifestDigest);
        JsonNode manifest = parse(manifestJson), coverage = parse(coverageJson);
        fields(manifest, "schemaVersion", "captureId", "snapshotId", "taskId", "authorityDigest", "workspace", "scopeDigest", "view", "files", "lookups", "coverage");
        long schemaVersion = count(manifest, "schemaVersion");
        if (schemaVersion != 1 && schemaVersion != 2) throw invalid();
        same(text(manifest, "captureId"), captureId); same(text(manifest, "snapshotId"), snapshotId);
        same(text(manifest, "taskId"), taskId); same(text(manifest, "authorityDigest"), authorityDigest);
        String scopeDigest = text(manifest, "scopeDigest"); sha256(scopeDigest);
        workspace(manifest.get("workspace"), taskId); view(manifest.get("view"), schemaVersion);
        Files files = files(manifest.get("files"), schemaVersion == 2);
        boolean requiredLookupMissing = lookups(manifest.get("lookups"), files, schemaVersion == 2);
        coverage(coverage, scopeDigest, files, requiredLookupMissing, schemaVersion == 2);
        String canonicalCoverage = encode(coverage);
        same(encode(manifest.get("coverage")), canonicalCoverage);
        String canonicalManifest = encode(manifest);
        same(digest(canonicalManifest), manifestDigest);
        return new Validated(canonicalManifest, canonicalCoverage, manifestDigest);
    }

    /**
     * 公共捕获采用独立身份契约，共用文件、查找及覆盖校验，不改变 ROOT 清单格式。
     */
    static Validated validatePublic(dev.agentworkbench.publicsearch.QuerySubject subject, String queryId,
                                    SourceSnapshotCapture.Captured captured) {
        uuid(queryId); uuid(captured.captureId()); uuid(captured.snapshotId());
        if (subject.kind() != dev.agentworkbench.publicsearch.QuerySubject.Kind.PROJECT_USER
                && subject.kind() != dev.agentworkbench.publicsearch.QuerySubject.Kind.TASK_USER) throw invalid();
        same(subject.taskId(), captured.taskId()); same(subject.authorityDigest(), captured.authorityDigest());
        JsonNode manifest = parse(captured.manifestJson()), coverage = parse(captured.coverageJson());
        fields(manifest, "schemaVersion", "kind", "queryId", "captureId", "snapshotId", "actorKind", "projectId", "taskId",
            "subjectAuthorityDigest", "workspace", "workspaceIdentity", "scopeDigest", "view", "files", "lookups", "coverage");
        if (count(manifest, "schemaVersion") != 2) throw invalid();
        same(text(manifest, "kind"), "PUBLIC_TYPESCRIPT_CAPTURE_V1"); same(text(manifest, "queryId"), queryId);
        same(text(manifest, "captureId"), captured.captureId()); same(text(manifest, "snapshotId"), captured.snapshotId());
        same(text(manifest, "actorKind"), subject.kind().name()); same(text(manifest, "projectId"), subject.projectId());
        if (!manifest.get("taskId").isTextual() || !subject.taskId().equals(manifest.get("taskId").textValue())) throw invalid();
        same(text(manifest, "subjectAuthorityDigest"), subject.authorityDigest());
        String scope = subject.captureScope().digest(); same(text(manifest, "scopeDigest"), scope);
        JsonNode physical = manifest.get("workspaceIdentity"); fields(physical, "path", "fileKey", "nativeKey");
        same(text(physical, "path"), subject.sourcePath()); text(physical, "fileKey"); text(physical, "nativeKey");
        JsonNode workspace = manifest.get("workspace");
        if (subject.taskId().isEmpty()) {
            fields(workspace, "kind", "bindingId", "identityDigest"); same(text(workspace, "kind"), "REPOSITORY_BINDING");
            same(text(workspace, "bindingId"), subject.bindingId());
        } else {
            fields(workspace, "kind", "taskId", "identityDigest"); same(text(workspace, "kind"), "TASK_WORKSPACE");
            same(text(workspace, "taskId"), subject.taskId());
        }
        same(text(workspace, "identityDigest"), digest(encode(physical))); view(manifest.get("view"), 2);
        same(text(manifest.get("view"), "optionsDigest"), SourceAnalysisService.optionsDigest(MAPPER));
        same(text(manifest.get("view"), "libraryManifestDigest"), TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
        Files capturedFiles = files(manifest.get("files"), true);
        for (FileIdentity file : capturedFiles.byId().values()) if ("PROJECT".equals(file.namespace()) && !subject.permits(file.path())) throw invalid();
        boolean missing = lookups(manifest.get("lookups"), capturedFiles, true);
        coverage(coverage, scope, capturedFiles, missing, true);
        String canonicalCoverage = encode(coverage), canonicalManifest = encode(manifest);
        same(encode(manifest.get("coverage")), canonicalCoverage); same(digest(canonicalManifest), captured.manifestDigest());
        same(canonicalManifest, captured.manifestJson()); same(canonicalCoverage, captured.coverageJson());
        return new Validated(canonicalManifest, canonicalCoverage, captured.manifestDigest());
    }

    /**
     * v1 canonical JSON 按对象键的 UTF-16 顺序排序，数组保持原序，仅允许 long 整数。
     */
    static String canonicalJson(String json) { return encode(parse(json)); }

    static String digest(String canonicalJson) {
        if (canonicalJson == null) throw invalid();
        unicode(canonicalJson);
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonicalJson.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException("SHA-256 unavailable", exception); }
    }

    private static JsonNode parse(String json) {
        if (json == null || json.isBlank() || json.length() > MAX_JSON_BYTES) throw invalid();
        unicode(json);
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_JSON_BYTES) throw invalid();
        try {
            JsonNode node = MAPPER.readTree(json);
            if (node == null || !node.isObject()) throw invalid();
            canonicalValue(node);
            return node;
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw invalid(); }
    }

    private static String encode(JsonNode node) {
        try {
            String result = MAPPER.writeValueAsString(canonicalValue(node));
            if (result.getBytes(StandardCharsets.UTF_8).length > MAX_JSON_BYTES) throw invalid();
            return result;
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw invalid(); }
    }

    private static Object canonicalValue(JsonNode node) {
        if (node == null) throw invalid();
        if (node.isObject()) {
            Map<String, Object> result = new TreeMap<>();
            var iterator = node.fields();
            while (iterator.hasNext()) {
                var entry = iterator.next(); unicode(entry.getKey()); result.put(entry.getKey(), canonicalValue(entry.getValue()));
            }
            return result;
        }
        if (node.isArray()) {
            List<Object> result = new ArrayList<>();
            for (JsonNode item : node) result.add(canonicalValue(item));
            return result;
        }
        if (node.isTextual()) { unicode(node.textValue()); return node.textValue(); }
        if (node.isIntegralNumber() && node.canConvertToLong()) return node.longValue();
        if (node.isBoolean()) return node.booleanValue();
        if (node.isNull()) return null;
        throw invalid();
    }

    private static void workspace(JsonNode node, String taskId) {
        String kind = text(node, "kind");
        if ("REPOSITORY_BINDING".equals(kind)) {
            fields(node, "kind", "bindingId", "identityDigest"); identifier(text(node, "bindingId"));
        } else if ("TASK_WORKSPACE".equals(kind)) {
            fields(node, "kind", "selectionKind", "taskId", "identityDigest");
            enumeration(node, "selectionKind", Set.of("TASK_OWNED", "SELECTED")); same(text(node, "taskId"), taskId);
        } else throw invalid();
        sha256(text(node, "identityDigest"));
    }

    private static void view(JsonNode node, long schemaVersion) {
        fields(node, "protocolVersion", "engine", "engineVersion", "optionsDigest", "libraryManifestDigest");
        if (count(node, "protocolVersion") != schemaVersion) throw invalid();
        same(text(node, "engine"), "typescript"); same(text(node, "engineVersion"), "5.7.2");
        sha256(text(node, "optionsDigest")); sha256(text(node, "libraryManifestDigest"));
    }

    private static Files files(JsonNode values, boolean namespaced) {
        array(values); Map<String, FileIdentity> byId = new HashMap<>(), byPathRole = new HashMap<>(); Set<String> paths = new HashSet<>();
        int captured = 0, omitted = 0; long total = 0; boolean sourceOmitted = false;
        for (JsonNode node : values) {
            if (namespaced) fields(node, "sourceId", "path", "namespace", "role", "state", "reason", "byteLength", "contentSha256", "objectId");
            else fields(node, "sourceId", "path", "role", "state", "reason", "byteLength", "contentSha256", "objectId");
            String sourceId = text(node, "sourceId"); identifier(sourceId);
            String path = path(node, "path"), role = enumeration(node, "role", ROLES);
            String namespace = namespace(node, role, namespaced);
            String state = enumeration(node, "state", Set.of("CAPTURED", "OMITTED"));
            boolean included = "CAPTURED".equals(state);
            FileIdentity file = new FileIdentity(sourceId, path, namespace, role, included);
            if (byId.putIfAbsent(sourceId, file) != null || !paths.add(namespace + ":" + path.toLowerCase(Locale.ROOT))) throw invalid();
            byPathRole.put(pathRole(path, role, namespace), file);
            if (included) {
                nullValue(node, "reason");
                long size = count(node, "byteLength");
                if (size > MAX_FILE_BYTES || (total += size) > MAX_TOTAL_BYTES) throw invalid();
                String hash = text(node, "contentSha256"); sha256(hash); same(text(node, "objectId"), "sha256:" + hash); captured++;
            } else {
                enumeration(node, "reason", FILE_OMISSION_REASONS);
                nullValue(node, "byteLength"); nullValue(node, "contentSha256"); nullValue(node, "objectId");
                omitted++; sourceOmitted |= !"LIB".equals(role);
            }
        }
        return new Files(byId, byPathRole, captured, omitted, sourceOmitted);
    }

    /**
     * FOUND 引用已捕获文件，OMITTED 引用已记原因的遗漏文件；MISSING 仅用于清单中不存在的 path/role。
     */
    private static boolean lookups(JsonNode values, Files files, boolean namespaced) {
        array(values); Set<String> keys = new HashSet<>(); boolean missing = false;
        for (JsonNode node : values) {
            if (namespaced) fields(node, "path", "namespace", "role", "required", "status", "sourceId");
            else fields(node, "path", "role", "required", "status", "sourceId");
            String path = path(node, "path"), role = enumeration(node, "role", ROLES);
            String namespace = namespace(node, role, namespaced);
            String key = pathRole(path, role, namespace);
            if (!keys.add(key)) throw invalid();
            boolean required = flag(node, "required");
            String status = enumeration(node, "status", Set.of("FOUND", "MISSING", "OMITTED"));
            FileIdentity corresponding = files.byPathRole().get(key);
            if ("FOUND".equals(status)) {
                FileIdentity file = files.byId().get(text(node, "sourceId"));
                if (file == null || !file.captured() || !file.path().equals(path) || !file.namespace().equals(namespace) || !file.role().equals(role)) throw invalid();
            } else if ("OMITTED".equals(status)) {
                if (corresponding == null || corresponding.captured() || !corresponding.path().equals(path)) throw invalid();
                same(text(node, "sourceId"), corresponding.sourceId()); missing |= required;
            } else {
                if (corresponding != null) throw invalid();
                nullValue(node, "sourceId"); missing |= required;
            }
        }
        return missing;
    }

    private static String pathRole(String path, String role, String namespace) { return namespace + ":" + role + ":" + path.toLowerCase(Locale.ROOT); }

    /**
     * manifest v2 的标准库与项目分命名空间；coverage v1 的目录缺口始终指项目范围。
     */
    private static String namespace(JsonNode node, String role, boolean namespaced) {
        if (!namespaced) return "";
        String expected = "LIB".equals(role) ? "LIB" : "PROJECT";
        String actual = enumeration(node, "namespace", Set.of("PROJECT", "LIB"));
        same(actual, expected);
        if ("RESOLUTION_METADATA".equals(role) && !(text(node, "path").equals("package.json") || text(node, "path").endsWith("/package.json"))) throw invalid();
        return actual;
    }

    private static void coverage(JsonNode node, String scopeDigest, Files files, boolean requiredLookupMissing, boolean namespaced) {
        fields(node, "schemaVersion", "status", "universe", "scopeDigest", "candidateCount", "capturedCount", "omissionCount",
            "enumerationComplete", "sourceSetComplete", "dependencyClosureComplete", "gaps");
        version(node, "schemaVersion"); same(text(node, "universe"), "EFFECTIVE_AUTHORIZED_SCOPE"); same(text(node, "scopeDigest"), scopeDigest);
        String status = enumeration(node, "status", Set.of("COMPLETE", "PARTIAL"));
        boolean enumerationComplete = flag(node, "enumerationComplete"), sourceComplete = flag(node, "sourceSetComplete"), closureComplete = flag(node, "dependencyClosureComplete");
        JsonNode gaps = node.get("gaps"); array(gaps); boolean sourceGap = false, closureGap = false; Set<String> gapKeys = new HashSet<>();
        for (JsonNode gap : gaps) {
            fields(gap, "path", "reason", "impact"); String path = path(gap, "path"), reason = text(gap, "reason");
            if (!GAP_REASONS.contains(reason) && !(namespaced && "DEPENDENCY_CLOSURE_UNPROVEN".equals(reason))) throw invalid();
            String impact = enumeration(gap, "impact", Set.of("SOURCE_SET", "DEPENDENCY_CLOSURE", "BOTH"));
            if ("DEPENDENCY_CLOSURE_UNPROVEN".equals(reason) && !("capture-policy".equals(path) && "DEPENDENCY_CLOSURE".equals(impact))) throw invalid();
            if (!gapKeys.add(path.toLowerCase(Locale.ROOT) + ":" + reason + ":" + impact)) throw invalid();
            sourceGap |= !"DEPENDENCY_CLOSURE".equals(impact); closureGap |= !"SOURCE_SET".equals(impact);
        }
        if (count(node, "candidateCount") != files.byId().size() || count(node, "capturedCount") != files.capturedCount()
            || count(node, "omissionCount") != files.omittedCount() + gaps.size()) throw invalid();
        boolean sourceIncomplete = !enumerationComplete || files.sourceOmitted() || sourceGap;
        boolean closureIncomplete = !enumerationComplete || files.omittedCount() > 0 || requiredLookupMissing || closureGap;
        if ((sourceComplete && sourceIncomplete) || (closureComplete && closureIncomplete)) throw invalid();
        boolean complete = enumerationComplete && sourceComplete && closureComplete && files.omittedCount() == 0 && gaps.isEmpty() && !requiredLookupMissing;
        if ("COMPLETE".equals(status)) { if (!complete) throw invalid(); }
        else if (complete || !(sourceIncomplete || closureIncomplete)) throw invalid();
    }

    private static void fields(JsonNode node, String... names) {
        if (node == null || !node.isObject() || node.size() != names.length) throw invalid();
        for (String name : names) if (!node.has(name)) throw invalid();
    }

    private static void array(JsonNode node) { if (node == null || !node.isArray() || node.size() > MAX_FILES) throw invalid(); }

    private static String text(JsonNode node, String name) {
        if (node == null || !node.isObject()) throw invalid();
        JsonNode value = node.get(name); if (value == null || !value.isTextual()) throw invalid();
        return value.textValue();
    }

    private static String enumeration(JsonNode node, String name, Set<String> allowed) {
        String value = text(node, name); if (!allowed.contains(value)) throw invalid(); return value;
    }

    private static long count(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) throw invalid();
        return value.longValue();
    }

    private static boolean flag(JsonNode node, String name) {
        JsonNode value = node.get(name); if (value == null || !value.isBoolean()) throw invalid(); return value.booleanValue();
    }

    private static void nullValue(JsonNode node, String name) { JsonNode value = node.get(name); if (value == null || !value.isNull()) throw invalid(); }

    private static void version(JsonNode node, String name) { if (count(node, name) != 1) throw invalid(); }

    private static String path(JsonNode node, String name) {
        String value = text(node, name);
        if (value.isBlank() || value.length() > 1024 || value.indexOf(':') >= 0 || value.indexOf('\\') >= 0) throw invalid();
        for (int index = 0; index < value.length(); index++) if (Character.isISOControl(value.charAt(index))) throw invalid();
        for (String component : value.split("/", -1)) if (component.isBlank() || ".".equals(component) || "..".equals(component) || ".git".equalsIgnoreCase(component)) throw invalid();
        return value;
    }

    private static void uuid(String value) {
        try { if (value == null || !UUID.fromString(value).toString().equals(value)) throw invalid(); }
        catch (IllegalArgumentException exception) { throw invalid(); }
    }

    private static void identifier(String value) { if (value == null || !value.matches("[A-Za-z0-9._:-]{1,200}")) throw invalid(); }

    private static void sha256(String value) { if (value == null || !value.matches("[0-9a-f]{64}")) throw invalid(); }

    private static void same(String actual, String expected) { if (!actual.equals(expected)) throw invalid(); }

    private static void unicode(String value) {
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (Character.isHighSurrogate(current)) {
                if (++index >= value.length() || !Character.isLowSurrogate(value.charAt(index))) throw invalid();
            } else if (Character.isLowSurrogate(current)) throw invalid();
        }
    }

    private static ApiException invalid() { return new ApiException(400, "SOURCE v1 元数据契约无效或不一致"); }
}
