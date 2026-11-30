package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import static dev.agentworkbench.Json.*;

/**
 * 严格核对 v2 捕获投影与单次分析回执；摘要与 namespace 不替代 Registry 的宿主授权。
 */
final class TypeScriptAnalysisProtocolV2 {
    private static final int MIB = 1024 * 1024;
    private static final String PIN = TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256;
    private static final Set<String> COMMON = Set.of("schemaVersion", "requestId", "snapshotId", "analysisViewId", "generationId", "status", "semanticLevel", "emptyMeaning", "reasons", "resultCount", "groups");
    private static final Set<String> FAILURES = Set.of("INVALID_REQUEST", "UNAVAILABLE", "LIMIT_REACHED", "FAILED");
    private static final Set<String> SUCCESS_REASONS = Set.of("COMPILER_DIAGNOSTICS", "SOURCE_SET_INCOMPLETE", "DEPENDENCY_CLOSURE_INCOMPLETE", "CAPTURE_COVERAGE_PARTIAL", "INCOMPLETE_BINDING_SOURCE", "UNVERIFIED_BINDING_OMITTED", "QUERY_SOURCE_INCOMPLETE");
    private static final Set<String> GAP_REASONS = Set.of("DIRECTORY_UNREADABLE", "ENUMERATION_FAILED", "FILE_LIMIT", "BYTE_LIMIT", "UNSUPPORTED_FILE_TYPE", "EXCLUDED_SENSITIVE", "CHANGED_DURING_CAPTURE", "SYMLINK_OR_REPARSE", "SPECIAL_FILE", "UNSUPPORTED_ENCODING", "UNREADABLE", "PATH_COLLISION", "DEPENDENCY_CLOSURE_UNPROVEN");
    private final ObjectMapper mapper;

    TypeScriptAnalysisProtocolV2(ObjectMapper mapper) { this.mapper = mapper; }

    void validateInput(LanguageAnalysisSupervisor.CapturedRequest request) throws Exception { input(request); }

    /**
     * 只派生分析视图身份；调用方仍须从已登记对象构造投影并证明当前原宿主授权。
     */
    String analysisViewId(Map<String, Object> wire) throws Exception {
        JsonNode input = mapper.valueToTree(wire);
        number(input, "schemaVersion", 2, 2);
        Map<String, Source> sources = sources(input);
        capture(input.get("captureCoverage"), sources.size()); options(input.get("options"));
        return view(input, sources);
    }

    Map<String, Object> validate(byte[] stdout, int exitCode, LanguageAnalysisSupervisor.CapturedRequest request) throws Exception {
        Input captured = input(request);
        JsonNode response = parse(stdout, MIB);
        number(response, "schemaVersion", 2, 2);
        for (String key : List.of("requestId", "snapshotId", "analysisViewId", "generationId")) check(text(captured.json, key).equals(text(response, key)), "RESPONSE_IDENTITY_MISMATCH");
        String status = text(response, "status");
        List<String> reasons = reasons(response.get("reasons"));
        JsonNode groups = array(response, "groups");
        int count = number(response, "resultCount", 0, 500);
        if (FAILURES.contains(status)) {
            fields(response, COMMON);
            check(exitCode == 1 && "NONE".equals(text(response, "semanticLevel")) && "NOT_EVALUATED".equals(text(response, "emptyMeaning"))
                && count == 0 && groups.isEmpty() && reasons.size() == 1, "INVALID_FAILURE_SEMANTICS");
        } else {
            Set<String> allowed = new HashSet<>(COMMON); allowed.addAll(Set.of("engine", "operation", "coverage", "captureCoverage", "analyzerCoverage", "diagnostics")); fields(response, allowed);
            check(Set.of("OK", "PARTIAL").contains(status) && exitCode == 0, "STATUS_EXIT_MISMATCH");
            check("CONFIRMED_BINDING".equals(text(response, "semanticLevel")), "INVALID_SEMANTIC_LEVEL");
            check(("OK".equals(status)) == reasons.isEmpty() && SUCCESS_REASONS.containsAll(reasons), "INVALID_STATUS_REASONS");
            check((count > 0 ? "NOT_EMPTY" : "OK".equals(status) ? "NO_MATCH_IN_COMPLETE_DECLARED_SCOPE" : "UNKNOWN_COVERAGE").equals(text(response, "emptyMeaning")), "INVALID_EMPTY_MEANING");
            success(response, captured, groups, count, reasons);
        }
        return mapper.convertValue(response, new TypeReference<>() { });
    }

    private Input input(LanguageAnalysisSupervisor.CapturedRequest request) throws Exception {
        JsonNode input = parse(request.input(), 32 * MIB);
        Set<String> required = Set.of("schemaVersion", "requestId", "snapshotId", "analysisViewId", "generationId", "libraryManifestSha256", "files", "options", "query", "captureCoverage");
        optionalFields(input, required, Set.of("timeoutMs")); number(input, "schemaVersion", 2, 2);
        identifier(text(input, "requestId")); identifier(text(input, "generationId"));
        check(request.requestId().equals(text(input, "requestId")) && request.snapshotId().equals(text(input, "snapshotId")) && request.generationId().equals(text(input, "generationId")), "CAPTURE_IDENTITY_MISMATCH");
        check(text(input, "snapshotId").matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"), "INVALID_SNAPSHOT_ID");
        check(text(input, "analysisViewId").matches("sha256:[a-f0-9]{64}") && PIN.equals(text(input, "libraryManifestSha256")), "INVALID_ANALYSIS_VIEW_ID");
        Map<String, Source> sources = sources(input);
        capture(input.get("captureCoverage"), sources.size()); options(input.get("options")); query(input.get("query"), sources);
        if (input.has("timeoutMs")) number(input, "timeoutMs", 1, 30_000);
        check(view(input, sources).equals(text(input, "analysisViewId")), "ANALYSIS_VIEW_ID_MISMATCH");
        return new Input(input, sources);
    }

    private Map<String, Source> sources(JsonNode input) throws Exception {
        JsonNode files = array(input, "files"); check(files.size() <= 10_000, "CAPTURE_FILE_LIMIT");
        Map<String, Source> result = new HashMap<>(); Set<String> paths = new HashSet<>(); List<Map<String, Object>> libraries = new ArrayList<>(); long total = 0;
        for (JsonNode file : files) {
            fields(file, Set.of("sourceId", "namespace", "path", "kind", "version", "sha256", "content"));
            String id = text(file, "sourceId"), namespace = text(file, "namespace"), path = path(text(file, "path"), false), kind = text(file, "kind");
            identifier(id); String hash = hash(text(file, "sha256")), content = text(file, "content");
            check(("PROJECT".equals(namespace) && Set.of("SOURCE", "RESOLUTION_METADATA").contains(kind)) || ("LIB".equals(namespace) && "LIB".equals(kind)), "INVALID_NAMESPACE_ROLE");
            check("SOURCE".equals(kind) ? path.endsWith(".ts") || path.endsWith(".tsx") : "LIB".equals(kind) ? path.matches("lib\\.[a-z0-9.]+\\.d\\.ts") : path.equals("package.json") || path.endsWith("/package.json"), "UNSUPPORTED_SOURCE_PATH");
            check(("sha256:" + hash).equals(text(file, "version")), "CONTENT_VERSION_MISMATCH");
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8); total += bytes.length;
            check(bytes.length <= 2 * MIB && total <= 16L * MIB, "SOURCE_BYTE_LIMIT");
            check(hash.equals(digest(bytes)), "SOURCE_HASH_MISMATCH");
            if ("RESOLUTION_METADATA".equals(kind)) parse(bytes, 2 * MIB);
            Source source = new Source(id, namespace, path, kind, text(file, "version"), hash, content, bytes.length);
            check(result.putIfAbsent(id, source) == null && paths.add(namespace + ":" + path.toLowerCase(Locale.ROOT)), "DUPLICATE_SOURCE_OR_PATH");
            if ("LIB".equals(kind)) libraries.add(obj("path", path, "sha256", hash, "byteLength", bytes.length));
        }
        libraries.sort(Comparator.comparing(row -> (String) row.get("path")));
        check(libraries.size() == 95 && PIN.equals(digest(canonical(mapper.valueToTree(libraries)).getBytes(StandardCharsets.UTF_8))), "CAPTURE_LIBRARY_MISMATCH");
        return Map.copyOf(result);
    }

    private String view(JsonNode input, Map<String, Source> sources) throws Exception {
        List<Map<String, Object>> files = sources.values().stream().sorted(Comparator.comparing((Source source) -> source.namespace).thenComparing(source -> source.path))
            .map(source -> obj("sourceId", source.id, "namespace", source.namespace, "path", source.path, "role", source.kind,
                "contentVersion", source.version, "sha256", source.hash, "byteLength", source.bytes)).toList();
        Map<String, Object> identity = obj("schemaVersion", 2, "snapshotId", text(input, "snapshotId"), "libraryManifestSha256", text(input, "libraryManifestSha256"),
            "files", files, "options", input.get("options"), "captureCoverage", input.get("captureCoverage"));
        return "sha256:" + digest(canonical(mapper.valueToTree(identity)).getBytes(StandardCharsets.UTF_8));
    }

    private void capture(JsonNode coverage, int files) {
        fields(coverage, Set.of("schemaVersion", "status", "universe", "scopeDigest", "candidateCount", "capturedCount", "omissionCount", "enumerationComplete", "sourceSetComplete", "dependencyClosureComplete", "gaps"));
        number(coverage, "schemaVersion", 1, 1); hash(text(coverage, "scopeDigest"));
        check("EFFECTIVE_AUTHORIZED_SCOPE".equals(text(coverage, "universe")), "INVALID_CAPTURE_COVERAGE");
        int candidates = number(coverage, "candidateCount", files, 10_000), captured = number(coverage, "capturedCount", files, files);
        JsonNode gaps = array(coverage, "gaps"); check(gaps.size() <= 10_000 && number(coverage, "omissionCount", 0, 20_000) == candidates - captured + gaps.size(), "INVALID_CAPTURE_COVERAGE");
        boolean sourceGap = false, closureGap = false; Set<String> seen = new HashSet<>();
        for (JsonNode gap : gaps) {
            fields(gap, Set.of("path", "reason", "impact")); String at = path(text(gap, "path"), false), reason = text(gap, "reason"), impact = text(gap, "impact");
            check(GAP_REASONS.contains(reason) && Set.of("SOURCE_SET", "DEPENDENCY_CLOSURE", "BOTH").contains(impact), "INVALID_CAPTURE_GAP");
            check(!"DEPENDENCY_CLOSURE_UNPROVEN".equals(reason) || "capture-policy".equals(at) && "DEPENDENCY_CLOSURE".equals(impact), "INVALID_CAPTURE_GAP");
            check(seen.add(at.toLowerCase(Locale.ROOT) + ":" + reason + ":" + impact), "DUPLICATE_CAPTURE_GAP");
            sourceGap |= !"DEPENDENCY_CLOSURE".equals(impact); closureGap |= !"SOURCE_SET".equals(impact);
        }
        boolean enumeration = bool(coverage, "enumerationComplete"), source = bool(coverage, "sourceSetComplete"), closure = bool(coverage, "dependencyClosureComplete");
        check(!(!enumeration && (source || closure)) && !(sourceGap && source) && !((closureGap || candidates != captured) && closure), "INVALID_CAPTURE_COVERAGE");
        boolean complete = enumeration && source && closure && candidates == captured && gaps.isEmpty();
        check(Set.of("COMPLETE", "PARTIAL").contains(text(coverage, "status")) && "COMPLETE".equals(text(coverage, "status")) == complete, "INVALID_CAPTURE_COVERAGE");
    }

    private void options(JsonNode options) {
        optionalFields(options, Set.of("target", "module", "moduleResolution", "jsx", "strict"), Set.of("esModuleInterop", "allowSyntheticDefaultImports", "baseUrl", "paths", "lib", "jsxImportSource"));
        check(Set.of("ES2020", "ES2022", "ESNext").contains(text(options, "target")) && Set.of("ESNext", "CommonJS", "NodeNext").contains(text(options, "module"))
            && Set.of("Bundler", "Node10", "NodeNext").contains(text(options, "moduleResolution")) && Set.of("Preserve", "React", "ReactJSX", "ReactJSXDev", "ReactNative").contains(text(options, "jsx")), "UNSUPPORTED_COMPILER_OPTION");
        for (String key : List.of("strict", "esModuleInterop", "allowSyntheticDefaultImports")) if (options.has(key)) bool(options, key);
        if (options.has("baseUrl") && !".".equals(text(options, "baseUrl"))) relative(text(options, "baseUrl"), false);
        if (options.has("jsxImportSource")) relative(text(options, "jsxImportSource"), false);
        if (options.has("lib")) { JsonNode libraries = array(options, "lib"); check(libraries.size() <= 128, "INVALID_LIBRARY_OPTIONS"); for (JsonNode library : libraries) check(library.isTextual() && library.textValue().matches("lib\\.[a-z0-9.]+\\.d\\.ts"), "INVALID_LIBRARY_OPTIONS"); }
        if (options.has("paths")) {
            JsonNode paths = options.get("paths"); check(paths.isObject() && paths.size() <= 100 && options.has("baseUrl"), "INVALID_PATH_MAPPINGS");
            paths.fields().forEachRemaining(entry -> { relative(entry.getKey(), true); JsonNode targets = entry.getValue(); check(targets.isArray() && !targets.isEmpty() && targets.size() <= 10, "INVALID_PATH_MAPPINGS"); for (JsonNode target : targets) { check(target.isTextual(), "INVALID_PATH_MAPPINGS"); relative(target.textValue(), true); } });
        }
    }

    private void query(JsonNode query, Map<String, Source> sources) {
        String operation = text(query, "operation"); number(query, "limit", 1, 500);
        if ("symbols".equals(operation)) { fields(query, Set.of("operation", "limit", "name")); String name = text(query, "name"); check(!name.isEmpty() && name.length() <= 256, "INVALID_SYMBOL_QUERY"); }
        else {
            check(Set.of("definition", "references").contains(operation), "UNSUPPORTED_OPERATION");
            Set<String> names = new HashSet<>(Set.of("operation", "limit", "path", "position")); if ("references".equals(operation)) { names.add("includeDeclaration"); bool(query, "includeDeclaration"); } fields(query, names);
            String path = path(text(query, "path"), false); Source source = sources.values().stream().filter(file -> "PROJECT".equals(file.namespace) && "SOURCE".equals(file.kind) && path.equals(file.path)).findFirst().orElse(null);
            check(source != null, "POSITION_SOURCE_NOT_CAPTURED"); source.offset(query.get("position"));
        }
    }

    private void success(JsonNode response, Input captured, JsonNode groups, int count, List<String> reasons) throws Exception {
        JsonNode input = captured.json, query = input.get("query"), engine = response.get("engine"); Map<String, Source> sources = captured.sources;
        fields(engine, Set.of("name", "version", "sha256", "libraryManifestSha256", "effectiveOptionsSha256"));
        check("typescript".equals(text(engine, "name")) && TypeScriptAnalysisLauncher.TYPESCRIPT_VERSION.equals(text(engine, "version")) && TypeScriptAnalysisLauncher.COMPILER_SHA256.equals(text(engine, "sha256")) && PIN.equals(text(engine, "libraryManifestSha256")), "ENGINE_IDENTITY_MISMATCH");
        check(digest(canonical(input.get("options")).getBytes(StandardCharsets.UTF_8)).equals(text(engine, "effectiveOptionsSha256")), "OPTIONS_IDENTITY_MISMATCH");
        String operation = text(query, "operation"); check(operation.equals(text(response, "operation")), "OPERATION_MISMATCH"); int limit = number(query, "limit", 1, 500);
        check(count <= limit && groups.size() <= limit, "RESULT_LIMIT_MISMATCH");
        check(input.get("captureCoverage").equals(response.get("captureCoverage")), "CAPTURE_COVERAGE_CHANGED");
        Diagnostics diagnostics = diagnostics(response.get("diagnostics"), sources);
        Set<String> complete = analyzer(response.get("analyzerCoverage"), sources, diagnostics);
        JsonNode capture = input.get("captureCoverage"), merged = response.get("coverage");
        boolean sourceScope = bool(capture, "enumerationComplete") && bool(capture, "sourceSetComplete"), closureScope = bool(capture, "enumerationComplete") && bool(capture, "dependencyClosureComplete");
        requiredReason(reasons, "CAPTURE_COVERAGE_PARTIAL", !"COMPLETE".equals(text(capture, "status")));
        requiredReason(reasons, "SOURCE_SET_INCOMPLETE", !sourceScope); requiredReason(reasons, "DEPENDENCY_CLOSURE_INCOMPLETE", !closureScope); requiredReason(reasons, "COMPILER_DIAGNOSTICS", diagnostics.globalError || !diagnostics.failed.isEmpty());
        if (!"symbols".equals(operation)) { String path = text(query, "path"); Source source = sources.values().stream().filter(file -> "PROJECT".equals(file.namespace) && path.equals(file.path)).findFirst().orElseThrow(); requiredReason(reasons, "QUERY_SOURCE_INCOMPLETE", !complete.contains(source.id)); }
        else check(!reasons.contains("QUERY_SOURCE_INCOMPLETE"), "INVALID_STATUS_REASONS");
        fields(merged, Set.of("status", "sourceSetComplete", "dependencyClosureComplete", "reasons"));
        check(reasons.equals(reasons(merged.get("reasons"))) && (reasons.isEmpty() ? "COMPLETE" : "PARTIAL").equals(text(merged, "status")), "MERGED_COVERAGE_MISMATCH");
        long sourceCount = sources.values().stream().filter(source -> "SOURCE".equals(source.kind)).count();
        check(bool(merged, "sourceSetComplete") == (sourceScope && complete.size() == sourceCount && !diagnostics.globalError)
            && bool(merged, "dependencyClosureComplete") == (closureScope && !diagnostics.globalError && diagnostics.failed.isEmpty() && reasons.isEmpty()), "MERGED_COVERAGE_MISMATCH");
        check(!reasons.isEmpty() || complete.size() == sourceCount, "INCOMPLETE_COVERAGE_REPORTED_OK");
        Set<String> groupIds = new HashSet<>(), visibleLibraries = new HashSet<>(diagnostics.libraries); int actual = 0;
        for (JsonNode group : groups) {
            fields(group, Set.of("groupId", "symbolId", "definition", "references")); String groupId = text(group, "groupId"); check(groupId.matches("tsg:[a-f0-9]{64}") && groupIds.add(groupId), "INVALID_GROUP_IDENTITY");
            JsonNode definition = group.get("definition"); Set<String> fields = new HashSet<>(Set.of("name", "kind", "containerName", "containerKind", "location"));
            if ("symbols".equals(operation)) { fields.addAll(Set.of("matchKind", "isCaseSensitive")); text(definition, "matchKind"); bool(definition, "isCaseSensitive"); } fields(definition, fields); text(definition, "name"); text(definition, "containerKind");
            JsonNode at = definition.get("location"); location(at, sources, complete, "symbols".equals(operation), visibleLibraries);
            Map<String, Object> identity = obj("generationId", text(input, "generationId"), "snapshotId", text(input, "snapshotId"), "analysisViewId", text(input, "analysisViewId"),
                "sourceId", text(at, "sourceId"), "sha256", text(at, "sha256"), "start", number(at, "start", 0, 2 * MIB), "length", number(at, "length", 1, 2 * MIB), "kind", text(definition, "kind"), "containerName", text(definition, "containerName"));
            check(("ts:" + digest(canonical(mapper.valueToTree(identity)).getBytes(StandardCharsets.UTF_8))).equals(text(group, "symbolId")), "SYMBOL_IDENTITY_MISMATCH");
            JsonNode references = array(group, "references"); check("references".equals(operation) || references.isEmpty(), "UNEXPECTED_REFERENCES"); Set<String> seen = new HashSet<>();
            for (JsonNode reference : references) {
                fields(reference, Set.of("location", "role", "isWriteAccess", "isInString", "engineIsDefinition")); JsonNode place = reference.get("location"); location(place, sources, complete, false, visibleLibraries);
                String role = text(reference, "role"); check(Set.of("REFERENCE", "DEFINITION").contains(role) && (bool(query, "includeDeclaration") || !"DEFINITION".equals(role)), "INVALID_REFERENCE_ROLE"); bool(reference, "isWriteAccess"); bool(reference, "isInString");
                check(reference.get("engineIsDefinition").isNull() || reference.get("engineIsDefinition").isBoolean(), "INVALID_REFERENCE_FLAG");
                check(seen.add(text(place, "sourceId") + ":" + place.get("start") + ":" + place.get("length") + ":" + role), "DUPLICATE_REFERENCE"); check(++actual <= limit, "RESULT_LIMIT_MISMATCH");
            }
            if (!"references".equals(operation)) actual++;
        }
        check(actual == count, "RESULT_COUNT_MISMATCH");
        check(number(response.get("analyzerCoverage"), "loadedLibraryCount", 0, 95) >= visibleLibraries.size(), "LOADED_LIBRARY_COVERAGE_MISMATCH");
    }

    private Set<String> analyzer(JsonNode coverage, Map<String, Source> sources, Diagnostics diagnostics) {
        fields(coverage, Set.of("sourceCount", "completeSourceCount", "files", "loadedLibraryCount", "capturedLibraryCount", "diagnosticLimitReached", "capturedResolutionMetadataCount"));
        int count = (int) sources.values().stream().filter(source -> "SOURCE".equals(source.kind)).count(), metadata = (int) sources.values().stream().filter(source -> "RESOLUTION_METADATA".equals(source.kind)).count();
        check(number(coverage, "sourceCount", 0, 10_000) == count && number(coverage, "capturedResolutionMetadataCount", 0, 10_000) == metadata && number(coverage, "capturedLibraryCount", 95, 95) == 95 && !bool(coverage, "diagnosticLimitReached"), "COVERAGE_COUNT_MISMATCH");
        number(coverage, "loadedLibraryCount", 0, 95); JsonNode files = array(coverage, "files"); check(files.size() == count, "COVERAGE_FILE_MISMATCH"); Set<String> seen = new HashSet<>(), complete = new HashSet<>();
        for (JsonNode file : files) {
            fields(file, Set.of("sourceId", "path", "namespace", "sha256", "version", "byteLength", "state", "reasons")); Source source = sources.get(text(file, "sourceId"));
            check(source != null && "SOURCE".equals(source.kind) && seen.add(source.id) && source.namespace.equals(text(file, "namespace")) && source.path.equals(text(file, "path")) && source.hash.equals(text(file, "sha256")) && source.version.equals(text(file, "version")) && source.bytes == number(file, "byteLength", 0, 2 * MIB), "COVERAGE_SOURCE_MISMATCH");
            List<String> reasons = reasons(file.get("reasons")); String state = text(file, "state"); check(Set.of("COMPLETE", "FAILED").contains(state), "INVALID_COVERAGE_STATE");
            if ("COMPLETE".equals(state)) { check(reasons.isEmpty() && !diagnostics.globalError && !diagnostics.failed.contains(source.id), "INVALID_COVERAGE_STATE"); complete.add(source.id); }
            else check(reasons.size() == 1 && ("SOURCE_NOT_ANALYZED".equals(reasons.getFirst()) || "COMPILER_DIAGNOSTICS".equals(reasons.getFirst()) && (diagnostics.globalError || diagnostics.failed.contains(source.id))), "INVALID_COVERAGE_STATE");
        }
        check(number(coverage, "completeSourceCount", 0, count) == complete.size(), "COVERAGE_COUNT_MISMATCH"); return complete;
    }

    private Diagnostics diagnostics(JsonNode rows, Map<String, Source> sources) throws Exception {
        check(rows != null && rows.isArray() && rows.size() <= 256, "DIAGNOSTIC_LIMIT"); Set<String> failed = new HashSet<>(), seen = new HashSet<>(), libraries = new HashSet<>(); boolean global = false;
        for (JsonNode row : rows) {
            fields(row, Set.of("code", "category", "sourceId", "path", "kind", "namespace", "range", "message")); number(row, "code", 0, Integer.MAX_VALUE); String category = text(row, "category"); check(Set.of("Warning", "Error", "Suggestion", "Message").contains(category) && text(row, "message").length() <= 2048, "INVALID_DIAGNOSTIC");
            check(seen.add(canonical(row)), "DUPLICATE_DIAGNOSTIC");
            if (row.get("sourceId").isNull()) { for (String key : List.of("path", "kind", "namespace", "range")) check(row.get(key).isNull(), "DIAGNOSTIC_SOURCE_MISMATCH"); if ("Error".equals(category)) global = true; }
            else {
                Source source = sources.get(text(row, "sourceId")); check(source != null && !"RESOLUTION_METADATA".equals(source.kind) && source.path.equals(text(row, "path")) && source.kind.equals(text(row, "kind")) && source.namespace.equals(text(row, "namespace")), "DIAGNOSTIC_SOURCE_MISMATCH");
                if (!row.get("range").isNull()) { fields(row.get("range"), Set.of("start", "end")); int start = source.offset(row.get("range").get("start")), end = source.offset(row.get("range").get("end")); check(end >= start, "LOCATION_RANGE_MISMATCH"); }
                if ("Error".equals(category)) failed.add(source.id);
                if ("LIB".equals(source.kind)) libraries.add(source.id);
            }
        }
        return new Diagnostics(Set.copyOf(failed), global, Set.copyOf(libraries));
    }

    private void location(JsonNode location, Map<String, Source> sources, Set<String> complete, boolean sourceOnly, Set<String> visibleLibraries) {
        fields(location, Set.of("sourceId", "path", "kind", "namespace", "sha256", "version", "range", "start", "length")); Source source = sources.get(text(location, "sourceId"));
        check(source != null && !"RESOLUTION_METADATA".equals(source.kind) && (!sourceOnly || "SOURCE".equals(source.kind)) && source.path.equals(text(location, "path")) && source.namespace.equals(text(location, "namespace")) && source.kind.equals(text(location, "kind")) && source.hash.equals(text(location, "sha256")) && source.version.equals(text(location, "version")) && (!"SOURCE".equals(source.kind) || complete.contains(source.id)), "LOCATION_SOURCE_MISMATCH");
        int start = number(location, "start", 0, source.content.length()), length = number(location, "length", 1, source.content.length()); check((long) start + length <= source.content.length(), "LOCATION_RANGE_MISMATCH"); JsonNode range = location.get("range"); fields(range, Set.of("start", "end"));
        check(source.offset(range.get("start")) == start && source.offset(range.get("end")) == start + length, "LOCATION_RANGE_MISMATCH");
        if ("LIB".equals(source.kind)) visibleLibraries.add(source.id);
    }

    private record Input(JsonNode json, Map<String, Source> sources) { }
    private record Diagnostics(Set<String> failed, boolean globalError, Set<String> libraries) { }

    private static final class Source {
        final String id, namespace, path, kind, version, hash, content; final int bytes; final List<Integer> starts = new ArrayList<>(), ends = new ArrayList<>();
        Source(String id, String namespace, String path, String kind, String version, String hash, String content, int bytes) {
            this.id = id; this.namespace = namespace; this.path = path; this.kind = kind; this.version = version; this.hash = hash; this.content = content; this.bytes = bytes; starts.add(0);
            for (int i = 0; i < content.length(); i++) if ("\r\n\u2028\u2029".indexOf(content.charAt(i)) >= 0) { ends.add(i); if (content.charAt(i) == '\r' && i + 1 < content.length() && content.charAt(i + 1) == '\n') i++; starts.add(i + 1); } ends.add(content.length());
        }
        int offset(JsonNode position) { fields(position, Set.of("line", "character")); int line = number(position, "line", 0, starts.size() - 1), at = starts.get(line) + number(position, "character", 0, ends.get(line) - starts.get(line)); check(!(at > 0 && at < content.length() && Character.isHighSurrogate(content.charAt(at - 1)) && Character.isLowSurrogate(content.charAt(at))), "LOCATION_SPLITS_SURROGATE"); return at; }
    }

    private JsonNode parse(byte[] bytes, int max) throws Exception { check(bytes != null && bytes.length > 0 && bytes.length <= max, "JSON_BYTE_LIMIT"); String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString(); JsonNode value = mapper.readTree(text); check(value != null && value.isObject(), "JSON_OBJECT_REQUIRED"); tree(value, 0); return value; }

    /**
     * 对齐固定 worker 的 JSON 值约束，metadata 字符串内部也不能藏非法 Unicode、数值或过深树。
     */
    private static void tree(JsonNode node, int depth) {
        check(depth <= 32, "JSON_DEPTH_EXCEEDED");
        if (node.isObject()) node.fields().forEachRemaining(entry -> { unicode(entry.getKey()); tree(entry.getValue(), depth + 1); });
        else if (node.isArray()) for (JsonNode child : node) tree(child, depth + 1);
        else if (node.isTextual()) unicode(node.textValue());
        else if (node.isNumber()) { double value = node.doubleValue(); check(Double.isFinite(value) && Math.rint(value) == value && Math.abs(value) <= 9_007_199_254_740_991D, "UNSAFE_JSON_NUMBER"); }
        else check(node.isNull() || node.isBoolean(), "INVALID_JSON_VALUE");
    }
    private String canonical(JsonNode node) throws Exception {
        check(node != null, "INVALID_CANONICAL_VALUE");
        if (node.isObject()) { Map<String, JsonNode> fields = new TreeMap<>(); node.fields().forEachRemaining(entry -> fields.put(entry.getKey(), entry.getValue())); List<String> values = new ArrayList<>(); for (var entry : fields.entrySet()) { unicode(entry.getKey()); values.add(mapper.writeValueAsString(entry.getKey()) + ":" + canonical(entry.getValue())); } return "{" + String.join(",", values) + "}"; }
        if (node.isArray()) { List<String> values = new ArrayList<>(); for (JsonNode value : node) values.add(canonical(value)); return "[" + String.join(",", values) + "]"; }
        if (node.isTextual()) { unicode(node.textValue()); return mapper.writeValueAsString(node.textValue()); }
        check(node.isNull() || node.isBoolean() || node.isIntegralNumber() && node.canConvertToLong() && Math.abs(node.longValue()) <= 9_007_199_254_740_991L && node.longValue() != Long.MIN_VALUE, "UNSAFE_CANONICAL_NUMBER"); return node.toString();
    }
    private static void requiredReason(List<String> reasons, String reason, boolean present) { check(reasons.contains(reason) == present, "COVERAGE_REASON_MISMATCH"); }
    private static List<String> reasons(JsonNode node) { check(node != null && node.isArray() && node.size() <= 256, "INVALID_REASONS"); List<String> result = new ArrayList<>(); String previous = ""; for (JsonNode value : node) { check(value.isTextual() && value.textValue().matches("[A-Z][A-Z0-9_]{0,127}") && previous.compareTo(value.textValue()) < 0, "INVALID_REASONS"); previous = value.textValue(); result.add(previous); } return result; }
    private static void optionalFields(JsonNode node, Set<String> required, Set<String> optional) { check(node != null && node.isObject(), "OBJECT_REQUIRED"); for (String name : required) check(node.has(name), "UNKNOWN_OR_MISSING_FIELD"); node.fieldNames().forEachRemaining(name -> check(required.contains(name) || optional.contains(name), "UNKNOWN_OR_MISSING_FIELD")); }
    private static void fields(JsonNode node, Set<String> names) { optionalFields(node, names, Set.of()); }
    private static JsonNode array(JsonNode node, String key) { JsonNode value = node == null ? null : node.get(key); check(value != null && value.isArray(), "ARRAY_REQUIRED"); return value; }
    private static String text(JsonNode node, String key) { JsonNode value = node == null ? null : node.get(key); check(value != null && value.isTextual(), "STRING_REQUIRED"); unicode(value.textValue()); return value.textValue(); }
    private static int number(JsonNode node, String key, int min, int max) { JsonNode value = node == null ? null : node.get(key); check(value != null && value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= min && value.intValue() <= max, "INTEGER_OUT_OF_RANGE"); return value.intValue(); }
    private static boolean bool(JsonNode node, String key) { JsonNode value = node == null ? null : node.get(key); check(value != null && value.isBoolean(), "BOOLEAN_REQUIRED"); return value.booleanValue(); }
    private static String hash(String value) { check(value.matches("[a-f0-9]{64}"), "INVALID_HASH"); return value; }
    private static void identifier(String value) { check(value.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}"), "INVALID_ID"); }
    private static String relative(String value, boolean star) { unicode(value); check(!value.isEmpty() && value.length() <= 1024 && !value.startsWith("/") && !value.endsWith("/") && !value.contains("\\") && !value.contains(":") && value.chars().noneMatch(c -> c < 32 || c == 127 || "?<>|\"#".indexOf(c) >= 0) && (star ? value.chars().filter(c -> c == '*').count() <= 1 : !value.contains("*")), "INVALID_PATH"); for (String part : value.split("/", -1)) check(!part.isEmpty() && !part.equals(".") && !part.equals(".."), "INVALID_PATH"); return value; }
    private static String path(String value, boolean star) { relative(value, star); for (String part : value.split("/", -1)) check(!part.equalsIgnoreCase(".git") && !part.matches("[\\x09-\\x0d\\x20\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff]*"), "INVALID_PATH"); return value; }
    private static void unicode(String value) { for (int i = 0; i < value.length(); i++) { char unit = value.charAt(i); if (Character.isHighSurrogate(unit)) check(++i < value.length() && Character.isLowSurrogate(value.charAt(i)), "INVALID_UNICODE"); else check(!Character.isLowSurrogate(unit), "INVALID_UNICODE"); } }
    private static String digest(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    private static void check(boolean condition, String reason) { if (!condition) throw new IllegalArgumentException("TYPESCRIPT_RESPONSE_REJECTED: " + reason); }
}
