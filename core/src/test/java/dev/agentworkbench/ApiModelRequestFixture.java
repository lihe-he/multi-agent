package dev.agentworkbench;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;

/**
 * 低层 API 夹具显式建立真实根领取，不由生产代码补造历史来源。
 */
final class ApiModelRequestFixture {
    private ApiModelRequestFixture() { }

    static void claim(ExecutionStore store, String taskId) {
        Map<String, Object> task = store.get("task", taskId);
        if (!str(task, "taskExecutionId").isBlank()) return;
        Map<String, Object> route = new LinkedHashMap<>(map(task, "routeSnapshot"));
        String routeId = str(task, "routeId");
        if (routeId.isBlank()) routeId = str(route, "id");
        if (routeId.isBlank()) routeId = "fixture-route-" + taskId;
        route.putIfAbsent("id", routeId); route.putIfAbsent("version", 1);
        String originalRouteId = routeId;
        store.editTask(taskId, value -> {
            value.put("routeId", originalRouteId); value.put("routeSnapshot", route); value.put("state", "DRAFT");
            Map<String, Object> contract = new LinkedHashMap<>(map(value, "contract"));
            contract.put("confirmed", true); value.put("contract", contract);
        }, null, "");
        TaskDispatchQueue queue = new TaskDispatchQueue(store);
        String actionId = str(queue.enqueue(taskId, "USER_APPROVAL", ignored -> { }), "id");
        if (queue.claim(actionId, 1, ignored -> { }).isEmpty()) throw new IllegalStateException("fixture root claim missing");
        store.editTask(taskId, value -> value.put("state", "RUNNING"), null, "");
    }

    static List<Map<String, Object>> reconciliations(Map<String, Object> diagnostics, String note) {
        return objects(map(diagnostics, "reservations").get("items")).stream()
            .map(record -> obj("modelRequestId", record.get("modelRequestId"), "modelRequestLeaseId", record.get("id"),
                "expectedVersion", record.get("version"), "remoteExecutionChecked", true, "note", note))
            .toList();
    }
}
