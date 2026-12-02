package dev.agentworkbench;

import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QueryCoordinator;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static dev.agentworkbench.Json.*;

/**
 * 给选中的来源分配同一个返回上限，保留各来源独立的快照、排序及覆盖边界。
 */
record RetrievalPublication(List<RetrievalSourceBatch> batches, Map<String, Object> coverage,
                            Map<String, Object> result, String status) {
    static RetrievalPublication combine(List<RetrievalSourceBatch> captured, QueryCondition condition) {
        var sources = new EnumMap<QueryCondition.SourceKind, RetrievalSourceBatch>(QueryCondition.SourceKind.class);
        for (var batch : captured) {
            var kind = QueryCondition.SourceKind.valueOf(str(batch.snapshot(), "sourceKind"));
            if (sources.put(kind, batch) != null) throw new IllegalStateException("查询来源重复");
        }
        if (!sources.keySet().equals(condition.sourceKinds())) throw new IllegalStateException("捕获来源与查询条件不一致");

        var selected = selectCandidates(sources, condition.limit());
        List<RetrievalSourceBatch> batches = new ArrayList<>();
        Map<String, Object> sourceCoverage = new LinkedHashMap<>();
        Map<String, Integer> queryReasons = new TreeMap<>();
        Map<String, Integer> captureReasons = new TreeMap<>();
        Map<String, Long> totals = new LinkedHashMap<>();
        boolean scanComplete = true, sourceSetComplete = true, enumerationComplete = true, allFailed = true;
        int matched = 0, returned = 0;
        for (var entry : sources.entrySet()) {
            var batch = entry.getValue();
            var candidates = selected.get(entry.getKey());
            var snapshot = batch.snapshot();
            var capture = map(snapshot, "coverage");
            var query = new LinkedHashMap<>(batch.queryCoverage());
            int count = num(query, "candidateCount", 0);
            matched += count;
            returned += candidates.size();
            query.put("returnedCount", candidates.size());
            query.put("resultLimitTruncated", count > candidates.size());
            batches.add(new RetrievalSourceBatch(batch.snapshotId(), snapshot, candidates, batch.omissions(), query));
            sourceCoverage.put(entry.getKey().name(), obj("snapshotId", batch.snapshotId(), "manifestDigest", snapshot.get("manifestDigest"),
                "consistency", snapshot.get("consistency"), "capture", capture, "query", query));

            allFailed &= "FAILED".equals(snapshot.get("state"));
            scanComplete &= bool(query, "scanComplete", false);
            enumerationComplete &= bool(capture, "enumerationComplete", false);
            sourceSetComplete &= bool(query, "sourceSetComplete", false);
            addReasons(captureReasons, map(capture, "reasonCounts"));
            addReasons(queryReasons, map(query, "reasonCounts"));
            for (String field : List.of("candidateCount", "capturedCount", "omittedCount", "failedCount", "capturedBytes")) {
                if (capture.get(field) instanceof Number n) totals.merge(field, n.longValue(), Long::sum);
            }
        }
        String state = allFailed ? "FAILED" : scanComplete && sourceSetComplete ? "PREPARED" : "PARTIAL";
        var capture = obj("status", state, "enumerationComplete", enumerationComplete,
            "sourceSetComplete", sourceSetComplete, "reasonCounts", captureReasons);
        capture.putAll(totals);
        var query = obj("scanComplete", scanComplete, "sourceSetComplete", sourceSetComplete, "candidateCount", matched,
            "returnedCount", returned, "resultLimitTruncated", matched > returned, "reasonCounts", queryReasons);
        var summary = new LinkedHashMap<>(query);
        summary.put("matchingPolicy", QueryCoordinator.MATCHING_POLICY);
        summary.put("selectionOrder", "ROUND_ROBIN_BY_SOURCE");
        return new RetrievalPublication(List.copyOf(batches), obj("capture", capture, "query", query, "sources", sourceCoverage),
            summary, "PREPARED".equals(state) ? "COMPLETED" : state);
    }

    /**
     * 来源按枚举顺序轮流取下一条，序号贯穿所有快照和分页。
     */
    private static Map<QueryCondition.SourceKind, List<Map<String, Object>>> selectCandidates(
            Map<QueryCondition.SourceKind, RetrievalSourceBatch> sources, int limit) {
        var selected = new EnumMap<QueryCondition.SourceKind, List<Map<String, Object>>>(QueryCondition.SourceKind.class);
        sources.keySet().forEach(kind -> selected.put(kind, new ArrayList<>()));
        int ordinal = 0;
        for (int index = 0; ordinal < limit; index++) {
            int before = ordinal;
            for (var source : sources.entrySet()) {
                var candidates = source.getValue().candidates();
                if (index >= candidates.size()) continue;
                var item = new LinkedHashMap<>(candidates.get(index));
                item.put("ordinal", ++ordinal);
                selected.get(source.getKey()).add(item);
                if (ordinal == limit) break;
            }
            if (ordinal == before) break;
        }
        return selected;
    }

    private static void addReasons(Map<String, Integer> totals, Map<String, Object> reasons) {
        reasons.forEach((reason, count) -> totals.merge(reason, ((Number) count).intValue(), Integer::sum));
    }
}
