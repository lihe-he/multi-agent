package dev.agentworkbench;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.agentworkbench.RepositoryIntegrationBlocks.Projection;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import dev.agentworkbench.runtime.WorkspaceRuntime.IntegrationWriteException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.id;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.now;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.strings;

/**
 * 已验收的文件成果按实际仓库排队；显式采纳保留暂存区和未选择的成果。
 */
final class RepositoryIntegrationQueue {
    private static final String KIND = "repositoryIntegrationCandidate";
    private static final String QUEUE_KIND = "repositoryIntegrationQueue";
    private static final String ATTEMPT_KIND = "repositoryIntegrationAttempt";
    private static final Set<String> ADOPTABLE = Set.of("PENDING", "READY", "PARTIALLY_ADOPTED");
    private static final Set<String> TERMINAL = Set.of("ADOPTED", "SKIPPED", "NO_CHANGES");
    private static final Set<String> SELECTION_FIELDS = Set.of("paths", "expectedTargetVersion");
    private static final Set<String> VALIDATION_FIELDS = Set.of("paths", "expectedTargetVersion", "selectionDigest");
    private static final ObjectWriter CANONICAL_JSON = new ObjectMapper().writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final ExecutionStore store;
    private final WorkspaceRuntime runtime;
    private final ExecutionNodes nodes;
    private final RepositoryIntegrationValidation validations;
    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    RepositoryIntegrationQueue(ExecutionStore store, WorkspaceRuntime runtime, ExecutionNodes nodes, RepositoryIntegrationValidation validations) {
        this.store = store;
        this.runtime = runtime;
        this.nodes = nodes;
        this.validations = validations;
    }

    /**
     * 调用方持有存储锁，将队列序号、候选和人工验收放在同一事务内保存。
     */
    Map<String, List<Map<String, Object>>> acceptanceRecords(Map<String, Object> task) {
        Map<String, Object> candidate = candidate(task);
        String queueKey = str(candidate, "queueKey");
        Map<String, Object> queue = store.find(QUEUE_KIND, queueKey);
        long position = queue == null ? 1 : Math.addExact(position(queue), 1);
        candidate.put("queuePosition", position);
        task.put("repositoryIntegrationCandidateId", candidate.get("id"));
        return new LinkedHashMap<>(Map.of(KIND, List.of(candidate), QUEUE_KIND,
            List.of(obj("id", queueKey, "queuePosition", position, "updatedAt", now()))));
    }

    private Map<String, Object> candidate(Map<String, Object> task) {
        Map<String, Object> execution = map(task, "execution");
        Map<String, Object> selection = map(task, "workspaceSelection");
        String taskId = str(task, "id");
        Map<String, Object> candidate = obj("id", id(), "schemaVersion", 2, "taskId", taskId,
            "projectId", task.get("projectId"), "execution", new LinkedHashMap<>(execution),
            "executionNodeId", str(execution, "executionNodeId"), "repositoryBindingId", str(execution, "repositoryBindingId"),
            "sourcePath", str(execution, "sourcePath"), "queueKey", "unavailable:" + taskId,
            "acceptanceRecord", new LinkedHashMap<>(map(task, "acceptanceRecord")), "acceptedVersion", str(task, "version"),
            "createdAt", now(), "updatedAt", now(), "state", "BLOCKED", "reason", "SOURCE_BASELINE_UNAVAILABLE",
            "changedPaths", List.of(), "adoptedPaths", List.of(), "remainingPaths", List.of(), "targetSnapshot", obj());
        if (str(execution, "repositoryBindingId").isBlank() || str(execution, "executionNodeId").isBlank()) return candidate;
        if (!str(map(selection, "sourceIdentity"), "commonDirectory").isBlank()) {
            candidate.put("queueKey", queueKey(str(execution, "executionNodeId"), map(selection, "sourceIdentity")));
        } else {
            candidate.put("queueKey", "binding:" + str(execution, "executionNodeId") + ":" + str(execution, "repositoryBindingId"));
        }
        Map<String, Object> target;
        try {
            target = runtime.integrationSnapshot(str(execution, "sourcePath"));
            candidate.put("queueKey", queueKey(str(execution, "executionNodeId"), target));
            candidate.put("targetSnapshot", target);
        } catch (RuntimeException exception) {
            candidate.put("reason", "TARGET_UNAVAILABLE");
            return candidate;
        }
        if (map(selection, "source").isEmpty()) return candidate;
        if (map(selection, "sourceIdentity").isEmpty()) {
            candidate.put("reason", "SOURCE_IDENTITY_UNAVAILABLE");
            return candidate;
        }
        if (!identityMatches(map(selection, "sourceIdentity"), target)) {
            candidate.put("reason", "SOURCE_IDENTITY_CHANGED");
            return candidate;
        }
        boolean targetChanged = !map(selection, "source").equals(map(target, "source"));
        PredecessorChain registrationChain = targetChanged
            ? resolveRegistrationChain(str(candidate, "queueKey"), map(selection, "source"), map(selection, "sourceIdentity"), target)
            : null;
        try {
            List<Map<String, Object>> records = store.taskCheckpointRecords(taskId, "checkpoint");
            Map<String, Object> baseline = records.stream().filter(item -> "WORKSPACE_READY".equals(str(map(item, "metadata"), "kind")))
                .findFirst().orElse(Map.of());
            Map<String, Object> result = records.reversed().stream().filter(item -> "EXECUTION_END".equals(str(map(item, "metadata"), "kind")))
                .findFirst().orElse(Map.of());
            candidate.put("baselineCheckpoint", reference(baseline));
            candidate.put("resultCheckpoint", reference(result));
            if (baseline.isEmpty() || result.isEmpty()) {
                candidate.put("reason", "REQUIRED_CHECKPOINT_MISSING");
                return candidate;
            }
            if (!"READY".equals(str(baseline, "status")) || !"READY".equals(str(result, "status"))) {
                candidate.put("reason", "REQUIRED_CHECKPOINT_INCOMPLETE");
                return candidate;
            }
            if (!str(task, "version").equals(str(result, "version"))
                    || !str(task, "version").equals(str(map(task, "acceptanceRecord"), "version"))
                    || !str(task, "taskExecutionId").equals(str(map(result, "metadata"), "taskExecutionId"))
                    || !str(task, "dispatchActionId").equals(str(map(result, "metadata"), "dispatchActionId"))) {
                candidate.put("reason", "RESULT_VERSION_MISMATCH");
                return candidate;
            }
            runtime.requireWorkspaceOwnership(taskId, str(task, "workspace"), task);
            Map<String, Object> before = checkedManifest(task, baseline);
            Map<String, Object> after = checkedManifest(task, result);
            List<Map<String, Object>> changes = changes(before, after);
            if (targetChanged && registrationChain == null) {
                candidate.putAll(obj("state", "BLOCKED", "reason", "TARGET_CHANGED_BEFORE_REGISTRATION",
                    "changedPaths", changes, "originalChangedPaths", changes,
                    "remainingPaths", changes.stream().map(item -> str(item, "path")).toList()));
                return candidate;
            }
            candidate.putAll(obj("state", changes.isEmpty() ? "NO_CHANGES" : "PENDING", "reason", changes.isEmpty() ? "NO_CHANGES" : "",
                "changedPaths", changes, "originalChangedPaths", changes,
                "remainingPaths", changes.stream().map(item -> str(item, "path")).toList()));
            if (registrationChain != null) {
                candidate.put("originalTargetSnapshot", registrationChain.startSnapshot());
                candidate.put("predecessorAttemptIds", registrationChain.attemptIds());
                candidate.put("revalidation", "REQUIRED");
            } else {
                candidate.put("originalTargetSnapshot", target);
            }
        } catch (RuntimeException exception) {
            candidate.put("reason", "CHECKPOINT_UNAVAILABLE");
        }
        return candidate;
    }

    Map<String, Object> page(String bindingId, long after, int limit) {
        if (bindingId.isBlank()) throw new ApiException(400, "bindingId 不能为空");
        if (after < 0) throw new ApiException(400, "队列分页位置无效");
        Map<String, Object> binding = store.get("repositoryBinding", bindingId);
        List<Map<String, Object>> candidates = store.list(KIND);
        String queueKey = "binding:" + str(binding, "executionNodeId") + ":" + bindingId;
        try { queueKey = queueKey(str(binding, "executionNodeId"), runtime.integrationSnapshot(str(binding, "path"))); }
        catch (RuntimeException ignored) {
            queueKey = candidates.stream().filter(item -> bindingId.equals(str(item, "repositoryBindingId")))
                .map(item -> str(item, "queueKey")).findFirst().orElse(queueKey);
        }
        String key = queueKey;
        List<Map<String, Object>> all = candidates.stream().filter(item -> key.equals(str(item, "queueKey")))
            .sorted(Comparator.comparingLong(this::position)).toList();
        int bounded = Math.max(1, Math.min(100, limit));
        List<Map<String, Object>> remaining = all.stream().filter(item -> position(item) > after).toList();
        List<Map<String, Object>> page = remaining.stream().limit(bounded).toList();
        Map<String, Map<String, Object>> blockersById = new LinkedHashMap<>();
        for (Map<String, Object> item : page) {
            Map<String, Object> blocker = pathBlocker(item);
            if (blocker != null) blockersById.putIfAbsent(str(blocker, "id"), blocker);
        }
        List<Map<String, Object>> blockers = blockersById.values().stream()
            .map(this::blockingCandidate).toList();
        List<Map<String, Object>> visibleCandidates = page.stream()
            .map(candidate -> "ADOPTION_UNKNOWN".equals(str(candidate, "state"))
                ? blockingCandidate(candidate) : candidate).toList();
        List<Map<String, Object>> recoveryBindings = store.list("repositoryBinding").stream()
            .filter(item -> str(binding, "projectId").equals(str(item, "projectId")))
            .filter(item -> str(binding, "executionNodeId").equals(str(item, "executionNodeId")))
            .filter(item -> bool(item, "enabled", false)).limit(100).map(this::bindingSummary).toList();
        return obj("queueKey", key, "bindingId", bindingId, "candidates", visibleCandidates,
            "blockingCandidates", blockers, "recoveryBindings", recoveryBindings,
            "hasMore", remaining.size() > bounded, "total", all.size(),
            "nextPosition", page.isEmpty() ? after : position(page.getLast()));
    }

    Map<String, Object> preview(String candidateId) {
        ReentrantLock lock = lock(store.get(KIND, candidateId));
        lock.lock();
        try { return inspect(store.get(KIND, candidateId), null, Map.of()).view(); }
        finally { lock.unlock(); }
    }

    /**
     * 只核对本次勾选的文件组合，未选中的配对文件以目标仓库现有内容为准。
     */
    Map<String, Object> selectionPreview(String candidateId, Map<String, Object> input) {
        if (!selectionFields(input, SELECTION_FIELDS))
            throw new ApiException(400, "组合预览需要选中文件和目标版本");
        ReentrantLock lock = lock(store.get(KIND, candidateId));
        lock.lock();
        try { return checkedSelection(store.get(KIND, candidateId), input).view(); }
        finally { lock.unlock(); }
    }

    Map<String, Object> startValidation(String candidateId, Map<String, Object> input) {
        if (!selectionFields(input, VALIDATION_FIELDS)
                || !(input.get("selectionDigest") instanceof String digest) || !digest.matches("[0-9a-f]{64}"))
            throw new ApiException(400, "组合验证需要选中文件、目标版本和预览摘要");
        ReentrantLock lock = lock(store.get(KIND, candidateId));
        lock.lock();
        try {
            Map<String, Object> candidate = store.get(KIND, candidateId);
            Inspection preview = checkedSelection(candidate, input);
            return validations.start(candidate, preview.view(), preview.projection());
        } finally { lock.unlock(); }
    }

    private boolean selectionFields(Map<String, Object> input, Set<String> required) {
        Set<String> keys = new HashSet<>(input.keySet());
        keys.remove("blocks");
        return required.equals(keys);
    }

    Map<String, Object> validationStatus(String candidateId, String digest) {
        if (!digest.matches("[0-9a-f]{64}")) throw new ApiException(400, "无效的组合摘要");
        ReentrantLock lock = lock(store.get(KIND, candidateId));
        lock.lock();
        try {
            Map<String, Object> candidate = store.get(KIND, candidateId);
            Map<String, Object> status = validations.describe(candidate, digest);
            if ("APPROVED".equals(status.get("status"))) {
                try { requireValidationCurrent(store.get("task", str(status, "taskId"))); }
                catch (RuntimeException exception) { status.putAll(obj("status", "INVALIDATED", "error", "目标仓库或执行授权已变化，请重新预览")); }
            }
            return status;
        } finally { lock.unlock(); }
    }

    /**
     * 每个执行阶段复核目标、候选、授权、选择摘要和实际准备副本。
     */
    void requireValidationCurrent(Map<String, Object> task) {
        Map<String, Object> link = map(task, "integrationValidation");
        Map<String, Object> candidate = store.get(KIND, str(link, "candidateId"));
        requireAuthority(candidate);
        Map<String, Object> target = map(candidate, "targetSnapshot");
        List<String> paths = strings(link.get("paths"));
        List<Map<String, Object>> changes = objects(map(task, "workspaceSelection").get("integrationChanges"));
        if (!ADOPTABLE.contains(str(candidate, "state")) || !isHead(candidate) || paths.isEmpty() || paths.size() != changes.size()
                || !sameJson(target, runtime.integrationSnapshot(str(candidate, "sourcePath")))
                || !str(task, "workspace").isBlank() && !runtime.fingerprint(str(task, "workspace")).equals(task.get("preparedIntegrationVersion")))
            throw new ApiException(409, "验证期间目标基线、选择或验证副本已变化，请重新预览");
        Map<String, Object> reviewed = obj("warnings", link.get("semanticWarnings"), "coverage", link.get("semanticCoverage"));
        validations.requireBinding(candidate, task, selectionDigest(candidate, changes, target, reviewed));
    }

    Map<String, Object> filePreview(String candidateId, String path) {
        Map<String, Object> candidate = store.get(KIND, candidateId);
        for (Map<String, Object> pending : objects(candidate.get("changedPaths"))) {
            if (path.equals(pending.get("path"))) return RepositoryIntegrationBlocks.preview(runtime, candidateId, pending);
        }
        Map<String, Object> change = objects(candidate.get("originalChangedPaths")).stream()
            .filter(item -> path.equals(str(item, "path"))).findFirst().orElseThrow(() -> new ApiException(404, "文件不属于原候选成果"));
        return RepositoryIntegrationFiles.preview(runtime, candidateId, change);
    }

    Map<String, Object> history(String taskId) {
        synchronized (store) {
            List<Map<String, Object>> candidates = store.list(KIND).stream().filter(item -> taskId.equals(str(item, "taskId")))
                .sorted(Comparator.comparingLong(this::position)).toList();
            return obj("candidates", candidates, "validations", candidates.stream().flatMap(item -> validations.history(item).stream()).toList(),
                "attempts", store.list(ATTEMPT_KIND).stream().filter(item -> taskId.equals(str(item, "taskId"))).toList());
        }
    }

    private record Inspection(Map<String, Object> view, Projection projection) {}

    private Inspection inspect(Map<String, Object> candidate, List<String> requested, Map<String, Object> input) {
        Map<String, Object> current = obj();
        List<Map<String, Object>> conflicts = new ArrayList<>();
        List<Map<String, Object>> fileConflicts = new ArrayList<>();
        List<String> adoptablePaths = new ArrayList<>();
        Map<String, Object> head = head(str(candidate, "queueKey"));
        String blocker = head != null && !str(head, "id").equals(str(candidate, "id")) ? str(head, "id") : "";
        Map<String, Object> pathBlocker = pathBlocker(candidate);
        if (pathBlocker != null) blocker = str(pathBlocker, "id");
        boolean inspected = false;
        PredecessorChain chain = null;
        if (ADOPTABLE.contains(str(candidate, "state"))) {
            try {
                requireAuthority(candidate);
            } catch (ApiException exception) {
                conflicts.add(obj("path", "<repository>", "reason", "原任务验收、候选关联或已冻结的执行授权已变化，请重新核对"));
            }
            if (conflicts.isEmpty()) current = previewTarget(candidate);
            if (blocker.isBlank()) {
                if (!conflicts.isEmpty()) {
                    markStale(candidate, "目标仓库或授权已变化，原候选不能继续采纳");
                } else {
                    boolean sameTarget = sameJson(map(candidate, "targetSnapshot"), current);
                    if (!sameTarget) chain = resolvePredecessorChain(candidate, current);
                    if (sameTarget || chain != null) {
                        inspectFiles(candidate, adoptablePaths, fileConflicts);
                        inspected = true;
                    } else {
                        conflicts.add(obj("path", "<repository>", "reason", "目标仓库身份、HEAD、分支、暂存区或文件内容已变化"));
                        markStale(candidate, "目标仓库或授权已变化，原候选不能继续采纳");
                    }
                }
            }
        }
        boolean missingContract = inspected && !validations.hasContract(candidate);
        boolean ready = !missingContract && ADOPTABLE.contains(str(candidate, "state")) && conflicts.isEmpty() && blocker.isBlank()
            && !adoptablePaths.isEmpty();
        if (requested == null) input = validations.defaultSelection(candidate, adoptablePaths);
        List<String> selected = requested == null ? strings(input.get("paths")) : requested;
        if (requested != null && (!ready || !adoptablePaths.containsAll(selected)))
            throw new ApiException(409, "队首、目标仓库或所选文件已变化，请刷新队列后重新选择");
        List<Map<String, Object>> blocks = RepositoryIntegrationBlocks.requested(input, selected);
        if (ready && selected.size() < adoptablePaths.size()) {
            runtime.inspectIntegrationFiles(str(candidate, "sourcePath"), objects(candidate.get("changedPaths")), selected);
        }
        Projection projection = RepositoryIntegrationBlocks.project(runtime, candidate, selected, blocks);
        Map<String, Object> semantic = RepositoryIntegrationConflicts.inspect(runtime, str(candidate, "sourcePath"),
            projection.changes(), projection.content());
        if (inspected && !sameJson(current, previewTarget(candidate)))
            throw new ApiException(409, "预览期间目标快照已变化，请重新读取队列");
        // 前序链和文件冲突只有在整批预检前后的目标一致时才可持久化。
        if (chain != null) {
            if (adoptablePaths.isEmpty()) {
                conflicts.add(obj("path", "<repository>", "reason", "前序候选已修改目标仓库且当前候选的全部剩余文件均存在冲突，原候选已过期"));
                markStale(candidate, "前序整合后当前候选没有可采纳的剩余文件，已标记过期");
            } else {
                advanceTargetSnapshot(candidate, current, chain.attemptIds());
            }
        }
        Map<String, Object> effectiveTarget = !current.isEmpty() ? current : map(candidate, "targetSnapshot");
        Map<String, Object> visibleCandidate = "ADOPTION_UNKNOWN".equals(str(candidate, "state")) ? blockingCandidate(candidate) : candidate;
        String digest = selectionDigest(candidate, projection.changes(), effectiveTarget, semantic);
        Map<String, Object> validation = ready ? validations.describe(candidate, digest) : obj();
        String state = missingContract ? "BLOCKED" : ready ? "READY" : str(candidate, "state");
        Map<String, Object> view = obj("candidate", visibleCandidate, "state", state, "currentTarget", current,
            "reason", missingContract ? "VALIDATION_CONTRACT_UNAVAILABLE" : str(candidate, "reason"),
            "conflicts", conflicts, "blockerCandidateId", blocker, "canSelect", ready,
            "canAdopt", ready && "APPROVED".equals(validation.get("status")),
            "fileConflicts", fileConflicts, "adoptablePaths", adoptablePaths,
            "predecessorAttemptIds", strings(candidate.get("predecessorAttemptIds")),
            "selectedPaths", selected, "selectedBlocks", blocks, "partialFiles", projection.partialFiles(), "selectionDigest", digest,
            "evidenceScope", evidenceScope(candidate, effectiveTarget),
            "semanticWarnings", objects(semantic.get("warnings")),
            "semanticCoverage", map(semantic, "coverage"),
            "reviewRequired", true, "codeBlockAdoption", RepositoryIntegrationBlocks.PROTOCOL, "combinationValidation", "REQUIRED",
            "validation", validation,
            "attempt", str(candidate, "activeAttemptId").isBlank() ? obj() : store.get(ATTEMPT_KIND, str(candidate, "activeAttemptId")));
        return new Inspection(view, projection);
    }

    private Map<String, Object> previewTarget(Map<String, Object> candidate) {
        try {
            return runtime.integrationSnapshot(str(candidate, "sourcePath"));
        } catch (IllegalArgumentException | IllegalStateException exception) {
            throw new ApiException(409, "无法核对目标仓库快照，请检查 Git 和工作目录后重新预览");
        }
    }

    private void markStale(Map<String, Object> candidate, String message) {
        candidate.putAll(obj("state", "STALE", "reason", "TARGET_OR_AUTHORIZATION_CHANGED", "updatedAt", now()));
        save(candidate, "REPOSITORY_INTEGRATION_STALE", message);
    }

    private Inspection checkedSelection(Map<String, Object> candidate, Map<String, Object> input) {
        if (!(input.get("expectedTargetVersion") instanceof String expected) || expected.isBlank())
            throw new ApiException(400, "expectedTargetVersion 必须为非空字符串");
        if (!ADOPTABLE.contains(str(candidate, "state"))) throw new ApiException(409, "候选当前不能采纳：" + str(candidate, "state"));
        List<String> paths = selectedPaths(input, objects(candidate.get("changedPaths")));
        Inspection inspection = inspect(candidate, paths, input);
        Map<String, Object> preview = inspection.view();
        requireAuthority(candidate);
        if (!expected.equals(str(map(map(candidate, "targetSnapshot"), "source"), "version"))
                || !expected.equals(str(map(map(preview, "currentTarget"), "source"), "version"))) {
            throw new ApiException(409, "目标版本与当前最新快照不一致，请刷新队列后重试");
        }
        if (input.containsKey("selectionDigest") && !preview.get("selectionDigest").equals(input.get("selectionDigest")))
            throw new ApiException(409, "所选文件或目标快照与预览摘要不一致，请重新预览");
        return inspection;
    }

    /**
     * 父子路径作为同组预检，保留文件与目录转换；独立文件的冲突不阻塞其他成果。
     */
    private void inspectFiles(Map<String, Object> candidate,
            List<String> adoptablePaths, List<Map<String, Object>> conflicts) {
        List<Map<String, Object>> changes = objects(candidate.get("changedPaths"));
        List<String> paths = changes.stream().map(item -> str(item, "path")).sorted().toList();
        if (paths.isEmpty()) return;
        try {
            runtime.inspectIntegrationFiles(str(candidate, "sourcePath"), changes, paths);
            adoptablePaths.addAll(paths);
            return;
        } catch (RuntimeException ignored) {
            // 整组失败后继续核对互不依赖的路径，供用户选择可采纳的部分。
        }
        Set<String> checked = new TreeSet<>();
        for (String path : paths) {
            if (checked.contains(path)) continue;
            List<String> group = paths.stream().filter(item -> item.equals(path) || item.startsWith(path + "/")).toList();
            checked.addAll(group);
            try {
                runtime.inspectIntegrationFiles(str(candidate, "sourcePath"), changes, group);
                adoptablePaths.addAll(group);
            } catch (RuntimeException exception) {
                for (String member : group) conflicts.add(obj("path", member, "reason", "文件前态、归档对象或目录依赖不符合采纳条件，请核对该文件及关联路径"));
            }
        }
    }

    Map<String, Object> adopt(String candidateId, Map<String, Object> input) {
        if (!Set.of("paths", "blocks", "expectedTargetVersion", "confirmReview", "selectionDigest", "validationTaskId").containsAll(input.keySet())
                || input.containsKey("blocks") && !input.containsKey("paths")) throw new ApiException(400, "采纳参数包含不支持的字段或缺少代码块路径");
        if (!Boolean.TRUE.equals(input.get("confirmReview"))) throw new ApiException(400, "采纳前必须明确确认已查看文件变化及重新验证要求");
        ReentrantLock lock = lock(store.get(KIND, candidateId));
        lock.lock();
        try {
            Map<String, Object> candidate = store.get(KIND, candidateId);
            Inspection inspection = checkedSelection(candidate, input);
            Map<String, Object> preview = inspection.view();
            Projection projection = inspection.projection();
            Map<String, Object> approval = validations.approval(candidate, preview, input);
            List<String> paths = strings(preview.get("selectedPaths"));
            String selectionDigest = str(preview, "selectionDigest");
            Map<String, Object> scope = evidenceScope(candidate, map(candidate, "targetSnapshot"));
            Map<String, Object> attempt = obj("id", id(), "candidateId", candidateId, "taskId", candidate.get("taskId"),
                "queueKey", candidate.get("queueKey"), "state", "PRECHECK", "createdAt", now(), "paths", paths,
                "selectionDigest", selectionDigest, "acceptedVersion", str(candidate, "acceptedVersion"),
                "combinationEvidence", approval, "selectedBlocks", projection.blocks(), "partialFiles", projection.partialFiles(),
                "semanticWarnings", preview.get("semanticWarnings"), "semanticCoverage", preview.get("semanticCoverage"),
                "predecessorAttemptIds", strings(candidate.get("predecessorAttemptIds")), "evidenceScope", scope,
                "expectedTarget", candidate.get("targetSnapshot"), "attemptedPaths", List.of(), "writtenPaths", List.of(),
                "ownerCoreSessionId", store.coreSessionId(), "requestedBy", "USER");
            boolean[] started = {false};
            try {
                Map<String, Object> result = runtime.applyIntegrationFiles(str(candidate, "sourcePath"), projection.changes(), paths,
                    map(candidate, "targetSnapshot"), progress -> {
                        synchronized (store) {
                            requireAuthority(candidate);
                            attempt.putAll(progress);
                            attempt.put("state", "ADOPTING");
                            attempt.put("updatedAt", now());
                            candidate.putAll(obj("state", "ADOPTING", "activeAttemptId", attempt.get("id"), "updatedAt", now()));
                            store.commitRecords(Map.of(KIND, List.of(candidate), ATTEMPT_KIND, List.of(attempt)), str(candidate, "taskId"),
                                started[0] ? null : "REPOSITORY_INTEGRATION_ADOPTING", "已保存原仓库采纳意图和逐文件进展；中断后不得自动重放");
                            started[0] = true;
                        }
                    });
                if (!started[0] || map(result, "snapshot").isEmpty()) throw new IllegalStateException("采纳缺少持久意图或完整的目标结果回执");
                synchronized (store) {
                    requireAuthority(candidate);
                    if (!sameJson(map(result, "snapshot"), runtime.integrationSnapshot(str(candidate, "sourcePath"))))
                        throw new ApiException(409, "采纳完成回执保存前目标仓库已变化，必须核对原现场");
                    validations.requireResult(candidate, preview, input, approval, result);
                    String revalidation = "PASSED";
                    List<String> adopted = new ArrayList<>(strings(candidate.get("adoptedPaths")));
                    adopted.addAll(paths.stream().filter(path -> !projection.content().containsKey(path)).toList());
                    List<Map<String, Object>> remaining = projection.remaining(objects(candidate.get("changedPaths")));
                    String state = remaining.isEmpty() ? "ADOPTED" : "PARTIALLY_ADOPTED";
                    candidate.putAll(obj("state", state, "reason", "", "updatedAt", now(), "lastAdoptedAt", now(),
                        "adoptedPaths", adopted, "changedPaths", remaining, "remainingPaths", remaining.stream().map(item -> str(item, "path")).toList(),
                        "adoptedTarget", result, "targetSnapshot", map(result, "snapshot"), "lastAttemptId", attempt.get("id"), "revalidation", revalidation));
                    candidate.remove("activeAttemptId");
                    candidate.remove("validationTaskId");
                    candidate.put("lastCombinationEvidence", approval);
                    attempt.putAll(obj("state", "APPLIED", "completedAt", now(), "result", result,
                        "evidenceScope", evidenceScope(candidate, map(result, "snapshot"))));
                    map(attempt, "evidenceScope").put("revalidation", revalidation);
                    store.commitRecords(Map.of(KIND, List.of(candidate), ATTEMPT_KIND, List.of(attempt)), str(candidate, "taskId"),
                        "REPOSITORY_INTEGRATION_ADOPTED", "所选文件已采纳，结果版本与必要验证及独立复审一致");
                    return obj("candidate", candidate, "target", result, "state", state, "revalidation", revalidation, "combinationEvidence", approval,
                        "selectedBlocks", projection.blocks(), "partialFiles", projection.partialFiles(),
                        "selectionDigest", selectionDigest, "evidenceScope", attempt.get("evidenceScope"),
                        "semanticWarnings", attempt.get("semanticWarnings"), "semanticCoverage", attempt.get("semanticCoverage"));
                }
            } catch (RuntimeException exception) {
                if (started[0] || exception instanceof IntegrationWriteException) {
                    if (exception instanceof IntegrationWriteException writeException) attempt.putAll(writeException.progress());
                    attempt.putAll(obj("state", "UNKNOWN", "lostAt", now()));
                    candidate.putAll(obj("state", "ADOPTION_UNKNOWN", "reason", "ADOPTION_INTERRUPTED", "updatedAt", now(), "activeAttemptId", attempt.get("id")));
                    try {
                        store.commitRecords(Map.of(KIND, List.of(candidate), ATTEMPT_KIND, List.of(attempt)), str(candidate, "taskId"),
                            "REPOSITORY_INTEGRATION_UNKNOWN", "原仓库写入或结果保存中断，保留原进展并阻塞后续采纳；不会自动重放");
                    } catch (RuntimeException storageFailure) { exception.addSuppressed(storageFailure); }
                    throw new ApiException(409, "原仓库采纳未完整确认，必须核对原现场和写入记录；不会自动重试");
                }
                throw exception;
            }
        } finally { lock.unlock(); }
    }

    Map<String, Object> skip(String candidateId, String note) {
        if (note.isBlank() || note.length() > 2000) throw new ApiException(400, "跳过原因不能为空且不能超过 2000 字符");
        ReentrantLock lock = lock(store.get(KIND, candidateId));
        lock.lock();
        try {
            Map<String, Object> candidate = store.get(KIND, candidateId);
            if (!ADOPTABLE.contains(str(candidate, "state")) && !Set.of("STALE", "BLOCKED").contains(str(candidate, "state"))) throw new ApiException(409, "候选当前不能跳过；未知写入必须先核对");
            validations.requireIdle(candidate);
            candidate.putAll(obj("state", "SKIPPED", "updatedAt", now(), "skippedAt", now(), "skipNote", note));
            save(candidate, "REPOSITORY_INTEGRATION_SKIPPED", "用户跳过未采纳文件：" + note);
            return candidate;
        } finally { lock.unlock(); }
    }

    Map<String, Object> reconciliationPreview(String candidateId) {
        Map<String, Object> candidate = store.get(KIND, candidateId);
        return reconciliationPreview(candidateId, str(candidate, "repositoryBindingId"));
    }

    Map<String, Object> reconciliationPreview(String candidateId, String bindingId) {
        ReentrantLock lock = lock(store.get(KIND, candidateId));
        lock.lock();
        try {
            Map<String, Object> candidate = store.get(KIND, candidateId);
            if (!"ADOPTION_UNKNOWN".equals(str(candidate, "state"))) throw new ApiException(409, "只有采纳结果未知的候选需要人工核对");
            requireAcceptedCandidate(candidate, store.get("task", str(candidate, "taskId")));
            Map<String, Object> binding = requireRecoveryBinding(candidate, bindingId, -1);
            Map<String, Object> currentTarget = runtime.integrationSnapshot(str(binding, "path"));
            requireSameRepositoryObject(candidate, currentTarget);
            return obj("candidateId", candidateId, "state", candidate.get("state"),
                "attempt", store.get(ATTEMPT_KIND, str(candidate, "activeAttemptId")),
                "binding", bindingSummary(binding), "currentTarget", currentTarget,
                "resolution", "CLOSE_REMAINING_WITHOUT_WRITING");
        } finally { lock.unlock(); }
    }

    /**
     * 人工核对只关闭原未知尝试和剩余成果；不补写文件，也不把部分效果声明为全部采纳。
     */
    Map<String, Object> reconcile(String candidateId, Map<String, Object> input) {
        if (!Set.of("expectedAttemptId", "expectedTargetSnapshot", "bindingId", "expectedBindingVersion", "filesChecked", "note").equals(input.keySet())
                || !(input.get("expectedAttemptId") instanceof String) || !(input.get("expectedTargetSnapshot") instanceof Map<?, ?>)
                || !(input.get("bindingId") instanceof String bindingId) || !(input.get("expectedBindingVersion") instanceof Number bindingVersion)
                || bindingVersion.intValue() < 1 || bindingVersion.doubleValue() != bindingVersion.intValue()
                || !Boolean.TRUE.equals(input.get("filesChecked")) || !(input.get("note") instanceof String note)
                || note.isBlank() || note.length() > 2000) throw new ApiException(400, "人工核对需要原尝试、完整目标快照、文件核对确认及原因");
        ReentrantLock lock = lock(store.get(KIND, candidateId));
        lock.lock();
        try {
            Map<String, Object> candidate = store.get(KIND, candidateId);
            if (!"ADOPTION_UNKNOWN".equals(str(candidate, "state")) || !str(input, "expectedAttemptId").equals(str(candidate, "activeAttemptId"))) throw new ApiException(409, "候选或原未知尝试已变化，请重新核对");
            Map<String, Object> task = store.get("task", str(candidate, "taskId"));
            requireAcceptedCandidate(candidate, task);
            Map<String, Object> binding = requireRecoveryBinding(candidate, bindingId, bindingVersion.intValue());
            Map<String, Object> snapshot = runtime.integrationSnapshot(str(binding, "path"));
            if (!sameJson(map(input, "expectedTargetSnapshot"), snapshot)) throw new ApiException(409, "目标仓库在人工核对后已变化，请刷新原现场");
            requireSameRepositoryObject(candidate, snapshot);
            Map<String, Object> attempt = store.get(ATTEMPT_KIND, str(candidate, "activeAttemptId"));
            synchronized (store) {
                requireAcceptedCandidate(candidate, store.get("task", str(candidate, "taskId")));
                Map<String, Object> currentBinding = requireRecoveryBinding(candidate, bindingId, bindingVersion.intValue());
                Map<String, Object> currentSnapshot = runtime.integrationSnapshot(str(currentBinding, "path"));
                if (!sameJson(snapshot, currentSnapshot)) throw new ApiException(409, "目标仓库在人工核对后已变化，请刷新原现场");
                requireSameRepositoryObject(candidate, currentSnapshot);
                attempt.putAll(obj("state", "RECONCILED", "reconciledAt", now(), "reconciliation", obj("actor", "USER", "note", note.trim(),
                    "filesChecked", true, "binding", bindingSummary(currentBinding), "snapshot", currentSnapshot, "resolution", "CLOSE_REMAINING_WITHOUT_WRITING")));
                candidate.putAll(obj("state", "SKIPPED", "reason", "UNKNOWN_EFFECTS_RECONCILED", "updatedAt", now(), "skippedAt", now(),
                    "skipNote", note.trim(), "lastAttemptId", attempt.get("id"), "revalidation", "REQUIRED"));
                candidate.remove("activeAttemptId");
                store.commitRecords(Map.of(KIND, List.of(candidate), ATTEMPT_KIND, List.of(attempt)), str(candidate, "taskId"),
                    "REPOSITORY_INTEGRATION_RECONCILED", "用户核对原仓库后关闭未知尝试及剩余成果；本次未写入文件，仍需核查最终组合");
            }
            return obj("candidate", candidate, "attempt", attempt, "state", "SKIPPED", "filesWritten", false);
        } finally { lock.unlock(); }
    }

    private Map<String, Object> blockingCandidate(Map<String, Object> candidate) {
        Map<String, Object> copy = new LinkedHashMap<>(candidate);
        List<Map<String, Object>> recoveryBindings = store.list("repositoryBinding").stream()
            .filter(binding -> str(candidate, "projectId").equals(str(binding, "projectId")))
            .filter(binding -> str(candidate, "executionNodeId").equals(str(binding, "executionNodeId")))
            .filter(binding -> bool(binding, "enabled", false))
            .limit(100).map(this::bindingSummary).toList();
        copy.put("recoveryBindings", recoveryBindings);
        return copy;
    }

    private Map<String, Object> requireRecoveryBinding(Map<String, Object> candidate, String bindingId, int expectedVersion) {
        if (bindingId.isBlank()) throw new ApiException(400, "bindingId 不能为空");
        Map<String, Object> binding = store.get("repositoryBinding", bindingId);
        Map<String, Object> node = store.get("executionNode", str(binding, "executionNodeId"));
        if (!str(candidate, "projectId").equals(str(binding, "projectId"))
                || !str(candidate, "executionNodeId").equals(str(binding, "executionNodeId"))
                || !str(nodes.localNode(), "id").equals(str(node, "id"))
                || !bool(node, "enabled", false) || !bool(binding, "enabled", false)
                || expectedVersion > 0 && num(binding, "version", 0) != expectedVersion)
            throw new ApiException(409, "核对绑定已变化或不属于原项目，请刷新绑定后重试");
        return binding;
    }

    private Map<String, Object> bindingSummary(Map<String, Object> binding) {
        return obj("id", binding.get("id"), "name", binding.get("name"), "path", binding.get("path"), "version", binding.get("version"));
    }

    private void requireAcceptedCandidate(Map<String, Object> candidate, Map<String, Object> task) {
        requireTaskCandidateIntegrity(candidate, task);
    }

    private void requireSameRepositoryObject(Map<String, Object> candidate, Map<String, Object> snapshot) {
        Map<String, Object> original = map(candidate, "targetSnapshot");
        for (String field : List.of("sourceDirectoryIdentity", "gitDirectoryIdentity", "commonDirectoryIdentity")) {
            if (str(original, field).isBlank() || !sameJson(original.get(field), snapshot.get(field)))
                throw new ApiException(409, "所选绑定不是原未知采纳对应的同一物理仓库");
        }
    }

    /**
     * 写入意图没有完整结束回执时保留未知，重启不重新写入用户文件。
     */
    void recover() {
        for (Map<String, Object> candidate : store.list(KIND)) {
            if (!"ADOPTING".equals(str(candidate, "state"))) continue;
            Map<String, Object> attempt = store.get(ATTEMPT_KIND, str(candidate, "activeAttemptId"));
            candidate.putAll(obj("state", "ADOPTION_UNKNOWN", "reason", "CORE_RESTARTED_DURING_ADOPTION", "updatedAt", now()));
            attempt.putAll(obj("state", "UNKNOWN", "lostAt", now()));
            store.commitRecords(Map.of(KIND, List.of(candidate), ATTEMPT_KIND, List.of(attempt)), str(candidate, "taskId"),
                "REPOSITORY_INTEGRATION_UNKNOWN", "原仓库采纳过程中核心退出，保留原路径进展并禁止自动重放");
        }
    }

    private void requireAuthority(Map<String, Object> candidate) {
        Map<String, Object> task = store.get("task", str(candidate, "taskId"));
        requireTaskCandidateIntegrity(candidate, task);
        nodes.requireCurrent(obj("id", task.get("id"), "projectId", candidate.get("projectId"), "execution", candidate.get("execution")));
    }

    /**
     * 核对任务与候选的双向关联、项目归属、人工验收记录、执行来源和结果检查点版本，防止漂移或孤立候选继续写入。
     */
    private void requireTaskCandidateIntegrity(Map<String, Object> candidate, Map<String, Object> task) {
        if (!"COMPLETED".equals(str(task, "state"))
                || !str(candidate, "id").equals(str(task, "repositoryIntegrationCandidateId"))
                || !str(candidate, "projectId").equals(str(task, "projectId"))
                || !map(task, "acceptanceRecord").equals(map(candidate, "acceptanceRecord"))
                || !map(task, "execution").equals(map(candidate, "execution"))
                || !str(candidate, "acceptedVersion").equals(str(task, "version"))
                || !str(candidate, "acceptedVersion").equals(str(map(task, "acceptanceRecord"), "version"))) {
            throw new ApiException(409, "原人工验收、候选关联或执行来源已变化");
        }
        Map<String, Object> resultCheckpoint = map(candidate, "resultCheckpoint");
        if (!resultCheckpoint.isEmpty() && !str(candidate, "acceptedVersion").equals(str(resultCheckpoint, "version"))) {
            throw new ApiException(409, "候选结果检查点与已验收版本不一致");
        }
    }

    /**
     * 仅当同队列、同物理工作目录中存在唯一且连续的 APPLIED 前序尝试链时，才允许候选推进到新目标快照。
     */
    private PredecessorChain resolvePredecessorChain(Map<String, Object> candidate, Map<String, Object> currentTarget) {
        Map<String, Object> startSnapshot = map(candidate, "targetSnapshot");
        if (!samePhysicalWorkingDirectory(startSnapshot, currentTarget)) {
            return null;
        }
        long maxPosition = position(candidate);
        List<Map<String, Object>> appliedAttempts = appliedPredecessorAttempts(str(candidate, "queueKey"), maxPosition, currentTarget);
        return findUniqueChain(startSnapshot, currentTarget, appliedAttempts);
    }

    /**
     * 登记候选时若目标已因同仓库前序整合前进，从唯一连续的 APPLIED 链核验来源基线与当前目标。
     */
    private PredecessorChain resolveRegistrationChain(String queueKey, Map<String, Object> expectedSource,
            Map<String, Object> expectedIdentity, Map<String, Object> currentTarget) {
        List<Map<String, Object>> appliedAttempts = appliedPredecessorAttempts(queueKey, Long.MAX_VALUE, currentTarget);
        PredecessorChain matched = null;
        for (Map<String, Object> attempt : appliedAttempts) {
            Map<String, Object> startSnapshot = map(attempt, "expectedTarget");
            if (!identityMatches(expectedIdentity, startSnapshot) || !sameJson(expectedSource, map(startSnapshot, "source"))) {
                continue;
            }
            PredecessorChain chain = findUniqueChain(startSnapshot, currentTarget, appliedAttempts);
            if (chain == null) {
                continue;
            }
            if (matched != null && !matched.attemptIds().equals(chain.attemptIds())) {
                return null;
            }
            matched = chain;
        }
        return matched;
    }

    private List<Map<String, Object>> appliedPredecessorAttempts(String queueKey, long maxPosition, Map<String, Object> target) {
        Map<String, Long> positions = new LinkedHashMap<>();
        for (Map<String, Object> item : store.list(KIND)) {
            if (queueKey.equals(str(item, "queueKey"))) {
                positions.put(str(item, "id"), position(item));
            }
        }
        return store.list(ATTEMPT_KIND).stream()
            .filter(attempt -> queueKey.equals(str(attempt, "queueKey")))
            .filter(attempt -> "APPLIED".equals(str(attempt, "state")))
            .filter(attempt -> {
                Long pos = positions.get(str(attempt, "candidateId"));
                return pos != null && pos < maxPosition;
            })
            .filter(attempt -> samePhysicalWorkingDirectory(map(attempt, "expectedTarget"), target)
                && samePhysicalWorkingDirectory(map(map(attempt, "result"), "snapshot"), target))
            .filter(attempt -> !sameJson(map(attempt, "expectedTarget"), map(map(attempt, "result"), "snapshot")))
            .toList();
    }

    private PredecessorChain findUniqueChain(Map<String, Object> startSnapshot, Map<String, Object> targetSnapshot,
            List<Map<String, Object>> appliedAttempts) {
        Map<String, Object> cursor = startSnapshot;
        List<String> attemptIds = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        while (!sameJson(cursor, targetSnapshot)) {
            Map<String, Object> expectedCursor = cursor;
            List<Map<String, Object>> next = appliedAttempts.stream()
                .filter(attempt -> sameJson(map(attempt, "expectedTarget"), expectedCursor))
                .toList();
            if (next.size() != 1) {
                return null;
            }
            Map<String, Object> step = next.getFirst();
            String attemptId = str(step, "id");
            if (attemptId.isBlank() || !visited.add(attemptId)) {
                return null;
            }
            attemptIds.add(attemptId);
            cursor = map(map(step, "result"), "snapshot");
            if (cursor.isEmpty()) {
                return null;
            }
        }
        return attemptIds.isEmpty() ? null : new PredecessorChain(startSnapshot, List.copyOf(attemptIds));
    }

    private boolean samePhysicalWorkingDirectory(Map<String, Object> left, Map<String, Object> right) {
        for (String field : List.of("sourceDirectoryIdentity", "gitDirectoryIdentity", "commonDirectoryIdentity")) {
            if (str(left, field).isBlank() || !sameJson(left.get(field), right.get(field))) {
                return false;
            }
        }
        return true;
    }

    private void advanceTargetSnapshot(Map<String, Object> candidate, Map<String, Object> currentTarget, List<String> newAttemptIds) {
        if (map(candidate, "originalTargetSnapshot").isEmpty()) {
            candidate.put("originalTargetSnapshot", map(candidate, "targetSnapshot"));
        }
        List<String> combined = new ArrayList<>(strings(candidate.get("predecessorAttemptIds")));
        for (String attemptId : newAttemptIds) {
            if (!combined.contains(attemptId)) {
                combined.add(attemptId);
            }
        }
        candidate.putAll(obj("targetSnapshot", currentTarget, "predecessorAttemptIds", combined,
            "revalidation", "REQUIRED", "updatedAt", now()));
        save(candidate, "REPOSITORY_INTEGRATION_TARGET_ADVANCED", "已核实同仓库前序整合链，采纳前需按最新组合基线重新验证和独立复审");
    }

    private Map<String, Object> evidenceScope(Map<String, Object> candidate, Map<String, Object> targetSnapshot) {
        String acceptedVersion = str(candidate, "acceptedVersion");
        String targetVersion = str(map(targetSnapshot, "source"), "version");
        boolean hasPredecessors = !strings(candidate.get("predecessorAttemptIds")).isEmpty();
        boolean partialAdopted = !str(candidate, "lastAttemptId").isBlank() || !strings(candidate.get("adoptedPaths")).isEmpty();
        boolean combinationChanged = hasPredecessors || partialAdopted || !acceptedVersion.equals(targetVersion);
        return obj(
            "originalAcceptanceVersion", acceptedVersion,
            "targetVersion", targetVersion,
            "predecessorAttemptCount", strings(candidate.get("predecessorAttemptIds")).size(),
            "combinationChanged", combinationChanged,
            "originalVerificationAppliesToCurrentCombination", false,
            "originalReviewAppliesToCurrentCombination", false,
            "revalidation", "REQUIRED");
    }

    /**
     * 绑定完整目标快照、原验收、前序链与所选归档对象。文件名允许换行，采用结构化编码。
     */
    private String selectionDigest(Map<String, Object> candidate, List<Map<String, Object>> changes,
            Map<String, Object> targetSnapshot, Map<String, Object> semantic) {
        Map<String, Object> canonical = obj("version", 2, "candidateId", candidate.get("id"), "taskId", candidate.get("taskId"),
            "queueKey", candidate.get("queueKey"), "acceptedVersion", candidate.get("acceptedVersion"),
            "acceptanceRecord", candidate.get("acceptanceRecord"), "execution", candidate.get("execution"),
            "baselineCheckpoint", candidate.get("baselineCheckpoint"), "resultCheckpoint", candidate.get("resultCheckpoint"),
            "predecessorAttemptIds", strings(candidate.get("predecessorAttemptIds")), "target", targetSnapshot,
            "changes", changes.stream().sorted(Comparator.comparing(change -> str(change, "path"))).toList());
        // 无适用预警的历史组合沿用原摘要。覆盖缺口和预警变化均需重新复审。
        if (!"NOT_APPLICABLE".equals(map(semantic, "coverage").get("status")) || !objects(semantic.get("warnings")).isEmpty()) {
            canonical.put("version", 3);
            canonical.put("semantic", semantic);
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(CANONICAL_JSON.writeValueAsBytes(canonical)));
        } catch (NoSuchAlgorithmException | JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private record PredecessorChain(Map<String, Object> startSnapshot, List<String> attemptIds) {
    }

    private Map<String, Object> head(String key) {
        return store.list(KIND).stream().filter(item -> key.equals(str(item, "queueKey")) && !TERMINAL.contains(str(item, "state")))
            .min(Comparator.comparingLong(this::position)).orElse(null);
    }

    private boolean isHead(Map<String, Object> candidate) {
        Map<String, Object> first = head(str(candidate, "queueKey"));
        return first != null && str(candidate, "id").equals(first.get("id")) && pathBlocker(candidate) == null;
    }

    private ReentrantLock lock(Map<String, Object> candidate) {
        return locks.computeIfAbsent(str(candidate, "queueKey"), ignored -> new ReentrantLock());
    }

    /**
     * 同一路径曾被其他物理仓库占用时，旧未决结果仍阻止沿新物理队列写入。
     */
    private Map<String, Object> pathBlocker(Map<String, Object> candidate) {
        String common = str(map(candidate, "targetSnapshot"), "commonDirectory");
        if (common.isBlank()) return null;
        return store.list(KIND).stream().filter(item -> !str(candidate, "queueKey").equals(str(item, "queueKey"))
                && str(candidate, "executionNodeId").equals(str(item, "executionNodeId"))
                && !TERMINAL.contains(str(item, "state")))
            .filter(item -> {
                String previous = str(map(item, "targetSnapshot"), "commonDirectory");
                return !previous.isBlank() && canonicalDirectory(common).equals(canonicalDirectory(previous));
            }).min(Comparator.comparing(item -> str(item, "createdAt"))).orElse(null);
    }

    private void save(Map<String, Object> candidate, String type, String message) {
        store.commitRecords(Map.of(KIND, List.of(candidate)), str(candidate, "taskId"), type, message);
    }

    private List<String> selectedPaths(Map<String, Object> input, List<Map<String, Object>> changes) {
        List<String> available = changes.stream().map(item -> str(item, "path")).toList();
        if (!input.containsKey("paths")) return available;
        if (!(input.get("paths") instanceof List<?> values) || values.isEmpty() || values.size() > 100
                || values.stream().anyMatch(value -> !(value instanceof String path) || path.isBlank())) throw new ApiException(400, "paths 必须为非空文件路径数组");
        List<String> paths = values.stream().map(String.class::cast).toList();
        if (paths.stream().distinct().count() != paths.size() || !available.containsAll(paths)) throw new ApiException(400, "路径重复或不属于当前未采纳的候选文件");
        return paths;
    }

    private Map<String, Object> checkedManifest(Map<String, Object> task, Map<String, Object> checkpoint) {
        Map<String, Object> manifest = runtime.checkpointManifest(str(task, "id"), str(checkpoint, "id"), str(checkpoint, "manifestSha256"));
        if (!str(task, "id").equals(str(checkpoint, "taskId")) || !str(task, "id").equals(str(manifest, "taskId"))
                || !runtime.checkpointWorkspaceMatches(str(checkpoint, "workspace"), str(task, "workspace"))
                || !str(checkpoint, "workspace").equals(str(manifest, "workspace")) || !str(checkpoint, "version").equals(str(manifest, "version"))
                || !str(checkpoint, "head").equals(str(manifest, "head")) || !"READY".equals(str(manifest, "status"))
                || !sameJson(map(checkpoint, "metadata"), map(manifest, "metadata"))) throw new ApiException(409, "检查点不属于原任务现场和版本");
        return manifest;
    }

    private List<Map<String, Object>> changes(Map<String, Object> before, Map<String, Object> after) {
        Map<String, Map<String, Object>> left = files(before);
        Map<String, Map<String, Object>> right = files(after);
        List<Map<String, Object>> result = new ArrayList<>();
        Set<String> paths = new TreeSet<>(left.keySet());
        paths.addAll(right.keySet());
        for (String path : paths) {
            Map<String, Object> original = left.getOrDefault(path, obj("exists", false, "state", "ABSENT"));
            Map<String, Object> current = right.getOrDefault(path, obj("exists", false, "state", "ABSENT"));
            if (logical(original).equals(logical(current))) continue;
            if (!Set.of("STORED", "ABSENT").contains(str(original, "state")) || !Set.of("STORED", "ABSENT").contains(str(current, "state"))) throw new ApiException(409, "候选包含未完整归档的文件");
            result.add(obj("path", path, "beforeExists", bool(original, "exists", false), "beforeSha256", str(original, "sha256"), "beforeExecutable", bool(original, "executable", false),
                "beforeBlob", str(original, "blob"), "afterExists", bool(current, "exists", false), "afterSha256", str(current, "sha256"), "afterExecutable", bool(current, "executable", false), "afterBlob", str(current, "blob")));
            if (result.size() > 100) throw new ApiException(409, "单个候选超过 100 个文件，请拆分任务");
        }
        return result;
    }

    private Map<String, Map<String, Object>> files(Map<String, Object> manifest) {
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        for (Map<String, Object> value : objects(manifest.get("files"))) {
            String path = str(value, "path");
            if (path.isBlank() || result.putIfAbsent(path, value) != null) throw new ApiException(409, "检查点文件路径缺失或重复");
        }
        return result;
    }

    private List<Object> logical(Map<String, Object> value) {
        return List.of(bool(value, "exists", false), str(value, "state"), str(value, "sha256"), bool(value, "executable", false));
    }

    private Map<String, Object> reference(Map<String, Object> value) {
        return value.isEmpty() ? obj() : obj("id", value.get("id"), "manifestSha256", value.get("manifestSha256"), "version", value.get("version"), "status", value.get("status"));
    }

    private long position(Map<String, Object> value) {
        if (!(value.get("queuePosition") instanceof Number number) || number.longValue() < 1) throw new ApiException(409, "仓库整合队列序号缺失，必须核对原记录");
        return number.longValue();
    }

    private boolean identityMatches(Map<String, Object> identity, Map<String, Object> snapshot) {
        return !identity.isEmpty() && identity.entrySet().stream().allMatch(entry -> sameJson(entry.getValue(), snapshot.get(entry.getKey())));
    }

    private boolean sameJson(Object left, Object right) {
        if (left instanceof Number a && right instanceof Number b) return a.toString().equals(b.toString());
        if (left instanceof Map<?, ?> a && right instanceof Map<?, ?> b) return a.keySet().equals(b.keySet())
            && a.entrySet().stream().allMatch(entry -> sameJson(entry.getValue(), b.get(entry.getKey())));
        if (left instanceof List<?> a && right instanceof List<?> b) {
            if (a.size() != b.size()) return false;
            for (int index = 0; index < a.size(); index++) if (!sameJson(a.get(index), b.get(index))) return false;
            return true;
        }
        return Objects.equals(left, right);
    }

    private String queueKey(String nodeId, Map<String, Object> snapshot) {
        String common = str(snapshot, "commonDirectory");
        String identity = str(snapshot, "commonDirectoryIdentity");
        if (common.isBlank() || identity.isBlank()) throw new ApiException(409, "缺少原仓库公共目录身份");
        synchronized (store) {
            List<Map<String, Object>> candidates = store.list(KIND).stream()
                .filter(item -> nodeId.equals(str(item, "executionNodeId"))).toList();
            for (Map<String, Object> candidate : candidates) {
                if (identity.equals(str(map(candidate, "targetSnapshot"), "commonDirectoryIdentity"))) return str(candidate, "queueKey");
            }
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((nodeId + "\n" + identity).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }

    private String canonicalDirectory(String directory) {
        String canonical = Path.of(directory).toAbsolutePath().normalize().toString();
        return System.getProperty("os.name", "").startsWith("Windows") ? canonical.toLowerCase(Locale.ROOT) : canonical;
    }
}
