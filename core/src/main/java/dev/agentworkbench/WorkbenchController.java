package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.ResourceManager.ResourceDiagnostics;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import static dev.agentworkbench.Json.*;

/**
 * 供桌面使用的版本化本机 HTTP 接口。
 */
@RestController
@RequestMapping("/api")
public class WorkbenchController {
    private final ExecutionStore store;
    private final WorkbenchCatalog catalog;
    private final WorkbenchEngine engine;
    private final WorkspaceRuntime runtime;
    private final ResourceManager resources;
    private final PlanValidator validator;
    private final ObjectMapper mapper;
    private final ConfigurableApplicationContext application;
    private final FileToolHistory fileTools;
    private final CheckpointExportHistory checkpointHistory;
    private final TerminalExportHistory terminalHistory;
    private final PublicQueryService publicQueries;
    private final RetrievalDiagnosticsService retrievalDiagnostics;

    public WorkbenchController(ExecutionStore store, WorkbenchCatalog catalog, WorkbenchEngine engine, WorkspaceRuntime runtime, ResourceManager resources, PlanValidator validator, ObjectMapper mapper, ConfigurableApplicationContext application) {
        this(store, catalog, engine, runtime, resources, validator, mapper, application,
            runtime == null ? null : new PublicQueryService(store, runtime));
    }

    @Autowired
    public WorkbenchController(ExecutionStore store, WorkbenchCatalog catalog, WorkbenchEngine engine, WorkspaceRuntime runtime,
                               ResourceManager resources, PlanValidator validator, ObjectMapper mapper,
                               ConfigurableApplicationContext application, PublicQueryService publicQueries) {
        this.store = store; this.catalog = catalog; this.engine = engine; this.runtime = runtime; this.resources = resources; this.validator = validator; this.mapper = mapper;
        this.application = application;
        this.fileTools = new FileToolHistory(store, catalog, runtime);
        this.checkpointHistory = new CheckpointExportHistory(store, runtime, mapper);
        this.terminalHistory = new TerminalExportHistory(store, mapper);
        this.publicQueries = publicQueries;
        this.retrievalDiagnostics = new RetrievalDiagnosticsService(store, catalog, runtime);
    }

    @GetMapping("/health")
    public Map<String, Object> health() { return obj("status", store.healthy() ? "UP" : "DEGRADED", "version", WorkbenchVersion.CURRENT, "apiVersion", 1, "schemaVersion", ExecutionStore.SCHEMA_VERSION, "workspaceSelectionVersion", 1, "fileToolProtocolVersion", 2, "diffViewProtocolVersion", 1, "checkpointProtocolVersion", 1, "integrationQueueProtocolVersion", 1, "terminalProtocolVersion", 1, "terminalLimits", TerminalController.limits(), "corePid", ProcessHandle.current().pid()); }

    @PostMapping("/shutdown")
    public Map<String, Object> shutdown() {
        Thread.startVirtualThread(() -> {
            try { Thread.sleep(200); } catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
            application.close();
        });
        return obj("status", "STOPPING", "message", "正在受控停止任务并保存状态");
    }

    @GetMapping("/state")
    public Map<String, Object> state() {
        List<Map<String, Object>> tasks = store.list("task");
        List<Map<String, Object>> summaries = tasks.stream().map(task -> {
            Map<String, Object> value = taskSnapshot(task);
            value.remove("partialDelivery");
            value.remove("blockedDelivery");
            value.remove("repairReplan");
            value.remove("evidence"); value.remove("context"); value.remove("profileSnapshot"); value.remove("routeSnapshot");
            if (value.containsKey("workflow")) { Map<String, Object> workflow = new java.util.LinkedHashMap<>(map(value, "workflow")); workflow.remove("dsl"); workflow.remove("bindings"); workflow.remove("agentDefinitions"); value.put("workflow", workflow); }
            value.remove("workflowHistory");
            if (value.containsKey("collaboration")) { Map<String, Object> collaboration = new java.util.LinkedHashMap<>(map(value, "collaboration")); collaboration.remove("definitions"); value.put("collaboration", collaboration); }
            value.put("evidenceCount", objects(task.get("evidence")).size()); return value;
        }).toList();
        return obj("projects", store.list("project"), "tasks", summaries, "routes", catalog.routes(), "memories", store.list("memory"), "profiles", store.list("profile"), "agentDefinitions", store.list("agentDefinition"),
            "executionNodes", executionNodes(), "repositoryBindings", store.list("repositoryBinding"), "workers", workers(), "processRecovery", engine.processRecovery(),
            "system", obj("version", WorkbenchVersion.CURRENT, "modelCapacity", 2, "activeModels", resources.activeModels(), "resources", resources.snapshot(), "storageHealthy", store.healthy(),
                "eventCursor", store.latestEvent(), "credentialStorage", "SESSION_ONLY", "releaseStatus", "DEVELOPMENT_PREVIEW", "terminalProtocolVersion", 1, "terminalLimits", TerminalController.limits(), "capabilities", List.of("Git 隔离工作目录", "三模式阶段编排", "根预算与验证预留", "独立审查与人工验收", "结果未知保护", "持久事件续读", "原现场持久交互终端"),
                "limitations", List.of("API 兼容性须按实际端点验证", "原生 CLI 费用与内部请求数为软预算", "本机工作目录隔离不等于操作系统安全隔离", "MCP、自动采纳、三端打包与长期性能尚待发布验收")));
    }

    @PostMapping("/projects")
    public Map<String, Object> project(@RequestBody Map<String, Object> body) { return catalog.importProject(body); }

    /**
     * 当前核心的持有、申请和依赖等待分别呈现；诊断读取不释放资源。
     */
    @GetMapping("/resources")
    public Map<String, Object> resourceDiagnostics(@RequestParam(defaultValue = "50") int limit) {
        if (limit < 1 || limit > 200) throw new ApiException(400, "资源诊断条数应为 1 至 200");
        ResourceDiagnostics snapshot = resources.diagnostics();
        List<Map<String, Object>> blocked = snapshot.blocked().stream().limit(limit)
            .map(request -> obj("requestId", request.requestId(), "owner", request.owner(), "missing", request.missing(),
                "holders", request.holders().stream().limit(limit).toList(), "holderCount", request.holders().size())).toList();
        List<Map<String, Object>> cycles = snapshot.rejectedCycles().reversed().stream().limit(limit)
            .map(cycle -> obj("rejectedId", cycle.rejectedId(), "rejectedKind", cycle.rejectedKind(), "owner", cycle.owner(),
                "edges", cycle.edges().stream().limit(limit).toList(), "edgeCount", cycle.edges().size(), "detectedAt", cycle.detectedAt())).toList();
        return obj("protocolVersion", 1, "scope", "LOCAL_LEASES_AND_TEAM_DEPENDENCIES", "capturedAt", now(),
            "capacities", snapshot.capacities(), "used", snapshot.used(),
            "admission", snapshot.admission(),
            "holders", obj("total", snapshot.holders().size(), "items", snapshot.holders().stream().limit(limit).toList()),
            "waiters", obj("total", snapshot.waiters().size(), "items", snapshot.waiters().stream().limit(limit).toList()),
            "dependencyWaits", obj("total", snapshot.dependencyWaits().size(), "items", snapshot.dependencyWaits().stream().limit(limit).toList()),
            "blocked", obj("total", snapshot.blocked().size(), "items", blocked),
            "rejectedCycles", obj("total", snapshot.rejectedCycles().size(), "items", cycles));
    }

    /**
     * 本机 MCP 等待与原持久门禁逐段采样，不推断未登记的资源申请。
     */
    @GetMapping("/resources/external-waits")
    public Map<String, Object> externalResourceWaits(@RequestParam(defaultValue = "50") int limit) {
        if (limit < 1 || limit > 200) throw new ApiException(400, "外部等待诊断条数应为 1 至 200");
        return engine.externalResourceWaits(limit);
    }

    /**
     * 只读显示持久未决预约，历史本地授予不表示当前进程仍在运行。
     */
    @GetMapping("/resources/model-request-leases")
    public Map<String, Object> modelRequestLeases(@RequestParam(defaultValue = "50") int limit) {
        return engine.modelRequestLeaseDiagnostics("", limit);
    }

    /**
     * 同机共享容量独立采样，只有原数据目录可以核对自己的未决请求。
     */
    @GetMapping("/resources/shared-model-capacity")
    public Map<String, Object> sharedModelCapacity(@RequestParam(defaultValue = "50") int limit) {
        if (limit < 1 || limit > 200) throw new ApiException(400, "共享预约条数应为 1 至 200");
        SharedModelCapacityLedger ledger = store.sharedModelCapacity();
        if (ledger == null) throw new ApiException(503, "当前核心尚未启用共享模型容量账本");
        Map<String, Object> snapshot = ledger.diagnostics(limit);
        snapshot.put("localDataIdentity", store.sharedDataIdentity());
        snapshot.put("coreSessionId", store.coreSessionId());
        snapshot.put("limit", limit);
        return snapshot;
    }

    @GetMapping("/tasks/{id}/model-request-leases")
    public Map<String, Object> taskModelRequestLeases(@PathVariable String id, @RequestParam(defaultValue = "200") int limit) {
        return engine.modelRequestLeaseDiagnostics(id, limit);
    }

    @GetMapping("/stage-resources")
    public Map<String, Object> stageResources(@RequestParam(defaultValue = "") String projectId) {
        return catalog.workflows().stageResources().list(projectId);
    }

    @PostMapping("/stage-resources")
    public Map<String, Object> createStageResource(@RequestBody Map<String, Object> body) {
        return catalog.workflows().stageResources().create(body);
    }

    @PostMapping("/stage-resources/{id}/enabled")
    public Map<String, Object> setStageResourceEnabled(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return catalog.workflows().stageResources().setEnabled(id, body);
    }

    @GetMapping("/execution-nodes")
    public List<Map<String, Object>> executionNodes() {
        catalog.nodes().localNode();
        return store.list("executionNode").stream().map(node -> {
            Map<String, Object> visible = new java.util.LinkedHashMap<>(node), worker = store.find("worker", str(node, "workerId"));
            visible.put("state", !bool(node, "enabled", false) ? "DISABLED" : worker != null && "RUNNING".equals(str(worker, "state"))
                && java.time.Instant.now().isBefore(java.time.Instant.parse(str(worker, "expiresAt"))) ? "ONLINE" : "OFFLINE");
            return visible;
        }).toList();
    }

    @PostMapping("/execution-nodes")
    public Map<String, Object> saveExecutionNode(@RequestBody Map<String, Object> body) { return catalog.nodes().saveNode(body); }

    @GetMapping("/repository-bindings")
    public List<Map<String, Object>> repositoryBindings(@RequestParam(defaultValue = "") String projectId) {
        if (!projectId.isBlank()) catalog.nodes().bindImportedProject(store.get("project", projectId));
        return store.list("repositoryBinding").stream().filter(binding -> projectId.isBlank() || projectId.equals(str(binding, "projectId"))).toList();
    }

    @PostMapping("/repository-bindings")
    public Map<String, Object> saveRepositoryBinding(@RequestBody Map<String, Object> body) { return catalog.nodes().saveBinding(body); }

    @GetMapping("/repository-bindings/{id}/workspace-options")
    public Map<String, Object> workspaceOptions(@PathVariable String id) { return catalog.nodes().workspaceOptions(id); }

    @GetMapping("/repository-integration-queue")
    public Map<String, Object> integrationQueue(@RequestParam String bindingId, @RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "50") int limit) {
        return engine.integrationCandidatePage(bindingId, after, limit);
    }

    @GetMapping("/repository-integration-queue/{id}/preview")
    public Map<String, Object> integrationPreview(@PathVariable String id) { return engine.integrationPreview(id); }

    @PostMapping("/repository-integration-queue/{id}/selection-preview")
    public Map<String, Object> integrationSelectionPreview(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return engine.integrationSelectionPreview(id, body);
    }

    @PostMapping("/repository-integration-queue/{id}/validate")
    public Map<String, Object> integrationValidate(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return engine.integrationValidate(id, body);
    }

    @GetMapping("/repository-integration-queue/{id}/validation")
    public Map<String, Object> integrationValidationStatus(@PathVariable String id, @RequestParam String selectionDigest) {
        return engine.integrationValidationStatus(id, selectionDigest);
    }

    @GetMapping("/repository-integration-queue/{id}/files")
    public Map<String, Object> integrationFilePreview(@PathVariable String id, @RequestParam String path) { return engine.integrationFilePreview(id, path); }

    @PostMapping("/repository-integration-queue/{id}/adopt")
    public Map<String, Object> integrationAdopt(@PathVariable String id, @RequestBody Map<String, Object> body) { return engine.integrationAdopt(id, body); }

    @PostMapping("/repository-integration-queue/{id}/skip")
    public Map<String, Object> integrationSkip(@PathVariable String id, @RequestBody Map<String, Object> body) { return engine.integrationSkip(id, body); }

    @GetMapping("/repository-integration-queue/{id}/reconciliation-preview")
    public Map<String, Object> integrationReconciliationPreview(@PathVariable String id, @RequestParam String bindingId) {
        return engine.integrationReconciliationPreview(id, bindingId);
    }

    @PostMapping("/repository-integration-queue/{id}/reconcile")
    public Map<String, Object> integrationReconcile(@PathVariable String id, @RequestBody Map<String, Object> body) { return engine.integrationReconcile(id, body); }

    @GetMapping("/workers")
    public List<Map<String, Object>> workers() { return store.list("worker").stream().limit(30).toList(); }

    @GetMapping("/process-recovery")
    public Map<String, Object> processRecovery() { return engine.processRecovery(); }

    @GetMapping("/process-recovery/{id}")
    public Map<String, Object> processSession(@PathVariable String id) { return engine.processSession(id); }

    @PostMapping("/process-recovery/{id}/{action}")
    public Map<String, Object> processRecoveryAction(@PathVariable String id, @PathVariable String action, @RequestBody Map<String, Object> body) { return engine.processRecoveryAction(id, action, body); }

    @GetMapping("/tasks/{id}/process-sessions")
    public List<Map<String, Object>> taskProcessSessions(@PathVariable String id) { return engine.taskProcessSessions(id); }

    @GetMapping("/tasks/{id}/worker-leases")
    public Map<String, Object> workerLeases(@PathVariable String id, @RequestParam(defaultValue = "0") long before,
            @RequestParam(defaultValue = "30") int limit, @RequestParam(defaultValue = "") String state) { return store.workerLeasePage(id, before, limit, state); }

    @GetMapping("/tasks/{id}/workspace-write-leases")
    public Map<String, Object> workspaceWriteLeases(@PathVariable String id, @RequestParam(defaultValue = "0") long before,
            @RequestParam(defaultValue = "30") int limit, @RequestParam(defaultValue = "") String state) { return store.workspaceWriteLeasePage(id, before, limit, state); }

    @PostMapping("/projects/{id}/scan")
    public Map<String, Object> scan(@PathVariable String id) { return catalog.scanProject(id); }

    @GetMapping("/projects/{id}/search")
    public Map<String, Object> search(@PathVariable String id, @RequestParam(defaultValue = "") String q) { return catalog.search(id, q); }

    @PostMapping("/projects/{id}/queries")
    public Map<String, Object> createProjectQuery(@PathVariable String id, @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject,
                                                  @RequestBody Map<String, Object> body) {
        return publicQueries().create(subject, id, body);
    }

    @PostMapping("/projects/{id}/queries/async")
    public Map<String, Object> enqueueProjectQuery(@PathVariable String id,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject,
            @RequestBody Map<String, Object> body) {
        return publicQueries().enqueue(subject, id, body);
    }

    @PostMapping("/projects/{id}/queries/{queryId}/cancel")
    public Map<String, Object> cancelProjectQuery(@PathVariable String id, @PathVariable String queryId,
            @RequestParam long expectedRevision,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject) {
        return publicQueries().cancel(subject, id, queryId, expectedRevision);
    }

    @PostMapping("/projects/{id}/queries/{parentQueryId}/followups")
    public Map<String, Object> createProjectFollowup(@PathVariable String id, @PathVariable String parentQueryId,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject,
            @RequestBody Map<String, Object> body) {
        return publicQueries().followup(subject, id, parentQueryId, body, false);
    }

    @PostMapping("/projects/{id}/queries/{parentQueryId}/followups/async")
    public Map<String, Object> enqueueProjectFollowup(@PathVariable String id, @PathVariable String parentQueryId,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject,
            @RequestBody Map<String, Object> body) {
        return publicQueries().followup(subject, id, parentQueryId, body, true);
    }

    @GetMapping("/projects/{id}/queries/{queryId}")
    public Map<String, Object> projectQuery(@PathVariable String id, @PathVariable String queryId,
                                            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject) {
        return publicQueries().get(subject, id, queryId);
    }

    @GetMapping("/projects/{id}/queries/{queryId}/candidates")
    public Map<String, Object> projectQueryCandidates(@PathVariable String id, @PathVariable String queryId,
            @RequestParam(defaultValue = "0") long afterOrdinal, @RequestParam(defaultValue = "50") int limit,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject) {
        return publicQueries().candidates(subject, id, queryId, afterOrdinal, limit);
    }

    @PostMapping("/tasks/{id}/queries")
    public Map<String, Object> createTaskQuery(@PathVariable String id,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject,
            @RequestBody Map<String, Object> body) {
        return publicQueries().createTask(subject, id, body);
    }

    @PostMapping("/tasks/{id}/queries/async")
    public Map<String, Object> enqueueTaskQuery(@PathVariable String id,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject,
            @RequestBody Map<String, Object> body) {
        return publicQueries().enqueueTask(subject, id, body);
    }

    @PostMapping("/tasks/{id}/queries/{queryId}/cancel")
    public Map<String, Object> cancelTaskQuery(@PathVariable String id, @PathVariable String queryId,
            @RequestParam long expectedRevision,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject) {
        return publicQueries().cancelTask(subject, id, queryId, expectedRevision);
    }

    @PostMapping("/tasks/{id}/queries/{parentQueryId}/followups")
    public Map<String, Object> createTaskFollowup(@PathVariable String id, @PathVariable String parentQueryId,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject,
            @RequestBody Map<String, Object> body) {
        return publicQueries().followupTask(subject, id, parentQueryId, body, false);
    }

    @PostMapping("/tasks/{id}/queries/{parentQueryId}/followups/async")
    public Map<String, Object> enqueueTaskFollowup(@PathVariable String id, @PathVariable String parentQueryId,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject,
            @RequestBody Map<String, Object> body) {
        return publicQueries().followupTask(subject, id, parentQueryId, body, true);
    }

    @GetMapping("/tasks/{id}/queries/{queryId}")
    public Map<String, Object> taskQuery(@PathVariable String id, @PathVariable String queryId,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject) {
        return publicQueries().getTask(subject, id, queryId);
    }

    @GetMapping("/tasks/{id}/queries/{queryId}/candidates")
    public Map<String, Object> taskQueryCandidates(@PathVariable String id, @PathVariable String queryId,
            @RequestParam(defaultValue = "0") long afterOrdinal, @RequestParam(defaultValue = "50") int limit,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject) {
        return publicQueries().candidatesTask(subject, id, queryId, afterOrdinal, limit);
    }

    private PublicQueryService publicQueries() {
        if (publicQueries == null) throw new ApiException(503, "公共检索服务未初始化");
        return publicQueries;
    }

    @GetMapping("/tasks/{id}/retrieval-diagnostics")
    public Map<String, Object> retrievalDiagnostics(@PathVariable String id, @RequestParam(defaultValue = "0") long before,
            @RequestParam(defaultValue = "30") int limit,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject) {
        return retrievalDiagnostics.diagnostics(subject, id, before, limit);
    }

    @GetMapping("/tasks/{id}/retrieval-diagnostics/{diagnosticId}")
    public Map<String, Object> retrievalDiagnostic(@PathVariable String id, @PathVariable String diagnosticId,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject) {
        return retrievalDiagnostics.diagnostic(subject, id, diagnosticId);
    }

    @GetMapping("/projects/{id}/retrieval-feedback")
    public Map<String, Object> projectRetrievalFeedback(@PathVariable String id, @RequestParam(defaultValue = "0") long before,
            @RequestParam(defaultValue = "30") int limit,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject) {
        return retrievalDiagnostics.feedback(subject, id, "", before, limit);
    }

    @PostMapping("/projects/{id}/retrieval-feedback")
    public Map<String, Object> projectRetrievalFeedback(@PathVariable String id, @RequestBody Map<String, Object> body,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject) {
        return retrievalDiagnostics.annotate(subject, id, "", body);
    }

    @GetMapping("/tasks/{id}/retrieval-feedback")
    public Map<String, Object> taskRetrievalFeedback(@PathVariable String id, @RequestParam(defaultValue = "0") long before,
            @RequestParam(defaultValue = "30") int limit,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject) {
        return retrievalDiagnostics.feedback(subject, str(store.get("task", id), "projectId"), id, before, limit);
    }

    @PostMapping("/tasks/{id}/retrieval-feedback")
    public Map<String, Object> taskRetrievalFeedback(@PathVariable String id, @RequestBody Map<String, Object> body,
            @RequestAttribute(value = "dev.agentworkbench.publicsearch.QuerySubject", required = false) dev.agentworkbench.publicsearch.QuerySubject subject) {
        return retrievalDiagnostics.annotate(subject, str(store.get("task", id), "projectId"), id, body);
    }

    @GetMapping("/projects/{id}")
    public Map<String, Object> project(@PathVariable String id) { return store.get("project", id); }

    @PostMapping("/tasks")
    public Map<String, Object> createTask(@RequestBody Map<String, Object> body) { return catalog.createTask(body); }

    @GetMapping("/tasks/{id}")
    public Map<String, Object> task(@PathVariable String id) {
        var task = store.get("task", id);
        var detail = taskSnapshot(task);
        detail.put("verificationTimeline", engine.verificationTimeline(task));
        return detail;
    }

    /**
     * 读取时核对已有准备记录，空任务回执不能被界面误作可替换现场。
     */
    private Map<String, Object> taskSnapshot(Map<String, Object> task) {
        Map<String, Object> snapshot = new LinkedHashMap<>(task);
        // 旧任务可能缺少余额或保留了调整前的数值，展示时按原计数重算。
        Map<String, Object> budget = new LinkedHashMap<>(map(task, "budget"));
        if (num(budget, "usedCalls", -1) >= 0) {
            BudgetPolicy.refreshBalances(budget);
            snapshot.put("budget", budget);
        }
        snapshot.put("diffViewProtocolVersion", 1);
        snapshot.put("partialDeliveryProtocolVersion", 1);
        snapshot.put("blockedDeliveryProtocolVersion", 1);
        snapshot.put("checkpointProtocolVersion", 1);
        snapshot.put("integrationQueueProtocolVersion", 1);
        snapshot.put("terminalProtocolVersion", 1);
        snapshot.put("workflowProtocolVersion", 1);
        String terminalId = str(task, "pendingTerminalId");
        if (terminalId.isBlank()) terminalId = str(task, "lastTerminalId");
        if (!terminalId.isBlank()) snapshot.put("terminal", engine.terminal(terminalId));
        snapshot.put("terminalHistoryPresent", !objects(engine.terminalPage(str(task, "id"), 0, 1).get("terminals")).isEmpty());
        if (task.containsKey("workspaceSelection")) snapshot.put("workspacePreparationPresent", runtime.hasWorkspacePreparation(str(task, "id")));
        if (!str(task, "workspaceWriteLeaseId").isBlank()) snapshot.put("workspaceWrite", store.get("workspaceWriteLease", str(task, "workspaceWriteLeaseId")));
        snapshot.put("workspaceWriteHistoryPresent", !store.taskDispatchRecords("workspaceWriteLease", str(task, "id")).isEmpty());
        return snapshot;
    }

    @GetMapping("/tasks/{id}/agent-runs")
    public Map<String, Object> agentRuns(@PathVariable String id, @RequestParam(defaultValue = "0") long before,
            @RequestParam(defaultValue = "30") int limit, @RequestParam(defaultValue = "") String state) {
        Map<String, Object> task = store.get("task", id);
        return store.agentRunPage(str(task, "projectId"), "", id, before, limit, state);
    }

    @GetMapping("/tasks/{id}/checkpoints")
    public Map<String, Object> checkpoints(@PathVariable String id, @RequestParam(defaultValue = "0") long before, @RequestParam(defaultValue = "30") int limit) {
        return engine.checkpointPage(id, before, limit);
    }

    @PostMapping("/tasks/{id}/checkpoints")
    public Map<String, Object> checkpoint(@PathVariable String id, @RequestBody Map<String, Object> body) { return engine.createCheckpoint(id, body); }

    @PostMapping("/tasks/{id}/checkpoint-restores/preview")
    public Map<String, Object> previewCheckpointRestore(@PathVariable String id, @RequestBody Map<String, Object> body) { return engine.previewCheckpointUndo(id, body); }

    @PostMapping("/tasks/{id}/checkpoint-restores")
    public Map<String, Object> checkpointRestore(@PathVariable String id, @RequestBody Map<String, Object> body) { return taskSnapshot(engine.requestCheckpointUndo(id, body)); }

    @GetMapping("/tasks/{id}/task-executions")
    public Map<String, Object> taskExecutions(@PathVariable String id, @RequestParam(defaultValue = "0") long before,
            @RequestParam(defaultValue = "30") int limit, @RequestParam(defaultValue = "") String state) {
        return store.taskExecutionPage(id, before, limit, state);
    }

    @GetMapping("/tasks/{id}/dispatch-actions")
    public Map<String, Object> dispatchActions(@PathVariable String id, @RequestParam(defaultValue = "0") long before,
            @RequestParam(defaultValue = "30") int limit, @RequestParam(defaultValue = "") String state) {
        return store.dispatchActionPage(id, before, limit, state);
    }

    @GetMapping("/tasks/{id}/model-requests")
    public Map<String, Object> modelRequests(@PathVariable String id, @RequestParam(defaultValue = "") String runId,
            @RequestParam(defaultValue = "0") long before, @RequestParam(defaultValue = "30") int limit,
            @RequestParam(defaultValue = "") String state, @RequestParam(defaultValue = "") String q) {
        return store.modelRequestPage(id, runId, before, limit, state, q);
    }

    @GetMapping("/projects/{id}/usage-trends")
    public Map<String, Object> usageTrends(@PathVariable String id, @RequestParam(defaultValue = "7") int days,
            @RequestParam(defaultValue = "") String sessionId, @RequestParam(defaultValue = "") String taskId) {
        return store.usageTrends(id, days, sessionId, taskId);
    }

    @GetMapping("/agent-definitions")
    public List<Map<String, Object>> agentDefinitions(@RequestParam(defaultValue = "") String projectId) {
        if (!projectId.isBlank()) store.get("project", projectId);
        return store.list("agentDefinition").stream().filter(definition -> projectId.isBlank() || str(definition, "projectId").isBlank() || projectId.equals(str(definition, "projectId"))).toList();
    }

    @PostMapping("/agent-definitions")
    public Map<String, Object> saveAgentDefinition(@RequestBody Map<String, Object> body) { return catalog.disableAgentDefinition(body); }

    @GetMapping("/agent-definitions/{id}/versions")
    public Map<String, Object> agentDefinitionVersions(@PathVariable String id, @RequestParam(defaultValue = "0") int before,
            @RequestParam(defaultValue = "15") int limit) { return store.agentDefinitionVersionPage(id, before, limit); }

    @GetMapping("/agent-definitions/{id}/versions/{version}")
    public Map<String, Object> agentDefinitionVersion(@PathVariable String id, @PathVariable int version) { return store.agentDefinitionVersion(id, version); }

    @PostMapping("/agent-definitions/{id}/rollback")
    public Map<String, Object> rollbackAgentDefinition(@PathVariable String id, @RequestBody Map<String, Object> body) {
        throw new ApiException(409, "历史职责内容需要创建 ROLLBACK 候选、试运行并明确发布");
    }

    @GetMapping("/agent-definitions/{id}/markdown")
    public Map<String, Object> exportAgentDefinitionMarkdown(@PathVariable String id) { return catalog.exportAgentDefinitionMarkdown(id); }

    @PostMapping("/agent-definitions/markdown/preview")
    public Map<String, Object> previewAgentDefinitionMarkdown(@RequestBody Map<String, Object> body) { return catalog.previewAgentDefinitionMarkdown(body); }

    @PostMapping("/agent-definitions/markdown/import")
    public Map<String, Object> importAgentDefinitionMarkdown(@RequestBody Map<String, Object> body) {
        throw new ApiException(409, "Markdown 职责导入需要创建候选、试运行并明确发布");
    }

    @PostMapping("/agent-definition-candidates")
    public Map<String, Object> createAgentDefinitionCandidate(@RequestBody Map<String, Object> body) { return engine.agentDefinitionTrials().create(body); }

    @GetMapping("/agent-definition-candidates")
    public Map<String, Object> agentDefinitionCandidates(@RequestParam(defaultValue = "") String definitionId,
            @RequestParam(defaultValue = "0") int before, @RequestParam(defaultValue = "15") int limit) {
        return engine.agentDefinitionTrials().page(definitionId, before, limit);
    }

    @GetMapping("/agent-definition-candidates/{id}")
    public Map<String, Object> agentDefinitionCandidate(@PathVariable String id) { return engine.agentDefinitionTrials().candidate(id); }

    @GetMapping("/agent-definition-candidates/{id}/samples")
    public Map<String, Object> agentDefinitionCandidateSamples(@PathVariable String id) { return engine.agentDefinitionTrials().samples(id); }

    @GetMapping("/agent-definition-candidates/{id}/trials")
    public Map<String, Object> agentDefinitionCandidateTrials(@PathVariable String id) { return engine.agentDefinitionTrials().trials("", id, ""); }

    @GetMapping("/tasks/{id}/agent-definition-trials/mcp-actions")
    public Map<String, Object> agentDefinitionTrialMcpActions(@PathVariable String id, @RequestParam String candidateId) {
        return engine.agentDefinitionTrialMcpActions(id, candidateId);
    }

    @PostMapping("/tasks/{id}/agent-definition-trials/preview")
    public Map<String, Object> previewAgentDefinitionTrial(@PathVariable String id, @RequestBody Map<String, Object> body) { return engine.previewAgentDefinitionTrial(id, body); }

    @PostMapping("/tasks/{id}/agent-definition-trials")
    public Map<String, Object> startAgentDefinitionTrial(@PathVariable String id, @RequestBody Map<String, Object> body) { return engine.startAgentDefinitionTrial(id, body); }

    @GetMapping("/tasks/{id}/agent-definition-trials")
    public Map<String, Object> taskAgentDefinitionTrials(@PathVariable String id, @RequestParam(defaultValue = "") String requestId) { return engine.agentDefinitionTrials().trials(id, "", requestId); }

    @GetMapping("/agent-definition-trials/{id}")
    public Map<String, Object> agentDefinitionTrial(@PathVariable String id) { return engine.agentDefinitionTrials().detail(id); }

    @PostMapping("/agent-definition-trials/{id}/cancel")
    public Map<String, Object> cancelAgentDefinitionTrial(@PathVariable String id, @RequestBody Map<String, Object> body) {
        if (!body.isEmpty()) throw new ApiException(400, "取消试运行不接受其他字段");
        return engine.cancelAgentDefinitionTrial(id);
    }

    @PostMapping("/agent-definition-candidates/{id}/publish")
    public Map<String, Object> publishAgentDefinitionCandidate(@PathVariable String id, @RequestBody Map<String, Object> body) { return engine.publishAgentDefinitionCandidate(id, body); }

    @GetMapping("/tasks/{id}/team")
    public Map<String, Object> team(@PathVariable String id) { return store.team(id); }

    @GetMapping("/tasks/{id}/team/messages")
    public Map<String, Object> teamMessages(@PathVariable String id, @RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "0") long before,
            @RequestParam(defaultValue = "40") int limit) { return store.teamMessages(id, after, before, limit, ""); }

    @PostMapping("/tasks/{id}/team/messages")
    public Map<String, Object> sendTeamMessage(@PathVariable String id, @RequestBody Map<String, Object> body) {
        if (!str(body, "requestId").matches("[A-Za-z0-9_-]{8,100}")) throw new ApiException(400, "用户团队消息编号无效");
        return store.teamMessage(id, "USER", str(body, "recipient"), str(body, "requestId"), catalog.redact(required(body, "content", 6000)), "", "");
    }

    @GetMapping("/tasks/{id}/mcp-operations")
    public List<Map<String, Object>> mcpOperations(@PathVariable String id) {
        store.get("task", id);
        return store.list("mcpOperation").stream().filter(operation -> id.equals(str(operation, "taskId"))).toList();
    }

    @PostMapping("/tasks/{id}/{action}")
    public Map<String, Object> action(@PathVariable String id, @PathVariable String action, @RequestBody(required = false) Map<String, Object> body) { return engine.action(id, action, body == null ? obj() : body); }

    @PostMapping("/tasks/{id}/mcp-authorization")
    public Map<String, Object> mcpAuthorization(@PathVariable String id, @RequestBody Map<String, Object> body) { return engine.action(id, "mcp-authorization", body); }

    @GetMapping("/tasks/{id}/diff")
    public Map<String, Object> diff(@PathVariable String id) {
        Map<String, Object> task = store.get("task", id); String workspace = str(task, "workspace");
        return runtime.legacyDiffView(workspace);
    }

    /**
     * 返回同一内容版本的完整文件清单和单文件预览，选择文件须保留原版本与基线。
     */
    @GetMapping("/tasks/{id}/diff-view")
    public Map<String, Object> diffView(@PathVariable String id, @RequestParam(defaultValue = "") String path,
            @RequestParam(defaultValue = "") String expectedVersion, @RequestParam(defaultValue = "") String expectedBase) {
        return runtime.diffView(str(store.get("task", id), "workspace"), path, expectedVersion, expectedBase);
    }

    @GetMapping("/tasks/{id}/operations")
    public List<Map<String, Object>> operations(@PathVariable String id) {
        store.get("task", id);
        return store.list("operation").stream().filter(operation -> id.equals(str(operation, "taskId"))).toList();
    }

    @GetMapping("/tasks/{id}/file-tool-operations")
    public Map<String, Object> fileToolOperations(@PathVariable String id, @RequestParam(defaultValue = "") String before,
            @RequestParam(defaultValue = "30") int limit, @RequestParam(defaultValue = "") String state) {
        return fileTools.page(id, before, limit, state);
    }

    @GetMapping("/tasks/{id}/events")
    public Map<String, Object> events(@PathVariable String id, @RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "200") int limit) {
        store.requireTaskExists(id); return store.events(id, after, limit);
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter subscribe(@RequestParam(defaultValue = "0") long after, @RequestHeader(value = "Last-Event-ID", required = false) String lastId) {
        long startingCursor = after;
        try { if (lastId != null) { startingCursor = Math.max(after, Long.parseLong(lastId)); } } catch (NumberFormatException ignored) { }
        SseEmitter emitter = new SseEmitter(60000L);
        AtomicBoolean closed = new AtomicBoolean();
        emitter.onCompletion(() -> closed.set(true)); emitter.onTimeout(() -> { closed.set(true); emitter.complete(); }); emitter.onError(ignored -> closed.set(true));
        long initial = startingCursor;
        Thread.startVirtualThread(() -> {
            long cursor = initial;
            try {
                while (!closed.get()) {
                    Map<String, Object> page = store.events(null, cursor, 100);
                    for (Map<String, Object> event : objects(page.get("events"))) {
                        emitter.send(SseEmitter.event().id(String.valueOf(event.get("id"))).name("event").data(event));
                        cursor = ((Number) event.get("id")).longValue();
                    }
                    if (!bool(page, "hasMore", false)) { emitter.send(SseEmitter.event().comment("heartbeat")); Thread.sleep(1500); }
                }
            } catch (Exception exception) { emitter.complete(); }
        });
        return emitter;
    }

    @PostMapping("/routes")
    public Map<String, Object> route(@RequestBody Map<String, Object> body) { return catalog.saveRoute(body); }

    @GetMapping("/routes")
    public List<Map<String, Object>> routes() { return catalog.routes(); }

    @PostMapping("/routes/{id}/probe")
    public Map<String, Object> probe(@PathVariable String id) { return catalog.probe(id); }

    @PostMapping("/memories")
    public Map<String, Object> memory(@RequestBody Map<String, Object> body) { return catalog.saveMemory(body); }

    @PatchMapping("/memories/{id}")
    public Map<String, Object> memory(@PathVariable String id, @RequestBody Map<String, Object> body) { return catalog.editMemory(id, body); }

    @DeleteMapping("/memories/{id}")
    public Map<String, Object> deleteMemory(@PathVariable String id) { store.get("memory", id); store.delete("memory", id); return obj("deleted", true); }

    @PostMapping("/profiles")
    public Map<String, Object> profile(@RequestBody Map<String, Object> body) { return catalog.saveProfile(body); }

    @GetMapping("/profiles/{id}/history")
    public List<Map<String, Object>> profileHistory(@PathVariable String id) { return store.list("profileRevision").stream().filter(item -> id.equals(str(item, "profileId"))).toList(); }

    @PostMapping("/plans/validate")
    public Map<String, Object> validate(@RequestBody Map<String, Object> body) { return validator.validate(body); }

    @GetMapping("/workflows")
    public List<Map<String, Object>> workflows(@RequestParam(defaultValue = "") String projectId) { return catalog.workflows().definitions(projectId); }

    @PostMapping("/workflows")
    public Map<String, Object> workflow(@RequestBody Map<String, Object> body) { return catalog.workflows().save(body); }

    @PostMapping("/workflows/validate")
    public Map<String, Object> validateWorkflow(@RequestBody Map<String, Object> body) { return catalog.workflows().validateDefinition(body); }

    @PostMapping("/workflows/readiness")
    public Map<String, Object> workflowReadiness(@RequestBody Map<String, Object> body) { return catalog.workflowReadiness(body); }

    @PostMapping("/workflows/import")
    public Map<String, Object> importWorkflow(@RequestBody Map<String, Object> body) { return catalog.workflows().imported(body); }

    @GetMapping("/workflows/{id}/versions")
    public Map<String, Object> workflowVersions(@PathVariable String id, @RequestParam(defaultValue = "0") int before, @RequestParam(defaultValue = "30") int limit) { return catalog.workflows().versionPage(id, before, limit); }

    @GetMapping("/workflows/{id}/versions/{version}")
    public Map<String, Object> workflowVersion(@PathVariable String id, @PathVariable int version) { return catalog.workflows().version(id, version); }

    @GetMapping("/workflows/{id}/versions/{version}/export")
    public Map<String, Object> exportWorkflow(@PathVariable String id, @PathVariable int version) { return catalog.workflows().exported(id, version); }

    @PostMapping("/workflows/{id}/rollback")
    public Map<String, Object> rollbackWorkflow(@PathVariable String id, @RequestBody Map<String, Object> body) { return catalog.workflows().rollback(id, body); }

    @GetMapping("/tasks/{id}/workflow-runs")
    public Map<String, Object> workflowRuns(@PathVariable String id, @RequestParam(defaultValue = "0") int before, @RequestParam(defaultValue = "30") int limit) { return engine.workflowRunPage(id, before, limit); }

    @GetMapping("/tasks/{id}/workflow-runs/{runId}/attempts")
    public Map<String, Object> workflowAttempts(@PathVariable String id, @PathVariable String runId, @RequestParam(defaultValue = "0") int before, @RequestParam(defaultValue = "30") int limit) { return engine.workflowAttemptPage(id, runId, before, limit); }

    @PostMapping("/tasks/{id}/workflow-selection")
    public Map<String, Object> selectWorkflow(@PathVariable String id, @RequestBody Map<String, Object> body) { return taskSnapshot(engine.action(id, "workflow-selection", body)); }

    @PostMapping("/tasks/{id}/workflow-readiness")
    public Map<String, Object> taskWorkflowReadiness(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return catalog.workflows().readiness(store.get("task", id), body);
    }

    @PostMapping("/tasks/{id}/workflow-restart")
    public Map<String, Object> restartWorkflow(@PathVariable String id, @RequestBody Map<String, Object> body) { return taskSnapshot(engine.action(id, "workflow-restart", body)); }

    @PostMapping("/tasks/{id}/workflow-generations")
    public Map<String, Object> generateWorkflow(@PathVariable String id, @RequestBody Map<String, Object> body) { return taskSnapshot(engine.action(id, "generate-workflow", body)); }

    @GetMapping("/tasks/{id}/workflow-generations")
    public List<Map<String, Object>> workflowGenerations(@PathVariable String id) { return engine.workflowProposals().generations(id); }

    @GetMapping("/tasks/{id}/workflow-proposals")
    public Map<String, Object> workflowProposals(@PathVariable String id, @RequestParam(defaultValue = "0") int before, @RequestParam(defaultValue = "30") int limit) { return engine.workflowProposals().page(id, before, limit); }

    @GetMapping("/tasks/{id}/workflow-proposals/{proposalId}")
    public Map<String, Object> workflowProposal(@PathVariable String id, @PathVariable String proposalId) { return engine.workflowProposals().proposal(id, proposalId); }

    @PostMapping("/tasks/{id}/workflow-proposals/{proposalId}/publish")
    public Map<String, Object> publishWorkflowProposal(@PathVariable String id, @PathVariable String proposalId, @RequestBody Map<String, Object> body) {
        return engine.publishWorkflowProposal(id, proposalId, body);
    }

    @GetMapping("/tasks/{id}/export")
    public ResponseEntity<byte[]> export(@PathVariable String id) throws IOException {
        engine.requireExecutionSettled(id);
        Map<String, Object> task = store.get("task", id);
        String workspace = str(task, "workspace");
        if (List.of("RUNNING", "QUEUED", "WAITING_RESOURCE", "PAUSING", "CANCELLING").contains(str(task, "state"))) { throw new ApiException(409, "请先暂停任务并等待停止确认后导出一致成果"); }
        String workspaceVersion = workspace.isBlank() ? "" : runtime.fingerprint(workspace);
        boolean unknownRestore = "UNKNOWN".equals(str(task, "state")) && !str(task, "pendingCheckpointRestoreId").isBlank();
        boolean unknownTerminal = "UNKNOWN".equals(str(task, "state")) && !str(task, "pendingTerminalId").isBlank();
        if (!workspace.isBlank() && !str(task, "version").equals(workspaceVersion) && !unknownRestore && !unknownTerminal) { throw new ApiException(409, "当前文件与任务记录的版本不同，请先重新验证，避免将新补丁与旧证据混合导出"); }
        String patch = workspace.isBlank() ? "" : runtime.exportPatch(workspace);
        if (!workspace.isBlank() && !workspaceVersion.equals(runtime.fingerprint(workspace))) { throw new ApiException(409, "生成补丁时文件发生变化，请停止外部修改并重新验证"); }
        FileToolHistory.Snapshot fileToolSnapshot = fileTools.snapshot(id);
        Map<String, Object> integrationSnapshot = engine.integrationHistory(id);
        var verificationTimeline = engine.verificationTimeline(task);
        CheckpointExportHistory.Snapshot checkpointSnapshot = checkpointHistory.snapshot(id, integrationSnapshot);
        TerminalExportHistory.Snapshot terminalSnapshot = terminalHistory.snapshot(id);
        Map<String, Object> retrievalSnapshot = retrievalDiagnostics.export(dev.agentworkbench.publicsearch.QuerySubject.localOwner(), id);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            putZip(zip, "manifest.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(obj("schemaVersion", 1, "taskId", id, "exportedAt", now(), "version", task.get("version"), "baseline", task.get("baseline"), "state", task.get("state"), "outcome", task.get("outcome"), "credentialsIncluded", false,
                "workspaceVersion", workspaceVersion, "workspaceMatchesRecordedVersion", workspace.isBlank() || str(task, "version").equals(workspaceVersion), "unknownRestoreEffects", unknownRestore, "unknownTerminalEffects", unknownTerminal, "checkpointProtocolVersion", 1,
                "checkpointArchiveBytes", checkpointSnapshot.bytes(), "checkpointArchiveScope", "REFERENCED_ROOT_FILES_INDEX_AND_ORIGINAL_RESTORE_JOURNALS", "terminalProtocolVersion", 1,
                "terminalSessions", terminalSnapshot.sessions().size(), "terminalArchiveBytes", terminalSnapshot.bytes(), "terminalArchiveScope", "ORIGINAL_OUTPUT_FILES_UNPUBLISHED_SEGMENTS_AND_RECORDED_GAPS",
                "terminalInputLedgerIncluded", false, "terminalControllerDigestsIncluded", false, "terminalOutputMayEchoInput", true)));
            putZip(zip, "task.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(task));
            putZip(zip, "verification-timeline.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(verificationTimeline));
            putZip(zip, "changes.patch", patch.getBytes(StandardCharsets.UTF_8));
            putZip(zip, "operations.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(operations(id)));
            putZip(zip, "file-tool-operations.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(fileToolSnapshot.operations()));
            putZip(zip, "file-tool-journal-sources.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(fileToolSnapshot.journals()));
            putZip(zip, "checkpoints.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(checkpointSnapshot.checkpoints()));
            putZip(zip, "checkpoint-restores.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(checkpointSnapshot.restores()));
            putZip(zip, "checkpoint-restore-journal-sources.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(checkpointSnapshot.journals()));
            putZip(zip, "repository-integrations.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(integrationSnapshot));
            for (var entry : checkpointSnapshot.files().entrySet()) putZip(zip, entry.getKey(), entry.getValue());
            putZip(zip, "terminals.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(terminalSnapshot.sessions()));
            putZip(zip, "terminal-output-sources.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(terminalSnapshot.outputSources()));
            for (var entry : terminalSnapshot.files().entrySet()) putZip(zip, entry.getKey(), entry.getValue());
            putZip(zip, "agent-runs.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.list("agentRun").stream().filter(run -> id.equals(str(run, "taskId"))).toList()));
            List<Map<String, Object>> definitionTrials = store.list("agentDefinitionTrial").stream().filter(trial -> id.equals(str(trial, "taskId"))).toList();
            putZip(zip, "agent-definition-trials.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(definitionTrials));
            putZip(zip, "agent-definition-candidates.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.list("agentDefinitionCandidate").stream()
                .filter(candidate -> definitionTrials.stream().anyMatch(trial -> str(candidate, "id").equals(str(trial, "candidateId")))).toList()));
            putZip(zip, "task-executions.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.taskDispatchRecords("taskExecution", id)));
            putZip(zip, "dispatch-actions.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.taskDispatchRecords("dispatchAction", id)));
            putZip(zip, "workspace-write-leases.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.taskDispatchRecords("workspaceWriteLease", id)));
            putZip(zip, "model-requests.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.list("modelRequest").stream().filter(request -> id.equals(str(request, "taskId"))).toList()));
            putZip(zip, "model-request-leases.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.list("modelRequestLease").stream().filter(lease -> id.equals(str(lease, "taskId"))).toList()));
            putZip(zip, "retrieval-diagnostics.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(retrievalSnapshot));
            List<Map<String, Object>> taskLeases = store.workerLeases("", id, "");
            putZip(zip, "worker-leases.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(taskLeases.stream().map(WorkerLedger::publicLease).toList()));
            putZip(zip, "workers.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.list("worker").stream().filter(worker -> taskLeases.stream().anyMatch(lease -> str(worker, "id").equals(str(lease, "workerId")))).toList()));
            putZip(zip, "process-sessions.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(engine.taskProcessSessions(id)));
            putZip(zip, "process-observations.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(engine.taskProcessObservations(id)));
            putZip(zip, "execution.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(task.getOrDefault("execution", obj("historical", true))));
            putZip(zip, "mcp-operations.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(mcpOperations(id)));
            putZip(zip, "team.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.team(id)));
            putZip(zip, "team-messages.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.list("teamMessage").stream().filter(message -> id.equals(str(message, "taskId"))).toList()));
            putZip(zip, "team-operations.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.list("teamOperation").stream().filter(operation -> id.equals(str(operation, "taskId"))).toList()));
            putZip(zip, "workflow-runs.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.list("workflowRun").stream().filter(run -> id.equals(str(run, "taskId"))).toList()));
            putZip(zip, "workflow-node-attempts.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.list("workflowNodeAttempt").stream().filter(attempt -> id.equals(str(attempt, "taskId"))).toList()));
            putZip(zip, "workflow-resource-leases.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.list("workflowResourceLease").stream().filter(lease -> id.equals(str(lease, "taskId"))).toList()));
            putZip(zip, "workflow-proposals.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.list("workflowProposal").stream().filter(proposal -> id.equals(str(proposal, "taskId"))).toList()));
            putZip(zip, "workflow-generations.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(store.list("workflowGeneration").stream().filter(generation -> id.equals(str(generation, "taskId"))).toList()));
            StringBuilder lines = new StringBuilder(); long cursor = 0;
            while (true) {
                Map<String, Object> page = store.events(id, cursor, 200);
                for (Map<String, Object> event : objects(page.get("events"))) { lines.append(mapper.writeValueAsString(event)).append('\n'); }
                cursor = ((Number) page.get("cursor")).longValue();
                if (!bool(page, "hasMore", false)) { break; }
            }
            putZip(zip, "events.jsonl", lines.toString().getBytes(StandardCharsets.UTF_8));
            putZip(zip, "README.md", ("# 任务交付包\n\n本包保存需求、固定计划、证据、原始事件和代码补丁。\n\n状态：" + task.get("state") + "\n代码版本：" + task.get("version") + "\n\n验收只记录用户决定，不自动写入原项目。应用补丁前请检查目标版本和未提交修改，并重新运行必要验证。未知操作、失败和未验证项以 task.json 及 operations.json 为准。凭据不包含在本包中。\n").getBytes(StandardCharsets.UTF_8));
        }
        engine.requireExecutionSettled(id);
        checkpointHistory.requireCurrent(id, checkpointSnapshot);
        terminalHistory.requireCurrent(id, terminalSnapshot);
        if (!integrationSnapshot.equals(engine.integrationHistory(id))) throw new ApiException(409, "导出期间仓库整合记录发生变化，请读取当前状态后重试");
        if (!workspace.isBlank() && !workspaceVersion.equals(runtime.fingerprint(workspace))) throw new ApiException(409, "导出期间文件发生变化，请重新读取当前现场。");
        if (!task.equals(store.get("task", id))) throw new ApiException(409, "导出期间任务记录发生变化，请读取当前状态后重试");
        if (!verificationTimeline.equals(engine.verificationTimeline(task))) throw new ApiException(409, "导出期间验证回执发生变化，请读取当前状态后重试");
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=task-" + id + ".zip").contentType(MediaType.parseMediaType("application/zip")).body(bytes.toByteArray());
    }

    @PostMapping("/backup")
    public Map<String, Object> backup() {
        if (resources.activeModels() > 0 || store.list("task").stream().anyMatch(task -> List.of("RUNNING", "WAITING_RESOURCE", "QUEUED", "PAUSING", "CANCELLING").contains(str(task, "state")))) { throw new ApiException(409, "请先暂停任务，才能创建一致备份"); }
        return obj("path", store.backup().toString(), "scope", "STRUCTURED_STATE_ONLY", "message", "仅结构化状态快照；工作目录与成果需通过任务交付包另存，不能当作完整灾难恢复备份");
    }

    private void putZip(ZipOutputStream zip, String path, byte[] content) throws IOException { zip.putNextEntry(new ZipEntry(path)); zip.write(content); zip.closeEntry(); }
}
