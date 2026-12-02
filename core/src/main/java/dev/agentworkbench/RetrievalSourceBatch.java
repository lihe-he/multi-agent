package dev.agentworkbench;

import java.util.List;
import java.util.Map;

/**
 * 同一来源的快照、关键词候选和覆盖统计，共同参与一次查询发布。
 */
record RetrievalSourceBatch(String snapshotId, Map<String, Object> snapshot,
                            List<Map<String, Object>> candidates, List<Map<String, Object>> omissions,
                            Map<String, Object> queryCoverage) {
    RetrievalSourceBatch {
        snapshot = Map.copyOf(snapshot);
        candidates = List.copyOf(candidates);
        omissions = List.copyOf(omissions);
        queryCoverage = Map.copyOf(queryCoverage);
    }
}
