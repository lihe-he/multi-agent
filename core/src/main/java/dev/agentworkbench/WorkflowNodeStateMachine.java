package dev.agentworkbench;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import static dev.agentworkbench.Json.now;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.strings;

/**
 * 按单次流程运行维护节点状态机与事件唤醒，保证节点状态沿受控边界单向演进。
 */
final class WorkflowNodeStateMachine {
    /**
     * 流程节点在单次运行内的生命周期阶段。
     */
    enum Phase {
        PENDING,
        READY,
        QUEUED,
        RUNNING,
        REFLECTING,
        SUCCEEDED,
        FAILED,
        CANCELLED,
        PAUSED,
        BUDGET_EXHAUSTED,
        WAITING_INPUT,
        BLOCKED,
        UNKNOWN;

        boolean terminal() {
            return this == SUCCEEDED
                || this == FAILED
                || this == CANCELLED
                || this == PAUSED
                || this == BUDGET_EXHAUSTED
                || this == WAITING_INPUT
                || this == BLOCKED
                || this == UNKNOWN;
        }

        boolean active() {
            return this == QUEUED || this == RUNNING || this == REFLECTING;
        }
    }

    private static final Map<Phase, Set<Phase>> ALLOWED_TRANSITIONS = Map.of(
        Phase.PENDING, Set.of(Phase.READY, Phase.CANCELLED, Phase.PAUSED, Phase.WAITING_INPUT, Phase.BLOCKED, Phase.UNKNOWN),
        Phase.READY, Set.of(Phase.QUEUED, Phase.CANCELLED, Phase.PAUSED, Phase.BUDGET_EXHAUSTED, Phase.WAITING_INPUT, Phase.UNKNOWN),
        Phase.QUEUED, Set.of(Phase.RUNNING, Phase.SUCCEEDED, Phase.FAILED, Phase.CANCELLED, Phase.PAUSED, Phase.BUDGET_EXHAUSTED, Phase.WAITING_INPUT, Phase.UNKNOWN),
        Phase.RUNNING, Set.of(Phase.REFLECTING, Phase.SUCCEEDED, Phase.FAILED, Phase.CANCELLED, Phase.PAUSED, Phase.BUDGET_EXHAUSTED, Phase.WAITING_INPUT, Phase.UNKNOWN),
        Phase.REFLECTING, Set.of(Phase.SUCCEEDED, Phase.FAILED, Phase.CANCELLED, Phase.PAUSED, Phase.BUDGET_EXHAUSTED, Phase.WAITING_INPUT, Phase.UNKNOWN)
    );

    private final String workflowRunId;
    private final List<String> topologicalOrder;
    private final Map<String, List<String>> dependenciesByNode;
    private final Map<String, Phase> phases = new LinkedHashMap<>();
    private final List<Map<String, Object>> transitions = new ArrayList<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private long eventSequence;

    WorkflowNodeStateMachine(String workflowRunId, List<String> topologicalOrder, Map<String, Map<String, Object>> nodesById,
            Map<String, Object> persistedNodes) {
        this.workflowRunId = workflowRunId;
        this.topologicalOrder = List.copyOf(topologicalOrder);
        Map<String, List<String>> dependencies = new LinkedHashMap<>();
        for (String nodeId : topologicalOrder) {
            Map<String, Object> node = nodesById.get(nodeId);
            dependencies.put(nodeId, List.copyOf(strings(node.get("dependencies"))));
            String persisted = persistedNodes == null || !(persistedNodes.get(nodeId) instanceof Map<?, ?> state)
                ? "PENDING"
                : String.valueOf(state.get("state"));
            Phase initial = switch (persisted) {
                case "SUCCEEDED" -> Phase.SUCCEEDED;
                case "PENDING", "FAILED", "PAUSED", "CANCELLED", "BUDGET_EXHAUSTED", "WAITING_INPUT", "BLOCKED" -> Phase.PENDING;
                default -> Phase.UNKNOWN;
            };
            phases.put(nodeId, initial);
        }
        this.dependenciesByNode = Map.copyOf(dependencies);
        refreshReadyNodes();
    }

    /**
     * 根据已完成依赖将等待中的节点推进为就绪态，并返回当前可派发的有序节点列表。
     */
    List<String> refreshReadyNodes() {
        lock.lock();
        try {
            List<String> readyNodes = new ArrayList<>();
            for (String nodeId : topologicalOrder) {
                Phase current = phases.get(nodeId);
                if (current == Phase.PENDING && dependenciesSatisfied(nodeId)) {
                    recordTransition(nodeId, Phase.PENDING, Phase.READY, "前置依赖已完成");
                    current = Phase.READY;
                }
                if (current == Phase.READY) {
                    readyNodes.add(nodeId);
                }
            }
            return readyNodes;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 校验并执行节点状态转换，唤醒等待状态变化的主协调线程。
     */
    void transition(String nodeId, Phase target, String reason) {
        lock.lock();
        try {
            Phase current = phases.get(nodeId);
            if (current == null) {
                throw new ApiException(409, "未知流程节点：" + nodeId);
            }
            if (current == target) {
                return;
            }
            if (current.terminal()) {
                if (target == Phase.UNKNOWN && current != Phase.SUCCEEDED) {
                    recordTransition(nodeId, current, Phase.UNKNOWN, reason);
                    return;
                }
                throw new ApiException(409, "节点已进入终态，禁止回退或重复派发：" + nodeId + " (" + current + " -> " + target + ")");
            }
            Set<Phase> allowed = ALLOWED_TRANSITIONS.getOrDefault(current, Set.of());
            if (!allowed.contains(target)) {
                throw new ApiException(409, "非法的节点状态转换：" + nodeId + " (" + current + " -> " + target + ")");
            }
            recordTransition(nodeId, current, target, reason);
            if (target == Phase.SUCCEEDED) {
                refreshReadyNodes();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 根据持久层最终状态更新节点终态。
     */
    void settleFromState(String nodeId, String persistedState, String reason) {
        Phase target = switch (persistedState) {
            case "SUCCEEDED" -> Phase.SUCCEEDED;
            case "CANCELLED" -> Phase.CANCELLED;
            case "PAUSED" -> Phase.PAUSED;
            case "BUDGET_EXHAUSTED" -> Phase.BUDGET_EXHAUSTED;
            case "WAITING_INPUT" -> Phase.WAITING_INPUT;
            case "UNKNOWN" -> Phase.UNKNOWN;
            default -> Phase.FAILED;
        };
        transition(nodeId, target, reason);
    }

    Phase phase(String nodeId) {
        lock.lock();
        try {
            Phase current = phases.get(nodeId);
            if (current == null) {
                throw new ApiException(409, "未知流程节点：" + nodeId);
            }
            return current;
        } finally {
            lock.unlock();
        }
    }

    boolean allSucceeded() {
        lock.lock();
        try {
            return topologicalOrder.stream().allMatch(id -> phases.get(id) == Phase.SUCCEEDED);
        } finally {
            lock.unlock();
        }
    }

    int activeCount() {
        lock.lock();
        try {
            return (int) phases.values().stream().filter(Phase::active).count();
        } finally {
            lock.unlock();
        }
    }

    long eventSequence() {
        lock.lock();
        try {
            return eventSequence;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 主动唤醒等待循环（例如取消信号或外部停止请求到达时）。
     */
    void signalExternalChange() {
        lock.lock();
        try {
            eventSequence++;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 在观察序号未变化时有界等待下一次状态事件，避免固定睡眠轮询。
     */
    void awaitChange(long observedSequence, long timeoutMillis) throws InterruptedException {
        if (timeoutMillis <= 0) {
            return;
        }
        lock.lock();
        try {
            if (eventSequence != observedSequence) {
                return;
            }
            changed.await(timeoutMillis, TimeUnit.MILLISECONDS);
        } finally {
            lock.unlock();
        }
    }

    Map<String, Object> summary() {
        lock.lock();
        try {
            Map<String, String> snapshot = new LinkedHashMap<>();
            phases.forEach((id, phase) -> snapshot.put(id, phase.name()));
            return obj(
                "workflowRunId", workflowRunId,
                "traceScope", "CURRENT_COORDINATOR_EXECUTION",
                "eventSequence", eventSequence,
                "phases", snapshot,
                "transitionCount", transitions.size(),
                "transitions", List.copyOf(transitions)
            );
        } finally {
            lock.unlock();
        }
    }

    private boolean dependenciesSatisfied(String nodeId) {
        for (String dependency : dependenciesByNode.getOrDefault(nodeId, List.of())) {
            if (phases.get(dependency) != Phase.SUCCEEDED) {
                return false;
            }
        }
        return true;
    }

    private void recordTransition(String nodeId, Phase from, Phase to, String reason) {
        phases.put(nodeId, to);
        eventSequence++;
        if (transitions.size() < 512) {
            transitions.add(obj(
                "sequence", eventSequence,
                "nodeId", nodeId,
                "from", from.name(),
                "to", to.name(),
                "reason", reason == null ? "" : reason,
                "at", now()
            ));
        }
        changed.signalAll();
    }
}
