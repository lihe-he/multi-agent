package dev.agentworkbench;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static dev.agentworkbench.Json.*;
import static dev.agentworkbench.RetrievalLedger.digest;
import static dev.agentworkbench.RetrievalLedger.json;

/**
 * 已发布符号结果的私有证明，绑定输入、完整候选投影与独立发布快照。
 */
final class PublicSymbolResultProof {
    private PublicSymbolResultProof() { }

    static Map<String, Object> create(Map<String, Object> input, RetrievalPublication publication) {
        Map<String, Object> proof = obj("id", input.get("id"), "schemaVersion", 1, "inputProofDigest", input.get("proofDigest"),
            "captureSnapshotId", input.get("snapshotId"), "publicationSnapshotId", input.get("publicationSnapshotId"),
            "analysisViewId", input.get("analysisViewId"), "queryDigest", input.get("queryDigest"),
            "rootQueryId", input.getOrDefault("rootQueryId", input.get("id")), "rootProofDigest", input.getOrDefault("rootProofDigest", input.get("proofDigest")),
            "parentQueryId", str(input, "parentQueryId"), "parentResultProofDigest", str(input, "parentResultProofDigest"),
            "result", publication.result(), "coverage", publication.coverage(), "status", publication.status(),
            "candidateDigest", candidateDigest(publication.batches().stream().flatMap(batch -> batch.candidates().stream().map(candidate -> {
                Map<String, Object> row = new LinkedHashMap<>(candidate); row.put("snapshotId", batch.snapshotId()); return row;
            })).toList()), "candidateCount", publication.batches().stream().mapToInt(batch -> batch.candidates().size()).sum(),
            "snapshots", publication.batches().stream().map(batch -> snapshot(batch.snapshotId(), batch.snapshot())).toList());
        if (json(proof).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 4 * 1024 * 1024) throw new ApiException(409, "PUBLIC_SYMBOL_RESULT_LIMIT");
        proof.put("proofDigest", digest(json(proof)));
        return proof;
    }

    static Map<String, Object> require(ExecutionStore store, Map<String, Object> query, Map<String, Object> input) {
        String queryId = str(query, "id"); Map<String, Object> proof = store.find("publicSymbolResult", queryId);
        if (proof == null) throw rejected();
        sealed(proof);
        if (!queryId.equals(proof.get("id")) || !input.get("proofDigest").equals(proof.get("inputProofDigest"))
                || !input.get("snapshotId").equals(proof.get("captureSnapshotId")) || !input.get("publicationSnapshotId").equals(proof.get("publicationSnapshotId"))
                || !input.get("analysisViewId").equals(proof.get("analysisViewId")) || !input.get("queryDigest").equals(proof.get("queryDigest"))
                || !input.getOrDefault("rootQueryId", input.get("id")).equals(proof.get("rootQueryId"))
                || !input.getOrDefault("rootProofDigest", input.get("proofDigest")).equals(proof.get("rootProofDigest"))
                || !str(input, "parentQueryId").equals(proof.get("parentQueryId")) || !str(input, "parentResultProofDigest").equals(proof.get("parentResultProofDigest"))
                || !Set.of("COMPLETED", "PARTIAL").contains(str(query, "status")) || !query.get("status").equals(proof.get("status"))
                || !json(query.get("result")).equals(json(proof.get("result"))) || !json(query.get("coverage")).equals(json(proof.get("coverage")))
                || !json(store.retrievalSnapshots(queryId)).equals(json(proof.get("snapshots")))) throw rejected();
        var candidates = candidates(store, queryId);
        if (num(proof, "candidateCount", -1) != candidates.size() || !candidateDigest(candidates).equals(proof.get("candidateDigest"))) throw rejected();
        return proof;
    }

    static List<Map<String, Object>> candidates(ExecutionStore store, String queryId) {
        List<Map<String, Object>> rows = new ArrayList<>(); long cursor = 0;
        for (int page = 0; page < 5; page++) {
            var next = store.retrievalCandidatePage(queryId, cursor, 100); rows.addAll(objects(next.get("candidates")));
            if (!bool(next, "hasMore", false)) return List.copyOf(rows);
            long advanced = ((Number) next.get("cursor")).longValue(); if (advanced <= cursor) throw rejected(); cursor = advanced;
        }
        throw rejected();
    }

    static String candidateDigest(List<Map<String, Object>> candidates) {
        return digest(json(candidates.stream().map(PublicSymbolResultProof::candidate).toList()));
    }

    static Map<String, Object> candidate(Map<String, Object> row) {
        if (row.containsKey("excerptDigest") && !digest(str(row, "excerpt")).equals(row.get("excerptDigest"))
                || row.containsKey("freshness") && !"CAPTURED_OBSERVATION".equals(row.get("freshness"))) throw rejected();
        return obj("ordinal", row.get("ordinal"), "id", row.get("id"), "snapshotId", row.get("snapshotId"), "contentDigest", row.get("contentDigest"),
            "location", row.get("location"), "excerpt", row.get("excerpt"), "excerptDigest", digest(str(row, "excerpt")), "attribution", row.get("attribution"));
    }

    static Map<String, Object> snapshot(String snapshotId, Map<String, Object> row) {
        return obj("snapshotId", snapshotId, "sourceKind", row.get("sourceKind"), "state", row.get("state"), "manifestDigest", row.get("manifestDigest"),
            "manifestJson", row.get("manifestJson"), "coverage", row.get("coverage"), "consistency", row.get("consistency"));
    }

    static void sealed(Map<String, Object> proof) {
        var fields = new LinkedHashMap<>(proof); fields.remove("proofDigest");
        if (!digest(json(fields)).equals(proof.get("proofDigest"))) throw rejected();
    }

    private static ApiException rejected() { return new ApiException(409, "PUBLIC_SYMBOL_RESULT_UNAVAILABLE"); }
}
