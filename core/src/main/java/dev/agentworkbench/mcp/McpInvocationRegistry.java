package dev.agentworkbench.mcp;

import dev.agentworkbench.ExternalWaitDiagnostics;
import dev.agentworkbench.ResourceManager.LeaseSnapshot;
import dev.agentworkbench.ResourceManager.ResourceOwner;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static dev.agentworkbench.Json.id;
import static dev.agentworkbench.Json.now;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;

/**
 * 登记锁只保护本地调用观察，不调用账本、资源管理器、传输或进程接口。
 */
final class McpInvocationRegistry {
    private final Object monitor = new Object();
    private final Map<String, Invocation> invocations = new LinkedHashMap<>();
    private final Map<String, Map<String, Object>> retained = new LinkedHashMap<>();

    Invocation begin(String serverId, String kind, String serverIdentity, Integer configVersion, Map<String, Object> source) {
        Invocation invocation = new Invocation(id(), serverId, kind, serverIdentity, configVersion, ExternalWaitDiagnostics.source(source));
        synchronized (monitor) { invocations.put(invocation.id, invocation); }
        return invocation;
    }

    Map<String, Object> snapshot(int limit) {
        synchronized (monitor) {
            String capturedAt = now();
            List<Map<String, Object>> holders = new ArrayList<>(), waiters = new ArrayList<>();
            Map<String, String> serverHolders = new LinkedHashMap<>();
            int transitions = 0;
            for (Invocation invocation : invocations.values()) {
                if ("HELD".equals(invocation.phase)) {
                    serverHolders.put(invocation.serverId, invocation.id);
                    Map<String, Object> holder = invocation.view();
                    holder.put("acquiredAt", invocation.acquiredAt);
                    holders.add(holder);
                } else if ("ACQUIRING".equals(invocation.phase) || "RELEASING".equals(invocation.phase)) transitions++;
            }
            for (Invocation invocation : invocations.values()) if ("WAITING".equals(invocation.phase)) {
                Map<String, Object> waiter = invocation.view();
                waiter.putAll(obj("waitingSince", invocation.waitingSince, "holderInvocationId", serverHolders.getOrDefault(invocation.serverId, "")));
                waiters.add(waiter);
            }
            Map<String, Object> holderSegment = ExternalWaitDiagnostics.segment("LOCAL_MCP_SERVICE_HOLDERS", capturedAt, "REGISTERED_LIFECYCLE_OBSERVATIONS", holders, limit);
            Map<String, Object> waiterSegment = ExternalWaitDiagnostics.segment("LOCAL_MCP_SERVICE_WAITERS", capturedAt, "REGISTERED_LIFECYCLE_OBSERVATIONS", waiters, limit);
            holderSegment.put("transitionCount", transitions);
            waiterSegment.put("transitionCount", transitions);
            return obj("serviceHolders", holderSegment, "serviceWaiters", waiterSegment,
                "retainedTransports", ExternalWaitDiagnostics.segment("LOCAL_MCP_RETAINED_TRANSPORTS", capturedAt, "LAST_RECORDED_LOCAL_STOP_FACTS", new ArrayList<>(retained.values()), limit));
        }
    }

    final class Invocation {
        private final String id;
        private final String serverId;
        private final String kind;
        private final String registeredAt = now();
        private String serverIdentity;
        private Integer serverConfigVersion;
        private Map<String, Object> source;
        private String operationId = "";
        private String phase = "ACQUIRING";
        private String acquiredAt = "";
        private String waitingSince = "";
        private LeaseSnapshot resourceLease;

        private Invocation(String id, String serverId, String kind, String serverIdentity, Integer configVersion, Map<String, Object> source) {
            this.id = id;
            this.serverId = serverId;
            this.kind = kind;
            this.serverIdentity = serverIdentity;
            this.serverConfigVersion = configVersion;
            this.source = source;
        }

        void waiting() {
            synchronized (monitor) {
                if (invocations.get(id) != this || !"ACQUIRING".equals(phase)) return;
                phase = "WAITING";
                waitingSince = now();
            }
        }

        void acquired() {
            synchronized (monitor) {
                phase = "HELD";
                acquiredAt = now();
            }
        }

        void identify(String identity, int configVersion, Map<String, Object> originalSource) {
            Map<String, Object> safeSource = ExternalWaitDiagnostics.source(originalSource);
            synchronized (monitor) {
                serverIdentity = identity;
                serverConfigVersion = configVersion;
                source = safeSource;
            }
        }

        void operationPersisted(Map<String, Object> operation) {
            String persistedId = str(operation, "id");
            Map<String, Object> safeSource = ExternalWaitDiagnostics.source(operation);
            synchronized (monitor) {
                operationId = persistedId;
                Map<String, Object> combined = new LinkedHashMap<>(source);
                combined.putAll(safeSource);
                source = ExternalWaitDiagnostics.source(combined);
            }
        }

        ResourceOwner owner() {
            synchronized (monitor) {
                return new ResourceOwner("mcp-invocation:" + id, str(source, "taskId"), str(source, "taskExecutionId"), str(source, "agentRunId"), operationId);
            }
        }

        void resourceGranted(LeaseSnapshot lease) { synchronized (monitor) { resourceLease = lease; } }
        void releasing() { synchronized (monitor) { phase = "RELEASING"; } }
        void finished() { synchronized (monitor) { invocations.remove(id, this); } }

        void stopObserved(LeaseSnapshot lease, String closeRequestedAt, boolean stopConfirmed, String observedAt) {
            synchronized (monitor) {
                Map<String, Object> observation = identity();
                observation.putAll(obj("resourceLease", lease, "closeRequested", true, "closeRequestedAt", closeRequestedAt,
                    "stopConfirmed", stopConfirmed, "stopObservedAt", observedAt, "capacityReleased", false));
                retained.put(id, Collections.unmodifiableMap(observation));
            }
        }

        void resourceReleased(String leaseId) {
            synchronized (monitor) {
                if (resourceLease != null && leaseId.equals(resourceLease.leaseId())) resourceLease = null;
                retained.remove(id);
            }
        }

        private Map<String, Object> identity() {
            return obj("invocationId", id, "invocationKind", kind, "serverId", serverId, "serverIdentity", serverIdentity,
                "serverConfigVersion", serverConfigVersion, "owner", owner(), "source", source, "operationId", operationId);
        }

        private Map<String, Object> view() {
            Map<String, Object> result = identity();
            result.putAll(obj("registeredAt", registeredAt, "resourceLease", resourceLease));
            return result;
        }
    }
}
