package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ApiException;

/**
 * 同视图续查仅接受固定引擎已有的定义和引用操作。
 */
public enum FollowupOperation {
    DEFINITION("definition"), REFERENCES("references");

    private final String wireValue;

    FollowupOperation(String wireValue) { this.wireValue = wireValue; }

    public String wireValue() { return wireValue; }

    public static FollowupOperation fromWire(Object value) {
        if ("definition".equals(value)) return DEFINITION;
        if ("references".equals(value)) return REFERENCES;
        throw new ApiException(400, "operation 只支持 definition 或 references");
    }
}
