package dev.agentworkbench;

import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.PublicQueryConditions;
import dev.agentworkbench.publicsearch.SymbolFollowupCondition;
import dev.agentworkbench.runtime.SourceCaptureFiles;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static dev.agentworkbench.Json.*;
import static dev.agentworkbench.RetrievalLedger.digest;
import static dev.agentworkbench.RetrievalLedger.json;

/**
 * 公共符号历史投影的锁外物理核验与锁内事实核验；冻结检查只在宿主内部使用。
 */
final class PublicSymbolVisibility {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private PublicSymbolVisibility() { }

    static Checked inspect(ExecutionStore store, QueryAuthorityResolver authorities, QuerySubject subject, Map<String, Object> query) {
        if (!PublicQueryConditions.isTypeScriptKind(str(map(query, "condition"), "kind"))) return new Checked(null, null, null, null);
        if (Thread.holdsLock(store)) throw new ApiException(409, "公共符号投影的物理复验必须在 store 锁外");
        authorities.requireCurrent(subject);
        try {
            if (PublicQueryConditions.fromMap(map(query, "condition")) instanceof SymbolFollowupCondition followup) return inspectFollowup(store, authorities, subject, query, followup);
            PublicQueryService.ownedQuery(subject, subject, query);
            if (!subject.asMap().equals(map(query, "subject"))) throw rejected();
            String queryId = str(query, "id");
            if (!java.util.UUID.fromString(queryId).toString().equals(queryId)) throw rejected();
            QueryCondition condition = QueryCondition.fromMap(map(query, "condition"));
            Set<QueryCondition.SourceKind> expected = Set.of(subject.taskId().isEmpty() ? QueryCondition.SourceKind.PROJECT_FILES : QueryCondition.SourceKind.TASK_WORKSPACE);
            if (!expected.equals(condition.sourceKinds()) || !condition.digest().equals(query.get("conditionDigest"))) throw rejected();
            Map<String, Object> proof = store.find("publicSymbolAnalysis", queryId);
            if (proof == null) {
                if (Set.of("COMPLETED", "PARTIAL").contains(str(query, "status"))) throw rejected();
                return new Checked(queryId, subject.authorityDigest(), json(query), null);
            }
            Map<String, Object> fields = new LinkedHashMap<>(proof); fields.remove("proofDigest");
            if (!digest(json(fields)).equals(proof.get("proofDigest")) || !queryId.equals(proof.get("id"))
                    || !subject.projectId().equals(proof.get("projectId")) || !subject.taskId().equals(str(proof, "taskId"))
                    || !subject.asMap().equals(map(proof, "subject")) || !subject.authorityDigest().equals(proof.get("authorityDigest"))
                    || !condition.digest().equals(proof.get("conditionDigest")) || !json(condition.toMap()).equals(json(proof.get("condition")))) throw rejected();
            var captured = new SourceSnapshotCapture.Captured(str(proof, "captureId"), str(proof, "snapshotId"), subject.taskId(), subject.authorityDigest(),
                str(proof, "manifestJson"), str(proof, "coverageJson"), str(proof, "manifestDigest"), List.of());
            SourceSnapshotMetadata.validatePublic(subject, queryId, captured);
            Map<String, Object> manifest = object(str(proof, "manifestJson"));
            var wireQuery = obj("operation", "symbols", "name", condition.query(), "limit", condition.limit());
            if (!json(wireQuery).equals(json(proof.get("wireQuery"))) || !digest(json(wireQuery)).equals(proof.get("queryDigest"))) throw rejected();
            List<Map<String, Object>> identities = objects(manifest.get("files")).stream().filter(file -> "CAPTURED".equals(file.get("state")))
                .sorted(Comparator.comparing((Map<String, Object> file) -> str(file, "namespace")).thenComparing(file -> str(file, "path")))
                .map(file -> obj("sourceId", file.get("sourceId"), "namespace", file.get("namespace"), "path", file.get("path"), "role", file.get("role"),
                    "contentVersion", "sha256:" + file.get("contentSha256"), "sha256", file.get("contentSha256"), "byteLength", file.get("byteLength"))).toList();
            String descriptor = SourceSnapshotMetadata.canonicalJson(json(obj("schemaVersion", 2, "snapshotId", proof.get("snapshotId"),
                "libraryManifestSha256", TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256, "files", identities,
                "options", SourceAnalysisService.defaultOptions(), "captureCoverage", manifest.get("coverage"))));
            if (!descriptor.equals(proof.get("descriptorJson")) || !("sha256:" + digest(descriptor)).equals(proof.get("analysisViewId"))) throw rejected();
            var pinned = SourceCaptureFiles.ancestors(Path.of(subject.sourcePath())); var root = pinned.getLast();
            if (!obj("path", root.path().toString(), "fileKey", root.key(), "nativeKey", root.nativeKey()).equals(map(manifest, "workspaceIdentity"))) throw rejected();
            SourceCaptureFiles.verify(pinned);
            if (Set.of("COMPLETED", "PARTIAL").contains(str(query, "status")) && required(query, proof)) PublicSymbolResultProof.require(store, query, proof);
            return new Checked(queryId, subject.authorityDigest(), json(query), json(proof));
        } catch (ApiException failure) { if (failure.status() >= 500) throw failure; throw rejected(); }
        catch (Exception failure) { throw rejected(); }
    }

    /**
     * 只保存原查询和 proof 的不可变 JSON；不授予输入构造、对象读取或再次派发权限。
     */
    static final class Checked {
        private final String queryId;
        private final String authorityDigest;
        private final String queryJson;
        private final String proofJson;
        private PublicSymbolLineage.State lineage;

        private Checked(String queryId, String authorityDigest, String queryJson, String proofJson) {
            this.queryId = queryId; this.authorityDigest = authorityDigest; this.queryJson = queryJson; this.proofJson = proofJson;
        }

        void requireCurrentFacts(ExecutionStore store, QuerySubject subject) {
            if (!matchesCurrentFacts(store, subject)) throw rejected();
        }

        /**
         * 版本变化只要求重新锁外核验；锁、存储及新版本证明的校验失败仍直接拒绝。
         */
        boolean matchesCurrentFacts(ExecutionStore store, QuerySubject subject) {
            if (queryId == null) return true;
            if (!Thread.holdsLock(store)) throw new ApiException(409, "公共符号投影的事实复验需要 store 锁");
            if (!store.healthy()) throw new ApiException(503, "公共符号投影存储已封闭");
            if (!subject.authorityDigest().equals(authorityDigest) || !queryJson.equals(json(store.retrievalQuery(queryId)))) return false;
            Map<String, Object> current = store.find("publicSymbolAnalysis", queryId);
            if (proofJson == null ? current != null : current == null || !proofJson.equals(json(current))) return false;
            if (lineage != null) lineage.requireFacts(store, subject);
            Map<String, Object> query = store.retrievalQuery(queryId);
            if (current != null && required(query, current) && Set.of("COMPLETED", "PARTIAL").contains(str(query, "status"))) PublicSymbolResultProof.require(store, query, current);
            return true;
        }
    }

    private static Checked inspectFollowup(ExecutionStore store, QueryAuthorityResolver authorities, QuerySubject subject,
                                           Map<String, Object> query, SymbolFollowupCondition condition) {
        PublicQueryService.ownedQuery(subject, subject, query);
        if (!subject.asMap().equals(map(query, "subject")) || !condition.digest().equals(query.get("conditionDigest"))) throw rejected();
        var lineage = PublicSymbolLineage.inspect(store, authorities, subject, condition);
        String queryId = str(query, "id"); Map<String, Object> input = store.find("publicSymbolAnalysis", queryId);
        if (input == null) {
            if (Set.of("COMPLETED", "PARTIAL").contains(str(query, "status"))) throw rejected();
        } else {
            PublicSymbolResultProof.sealed(input); lineage.requireInput(input);
            if (!queryId.equals(input.get("id")) || !subject.asMap().equals(map(input, "subject")) || !subject.authorityDigest().equals(input.get("authorityDigest"))
                    || !condition.digest().equals(input.get("conditionDigest")) || !json(condition.toMap()).equals(json(input.get("condition"))) || !required(query, input)
                    || !json(wireQuery(condition, lineage.anchor())).equals(json(input.get("wireQuery")))
                    || !digest(json(input.get("wireQuery"))).equals(input.get("queryDigest"))) throw rejected();
            if (Set.of("COMPLETED", "PARTIAL").contains(str(query, "status"))) PublicSymbolResultProof.require(store, query, input);
        }
        Checked checked = new Checked(queryId, subject.authorityDigest(), json(query), input == null ? null : json(input)); checked.lineage = lineage;
        return checked;
    }

    static Map<String, Object> wireQuery(SymbolFollowupCondition condition, Map<String, Object> anchor) {
        var query = obj("operation", condition.operation().wireValue(), "path", map(anchor, "location").get("relativePath"),
            "position", map(map(anchor, "location"), "range").get("start"), "limit", condition.limit());
        if (condition instanceof SymbolFollowupCondition.References references) query.put("includeDeclaration", references.includeDeclaration());
        return query;
    }

    private static boolean required(Map<String, Object> query, Map<String, Object> proof) {
        int version = num(proof, "schemaVersion", -1);
        if (version == 1 && !proof.containsKey("resultProofRequired") && !map(map(query, "result"), "navigation").containsKey("proofVersion")) return false;
        if (version != 2 || !Boolean.TRUE.equals(proof.get("resultProofRequired"))) throw rejected();
        return true;
    }

    private static Map<String, Object> object(String encoded) throws Exception {
        return JSON.readValue(encoded, new com.fasterxml.jackson.core.type.TypeReference<>() { });
    }

    private static ApiException rejected() { return new ApiException(409, "PUBLIC_SYMBOL_SOURCE_UNAVAILABLE"); }
}
