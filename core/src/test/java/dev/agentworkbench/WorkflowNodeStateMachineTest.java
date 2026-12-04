package dev.agentworkbench;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 校验流程节点状态机的拓扑就绪推进、合法转换边界与异步事件唤醒。
 */
class WorkflowNodeStateMachineTest {
    @Test
    void advancesReadyNodesAlongDependenciesAndBlocksTerminalRollback() {
        Map<String, Map<String, Object>> nodes = Map.of(
            "investigate", obj("id", "investigate", "dependencies", List.of()),
            "reflect", obj("id", "reflect", "dependencies", List.of("investigate")),
            "implement", obj("id", "implement", "dependencies", List.of("reflect"))
        );
        List<String> order = List.of("investigate", "reflect", "implement");
        WorkflowNodeStateMachine machine = new WorkflowNodeStateMachine("run-1", order, nodes, obj());

        assertEquals(List.of("investigate"), machine.refreshReadyNodes());
        assertEquals(WorkflowNodeStateMachine.Phase.READY, machine.phase("investigate"));
        assertEquals(WorkflowNodeStateMachine.Phase.PENDING, machine.phase("reflect"));

        machine.transition("investigate", WorkflowNodeStateMachine.Phase.QUEUED, "入队");
        machine.transition("investigate", WorkflowNodeStateMachine.Phase.RUNNING, "运行中");
        assertEquals(1, machine.activeCount());
        machine.settleFromState("investigate", "SUCCEEDED", "调查完成");

        assertEquals(List.of("reflect"), machine.refreshReadyNodes());
        assertThrows(ApiException.class,
            () -> machine.transition("investigate", WorkflowNodeStateMachine.Phase.QUEUED, "禁止已完成节点回退"));

        machine.transition("reflect", WorkflowNodeStateMachine.Phase.QUEUED, "入队");
        machine.transition("reflect", WorkflowNodeStateMachine.Phase.RUNNING, "开始自检");
        machine.transition("reflect", WorkflowNodeStateMachine.Phase.REFLECTING, "补充核查");
        machine.settleFromState("reflect", "SUCCEEDED", "自检通过");

        assertEquals(List.of("implement"), machine.refreshReadyNodes());
        machine.transition("implement", WorkflowNodeStateMachine.Phase.QUEUED, "入队");
        machine.transition("implement", WorkflowNodeStateMachine.Phase.RUNNING, "实现中");
        assertFalse(machine.allSucceeded());
        machine.settleFromState("implement", "SUCCEEDED", "实现完成");
        assertTrue(machine.allSucceeded());
        assertEquals(0, machine.activeCount());
    }

    @Test
    void preservesCompletedNodesOnResumeAndWakesWaitersImmediately() throws Exception {
        Map<String, Map<String, Object>> nodes = Map.of(
            "left", obj("id", "left", "dependencies", List.of()),
            "right", obj("id", "right", "dependencies", List.of("left"))
        );
        Map<String, Object> persisted = obj("left", obj("state", "SUCCEEDED"), "right", obj("state", "PENDING"));
        WorkflowNodeStateMachine machine = new WorkflowNodeStateMachine("run-resume", List.of("left", "right"), nodes, persisted);

        assertEquals(WorkflowNodeStateMachine.Phase.SUCCEEDED, machine.phase("left"));
        assertEquals(List.of("right"), machine.refreshReadyNodes());

        long observed = machine.eventSequence();
        CompletableFuture<Void> signal = CompletableFuture.runAsync(() -> {
            try {
                Thread.sleep(20);
                machine.transition("right", WorkflowNodeStateMachine.Phase.QUEUED, "异步入队");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
        long started = System.nanoTime();
        machine.awaitChange(observed, 5000);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        signal.get(2, TimeUnit.SECONDS);
        assertTrue(elapsedMillis < 2000, "事件唤醒不应等待完整超时");
        assertEquals(WorkflowNodeStateMachine.Phase.QUEUED, machine.phase("right"));
    }

    @Test
    void doesNotRedispatchPersistedLiveOrUnknownNodesAndRetainsPauseSeparately() {
        Map<String, Map<String, Object>> nodes = Map.of(
            "live", obj("id", "live", "dependencies", List.of()),
            "unknown", obj("id", "unknown", "dependencies", List.of()),
            "paused", obj("id", "paused", "dependencies", List.of()),
            "dependent", obj("id", "dependent", "dependencies", List.of("live"))
        );
        WorkflowNodeStateMachine machine = new WorkflowNodeStateMachine("run-recovery", List.of("live", "unknown", "paused", "dependent"),
            nodes, obj("live", obj("state", "RUNNING"), "unknown", obj("state", "UNKNOWN"), "paused", obj("state", "PAUSED")));
        assertEquals(WorkflowNodeStateMachine.Phase.UNKNOWN, machine.phase("live"));
        assertEquals(WorkflowNodeStateMachine.Phase.UNKNOWN, machine.phase("unknown"));
        assertEquals(List.of("paused"), machine.refreshReadyNodes());
        machine.transition("paused", WorkflowNodeStateMachine.Phase.QUEUED, "显式接续已停止尝试");
        assertThrows(ApiException.class, () -> machine.transition("paused", WorkflowNodeStateMachine.Phase.READY, "禁止同次排队回退"));
        machine.settleFromState("paused", "PAUSED", "原请求未发出即确认暂停");
        assertEquals(WorkflowNodeStateMachine.Phase.PAUSED, machine.phase("paused"));
        assertEquals(WorkflowNodeStateMachine.Phase.PENDING, machine.phase("dependent"));
        assertFalse(machine.allSucceeded());
        assertThrows(ApiException.class, () -> machine.transition("unknown", WorkflowNodeStateMachine.Phase.QUEUED, "禁止未知重放"));
    }

    @Test
    void consumesAChangeThatHappenedBeforeWaitingWithoutLosingTheWakeup() throws Exception {
        WorkflowNodeStateMachine machine = new WorkflowNodeStateMachine("run-notification", List.of("one"),
            Map.of("one", obj("id", "one", "dependencies", List.of())), obj());
        long observed = machine.eventSequence();
        machine.signalExternalChange();
        long started = System.nanoTime();
        machine.awaitChange(observed, 5000);
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1000);
    }
}
