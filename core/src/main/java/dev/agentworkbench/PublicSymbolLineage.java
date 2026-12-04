package dev.agentworkbench;

import dev.agentworkbench.publicsearch.QueryAuthorityResolver;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.PublicQueryConditions;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.SymbolFollowupCondition;
import java.util.Map;
import java.util.List;
import java.util.Set;
import static dev.agentworkbench.Json.*;
import static dev.agentworkbench.RetrievalLedger.digest;
import static dev.agentworkbench.RetrievalLedger.json;

/**
 * 续查只复核根与直接父结果；不递归读取任意长度的祖先链。
 */
final class PublicSymbolLineage {
    private PublicSymbolLineage() { }

    static State inspect(ExecutionStore store, QueryAuthorityResolver authorities, QuerySubject subject, SymbolFollowupCondition condition) {
        if (Thread.holdsLock(store)) throw rejected();
        var root = PublicQueryService.ownedQuery(subject, subject, store.retrievalQuery(condition.rootQueryId()));
        if (!QueryCondition.TYPESCRIPT_SYMBOL_V1.equals(str(map(root, "condition"), "kind"))) throw rejected();
        var checked = PublicSymbolVisibility.inspect(store, authorities, subject, root);
        return authorities.withCurrentFacts(subject, () -> {
            checked.requireCurrentFacts(store, subject);
            Map<String, Object> rootInput = store.find("publicSymbolAnalysis", condition.rootQueryId());
            if (rootInput == null || !bool(rootInput, "resultProofRequired", false)) throw new ApiException(409, "REQUIRES_NAME_RERUN");
            var rootResult = PublicSymbolResultProof.require(store, root, rootInput);
            var parent = PublicQueryService.ownedQuery(subject, subject, store.retrievalQuery(condition.parentQueryId()));
            var parentInput = store.find("publicSymbolAnalysis", condition.parentQueryId());
            if (parentInput == null) throw rejected();
            PublicSymbolResultProof.sealed(parentInput);
            var parentCondition = PublicQueryConditions.fromMap(map(parent, "condition"));
            if (!parentCondition.digest().equals(parentInput.get("conditionDigest")) || !parentCondition.digest().equals(parent.get("conditionDigest"))
                    || !json(parentCondition.toMap()).equals(json(parentInput.get("condition"))) || !subject.asMap().equals(map(parentInput, "subject"))
                    || !subject.asMap().equals(map(parent, "subject")) || !parent.get("id").equals(parentInput.get("id"))
                    || !subject.authorityDigest().equals(parentInput.get("authorityDigest"))) throw rejected();
            if (!condition.parentQueryId().equals(condition.rootQueryId())) {
                if (!(parentCondition instanceof SymbolFollowupCondition prior) || !condition.rootQueryId().equals(prior.rootQueryId())
                        || !condition.rootQueryId().equals(parentInput.get("rootQueryId")) || !rootInput.get("proofDigest").equals(parentInput.get("rootProofDigest"))) throw rejected();
                sameView(rootInput, parentInput);
            }
            var parentResult = PublicSymbolResultProof.require(store, parent, parentInput);
            var anchor = anchor(store, condition.parentQueryId(), condition.candidateId());
            if (!subject.projectId().equals(map(anchor, "attribution").get("projectId"))
                    || !rootInput.get("analysisViewId").equals(map(anchor, "attribution").get("analysisViewId"))
                    || !condition.sourceKinds().stream().map(Enum::name).toList().contains(str(map(anchor, "attribution"), "sourceKind"))) throw rejected();
            return new State(checked, json(root), json(rootInput), json(rootResult), json(parent), json(parentInput), json(parentResult),
                json(anchor), condition.rootQueryId(), condition.parentQueryId(), condition.candidateId());
        });
    }

    static Map<String, Object> anchor(ExecutionStore store, String parentId, String candidateId) {
        var row = PublicSymbolResultProof.candidates(store, parentId).stream().filter(candidate -> candidateId.equals(candidate.get("id"))).findFirst()
            .orElseThrow(() -> new ApiException(404, "父查询中没有该项目候选"));
        var location = map(row, "location");
        if (!Set.of("PROJECT_FILES", "TASK_WORKSPACE").contains(str(map(row, "attribution"), "sourceKind")) || !"CAPTURED_OBSERVATION".equals(row.get("freshness"))
                || num(location, "start", -1) < 0 || num(location, "length", -1) < 1 || str(location, "sourceId").isBlank()
                || str(location, "relativePath").isBlank()) throw rejected();
        return row;
    }

    static Map<String, Object> anchorIdentity(Map<String, Object> row) {
        return obj("candidateId", row.get("id"), "candidateDigest", digest(json(PublicSymbolResultProof.candidate(row))),
            "sourceId", map(row, "location").get("sourceId"), "path", map(row, "location").get("relativePath"), "sha256", row.get("contentDigest"),
            "start", map(row, "location").get("start"), "length", map(row, "location").get("length"),
            "role", map(row, "location").getOrDefault("entryRole", "DEFINITION"), "groupId", map(row, "location").get("groupId"),
            "hitId", map(row, "location").getOrDefault("hitId", row.get("id")));
    }

    static void sameView(Map<String, Object> root, Map<String, Object> child) {
        for (String field : List.of("snapshotId", "captureId", "manifestJson", "coverageJson", "manifestDigest", "analysisViewId", "descriptorJson", "engine")) {
            if (!json(root.get(field)).equals(json(child.get(field)))) throw rejected();
        }
    }

    static final class State {
        private final PublicSymbolVisibility.Checked rootChecked;
        private final String rootQuery, rootInput, rootResult, parentQuery, parentInput, parentResult, anchorJson;
        private final String rootId, parentId, candidateId;

        private State(PublicSymbolVisibility.Checked rootChecked, String rootQuery, String rootInput, String rootResult, String parentQuery,
                      String parentInput, String parentResult, String anchorJson, String rootId, String parentId, String candidateId) {
            this.rootChecked = rootChecked; this.rootQuery = rootQuery; this.rootInput = rootInput; this.rootResult = rootResult;
            this.parentQuery = parentQuery; this.parentInput = parentInput; this.parentResult = parentResult; this.anchorJson = anchorJson;
            this.rootId = rootId; this.parentId = parentId; this.candidateId = candidateId;
        }

        Map<String, Object> rootInput() { return parse(rootInput); }
        Map<String, Object> anchor() { return parse(anchorJson); }
        String parentResultDigest() { return str(parse(parentResult), "proofDigest"); }

        void requireFacts(ExecutionStore store, QuerySubject subject) {
            rootChecked.requireCurrentFacts(store, subject);
            if (!rootQuery.equals(json(store.retrievalQuery(rootId))) || !rootInput.equals(json(store.find("publicSymbolAnalysis", rootId)))
                    || !rootResult.equals(json(store.find("publicSymbolResult", rootId))) || !parentQuery.equals(json(store.retrievalQuery(parentId)))
                    || !parentInput.equals(json(store.find("publicSymbolAnalysis", parentId))) || !parentResult.equals(json(store.find("publicSymbolResult", parentId)))
                    || !anchorJson.equals(json(PublicSymbolLineage.anchor(store, parentId, candidateId)))) throw rejected();
            PublicSymbolResultProof.require(store, store.retrievalQuery(parentId), store.find("publicSymbolAnalysis", parentId));
        }

        void requireInput(Map<String, Object> child) {
            var root = rootInput(); sameView(root, child);
            if (!rootId.equals(child.get("rootQueryId")) || !root.get("proofDigest").equals(child.get("rootProofDigest"))
                    || !parentId.equals(child.get("parentQueryId")) || !parentResultDigest().equals(child.get("parentResultProofDigest"))
                    || !json(anchorIdentity(anchor())).equals(json(child.get("anchor")))) throw rejected();
        }
    }

    private static Map<String, Object> parse(String value) {
        try { return new com.fasterxml.jackson.databind.ObjectMapper().readValue(value, new com.fasterxml.jackson.core.type.TypeReference<>() { }); }
        catch (Exception failure) { throw rejected(); }
    }

    private static ApiException rejected() { return new ApiException(409, "PUBLIC_SYMBOL_LINEAGE_UNAVAILABLE"); }
}
