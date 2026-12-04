package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
import dev.agentworkbench.runtime.SourceCaptureFiles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import static dev.agentworkbench.Json.*;
import static dev.agentworkbench.RetrievalLedger.digest;
import static dev.agentworkbench.RetrievalLedger.json;

/**
 * 符号选材核对整份已捕获 Program 输入；原观察不提升为完整依赖闭包或新模型判断。
 */
final class SymbolSelectionView {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String queryId;
    private final String proofJson;
    private final List<Map<String, Object>> candidates;
    private final Map<String, Map<String, Object>> projectFiles;
    private final Map<String, Object> workspaceIdentity;

    private SymbolSelectionView(String queryId, String proofJson, List<Map<String, Object>> candidates, Map<String, Map<String, Object>> projectFiles,
                                Map<String, Object> workspaceIdentity) {
        this.queryId = queryId; this.proofJson = proofJson; this.candidates = List.copyOf(candidates); this.projectFiles = Map.copyOf(projectFiles);
        this.workspaceIdentity = Map.copyOf(workspaceIdentity);
    }

    static boolean isSymbol(Map<String, Object> row) { return QueryCondition.TYPESCRIPT_SYMBOL_V1.equals(row.get("queryKind")); }

    static SymbolSelectionView load(ExecutionStore store, QuerySubject project, String queryId, List<Map<String, Object>> candidates) {
        Map<String, Object> record = store.find("publicSymbolAnalysis", queryId);
        if (record == null || !queryId.equals(record.get("id")) || !project.projectId().equals(record.get("projectId")) || !str(record, "taskId").isBlank()
                || !project.asMap().equals(map(record, "subject")) || !project.authorityDigest().equals(record.get("authorityDigest"))) throw stale();
        Map<String, Object> proof = new LinkedHashMap<>(record); proof.remove("proofDigest");
        if (!digest(json(proof)).equals(record.get("proofDigest"))) throw stale();
        if (bool(record, "resultProofRequired", false)) PublicSymbolResultProof.require(store, store.retrievalQuery(queryId), record);
        else if (num(record, "schemaVersion", -1) != 1 || map(map(store.retrievalQuery(queryId), "result"), "navigation").containsKey("proofVersion")) throw stale();
        try {
            var condition = QueryCondition.fromMap(map(record, "condition"));
            if (!QueryCondition.TYPESCRIPT_SYMBOL_V1.equals(condition.kind()) || !condition.digest().equals(record.get("conditionDigest"))) throw stale();
            Map<String, Object> manifest = object(str(record, "manifestJson")), coverage = object(str(record, "coverageJson"));
            var captured = new SourceSnapshotCapture.Captured(str(record, "captureId"), str(record, "snapshotId"), "", project.authorityDigest(),
                str(record, "manifestJson"), str(record, "coverageJson"), str(record, "manifestDigest"), List.of());
            SourceSnapshotMetadata.validatePublic(project, queryId, captured);
            Map<String, Object> descriptor = object(str(record, "descriptorJson"));
            if (!str(record, "descriptorJson").equals(SourceSnapshotMetadata.canonicalJson(str(record, "descriptorJson")))
                    || !("sha256:" + digest(str(record, "descriptorJson"))).equals(record.get("analysisViewId"))) throw stale();
            Map<String, Object> wireQuery = obj("operation", "symbols", "name", condition.query(), "limit", condition.limit());
            if (!json(wireQuery).equals(json(record.get("wireQuery"))) || !digest(json(wireQuery)).equals(record.get("queryDigest"))) throw stale();
            List<Map<String, Object>> identities = objects(manifest.get("files")).stream().filter(file -> "CAPTURED".equals(file.get("state")))
                .sorted(Comparator.comparing((Map<String, Object> file) -> str(file, "namespace")).thenComparing(file -> str(file, "path")))
                .map(file -> obj("sourceId", file.get("sourceId"), "namespace", file.get("namespace"), "path", file.get("path"), "role", file.get("role"),
                    "contentVersion", "sha256:" + file.get("contentSha256"), "sha256", file.get("contentSha256"), "byteLength", file.get("byteLength"))).toList();
            Map<String, Object> expectedDescriptor = obj("schemaVersion", 2, "snapshotId", record.get("snapshotId"), "libraryManifestSha256", TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256,
                "files", identities, "options", SourceAnalysisService.defaultOptions(), "captureCoverage", coverage);
            if (!json(expectedDescriptor).equals(json(descriptor))) throw stale();
            Map<String, Map<String, Object>> files = new LinkedHashMap<>();
            for (var file : objects(manifest.get("files"))) if ("PROJECT".equals(file.get("namespace")) && "CAPTURED".equals(file.get("state"))) {
                if (!Set.of("SOURCE", "RESOLUTION_METADATA").contains(str(file, "role")) || files.put(str(file, "path"), file) != null) throw stale();
            }
            for (var candidate : candidates) {
                Map<String, Object> attribution = map(candidate, "attribution"), location = map(candidate, "location");
                String symbolId = str(location, "symbolId"), path = str(location, "relativePath"); Map<String, Object> file = files.get(path);
                if (!isSymbol(candidate) || !"PROJECT_FILES".equals(candidate.get("sourceKind")) || file == null || !"SOURCE".equals(file.get("role"))
                        || !queryId.equals(candidate.get("queryId")) || !record.get("conditionDigest").equals(candidate.get("conditionDigest"))
                        || !record.get("snapshotId").equals(candidate.get("snapshotId")) || !record.get("manifestDigest").equals(candidate.get("sourceView"))
                        || !file.get("contentSha256").equals(candidate.get("contentDigest")) || !file.get("contentSha256").equals(candidate.get("contentVersion"))
                        || !file.get("sourceId").equals(location.get("sourceId")) || !symbolId.matches("ts:[0-9a-f]{64}") || !str(location, "groupId").matches("tsg:[0-9a-f]{64}")
                        || !digest(queryId + "\n" + record.get("analysisViewId") + "\n" + symbolId).equals(candidate.get("id"))
                        || !project.projectId().equals(attribution.get("projectId")) || !"PROJECT_FILES".equals(attribution.get("sourceKind"))
                        || !QueryCondition.TYPESCRIPT_SYMBOL_V1.equals(attribution.get("queryKind")) || !record.get("analysisViewId").equals(attribution.get("analysisViewId"))
                        || !record.get("queryDigest").equals(attribution.get("queryDigest")) || !"CONFIRMED_BINDING".equals(attribution.get("semanticLevel"))
                        || str(attribution, "symbolName").isBlank() || str(attribution, "symbolKind").isBlank()) throw stale();
                String generationId = str(attribution, "generationId");
                if (!generationId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                        || !(attribution.get("containerName") instanceof String)) throw stale();
                var identity = obj("generationId", generationId, "snapshotId", record.get("snapshotId"), "analysisViewId", record.get("analysisViewId"),
                    "sourceId", file.get("sourceId"), "sha256", file.get("contentSha256"), "start", integer(location.get("start")),
                    "length", integer(location.get("length")), "kind", attribution.get("symbolKind"), "containerName", attribution.get("containerName"));
                if (!("ts:" + digest(json(identity))).equals(symbolId)) throw stale();
            }
            return new SymbolSelectionView(queryId, json(record), candidates, files, map(manifest, "workspaceIdentity"));
        } catch (ApiException failure) { throw failure; }
        catch (Exception failure) { throw stale(); }
    }

    void requireScope(Predicate<String> permits) {
        for (String path : projectFiles.keySet()) if (!permits.test(path)) throw new ApiException(403, "符号分析视图的必要输入不在任务 read/search 范围内");
    }

    void requireOriginal(ExecutionStore store) {
        Map<String, Object> current = store.find("publicSymbolAnalysis", queryId);
        if (current == null || !proofJson.equals(json(current))) throw stale();
        if (bool(current, "resultProofRequired", false)) PublicSymbolResultProof.require(store, store.retrievalQuery(queryId), current);
    }

    void verifyFiles(QuerySubject subject, TextSnapshotCapture capture) {
        requirePhysical(subject);
        Set<String> paths = projectFiles.keySet();
        var exact = new TextSnapshotCapture.Scope() {
            @Override public boolean permits(String path) { return paths.contains(path) && subject.captureScope().permits(path); }
            @Override public boolean mayDescend(String directory) { return subject.mayDescend(directory) && (directory.isEmpty() || paths.stream().anyMatch(path -> path.startsWith(directory + "/"))); }
            @Override public String digest() { return RetrievalLedger.digest(json(paths.stream().sorted().toList())); }
        };
        TextSnapshotCapture.Snapshot current;
        try { current = capture.capture(Path.of(subject.sourcePath()), exact); }
        catch (RuntimeException failure) { throw stale(); }
        requirePhysical(subject);
        if (!"PREPARED".equals(current.status()) || current.capturedEntries().size() != projectFiles.size()) throw stale();
        Map<String, TextSnapshotCapture.Entry> files = new HashMap<>();
        for (var entry : current.capturedEntries()) {
            Map<String, Object> original = projectFiles.get(entry.relativePath());
            if (original == null || !entry.contentSha256().equals(original.get("contentSha256")) || entry.content().length != ((Number) original.get("byteLength")).longValue()) throw stale();
            files.put(entry.relativePath(), entry);
        }
        for (var candidate : candidates) verifyCandidate(candidate, files.get(str(map(candidate, "location"), "relativePath")));
    }

    /**
     * 原项目沿用登记时的目录身份；任务克隆拥有独立且已由 resolver 核验的现场身份。
     */
    private void requirePhysical(QuerySubject subject) {
        if (subject.kind() != QuerySubject.Kind.PROJECT_USER) return;
        try {
            var ancestors = SourceCaptureFiles.ancestors(Path.of(subject.sourcePath())); var root = ancestors.getLast();
            if (!obj("path", root.path().toString(), "fileKey", root.key(), "nativeKey", root.nativeKey()).equals(workspaceIdentity)) throw stale();
            SourceCaptureFiles.verify(ancestors);
        } catch (Exception failure) { throw stale(); }
    }

    private void verifyCandidate(Map<String, Object> candidate, TextSnapshotCapture.Entry entry) {
        if (entry == null) throw stale();
        String text = new String(entry.content(), StandardCharsets.UTF_8); Map<String, Object> location = map(candidate, "location"), range = map(location, "range");
        int start = integer(location.get("start")), length = integer(location.get("length"));
        if (start < 0 || length < 1 || (long) start + length > text.length()) throw stale();
        List<Integer> starts = new ArrayList<>(), ends = new ArrayList<>(); starts.add(0);
        for (int index = 0; index < text.length(); index++) if ("\r\n\u2028\u2029".indexOf(text.charAt(index)) >= 0) {
            ends.add(index); if (text.charAt(index) == '\r' && index + 1 < text.length() && text.charAt(index + 1) == '\n') index++; starts.add(index + 1);
        }
        ends.add(text.length());
        Map<String, Object> from = map(range, "start"), to = map(range, "end");
        int line = integer(from.get("line")), endLine = integer(to.get("line"));
        if (line < 0 || line >= starts.size() || endLine < line || endLine >= starts.size()
                || integer(from.get("character")) < 0 || integer(from.get("character")) > ends.get(line) - starts.get(line)
                || integer(to.get("character")) < 0 || integer(to.get("character")) > ends.get(endLine) - starts.get(endLine)
                || starts.get(line) + integer(from.get("character")) != start || starts.get(endLine) + integer(to.get("character")) != start + length) throw stale();
        if (splitSurrogate(text, start) || splitSurrogate(text, start + length)) throw stale();
        String matched = text.substring(start, start + length), sourceLine = text.substring(starts.get(line), ends.get(line));
        int previewEnd = Math.min(512, sourceLine.length()); if (splitSurrogate(sourceLine, previewEnd)) previewEnd--;
        if (integer(location.get("line")) != line + 1 || integer(location.get("startCharacter")) != start || integer(location.get("endCharacter")) != start + length
                || integer(location.get("startByte")) != text.substring(0, start).getBytes(StandardCharsets.UTF_8).length
                || integer(location.get("endByte")) != text.substring(0, start + length).getBytes(StandardCharsets.UTF_8).length
                || !matched.equals(location.get("matchedText")) || !digest(sourceLine).equals(location.get("lineSha256"))
                || !Boolean.valueOf(sourceLine.length() > 512).equals(location.get("linePreviewTruncated"))
                || !sourceLine.substring(0, previewEnd).equals(candidate.get("excerpt")) || !digest(str(candidate, "excerpt")).equals(candidate.get("excerptDigest"))) throw stale();
    }

    private static boolean splitSurrogate(String text, int at) { return at > 0 && at < text.length() && Character.isHighSurrogate(text.charAt(at - 1)) && Character.isLowSurrogate(text.charAt(at)); }
    private static int integer(Object value) {
        if (!(value instanceof Integer || value instanceof Long) || ((Number) value).longValue() < 0 || ((Number) value).longValue() > Integer.MAX_VALUE) throw stale();
        return ((Number) value).intValue();
    }
    private static Map<String, Object> object(String encoded) {
        try { return JSON.readValue(encoded, new TypeReference<>() { }); }
        catch (Exception failure) { throw stale(); }
    }
    private static ApiException stale() { return new ApiException(409, "所选符号分析视图、候选版本或任务现场已变化，请重新检索"); }
}
