package dev.agentworkbench.runtime;

import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * 请求派发前原子承诺预算与身份，收到结果后保存观测；普通预算回调仍可使用。
 */
public interface ModelCallObserver extends BooleanSupplier {
    boolean begin(Map<String, Object> metadata);
    void end(Map<String, Object> observation);
    /**
     * 一次 API 传输的容量作用域独立于工具会话；核心实现持久绑定远端授予。
     */
    default AutoCloseable acquireApiRequest() { return tools() == null ? () -> {} : tools().acquireModel(); }
    default String activeModelRequestId() { return ""; }
    default String activeModelRequestLeaseId() { return ""; }
    default AgentToolSession tools() { return null; }
    default String lastRequestId() { return ""; }

    /**
     * 仅根任务的实施与修复运行携带用户确认的文件步骤。
     */
    default List<Map<String, Object>> editSteps() { return List.of(); }

    /**
     * 无工具调用的成功输出可申请一次只读核查；空决定结束当前运行。
     */
    default Map<String, Object> completionCheck(String output) { return Map.of(); }

    default boolean hasCompletionCheck() { return false; }

    /**
     * 只有获得任务显式检索选择的原模型阶段才由核心构造最终 HTTP 请求。
     */
    default boolean hasRetrievalSelection() { return false; }

    /**
     * 先复核候选再承诺预算；READY 回执携带需要原样发送的请求正文。
     */
    default Map<String, Object> beginSelectedApiRequest(Map<String, Object> metadata) {
        throw new IllegalStateException("当前模型运行没有检索选择");
    }

    /**
     * 上下文摘要落入历史前由核心执行凭据脱敏。
     */
    default String redactContextSummary(String summary) { return summary; }

    /**
     * 保存独立的摘要校验和应用终态，不改写供应商请求回执。
     */
    default void contextCompactionFinished(String requestId, String state, Map<String, Object> details) { }

    /**
     * 可选的阶段输入只由核心按原领取投影，不从模型或 Worker 参数取得。
     */
    default Map<String, Object> stageInput(Map<String, Object> lease) { return Map.of(); }

    /**
     * 原生阶段输入工具只有取得本次核心消费回执后才可支撑成功终态。
     */
    default Map<String, Object> stageInputReceipt() { return Map.of(); }

    /**
     * 文件检查点上下文由原核心提供，不从模型参数取得。
     */
    default Map<String, Object> checkpointContext() { return Map.of(); }

    /**
     * 工具完成后单独发布文件快照，保存失败不改写原工具回执。
     */
    default void checkpoint(Map<String, Object> descriptor) { }

    @Override
    default boolean getAsBoolean() { return begin(Map.of()); }
}
