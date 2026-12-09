package dev.agentworkbench;

import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * 全量资源申请采用原子授予，等待时不持有临时预留，避免反向申请互锁。
 */
@Component
public class ResourceManager {
    private static final int RETAINED_CYCLES = 32;
    private final Map<String, Integer> used = new HashMap<>();
    private final Map<String, Integer> capacities = new HashMap<>(Map.of("model", 2, "tool", 2, "process", 4));
    private final Map<String, Lease> leases = new LinkedHashMap<>();
    private final Map<String, ResourceRequest> requests = new LinkedHashMap<>();
    private final Map<String, DependencyWaitSnapshot> dependencies = new LinkedHashMap<>();
    private final Deque<CycleReport> rejectedCycles = new ArrayDeque<>();
    private final ReentrantLock reservations = new ReentrantLock();
    private final Condition changed = reservations.newCondition();
    private long sequence;
    private String admissionFailure = "";

    public Lease acquire(Map<String, Integer> requested, BooleanSupplier cancelled) {
        ResourceOwner owner = new ResourceOwner(id("anonymous"), "", "", "", "");
        return acquire(owner, requested, cancelled);
    }

    public Lease acquire(ResourceOwner owner, Map<String, Integer> requested, BooleanSupplier cancelled) {
        Objects.requireNonNull(owner, "资源申请缺少执行主体");
        Objects.requireNonNull(cancelled, "资源申请缺少停止检查");
        reservations.lock();
        try {
            ResourceRequest request = registerRequest(owner, requested);
            try {
                awaitAvailable(request, cancelled);
                Lease lease = new Lease(new LeaseSnapshot(id("lease"), request.requestId(), owner, request.resources(), ++sequence, Instant.now()));
                registerGranted(request, List.of(lease));
                return lease;
            } finally {
                requests.remove(request.requestId());
                changed.signalAll();
            }
        } finally {
            reservations.unlock();
        }
    }

    /**
     * 模型与本地执行容量全量准入一次，远端预约和本地作用域分别归还。
     */
    public ModelRequestGrant acquireModelRequest(ResourceOwner owner, String routeId, BooleanSupplier cancelled) {
        return acquireModelRequest(owner, routeId, cancelled, null);
    }

    /**
     * 本核心授予与共享预约使用同一原租约；共享容量不足时先归还本地授予再等待。
     */
    ModelRequestGrant acquireModelRequest(ResourceOwner owner, String routeId, BooleanSupplier cancelled, ModelReservation preparation) {
        Objects.requireNonNull(owner, "模型申请缺少执行主体");
        Objects.requireNonNull(cancelled, "模型申请缺少停止检查");
        String routeResource = "route:" + modelRouteId(routeId);
        reservations.lock();
        try {
            ResourceRequest request = registerRequest(owner, Map.of("model", 1, "process", 1, routeResource, 1));
            try {
                while (true) {
                    awaitAvailable(request, cancelled);
                    Instant grantedAt = Instant.now();
                    Lease local = new Lease(new LeaseSnapshot(id("lease"), request.requestId(), owner, Map.of("process", 1), ++sequence, grantedAt));
                    Lease remote = new Lease(new LeaseSnapshot(id("lease"), request.requestId(), owner, Map.of("model", 1, routeResource, 1), ++sequence, grantedAt));
                    ModelRequestGrant grant = new ModelRequestGrant(remote, local);
                    registerGranted(request, List.of(remote, local));
                    requests.remove(request.requestId());
                    boolean prepared = false;
                    try {
                        prepared = preparation == null || prepareModelOutsideLock(preparation, remote.snapshot(), cancelled);
                        if (prepared) return grant;
                    } finally {
                        if (!prepared) {
                            local.close();
                            remote.close();
                        }
                    }
                    requests.put(request.requestId(), request);
                    try {
                        changed.await(100, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new CancellationException("共享模型容量等待已中断");
                    }
                }
            } finally {
                requests.remove(request.requestId());
                changed.signalAll();
            }
        } finally {
            reservations.unlock();
        }
    }

    private boolean prepareModelOutsideLock(ModelReservation preparation, LeaseSnapshot remote, BooleanSupplier cancelled) {
        reservations.unlock();
        try {
            boolean prepared = preparation.tryPrepare(remote);
            if (prepared && !cancelled.getAsBoolean() && !Thread.currentThread().isInterrupted()) return true;
            preparation.abort(remote);
            if (prepared) throw new CancellationException("原模型请求在绑定前已停止");
            return false;
        } catch (RuntimeException exception) {
            try { preparation.abort(remote); }
            catch (RuntimeException abortFailure) {
                blockAdmission("共享模型预约未确认归还，停止新增准入");
                exception.addSuppressed(abortFailure);
            }
            throw exception;
        } finally {
            reservations.lock();
        }
    }

    interface ModelReservation {
        boolean tryPrepare(LeaseSnapshot remote);
        void abort(LeaseSnapshot remote);
    }

    private ResourceRequest registerRequest(ResourceOwner owner, Map<String, Integer> requested) {
        requireAdmission();
        Map<String, Integer> ordered = validate(requested);
        ResourceRequest request = new ResourceRequest(id("request"), owner, ordered, ++sequence, Instant.now());
        requests.put(request.requestId(), request);
        return request;
    }

    private void awaitAvailable(ResourceRequest request, BooleanSupplier cancelled) {
        while (true) {
            requireAdmission();
            if (cancelledOutsideLock(cancelled) || Thread.currentThread().isInterrupted()) {
                throw new CancellationException("根任务已停止");
            }
            requireAdmission();
            if (available(request.resources(), freeResources())) {
                return;
            }
            rejectCycle(request.requestId(), "RESOURCE", request.owner());
            try {
                changed.await(100, TimeUnit.MILLISECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new CancellationException("资源等待已中断");
            }
        }
    }

    private void registerGranted(ResourceRequest request, List<Lease> granted) {
        Map<String, Integer> originalUsage = new HashMap<>(used);
        Map<String, Integer> totalUsage = new HashMap<>(used);
        request.resources().forEach((resource, count) -> totalUsage.merge(resource, count, Integer::sum));
        try {
            for (Lease lease : granted) {
                if (leases.putIfAbsent(lease.leaseId(), lease) != null) {
                    throw new ApiException(409, "资源授予的租约编号已存在");
                }
            }
            used.clear();
            used.putAll(totalUsage);
        } catch (RuntimeException | Error exception) {
            for (Lease lease : granted) {
                leases.remove(lease.leaseId(), lease);
            }
            used.clear();
            used.putAll(originalUsage);
            throw exception;
        }
    }

    /**
     * 依赖只覆盖真实等待区间；关闭原句柄不会移除同一主体的其他等待。
     */
    public DependencyWait dependencyWait(ResourceOwner owner, ResourceOwner target, String reason) {
        Objects.requireNonNull(owner, "依赖等待缺少执行主体");
        Objects.requireNonNull(target, "依赖等待缺少目标主体");
        reservations.lock();
        try {
            DependencyWaitSnapshot snapshot = new DependencyWaitSnapshot(id("wait"), owner, target, reason == null ? "" : reason, ++sequence, Instant.now());
            dependencies.put(snapshot.waitId(), snapshot);
            try {
                rejectCycle(snapshot.waitId(), "DEPENDENCY", owner);
                changed.signalAll();
                return new DependencyWait(snapshot);
            } catch (RuntimeException exception) {
                dependencies.remove(snapshot.waitId());
                changed.signalAll();
                throw exception;
            }
        } finally {
            reservations.unlock();
        }
    }

    public int activeModels() {
        reservations.lock();
        try {
            return used.getOrDefault("model", 0);
        } finally {
            reservations.unlock();
        }
    }

    public Map<String, Integer> snapshot() {
        reservations.lock();
        try {
            return Map.copyOf(used);
        } finally {
            reservations.unlock();
        }
    }

    public AdmissionState admission() {
        reservations.lock();
        try {
            return new AdmissionState(!admissionFailure.isEmpty(), admissionFailure);
        } finally {
            reservations.unlock();
        }
    }

    public ResourceDiagnostics diagnostics() {
        reservations.lock();
        try {
            List<LeaseSnapshot> holders = leaseSnapshots();
            Map<String, Integer> free = freeResources();
            List<BlockedRequest> blocked = new ArrayList<>();
            for (ResourceRequest request : requests.values()) {
                Map<String, Integer> missing = missingResources(request.resources(), free);
                if (!missing.isEmpty()) {
                    List<LeaseSnapshot> blocking = holders.stream().filter(lease -> lease.resources().keySet().stream().anyMatch(missing::containsKey)).toList();
                    blocked.add(new BlockedRequest(request.requestId(), request.owner(), missing, blocking));
                }
            }
            return new ResourceDiagnostics(knownCapacities(), used, holders, new ArrayList<>(requests.values()),
                new ArrayList<>(dependencies.values()), blocked, new ArrayList<>(rejectedCycles), new AdmissionState(!admissionFailure.isEmpty(), admissionFailure));
        } finally {
            reservations.unlock();
        }
    }

    /**
     * 显式登记的逻辑容量不可变，不能覆盖模型、工具或其他内部资源。
     */
    void configureDeclaredCapacities(Map<String, Integer> definitions) {
        reservations.lock();
        try {
            for (var entry : definitions.entrySet()) {
                String key = entry.getKey();
                Integer capacity = entry.getValue();
                if (key == null || !key.matches("declared:[0-9a-f-]{36}") || capacity == null || capacity < 1 || capacity > 64
                        || capacities.containsKey(key) && !capacities.get(key).equals(capacity)) {
                    throw new ApiException(409, "登记的逻辑资源容量无效或已经变化");
                }
            }
            capacities.putAll(definitions);
            changed.signalAll();
        } finally {
            reservations.unlock();
        }
    }

    /**
     * 恢复整组原租约时先核对全部身份和总容量，失败不留下部分占用。
     */
    Map<String, Lease> restoreDeclaredLeases(List<LeaseSnapshot> snapshots) {
        reservations.lock();
        try {
            Map<String, LeaseSnapshot> restore = new LinkedHashMap<>();
            Set<String> requestIds = new LinkedHashSet<>();
            Map<String, Integer> totals = new HashMap<>(used);
            for (LeaseSnapshot snapshot : snapshots) {
                if (snapshot == null || snapshot.leaseId() == null || snapshot.leaseId().isBlank()
                        || snapshot.requestId() == null || snapshot.requestId().isBlank() || snapshot.owner() == null
                        || snapshot.grantedAt() == null || snapshot.sequence() < 1 || snapshot.resources().isEmpty()
                        || snapshot.resources().keySet().stream().anyMatch(key -> !key.startsWith("declared:") || !capacities.containsKey(key))
                        || restore.putIfAbsent(snapshot.leaseId(), snapshot) != null || !requestIds.add(snapshot.requestId())
                        || requests.containsKey(snapshot.requestId())) {
                    throw new ApiException(409, "逻辑资源恢复的原租约或请求身份不完整或重复");
                }
                validate(snapshot.resources());
                Lease existing = leases.get(snapshot.leaseId());
                if (existing != null && !existing.snapshot.equals(snapshot)
                        || leases.values().stream().anyMatch(lease -> lease.requestId().equals(snapshot.requestId()) && !lease.leaseId().equals(snapshot.leaseId()))) {
                    throw new ApiException(409, "逻辑资源恢复与当前租约身份冲突");
                }
                if (existing == null) snapshot.resources().forEach((key, count) -> totals.merge(key, count, Integer::sum));
            }
            if (totals.entrySet().stream().anyMatch(entry -> entry.getValue() > capacity(entry.getKey()))) {
                throw new ApiException(409, "逻辑资源恢复的总占用超过登记容量");
            }
            Map<String, Lease> restored = new LinkedHashMap<>();
            for (LeaseSnapshot snapshot : restore.values()) {
                Lease lease = leases.computeIfAbsent(snapshot.leaseId(), ignored -> new Lease(snapshot));
                restored.put(snapshot.leaseId(), lease);
                sequence = Math.max(sequence, snapshot.sequence());
            }
            used.clear();
            used.putAll(totals);
            changed.signalAll();
            return Map.copyOf(restored);
        } finally {
            reservations.unlock();
        }
    }

    /**
     * 启动准入前只恢复原模型与路由预约，本地进程授予不恢复。
     */
    Map<String, Lease> restoreModelRequestLeases(List<LeaseSnapshot> snapshots) {
        if (snapshots == null) {
            throw new ApiException(409, "模型预约恢复缺少原租约集合");
        }
        reservations.lock();
        try {
            Map<String, LeaseSnapshot> restore = new LinkedHashMap<>();
            Set<String> requestIds = new LinkedHashSet<>();
            Map<String, Integer> totals = new HashMap<>(used);
            for (LeaseSnapshot snapshot : snapshots) {
                validateModelRequestSnapshot(snapshot);
                if (restore.putIfAbsent(snapshot.leaseId(), snapshot) != null || !requestIds.add(snapshot.requestId())
                        || requests.containsKey(snapshot.requestId())) {
                    throw new ApiException(409, "模型预约恢复的原租约或请求身份重复");
                }
                Lease existing = leases.get(snapshot.leaseId());
                if (existing != null && !existing.snapshot.equals(snapshot)
                        || leases.values().stream().anyMatch(lease -> lease.requestId().equals(snapshot.requestId()) && !lease.leaseId().equals(snapshot.leaseId()))) {
                    throw new ApiException(409, "模型预约恢复与当前租约身份冲突");
                }
                if (existing == null) {
                    snapshot.resources().forEach((resource, count) -> totals.merge(resource, count, Integer::sum));
                }
            }
            if (totals.entrySet().stream().anyMatch(entry -> entry.getValue() > capacity(entry.getKey()))) {
                throw new ApiException(409, "模型预约恢复的总占用超过容量");
            }
            Map<String, Lease> restored = new LinkedHashMap<>();
            for (LeaseSnapshot snapshot : restore.values()) {
                Lease lease = leases.get(snapshot.leaseId());
                restored.put(snapshot.leaseId(), lease == null ? new Lease(snapshot) : lease);
            }
            Map<String, Lease> result = Map.copyOf(restored);
            Map<String, Lease> originalLeases = new LinkedHashMap<>(leases);
            Map<String, Integer> originalUsage = new HashMap<>(used);
            try {
                leases.putAll(restored);
                used.clear();
                used.putAll(totals);
            } catch (RuntimeException | Error exception) {
                leases.clear();
                leases.putAll(originalLeases);
                used.clear();
                used.putAll(originalUsage);
                throw exception;
            }
            for (LeaseSnapshot snapshot : restore.values()) {
                sequence = Math.max(sequence, snapshot.sequence());
            }
            changed.signalAll();
            return result;
        } finally {
            reservations.unlock();
        }
    }

    private void validateModelRequestSnapshot(LeaseSnapshot snapshot) {
        if (snapshot == null || !stableIdentity(snapshot.leaseId()) || !stableIdentity(snapshot.requestId())
                || snapshot.grantedAt() == null || snapshot.sequence() < 1 || snapshot.resources().size() != 2
                || !Integer.valueOf(1).equals(snapshot.resources().get("model"))) {
            throw new ApiException(409, "模型预约恢复的原租约或授予信息无效");
        }
        ResourceOwner owner = snapshot.owner();
        if (owner == null || !stableIdentity(owner.taskId()) || !stableIdentity(owner.taskExecutionId())
                || !stableIdentity(owner.agentRunId()) || !owner.ownerId().equals("agent:" + owner.taskId() + ":" + owner.agentRunId())
                || !owner.operationId().isEmpty() && !stableIdentity(owner.operationId())) {
            throw new ApiException(409, "模型预约恢复缺少原 Agent 执行主体");
        }
        String routeResource = "";
        for (String resource : snapshot.resources().keySet()) {
            if (!"model".equals(resource)) {
                routeResource = resource;
            }
        }
        if (routeResource == null || !routeResource.startsWith("route:") || !Integer.valueOf(1).equals(snapshot.resources().get(routeResource))) {
            throw new ApiException(409, "模型预约恢复只能包含原模型与路由容量");
        }
        modelRouteId(routeResource.substring("route:".length()));
    }

    private static boolean stableIdentity(String value) {
        return value != null && !value.isBlank() && value.codePoints().noneMatch(character -> Character.isWhitespace(character) || Character.isSpaceChar(character));
    }

    private static String modelRouteId(String routeId) {
        if (!stableIdentity(routeId) || routeId.indexOf(':') >= 0) {
            throw new ApiException(409, "模型路由编号必须非空且不含空白或资源键前缀");
        }
        return routeId;
    }

    void blockAdmission(String reason) {
        reservations.lock();
        try {
            if (admissionFailure.isEmpty()) admissionFailure = required(reason, "资源恢复失败原因");
            changed.signalAll();
        } finally {
            reservations.unlock();
        }
    }

    private void requireAdmission() {
        if (!admissionFailure.isEmpty()) throw new ApiException(503, "资源恢复未通过核对，已封闭新准入：" + admissionFailure);
    }

    private Map<String, Integer> validate(Map<String, Integer> requested) {
        if (requested == null) {
            throw new ApiException(409, "资源需求不能为空");
        }
        Map<String, Integer> ordered = new TreeMap<>();
        for (var entry : requested.entrySet()) {
            String resource = entry.getKey();
            Integer count = entry.getValue();
            if (resource == null || resource.isBlank() || !resource.equals(resource.trim()) || count == null
                || count < 1 || count > capacity(resource)) {
                throw new ApiException(409, "资源需求无法满足：" + resource);
            }
            ordered.put(resource, count);
        }
        return immutableMap(ordered);
    }

    /**
     * 停止检查可能访问持久存储，不能在资源锁内等待其他业务锁。
     */
    private boolean cancelledOutsideLock(BooleanSupplier cancelled) {
        reservations.unlock();
        try {
            return cancelled.getAsBoolean();
        } finally {
            reservations.lock();
        }
    }

    private int capacity(String resource) {
        return capacities.getOrDefault(resource, 1);
    }

    private Map<String, Integer> knownCapacities() {
        Map<String, Integer> known = new TreeMap<>(capacities);
        used.keySet().forEach(resource -> known.putIfAbsent(resource, capacity(resource)));
        requests.values().forEach(request -> request.resources().keySet().forEach(resource -> known.putIfAbsent(resource, capacity(resource))));
        return known;
    }

    private Map<String, Integer> freeResources() {
        Map<String, Integer> free = knownCapacities();
        free.replaceAll((resource, capacity) -> capacity - used.getOrDefault(resource, 0));
        return free;
    }

    private boolean available(Map<String, Integer> demand, Map<String, Integer> free) {
        return demand.entrySet().stream().allMatch(entry -> entry.getValue() <= free.getOrDefault(entry.getKey(), capacity(entry.getKey())));
    }

    private Map<String, Integer> missingResources(Map<String, Integer> demand, Map<String, Integer> free) {
        Map<String, Integer> missing = new TreeMap<>();
        demand.forEach((resource, count) -> {
            int shortage = count - free.getOrDefault(resource, capacity(resource));
            if (shortage > 0) {
                missing.put(resource, shortage);
            }
        });
        return missing;
    }

    private List<LeaseSnapshot> leaseSnapshots() {
        return leases.values().stream().map(lease -> lease.snapshot).toList();
    }

    /**
     * 可继续的主体先在分析副本中归还持有量，容量大于一时不能直接按持有者边判环。
     */
    private void rejectCycle(String newestId, String kind, ResourceOwner owner) {
        List<LeaseSnapshot> holders = leaseSnapshots();
        Map<String, Map<String, Integer>> allocations = new LinkedHashMap<>();
        Set<String> unfinished = new LinkedHashSet<>();
        for (LeaseSnapshot holder : holders) {
            String ownerId = holder.owner().ownerId();
            unfinished.add(ownerId);
            Map<String, Integer> allocation = allocations.computeIfAbsent(ownerId, ignored -> new HashMap<>());
            holder.resources().forEach((resource, count) -> allocation.merge(resource, count, Integer::sum));
        }
        requests.values().forEach(request -> unfinished.add(request.owner().ownerId()));
        dependencies.values().forEach(wait -> {
            unfinished.add(wait.owner().ownerId());
            unfinished.add(wait.target().ownerId());
        });
        Map<String, Integer> work = freeResources();
        boolean progressed;
        do {
            progressed = false;
            for (String ownerId : new ArrayList<>(unfinished)) {
                if (canFinish(ownerId, unfinished, work)) {
                    allocations.getOrDefault(ownerId, Map.of()).forEach((resource, count) -> work.merge(resource, count, Integer::sum));
                    unfinished.remove(ownerId);
                    progressed = true;
                }
            }
        } while (progressed);
        if (!unfinished.contains(owner.ownerId())) {
            return;
        }
        Map<String, List<CycleEdge>> graph = waitGraph(unfinished, work, holders, allocations);
        List<CycleEdge> cycle = newestCycle(owner.ownerId(), newestId, graph);
        if (cycle.isEmpty() || !latestWait(newestId, cycle)) {
            return;
        }
        CycleReport report = new CycleReport(newestId, kind, owner, cycle, Instant.now());
        rejectedCycles.addLast(report);
        while (rejectedCycles.size() > RETAINED_CYCLES) {
            rejectedCycles.removeFirst();
        }
        throw new ResourceCycleException("RESOURCE".equals(kind) ? newestId : "", "DEPENDENCY".equals(kind) ? newestId : "", report);
    }

    private boolean latestWait(String newestId, List<CycleEdge> cycle) {
        long newestSequence = waitSequence(newestId);
        return cycle.stream().allMatch(edge -> waitSequence(edge.waitId()) <= newestSequence);
    }

    private long waitSequence(String waitId) {
        ResourceRequest request = requests.get(waitId);
        if (request != null) {
            return request.sequence();
        }
        DependencyWaitSnapshot dependency = dependencies.get(waitId);
        return dependency == null ? -1 : dependency.sequence();
    }

    /**
     * 同主体有多个并行申请时，任一完整需求可推进就不判其已互锁。
     */
    private boolean canFinish(String ownerId, Set<String> unfinished, Map<String, Integer> work) {
        for (DependencyWaitSnapshot wait : dependencies.values()) {
            if (ownerId.equals(wait.owner().ownerId()) && unfinished.contains(wait.target().ownerId())) {
                return false;
            }
        }
        boolean pending = false;
        for (ResourceRequest request : requests.values()) {
            if (ownerId.equals(request.owner().ownerId())) {
                pending = true;
                if (available(request.resources(), work)) {
                    return true;
                }
            }
        }
        return !pending;
    }

    private Map<String, List<CycleEdge>> waitGraph(Set<String> unfinished, Map<String, Integer> work, List<LeaseSnapshot> holders,
        Map<String, Map<String, Integer>> allocations) {
        Map<String, List<CycleEdge>> graph = new LinkedHashMap<>();
        for (ResourceRequest request : requests.values()) {
            if (!unfinished.contains(request.owner().ownerId())) {
                continue;
            }
            for (String resource : missingResources(request.resources(), work).keySet()) {
                for (LeaseSnapshot holder : holders) {
                    if (unfinished.contains(holder.owner().ownerId()) && holder.resources().containsKey(resource)) {
                        boolean sameOwner = request.owner().ownerId().equals(holder.owner().ownerId());
                        int alreadyHeld = allocations.getOrDefault(request.owner().ownerId(), Map.of()).getOrDefault(resource, 0);
                        if (sameOwner && alreadyHeld + request.resources().get(resource) <= capacity(resource)) {
                            continue;
                        }
                        CycleEdge edge = new CycleEdge(request.owner(), holder.owner(), "RESOURCE", request.requestId(), List.of(resource), List.of(holder.leaseId()));
                        graph.computeIfAbsent(request.owner().ownerId(), ignored -> new ArrayList<>()).add(edge);
                    }
                }
            }
        }
        for (DependencyWaitSnapshot wait : dependencies.values()) {
            if (unfinished.contains(wait.owner().ownerId()) && unfinished.contains(wait.target().ownerId())) {
                CycleEdge edge = new CycleEdge(wait.owner(), wait.target(), "DEPENDENCY", wait.waitId(), List.of(), List.of());
                graph.computeIfAbsent(wait.owner().ownerId(), ignored -> new ArrayList<>()).add(edge);
            }
        }
        return graph;
    }

    private List<CycleEdge> newestCycle(String ownerId, String newestId, Map<String, List<CycleEdge>> graph) {
        for (CycleEdge first : graph.getOrDefault(ownerId, List.of())) {
            if (!newestId.equals(first.waitId())) {
                continue;
            }
            if (ownerId.equals(first.target().ownerId())) {
                return List.of(first);
            }
            Deque<String> pending = new ArrayDeque<>();
            Set<String> visited = new LinkedHashSet<>();
            Map<String, CycleEdge> previous = new HashMap<>();
            pending.add(first.target().ownerId());
            visited.add(first.target().ownerId());
            while (!pending.isEmpty()) {
                String current = pending.removeFirst();
                for (CycleEdge edge : graph.getOrDefault(current, List.of())) {
                    String target = edge.target().ownerId();
                    if (!visited.add(target)) {
                        continue;
                    }
                    previous.put(target, edge);
                    if (ownerId.equals(target)) {
                        List<CycleEdge> path = new ArrayList<>();
                        String step = ownerId;
                        while (!first.target().ownerId().equals(step)) {
                            CycleEdge preceding = previous.get(step);
                            path.add(preceding);
                            step = preceding.owner().ownerId();
                        }
                        Collections.reverse(path);
                        path.addFirst(first);
                        return path;
                    }
                    pending.addLast(target);
                }
            }
        }
        return List.of();
    }

    private static String id(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    private static Map<String, Integer> immutableMap(Map<String, Integer> values) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    private static String required(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new ApiException(409, label + "不能为空");
        }
        return value;
    }

    private static String optional(String value) {
        return value == null ? "" : value;
    }

    /**
     * ownerId 固定标识执行主体，operationId 仅标明本次资源动作来源。
     */
    public record ResourceOwner(String ownerId, String taskId, String taskExecutionId, String agentRunId, String operationId) {
        public ResourceOwner {
            ownerId = required(ownerId, "资源主体身份");
            taskId = optional(taskId);
            taskExecutionId = optional(taskExecutionId);
            agentRunId = optional(agentRunId);
            operationId = optional(operationId);
        }

        public static ResourceOwner agent(String taskId, String taskExecutionId, String agentRunId, String operationId) {
            required(taskId, "根任务身份");
            required(agentRunId, "Agent 运行身份");
            return new ResourceOwner("agent:" + taskId + ":" + agentRunId, taskId, taskExecutionId, agentRunId, operationId);
        }

        public ResourceOwner withOperation(String operationId) {
            return new ResourceOwner(ownerId, taskId, taskExecutionId, agentRunId, operationId);
        }
    }

    public record ResourceRequest(String requestId, ResourceOwner owner, Map<String, Integer> resources, long sequence, Instant queuedAt) {
        public ResourceRequest {
            resources = immutableMap(resources);
        }
    }

    public record LeaseSnapshot(String leaseId, String requestId, ResourceOwner owner, Map<String, Integer> resources, long sequence, Instant grantedAt) {
        public LeaseSnapshot {
            resources = immutableMap(resources);
        }
    }

    /**
     * 两份原授予共享申请身份，调用方分别管理远端预约和本地作用域。
     */
    public record ModelRequestGrant(Lease remoteLease, Lease localProcessLease) { }

    public record DependencyWaitSnapshot(String waitId, ResourceOwner owner, ResourceOwner target, String reason, long sequence, Instant since) {}

    public record BlockedRequest(String requestId, ResourceOwner owner, Map<String, Integer> missing, List<LeaseSnapshot> holders) {
        public BlockedRequest {
            missing = immutableMap(missing);
            holders = List.copyOf(holders);
        }
    }

    public record CycleEdge(ResourceOwner owner, ResourceOwner target, String kind, String waitId, List<String> resources, List<String> leaseIds) {
        public CycleEdge {
            resources = List.copyOf(resources);
            leaseIds = List.copyOf(leaseIds);
        }
    }

    public record CycleReport(String rejectedId, String rejectedKind, ResourceOwner owner, List<CycleEdge> edges, Instant detectedAt) {
        public CycleReport {
            edges = List.copyOf(edges);
        }
    }

    public record ResourceDiagnostics(Map<String, Integer> capacities, Map<String, Integer> used, List<LeaseSnapshot> holders,
        List<ResourceRequest> waiters, List<DependencyWaitSnapshot> dependencyWaits, List<BlockedRequest> blocked, List<CycleReport> rejectedCycles, AdmissionState admission) {
        public ResourceDiagnostics {
            capacities = immutableMap(capacities);
            used = immutableMap(used);
            holders = List.copyOf(holders);
            waiters = List.copyOf(waiters);
            dependencyWaits = List.copyOf(dependencyWaits);
            blocked = List.copyOf(blocked);
            rejectedCycles = List.copyOf(rejectedCycles);
        }
    }

    public record AdmissionState(boolean blocked, String reason) { }

    /**
     * 循环拒绝发生在新动作外派前，不改变任何已持有租约。
     */
    public static final class ResourceCycleException extends ApiException {
        private final String requestId;
        private final String waitId;
        private final CycleReport cycle;

        private ResourceCycleException(String requestId, String waitId, CycleReport cycle) {
            super(409, "资源等待形成循环，尚未派发的动作已拒绝");
            this.requestId = requestId;
            this.waitId = waitId;
            this.cycle = cycle;
        }

        public String requestId() { return requestId; }
        public String waitId() { return waitId; }
        public CycleReport cycle() { return cycle; }
    }

    public final class Lease implements AutoCloseable {
        private final LeaseSnapshot snapshot;
        private boolean closed;

        private Lease(LeaseSnapshot snapshot) {
            this.snapshot = snapshot;
        }

        public String leaseId() { return snapshot.leaseId(); }
        public String requestId() { return snapshot.requestId(); }
        public ResourceOwner owner() { return snapshot.owner(); }
        public Map<String, Integer> resources() { return snapshot.resources(); }
        public LeaseSnapshot snapshot() { return snapshot; }

        @Override
        public void close() {
            reservations.lock();
            try {
                if (closed) {
                    return;
                }
                snapshot.resources().forEach((key, count) -> used.compute(key, (ignored, current) -> {
                    int remaining = (current == null ? 0 : current) - count;
                    return remaining > 0 ? remaining : null;
                }));
                leases.remove(snapshot.leaseId());
                closed = true;
                changed.signalAll();
            } finally {
                reservations.unlock();
            }
        }
    }

    public final class DependencyWait implements AutoCloseable {
        private final DependencyWaitSnapshot snapshot;

        private DependencyWait(DependencyWaitSnapshot snapshot) {
            this.snapshot = snapshot;
        }

        public String waitId() { return snapshot.waitId(); }

        @Override
        public void close() {
            reservations.lock();
            try {
                dependencies.remove(snapshot.waitId());
                changed.signalAll();
            } finally {
                reservations.unlock();
            }
        }
    }
}
