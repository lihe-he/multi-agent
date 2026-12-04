package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.PublicQueryCondition;
import dev.agentworkbench.publicsearch.PublicQueryConditions;
import dev.agentworkbench.publicsearch.SymbolFollowupCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.runtime.SourceCaptureFiles;
import dev.agentworkbench.runtime.SourceObjectStore;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import static dev.agentworkbench.Json.*;
import static dev.agentworkbench.RetrievalLedger.digest;
import static dev.agentworkbench.RetrievalLedger.json;

/**
 * 公共分析的私有登记器；查询事实与不可变对象共同绑定输入，不借用 ROOT SOURCE 表。
 */
final class PublicSymbolRegistry {
    private final ExecutionStore store;
    private final QueryAuthorityResolver authorities;
    private final SourceObjectStore objects;
    private final TypeScriptAnalysisLauncher launcher;
    private final ObjectMapper mapper = new ObjectMapper();

    PublicSymbolRegistry(ExecutionStore store, QueryAuthorityResolver authorities, SourceObjectStore objects,
                         TypeScriptAnalysisLauncher launcher) {
        this.store = store; this.authorities = authorities; this.objects = objects; this.launcher = launcher;
    }

    /**
     * 实例只能由登记器从验证过的对象生成；HTTP 不能构造 owner 或自报分析 wire。
     */
    final class Prepared {
        private final QuerySubject subject;
        private final Map<String, Object> record;
        private final List<SourceSnapshotRegistry.CapturedFile> files;
        private final String recordJson;
        private final PublicSymbolLineage.State lineage;

        private Prepared(QuerySubject subject, Map<String, Object> record, List<SourceSnapshotRegistry.CapturedFile> files) {
            this(subject, record, files, null);
        }

        private Prepared(QuerySubject subject, Map<String, Object> record, List<SourceSnapshotRegistry.CapturedFile> files, PublicSymbolLineage.State lineage) {
            this.subject = subject; this.record = record; this.files = List.copyOf(files); recordJson = json(record);
            this.lineage = lineage;
        }

        Map<String, Object> record() { return object(recordJson); }
        List<SourceSnapshotRegistry.CapturedFile> files() { return files; }

        LanguageAnalysisSupervisor.CapturedRequest request(String requestId, String generationId, int timeout) {
            requireCurrent();
            Map<String, Object> wire = wire(str(record, "snapshotId"), files, object(str(record, "coverageJson")), map(record, "wireQuery"), requestId, generationId, timeout);
            wire.put("analysisViewId", record.get("analysisViewId"));
            try {
                if (!launcher.analysisViewId(wire).equals(record.get("analysisViewId"))) throw rejected();
                var captured = new LanguageAnalysisSupervisor.CapturedRequest(requestId, str(record, "snapshotId"), generationId, mapper.writeValueAsBytes(wire));
                launcher.validateInput(captured); return captured;
            } catch (ApiException failure) { throw failure; }
            catch (Exception failure) { throw rejected(); }
        }

        LanguageAnalysisSupervisor.QueryAuthorization owner() {
            return new LanguageAnalysisSupervisor.QueryAuthorization() {
                @Override public String queryId() { return str(record, "id"); }
                @Override public String projectId() { return subject.projectId(); }
                @Override public String taskId() { return subject.taskId(); }
                @Override public String authorityDigest() { return subject.authorityDigest(); }
                @Override public Map<String, Object> identity() {
                    return obj("ownerKind", "PUBLIC_SYMBOL_QUERY", "queryId", queryId(), "projectId", projectId(), "taskId", taskId(),
                        "authorityDigest", authorityDigest(), "snapshotId", record.get("snapshotId"), "analysisViewId", record.get("analysisViewId"),
                        "queryDigest", record.get("queryDigest"), "proofDigest", record.get("proofDigest"));
                }
                @Override public void requireCurrent() { Prepared.this.requireCurrent(); }
                @Override public void requireCurrentFacts() { Prepared.this.requireFacts(); }
            };
        }

        void requireCurrent() {
            outsideStore(); authorities.requireCurrent(subject);
            requirePhysical(subject, object(str(record, "manifestJson")));
            synchronized (store) { requireFacts(); }
        }

        void requireFacts() {
            authorities.withCurrentFacts(subject, () -> {
                requireQuery(subject, str(record, "id"), map(record, "condition"), ((Number) record.get("claimRevision")).longValue());
                Map<String, Object> current = store.find("publicSymbolAnalysis", str(record, "id"));
                if (current == null || !recordJson.equals(json(current))) throw rejected();
                if (lineage != null) { lineage.requireFacts(store, subject); lineage.requireInput(record); }
                return null;
            });
        }
    }

    Prepared register(QuerySubject subject, String queryId, QueryCondition condition, long claimRevision, SourceSnapshotCapture.Captured captured) {
        return registerRoot(subject, queryId, condition, claimRevision, captured, false);
    }

    Prepared registerNewRoot(QuerySubject subject, String queryId, QueryCondition condition, long claimRevision, SourceSnapshotCapture.Captured captured) {
        return registerRoot(subject, queryId, condition, claimRevision, captured, true);
    }

    private Prepared registerRoot(QuerySubject subject, String queryId, QueryCondition condition, long claimRevision,
                                  SourceSnapshotCapture.Captured captured, boolean resultProofRequired) {
        outsideStore();
        var metadata = SourceSnapshotMetadata.validatePublic(subject, queryId, captured);
        Map<String, Object> manifest = object(metadata.manifestJson()), coverage = object(metadata.coverageJson());
        List<SourceSnapshotRegistry.CapturedFile> files = readObjects(captured.snapshotId(), manifest);
        Map<String, Object> wireQuery = obj("operation", "symbols", "name", condition.query(), "limit", condition.limit());
        Map<String, Object> projection = wire(captured.snapshotId(), files, coverage, wireQuery, id(), id(), 30_000);
        String viewId;
        try { viewId = launcher.analysisViewId(projection); }
        catch (Exception failure) { throw rejected(); }
        List<Map<String, Object>> identities = files.stream().sorted(java.util.Comparator.comparing(SourceSnapshotRegistry.CapturedFile::namespace)
            .thenComparing(SourceSnapshotRegistry.CapturedFile::path)).map(file -> obj("sourceId", file.sourceId(), "namespace", file.namespace(), "path", file.path(),
                "role", file.role(), "contentVersion", "sha256:" + file.sha256(), "sha256", file.sha256(), "byteLength", file.byteLength())).toList();
        String descriptor = SourceSnapshotMetadata.canonicalJson(json(obj("schemaVersion", 2, "snapshotId", captured.snapshotId(), "libraryManifestSha256",
            TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256, "files", identities, "options", SourceAnalysisService.defaultOptions(), "captureCoverage", coverage)));
        if (!viewId.equals("sha256:" + digest(descriptor))) throw rejected();
        Map<String, Object> record = obj("id", queryId, "schemaVersion", 1, "projectId", subject.projectId(), "taskId", subject.taskId(),
            "subject", subject.asMap(), "authorityDigest", subject.authorityDigest(), "condition", condition.toMap(), "conditionDigest", condition.digest(),
            "claimRevision", claimRevision, "captureId", captured.captureId(), "snapshotId", captured.snapshotId(), "manifestJson", metadata.manifestJson(),
            "coverageJson", metadata.coverageJson(), "manifestDigest", metadata.manifestDigest(), "analysisViewId", viewId, "descriptorJson", descriptor,
            "wireQuery", wireQuery, "queryDigest", digest(json(wireQuery)), "engine", obj("name", "typescript", "version", TypeScriptAnalysisLauncher.TYPESCRIPT_VERSION,
                "workerSha256", TypeScriptAnalysisLauncher.WORKER_SHA256, "compilerSha256", TypeScriptAnalysisLauncher.COMPILER_SHA256,
                "libraryManifestSha256", TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256), "createdAt", now());
        if (resultProofRequired) {
            record.put("schemaVersion", 2); record.put("resultProofRequired", true); record.put("publicationSnapshotId", captured.snapshotId());
        }
        record.put("proofDigest", digest(json(record)));
        authorities.requireCurrent(subject); requirePhysical(subject, manifest);
        authorities.withCurrentFacts(subject, () -> {
            requireQuery(subject, queryId, condition.toMap(), claimRevision);
            if (store.find("publicSymbolAnalysis", queryId) != null) throw rejected();
            store.put("publicSymbolAnalysis", record); return null;
        });
        return new Prepared(subject, object(json(record)), files);
    }

    /**
     * 子查询复读根对象并派生独立输入证明；不再次捕获实时文件或复用父查询领取状态。
     */
    Prepared registerFollowup(QuerySubject subject, String queryId, SymbolFollowupCondition condition, long claimRevision) {
        outsideStore();
        var lineage = PublicSymbolLineage.inspect(store, authorities, subject, condition); var root = lineage.rootInput();
        var manifest = object(str(root, "manifestJson"));
        List<SourceSnapshotRegistry.CapturedFile> files = readObjects(str(root, "snapshotId"), manifest);
        var anchor = lineage.anchor(); var location = map(anchor, "location");
        var file = files.stream().filter(candidate -> str(location, "sourceId").equals(candidate.sourceId())).findFirst().orElseThrow(PublicSymbolRegistry::rejected);
        int start = num(location, "start", -1), length = num(location, "length", -1);
        if (!"PROJECT".equals(file.namespace()) || !"SOURCE".equals(file.role()) || !subject.permits(file.path())
                || !file.path().equals(location.get("relativePath")) || !file.sha256().equals(anchor.get("contentDigest"))
                || start < 0 || length < 1 || (long) start + length > file.text().length()
                || !file.text().substring(start, start + length).equals(location.get("matchedText"))) throw rejected();
        Map<String, Object> record = new LinkedHashMap<>();
        for (String field : List.of("captureId", "snapshotId", "manifestJson", "coverageJson", "manifestDigest", "analysisViewId", "descriptorJson", "engine")) record.put(field, root.get(field));
        var wireQuery = PublicSymbolVisibility.wireQuery(condition, anchor);
        record.putAll(obj("id", queryId, "schemaVersion", 2, "resultProofRequired", true, "projectId", subject.projectId(), "taskId", subject.taskId(),
            "subject", subject.asMap(), "authorityDigest", subject.authorityDigest(), "condition", condition.toMap(), "conditionDigest", condition.digest(),
            "claimRevision", claimRevision, "rootQueryId", condition.rootQueryId(), "rootProofDigest", root.get("proofDigest"), "parentQueryId", condition.parentQueryId(),
            "parentResultProofDigest", lineage.parentResultDigest(), "anchor", PublicSymbolLineage.anchorIdentity(anchor), "publicationSnapshotId", id(),
            "wireQuery", wireQuery, "queryDigest", digest(json(wireQuery)), "createdAt", now()));
        record.put("proofDigest", digest(json(record)));
        var projection = wire(str(record, "snapshotId"), files, object(str(record, "coverageJson")), wireQuery, id(), id(), 30_000);
        try { if (!record.get("analysisViewId").equals(launcher.analysisViewId(projection))) throw rejected(); }
        catch (Exception failure) { throw rejected(); }
        authorities.requireCurrent(subject); requirePhysical(subject, manifest);
        authorities.withCurrentFacts(subject, () -> {
            lineage.requireFacts(store, subject); lineage.requireInput(record); requireQuery(subject, queryId, condition.toMap(), claimRevision);
            if (store.find("publicSymbolAnalysis", queryId) != null) throw rejected();
            store.put("publicSymbolAnalysis", record); return null;
        });
        return new Prepared(subject, object(json(record)), files, lineage);
    }

    private void requireQuery(QuerySubject subject, String queryId, Map<String, Object> condition, long revision) {
        var query = PublicQueryService.ownedQuery(subject, subject, store.retrievalQuery(queryId));
        PublicQueryCondition parsed = PublicQueryConditions.fromMap(condition);
        if (!PublicQueryConditions.isTypeScriptKind(parsed.kind()) || !parsed.digest().equals(query.get("conditionDigest"))
                || !json(condition).equals(json(query.get("condition"))) || !subject.asMap().equals(map(query, "subject"))
                || !"CAPTURING".equals(str(query, "status")) || ((Number) query.get("revision")).longValue() != revision) throw rejected();
    }

    private List<SourceSnapshotRegistry.CapturedFile> readObjects(String snapshotId, Map<String, Object> manifest) {
        List<SourceSnapshotRegistry.CapturedFile> files = new ArrayList<>();
        try (var reader = objects.openReadSession(snapshotId)) {
            for (var file : objects(manifest.get("files"))) {
                if (!"CAPTURED".equals(str(file, "state"))) continue;
                byte[] bytes = reader.readVerified(str(file, "contentSha256"), ((Number) file.get("byteLength")).longValue());
                String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
                files.add(new SourceSnapshotRegistry.CapturedFile(str(file, "namespace"), str(file, "role"), str(file, "path"), str(file, "sourceId"), str(file, "contentSha256"), bytes.length, text));
            }
        } catch (Exception failure) { throw rejected(); }
        return List.copyOf(files);
    }

    private Map<String, Object> wire(String snapshotId, List<SourceSnapshotRegistry.CapturedFile> captured, Map<String, Object> coverage,
                                     Map<String, Object> query, String requestId, String generationId, int timeout) {
        List<Map<String, Object>> files = captured.stream().map(file -> obj("sourceId", file.sourceId(), "namespace", file.namespace(), "path", file.path(),
            "kind", file.role(), "version", "sha256:" + file.sha256(), "sha256", file.sha256(), "content", file.text())).toList();
        return obj("schemaVersion", 2, "requestId", requestId, "snapshotId", snapshotId, "generationId", generationId,
            "libraryManifestSha256", TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256, "files", files, "options", SourceAnalysisService.defaultOptions(),
            "captureCoverage", coverage, "query", query, "timeoutMs", timeout);
    }

    private void requirePhysical(QuerySubject subject, Map<String, Object> manifest) {
        try {
            var pinned = SourceCaptureFiles.ancestors(Path.of(subject.sourcePath())); var root = pinned.getLast();
            if (!obj("path", root.path().toString(), "fileKey", root.key(), "nativeKey", root.nativeKey()).equals(map(manifest, "workspaceIdentity"))) throw rejected();
            SourceCaptureFiles.verify(pinned);
        } catch (Exception failure) { throw rejected(); }
    }

    private Map<String, Object> object(String encoded) {
        try { return mapper.readValue(encoded, new TypeReference<>() { }); }
        catch (Exception failure) { throw rejected(); }
    }

    private void outsideStore() { if (Thread.holdsLock(store)) throw new ApiException(409, "公共符号对象读取与分析必须在 store 锁外"); }
    private static ApiException rejected() { return new ApiException(409, "PUBLIC_SYMBOL_REGISTRATION_REJECTED"); }
}
