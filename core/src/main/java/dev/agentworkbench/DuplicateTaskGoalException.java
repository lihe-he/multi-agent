package dev.agentworkbench;

/**
 * 目标冲突指向已有任务，客户端可保留当前草稿和所选资料。
 */
public final class DuplicateTaskGoalException extends ApiException {
    private final String existingTaskId;

    public DuplicateTaskGoalException(String existingTaskId, String message) {
        super(409, message);
        this.existingTaskId = existingTaskId;
    }

    public String existingTaskId() {
        return existingTaskId;
    }
}
