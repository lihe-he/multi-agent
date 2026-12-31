package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.runtime.NativeCliReceipt;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.sqlite.Function;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

import static dev.agentworkbench.Json.*;

/**
 * 状态、操作意图和事件共用 SQLite 事务；写失败立即封闭派发。
 */
@Component
public class ExecutionStore implements AutoCloseable {
    /**
     * 结构化状态版本包含终端会话、原动作与字节游标索引。
     */
    public static final int SCHEMA_VERSION = 20;
    private final Connection connection;
    private final ObjectMapper mapper;
    private final Path directory;
    /**
     * 整个核心生命周期持有跨进程锁，防止第二实例恢复并接管相同任务目录。
     */
    private final FileChannel ownershipChannel;
    private final FileLock ownershipLock;
    private volatile boolean healthy = true;
    private ModelRequestLeases modelReservations;
    private SharedModelCapacityLedger sharedModelCapacity;
    private String sharedDataIdentity = "";
    /**
     * 持锁开库的本次身份，同一 JVM 重开数据目录也不能沿用旧核心会话。
     */
    private final String coreSessionId = java.util.UUID.randomUUID().toString();

    @Autowired
    public ExecutionStore(ObjectMapper mapper, @Value("${workbench.data-dir:./data}") String dataDir,
                          @Value("${workbench.shared-capacity-dir:}") String sharedCapacityDirectory) throws Exception {
        this(mapper, dataDir);
        try {
            Path sharedDirectory = sharedCapacityDirectory.isBlank()
                ? Path.of(System.getProperty("user.home"), ".agent-workbench", "shared-capacity") : Path.of(sharedCapacityDirectory);
            if (!sharedDirectory.isAbsolute()) throw new IllegalArgumentException("共享模型容量目录必须为绝对路径");
            enableSharedModelCapacity(new SharedModelCapacityLedger(mapper, sharedDirectory));
        } catch (Exception exception) {
            try { close(); } catch (Exception closeFailure) { exception.addSuppressed(closeFailure); }
            throw exception;
        }
    }

    /**
     * 独立嵌入夹具可仅创建本目录存储；产品入口使用包含共享容量目录的构造。
     */
    public ExecutionStore(ObjectMapper mapper, String dataDir) throws Exception {
        this.mapper = mapper;
        directory = Path.of(dataDir).toAbsolutePath().normalize();
        Files.createDirectories(directory);
        FileChannel channel = null;
        FileLock lock = null;
        Connection opened = null;
        try {
            channel = FileChannel.open(directory.resolve(".core.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try { lock = channel.tryLock(); }
            catch (OverlappingFileLockException exception) { throw new IllegalStateException("核心数据目录已被另一个实例占用，请关闭旧核心后重试", exception); }
            if (lock == null) { throw new IllegalStateException("核心数据目录已被另一个实例占用，请关闭旧核心后重试"); }
            opened = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("workbench.sqlite"));
            Function.create(opened, "session_search_fold", new Function() {
                @Override
                protected void xFunc() throws SQLException { result(foldSearch(value_text(0))); }
            }, 1, Function.FLAG_DETERMINISTIC);
            UsageTrends.install(opened);
            try (var statement = opened.createStatement()) {
                int schemaVersion;
                try (var version = statement.executeQuery("PRAGMA user_version")) {
                    schemaVersion = version.next() ? version.getInt(1) : 0;
                    if (schemaVersion > SCHEMA_VERSION) throw new IllegalStateException("数据版本高于当前核心支持范围，请使用兼容版本");
                }
                statement.execute("PRAGMA journal_mode=WAL");
                statement.execute("PRAGMA synchronous=FULL");
                statement.execute("PRAGMA busy_timeout=5000");
                statement.execute("PRAGMA foreign_keys=ON");
                opened.setAutoCommit(false);
                statement.execute("CREATE TABLE IF NOT EXISTS entities(kind TEXT NOT NULL,id TEXT NOT NULL,body TEXT NOT NULL,PRIMARY KEY(kind,id))");
                if (schemaVersion < 20) {
                    try (var unresolved = statement.executeQuery("SELECT 1 FROM entities AS entity WHERE (entity.kind='modelRequestLease' AND json_extract(entity.body,'$.state') IN ('HELD','UNKNOWN') AND json_type(entity.body,'$.sharedCapacity') IS NULL) OR (entity.kind='modelRequest' AND json_extract(entity.body,'$.engine')='API' AND (json_extract(entity.body,'$.state')='DISPATCHING' OR (json_extract(entity.body,'$.state')='UNKNOWN' AND coalesce(json_extract(entity.body,'$.remoteOutcome'),'UNKNOWN')<>'RESPONSE_RECEIVED')) AND coalesce(json_extract(entity.body,'$.modelRequestLeaseId'),'')='') LIMIT 1")) {
                        if (unresolved.next()) throw new IllegalStateException("历史未决模型请求尚未核对，请先使用原版本逐项核对后升级；原数据版本保持不变");
                    }
                }
                statement.execute("CREATE TABLE IF NOT EXISTS events(id INTEGER PRIMARY KEY AUTOINCREMENT,task_id TEXT NOT NULL,type TEXT NOT NULL,message TEXT NOT NULL,created_at TEXT NOT NULL)");
                statement.execute("CREATE INDEX IF NOT EXISTS events_task_id ON events(task_id,id)");
                statement.execute("CREATE TABLE IF NOT EXISTS source_captures(capture_id TEXT NOT NULL PRIMARY KEY,snapshot_id TEXT NOT NULL UNIQUE,task_id TEXT NOT NULL,revision INTEGER NOT NULL CHECK(revision>=0),state TEXT NOT NULL CHECK(state IN ('CAPTURING','PREPARED','REJECTED','FAILED','UNKNOWN')),authority_digest TEXT NOT NULL CHECK(length(authority_digest)=64),created_at TEXT NOT NULL,updated_at TEXT NOT NULL,UNIQUE(capture_id,snapshot_id,task_id,authority_digest))");
                statement.execute("CREATE INDEX IF NOT EXISTS source_captures_task_state ON source_captures(task_id,state,revision)");
                statement.execute("CREATE TABLE IF NOT EXISTS source_snapshots(snapshot_id TEXT NOT NULL PRIMARY KEY,capture_id TEXT NOT NULL UNIQUE,task_id TEXT NOT NULL,authority_digest TEXT NOT NULL CHECK(length(authority_digest)=64),state TEXT NOT NULL CHECK(state IN ('PREPARED','INVALIDATED','CORRUPT','DELETED')),revision INTEGER NOT NULL CHECK(revision>=0),manifest_json TEXT NOT NULL,coverage_json TEXT NOT NULL,manifest_digest TEXT NOT NULL CHECK(length(manifest_digest)=64),created_at TEXT NOT NULL,updated_at TEXT NOT NULL,FOREIGN KEY(capture_id,snapshot_id,task_id,authority_digest) REFERENCES source_captures(capture_id,snapshot_id,task_id,authority_digest))");
                statement.execute("CREATE INDEX IF NOT EXISTS source_snapshots_task ON source_snapshots(task_id,state,created_at)");
                statement.execute("CREATE TABLE IF NOT EXISTS source_authorities(authority_digest TEXT NOT NULL PRIMARY KEY CHECK(length(authority_digest)=64),task_id TEXT NOT NULL,operation_id TEXT NOT NULL,envelope_json TEXT NOT NULL,created_at TEXT NOT NULL,UNIQUE(authority_digest,task_id,operation_id))");
                statement.execute("CREATE TABLE IF NOT EXISTS source_capture_authorities(capture_id TEXT NOT NULL PRIMARY KEY,snapshot_id TEXT NOT NULL UNIQUE,task_id TEXT NOT NULL,authority_digest TEXT NOT NULL,operation_id TEXT NOT NULL,FOREIGN KEY(capture_id,snapshot_id,task_id,authority_digest) REFERENCES source_captures(capture_id,snapshot_id,task_id,authority_digest),FOREIGN KEY(authority_digest,task_id,operation_id) REFERENCES source_authorities(authority_digest,task_id,operation_id))");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS source_snapshots_authority_reference ON source_snapshots(snapshot_id,task_id,authority_digest)");
                statement.execute("CREATE TABLE IF NOT EXISTS source_analysis_views(analysis_view_id TEXT NOT NULL PRIMARY KEY,snapshot_id TEXT NOT NULL,task_id TEXT NOT NULL,authority_digest TEXT NOT NULL,descriptor_json TEXT NOT NULL,created_at TEXT NOT NULL,FOREIGN KEY(snapshot_id,task_id,authority_digest) REFERENCES source_snapshots(snapshot_id,task_id,authority_digest))");
                RetrievalLedgerSchema.initialize(statement, schemaVersion);
                RetrievalLedger.recover(opened);
                statement.execute("CREATE TABLE IF NOT EXISTS session_messages(sequence INTEGER PRIMARY KEY AUTOINCREMENT,id TEXT NOT NULL UNIQUE,session_id TEXT NOT NULL,request_id TEXT NOT NULL,body TEXT NOT NULL,UNIQUE(session_id,request_id))");
                statement.execute("CREATE INDEX IF NOT EXISTS session_messages_cursor ON session_messages(session_id,sequence)");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_session_project ON entities(kind,json_extract(body,'$.projectId'))");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_agent_run_task ON entities(json_extract(body,'$.taskId'),json_extract(body,'$.stage')) WHERE kind='agentRun'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_model_request_run ON entities(json_extract(body,'$.agentRunId'),json_extract(body,'$.state')) WHERE kind='modelRequest'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_model_request_task ON entities(json_extract(body,'$.taskId')) WHERE kind='modelRequest'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_model_lease_request ON entities(json_extract(body,'$.modelRequestId')) WHERE kind='modelRequestLease'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_model_lease_task_state ON entities(json_extract(body,'$.taskId'),json_extract(body,'$.state')) WHERE kind='modelRequestLease'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_model_request_project_created ON entities(json_extract(body,'$.projectId'),json_extract(body,'$.createdAt')) WHERE kind='modelRequest'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_subtask_root ON entities(json_extract(body,'$.taskId'),json_extract(body,'$.parentRunId'),json_extract(body,'$.state')) WHERE kind='subtask'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_subtask_dispatch ON entities(json_extract(body,'$.parentRunId'),json_extract(body,'$.requestId'),json_extract(body,'$.toolCallId')) WHERE kind='subtask'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_team_message ON entities(json_extract(body,'$.teamId'),json_extract(body,'$.sequence')) WHERE kind='teamMessage'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_effect_state ON entities(json_extract(body,'$.taskId'),json_extract(body,'$.state')) WHERE kind IN ('operation','mcpOperation','teamOperation')");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_checkpoint_task ON entities(json_extract(body,'$.taskId')) WHERE kind IN ('checkpoint','checkpointRestorePreview')");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_worker_lease_operation ON entities(json_extract(body,'$.operationKind'),json_extract(body,'$.operationId')) WHERE kind='workerLease'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_worker_lease_owner ON entities(json_extract(body,'$.workerId'),json_extract(body,'$.state')) WHERE kind='workerLease'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_worker_lease_task ON entities(json_extract(body,'$.taskId'),json_extract(body,'$.state')) WHERE kind='workerLease'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_process_session_owner ON entities(json_extract(body,'$.ownerCorePid'),json_extract(body,'$.ownerCoreStartedAt'),json_extract(body,'$.state')) WHERE kind='processSession'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_process_observation_session ON entities(json_extract(body,'$.sessionId')) WHERE kind='processObservation'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_task_execution_attempt ON entities(json_extract(body,'$.taskId'),json_extract(body,'$.attempt')) WHERE kind='taskExecution'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_dispatch_execution ON entities(json_extract(body,'$.taskExecutionId')) WHERE kind='dispatchAction'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_dispatch_active_task ON entities(json_extract(body,'$.taskId')) WHERE kind='dispatchAction' AND json_extract(body,'$.state') IN ('PENDING','CLAIMED')");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_dispatch_pending ON entities(json_extract(body,'$.state')) WHERE kind='dispatchAction'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_dispatch_task ON entities(json_extract(body,'$.taskId'),json_extract(body,'$.state')) WHERE kind IN ('dispatchAction','taskExecution')");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_workspace_write_root ON entities(json_extract(body,'$.taskExecutionId')) WHERE kind='workspaceWriteLease'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_workspace_write_scope ON entities(json_extract(body,'$.scopeKey')) WHERE kind='workspaceWriteLease' AND json_extract(body,'$.protectionReleased')=0");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_workspace_write_task ON entities(json_extract(body,'$.taskId'),json_extract(body,'$.state')) WHERE kind='workspaceWriteLease'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_terminal_active_task ON entities(json_extract(body,'$.taskId')) WHERE kind='terminalSession' AND json_extract(body,'$.state') IN ('QUEUED','STARTING','RUNNING','STOPPING')");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_terminal_task ON entities(json_extract(body,'$.taskId')) WHERE kind='terminalSession'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_terminal_start_request ON entities(json_extract(body,'$.taskId'),json_extract(body,'$.startRequestId')) WHERE kind='terminalSession' AND json_extract(body,'$.startRequestId') IS NOT NULL");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_terminal_action_request ON entities(json_extract(body,'$.terminalId'),json_extract(body,'$.requestId')) WHERE kind='terminalAction'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_terminal_action_sequence ON entities(json_extract(body,'$.terminalId'),json_extract(body,'$.sequence')) WHERE kind='terminalAction'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_terminal_action_state ON entities(json_extract(body,'$.terminalId'),json_extract(body,'$.state')) WHERE kind='terminalAction'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_terminal_output_offset ON entities(json_extract(body,'$.terminalId'),json_extract(body,'$.epoch'),json_extract(body,'$.offset')) WHERE kind='terminalOutputSegment'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_terminal_output_next ON entities(json_extract(body,'$.terminalId'),json_extract(body,'$.epoch'),json_extract(body,'$.next')) WHERE kind='terminalOutputSegment'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_workflow_generation ON entities(json_extract(body,'$.taskId'),json_extract(body,'$.generation')) WHERE kind='workflowRun'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_workflow_run_task ON entities(json_extract(body,'$.taskId'),json_extract(body,'$.state')) WHERE kind='workflowRun'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_workflow_node_attempt ON entities(json_extract(body,'$.workflowRunId'),json_extract(body,'$.nodeId'),json_extract(body,'$.attempt')) WHERE kind='workflowNodeAttempt'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_workflow_node_active ON entities(json_extract(body,'$.workflowRunId'),json_extract(body,'$.nodeId')) WHERE kind='workflowNodeAttempt' AND json_extract(body,'$.endedAt') IS NULL");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_workflow_nodes_run ON entities(json_extract(body,'$.workflowRunId'),json_extract(body,'$.nodeId')) WHERE kind='workflowNodeAttempt'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_workflow_resource_attempt ON entities(json_extract(body,'$.workflowNodeAttemptId')) WHERE kind='workflowResourceLease'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_workflow_resource_task ON entities(json_extract(body,'$.taskId'),json_extract(body,'$.state')) WHERE kind='workflowResourceLease'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_workflow_proposal_source ON entities(json_extract(body,'$.agentRunId'),json_extract(body,'$.modelRequestId'),json_extract(body,'$.toolCallId')) WHERE kind='workflowProposal'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_schedule_occurrence ON entities(json_extract(body,'$.scheduleId'),json_extract(body,'$.occurrenceKey')) WHERE kind='scheduleOccurrence'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_schedule_occurrence_history ON entities(json_extract(body,'$.scheduleId'),json_extract(body,'$.state')) WHERE kind='scheduleOccurrence'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_schedule_revision_order ON entities(json_extract(body,'$.scheduleId'),json_extract(body,'$.version')) WHERE kind='scheduleRevision'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_schedule_revision_version ON entities(json_extract(body,'$.scheduleId'),json_extract(body,'$.version')) WHERE kind='scheduleRevision'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_schedule_recovery_occurrence ON entities(json_extract(body,'$.occurrenceId'),json_extract(body,'$.createdAt')) WHERE kind='scheduleOccurrenceRecovery'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_retrieval_diagnostic_call ON entities(json_extract(body,'$.agentRunId'),json_extract(body,'$.modelRequestId'),json_extract(body,'$.toolCallId')) WHERE kind='retrievalDiagnostic'");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_retrieval_diagnostic_task ON entities(json_extract(body,'$.taskId')) WHERE kind='retrievalDiagnostic'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_retrieval_feedback_request ON entities(json_extract(body,'$.feedbackScope'),json_extract(body,'$.requestId')) WHERE kind='retrievalFeedback'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_retrieval_feedback_successor ON entities(json_extract(body,'$.supersedesId')) WHERE kind='retrievalFeedback' AND json_extract(body,'$.supersedesId') IS NOT NULL");
                statement.execute("CREATE INDEX IF NOT EXISTS entities_retrieval_feedback_scope ON entities(json_extract(body,'$.feedbackScope')) WHERE kind='retrievalFeedback'");
                statement.execute("UPDATE entities SET body=json_set(body,'$.status','UNKNOWN','$.reason','CORE_REOPENED_NO_REPLAY','$.presentation','NO_MESSAGE') WHERE kind='retrievalDiagnostic' AND json_extract(body,'$.status')='PREPARED'");
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS entities_task_schedule_occurrence ON entities(json_extract(body,'$.scheduleOccurrenceId')) WHERE kind='task' AND json_extract(body,'$.scheduleOccurrenceId') IS NOT NULL");
                boolean rebuildSearch;
                try (var tables = statement.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='session_search'")) { rebuildSearch = schemaVersion < 3 || !tables.next(); }
                statement.execute("CREATE VIRTUAL TABLE IF NOT EXISTS session_search USING fts5(project_id UNINDEXED,session_id UNINDEXED,message_id UNINDEXED,sequence UNINDEXED,content,tokenize='trigram case_sensitive 1')");
                statement.execute("CREATE TRIGGER IF NOT EXISTS session_search_insert AFTER INSERT ON session_messages BEGIN INSERT INTO session_search(rowid,project_id,session_id,message_id,sequence,content) VALUES(new.sequence,json_extract(new.body,'$.projectId'),new.session_id,new.id,new.sequence,session_search_fold(json_extract(new.body,'$.content'))); END");
                statement.execute("CREATE TRIGGER IF NOT EXISTS session_search_delete AFTER DELETE ON session_messages BEGIN DELETE FROM session_search WHERE rowid=old.sequence; END");
                statement.execute("CREATE TRIGGER IF NOT EXISTS session_search_update AFTER UPDATE ON session_messages BEGIN DELETE FROM session_search WHERE rowid=old.sequence; INSERT INTO session_search(rowid,project_id,session_id,message_id,sequence,content) VALUES(new.sequence,json_extract(new.body,'$.projectId'),new.session_id,new.id,new.sequence,session_search_fold(json_extract(new.body,'$.content'))); END");
                if (rebuildSearch) {
                    statement.execute("DELETE FROM session_search");
                    statement.execute("INSERT INTO session_search(rowid,project_id,session_id,message_id,sequence,content) SELECT sequence,json_extract(body,'$.projectId'),session_id,id,sequence,session_search_fold(json_extract(body,'$.content')) FROM session_messages");
                }
                statement.execute("PRAGMA user_version=" + SCHEMA_VERSION);
                opened.commit(); opened.setAutoCommit(true);
            }
            connection = opened; ownershipChannel = channel; ownershipLock = lock;
        } catch (Exception exception) {
            if (opened != null) { try { if (!opened.getAutoCommit()) opened.rollback(); } catch (SQLException ignored) { } }
            if (opened != null) { try { opened.close(); } catch (SQLException ignored) { } }
            if (lock != null) { try { lock.release(); } catch (java.io.IOException ignored) { } }
            if (channel != null) { try { channel.close(); } catch (java.io.IOException ignored) { } }
            throw exception;
        }
    }

    public Path directory() { return directory; }
    public boolean healthy() { return healthy; }
    String coreSessionId() { return coreSessionId; }

    synchronized void enableSharedModelCapacity(SharedModelCapacityLedger ledger) {
        if (modelReservations != null || sharedModelCapacity != null) throw new ApiException(409, "模型预约已经初始化，不能切换共享账本");
        sharedDataIdentity = physicalDataIdentity();
        sharedModelCapacity = Objects.requireNonNull(ledger);
    }

    SharedModelCapacityLedger sharedModelCapacity() { return sharedModelCapacity; }

    String sharedDataIdentity() {
        if (sharedModelCapacity == null) return "";
        if (!sharedDataIdentity.equals(physicalDataIdentity())) throw new ApiException(503, "原数据目录物理身份已变化，停止共享容量准入");
        return sharedDataIdentity;
    }

    private String physicalDataIdentity() {
        try {
            Path realDirectory = directory.toRealPath();
            String source = realDirectory + "\n" + SharedModelCapacityLedger.physicalDirectoryIdentity(realDirectory);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new ApiException(503, "原数据目录身份无法核对，停止共享容量准入");
        }
    }

    synchronized ModelRequestLeases installModelRequestLeases(ResourceManager resources) {
        if (modelReservations == null) modelReservations = new ModelRequestLeases(this, resources);
        else if (!modelReservations.uses(resources)) throw new ApiException(409, "数据目录已经绑定另一资源管理器");
        return modelReservations;
    }

    synchronized ModelRequestLeases modelRequestLeases() {
        if (modelReservations == null) {
            modelReservations = new ModelRequestLeases(this, new ResourceManager());
            modelReservations.recover();
        }
        return modelReservations;
    }


    private void recoverModelRequestsBeforeFinish() {
        if (modelReservations != null) modelReservations.recover();
        else if (!list("modelRequestLease").isEmpty()) modelRequestLeases();
    }

    public synchronized List<Map<String, Object>> list(String kind) {
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind=? ORDER BY rowid DESC")) {
            query.setString(1, kind);
            try (var rows = query.executeQuery()) {
                List<Map<String, Object>> result = new ArrayList<>();
                while (rows.next()) { result.add(decode(rows.getString(1))); }
                return result;
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 沿用项目索引，只读取最近一条阻止重复建单的任务。历史证据和上下文无需反序列化。
     */
    synchronized Map<String, Object> existingTaskForGoal(String projectId, String goal) {
        String sql = """
            SELECT id, json_extract(body,'$.title'), json_extract(body,'$.state'), json_extract(body,'$.acceptedAt')
            FROM entities
            WHERE kind='task' AND json_extract(body,'$.projectId')=? AND json_extract(body,'$.goal')=?
              AND coalesce(json_extract(body,'$.state'),'') NOT IN ('FAILED','CANCELLED','CLOSED')
            ORDER BY rowid DESC LIMIT 1
            """;
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, projectId);
            query.setString(2, goal);
            try (var row = query.executeQuery()) {
                if (!row.next()) return Map.of();
                return obj("id", row.getString(1), "title", row.getString(2), "state", row.getString(3), "acceptedAt", row.getString(4));
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 按操作创建顺序读取最近一次根审查及其前一轮必要验证。单独重试审查可复用同轮验证。
     */
    synchronized List<Map<String, Object>> latestGateOperations(String taskId, int commandCount) {
        String sql = """
            SELECT operation.body FROM entities operation
            WHERE operation.kind='operation' AND json_extract(operation.body,'$.taskId')=?
              AND (json_extract(operation.body,'$.kind')='REVIEW'
                   OR (json_extract(operation.body,'$.kind')='VERIFICATION' AND json_extract(operation.body,'$.stage')='verify'
                       AND json_type(operation.body,'$.reproduction') IS NULL))
            ORDER BY operation.rowid DESC
            """;
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, taskId);
            try (var rows = query.executeQuery()) {
                List<Map<String, Object>> operations = new ArrayList<>();
                while (operations.size() <= commandCount && rows.next()) {
                    Map<String, Object> operation = decode(rows.getString(1));
                    if ("REVIEW".equals(operation.get("kind")) && !operations.isEmpty()) {
                        if ("VERIFICATION".equals(operations.getFirst().get("kind"))) break;
                        continue;
                    }
                    operations.addFirst(operation);
                }
                return operations;
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    public synchronized Map<String, Object> find(String kind, String id) {
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind=? AND id=?")) {
            query.setString(1, kind);
            query.setString(2, id);
            try (var rows = query.executeQuery()) { return rows.next() ? decode(rows.getString(1)) : null; }
        } catch (Exception exception) { throw failure(exception); }
    }

    public Map<String, Object> get(String kind, String id) {
        Map<String, Object> result = find(kind, id);
        if (result == null) { throw new ApiException(404, "记录不存在：" + kind); }
        return result;
    }

    /**
     * 历史分页通过任务编号核对对应记录的存在性。
     */
    synchronized void requireTaskExists(String taskId) {
        try (var query = connection.prepareStatement("SELECT 1 FROM entities AS entity WHERE entity.kind='task' AND entity.id=?")) {
            query.setString(1, taskId);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new ApiException(404, "记录不存在：task");
            }
        } catch (SQLException exception) {
            throw failure(exception);
        }
    }

    public synchronized Map<String, Object> put(String kind, Map<String, Object> entity) {
        transaction(() -> write(kind, entity));
        return entity;
    }

    /**
     * 只登记私有捕获意图；摘要比较不代替宿主授权，也不表示对象已写入。
     */
    synchronized boolean beginSourceCapture(String captureId, String taskId, String authorityDigest, String snapshotId) {
        requireSourceUuid(captureId, "captureId"); requireSourceUuid(snapshotId, "snapshotId");
        requireSourceTaskId(taskId); requireSourceSha256(authorityDigest);
        int[] inserted = {0}; String timestamp = now();
        transaction(() -> {
            try (var statement = connection.prepareStatement("INSERT INTO source_captures(capture_id,snapshot_id,task_id,revision,state,authority_digest,created_at,updated_at) VALUES(?,?,?,0,'CAPTURING',?,?,?) ON CONFLICT DO NOTHING")) {
                statement.setString(1, captureId); statement.setString(2, snapshotId); statement.setString(3, taskId);
                statement.setString(4, authorityDigest); statement.setString(5, timestamp); statement.setString(6, timestamp);
                inserted[0] = statement.executeUpdate();
            }
        });
        return inserted[0] == 1;
    }

    /**
     * 由宿主 envelope 同事务保存捕获意图与可回解引用；调用者在此边界复核当前宿主事实。
     */
    synchronized boolean beginAuthorizedSourceCapture(SourceAuthorityResolver.Envelope authority, String captureId, String snapshotId) {
        requireSourceUuid(captureId, "captureId"); requireSourceUuid(snapshotId, "snapshotId");
        requireSourceTaskId(authority.taskId()); requireSourceSha256(authority.digest());
        boolean[] created = {false}; String timestamp = now();
        transaction(() -> {
            try (var existing = connection.prepareStatement("SELECT 1 FROM source_captures WHERE capture_id=? OR snapshot_id=?")) {
                existing.setString(1, captureId); existing.setString(2, snapshotId);
                try (var rows = existing.executeQuery()) { if (rows.next()) return; }
            }
            try (var insert = connection.prepareStatement("INSERT INTO source_authorities(authority_digest,task_id,operation_id,envelope_json,created_at) VALUES(?,?,?,?,?) ON CONFLICT(authority_digest) DO NOTHING")) {
                insert.setString(1, authority.digest()); insert.setString(2, authority.taskId()); insert.setString(3, authority.operationId());
                insert.setString(4, authority.canonicalJson()); insert.setString(5, timestamp); insert.executeUpdate();
            }
            try (var existing = connection.prepareStatement("SELECT task_id,operation_id,envelope_json FROM source_authorities WHERE authority_digest=?")) {
                existing.setString(1, authority.digest());
                try (var rows = existing.executeQuery()) {
                    if (!rows.next() || !authority.taskId().equals(rows.getString(1)) || !authority.operationId().equals(rows.getString(2))
                            || !authority.canonicalJson().equals(rows.getString(3))) throw new SQLException("SOURCE authority identity conflict");
                }
            }
            try (var insert = connection.prepareStatement("INSERT INTO source_captures(capture_id,snapshot_id,task_id,revision,state,authority_digest,created_at,updated_at) VALUES(?,?,?,0,'CAPTURING',?,?,?)")) {
                insert.setString(1, captureId); insert.setString(2, snapshotId); insert.setString(3, authority.taskId());
                insert.setString(4, authority.digest()); insert.setString(5, timestamp); insert.setString(6, timestamp); insert.executeUpdate();
            }
            try (var insert = connection.prepareStatement("INSERT INTO source_capture_authorities(capture_id,snapshot_id,task_id,authority_digest,operation_id) VALUES(?,?,?,?,?)")) {
                insert.setString(1, captureId); insert.setString(2, snapshotId); insert.setString(3, authority.taskId());
                insert.setString(4, authority.digest()); insert.setString(5, authority.operationId()); insert.executeUpdate();
            }
            appendEvent(authority.taskId(), "SOURCE_CAPTURE_STARTED", "SOURCE capture " + captureId + " reserved");
            created[0] = true;
        });
        return created[0];
    }

    /**
     * 私有绑定只提供后续原 actor 重解算的字节；缺少绑定的历史元数据不能据此消费源码。
     */
    synchronized Map<String, Object> sourceSnapshotAuthority(String snapshotId) {
        requireSourceUuid(snapshotId, "snapshotId");
        try (var query = connection.prepareStatement("SELECT b.capture_id,b.snapshot_id,b.task_id,b.authority_digest,b.operation_id,a.envelope_json FROM source_capture_authorities b JOIN source_authorities a ON a.authority_digest=b.authority_digest AND a.task_id=b.task_id AND a.operation_id=b.operation_id WHERE b.snapshot_id=?")) {
            query.setString(1, snapshotId);
            try (var rows = query.executeQuery()) {
                return rows.next() ? obj("captureId", rows.getString(1), "snapshotId", rows.getString(2), "taskId", rows.getString(3),
                    "authorityDigest", rows.getString(4), "operationId", rows.getString(5), "envelopeJson", rows.getString(6)) : null;
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 分析 view 与已准备、已绑定原授权的 UUID 快照持久关联；相同身份不能替换描述字节。
     */
    synchronized boolean bindSourceAnalysisView(String snapshotId, String taskId, String authorityDigest, String viewId, String descriptorJson) {
        requireSourceUuid(snapshotId, "snapshotId"); requireSourceTaskId(taskId); requireSourceSha256(authorityDigest);
        if (viewId == null || !viewId.matches("sha256:[0-9a-f]{64}") || descriptorJson == null || !descriptorJson.equals(SourceSnapshotMetadata.canonicalJson(descriptorJson))
                || !viewId.equals("sha256:" + SourceSnapshotMetadata.digest(descriptorJson))) throw new ApiException(400, "SOURCE 分析视图身份无效");
        boolean[] bound = {false};
        transaction(() -> {
            try (var query = connection.prepareStatement("SELECT 1 FROM source_snapshots s JOIN source_capture_authorities b ON b.snapshot_id=s.snapshot_id AND b.capture_id=s.capture_id AND b.task_id=s.task_id AND b.authority_digest=s.authority_digest WHERE s.snapshot_id=? AND s.task_id=? AND s.authority_digest=? AND s.state='PREPARED'")) {
                query.setString(1, snapshotId); query.setString(2, taskId); query.setString(3, authorityDigest);
                try (var rows = query.executeQuery()) { if (!rows.next()) return; }
            }
            int inserted;
            try (var insert = connection.prepareStatement("INSERT INTO source_analysis_views(analysis_view_id,snapshot_id,task_id,authority_digest,descriptor_json,created_at) VALUES(?,?,?,?,?,?) ON CONFLICT(analysis_view_id) DO NOTHING")) {
                insert.setString(1, viewId); insert.setString(2, snapshotId); insert.setString(3, taskId); insert.setString(4, authorityDigest);
                insert.setString(5, descriptorJson); insert.setString(6, now()); inserted = insert.executeUpdate();
            }
            Map<String, Object> stored = sourceAnalysisView(viewId);
            if (stored == null || !snapshotId.equals(stored.get("snapshotId")) || !taskId.equals(stored.get("taskId"))
                    || !authorityDigest.equals(stored.get("authorityDigest")) || !descriptorJson.equals(stored.get("descriptorJson"))) throw new SQLException("SOURCE analysis view identity conflict");
            if (inserted == 1) appendEvent(taskId, "SOURCE_ANALYSIS_VIEW_REGISTERED", "SOURCE analysis view " + viewId + " registered");
            bound[0] = true;
        });
        return bound[0];
    }

    synchronized Map<String, Object> sourceAnalysisView(String viewId) {
        if (viewId == null || !viewId.matches("sha256:[0-9a-f]{64}")) throw new ApiException(400, "SOURCE 分析视图身份无效");
        try (var query = connection.prepareStatement("SELECT snapshot_id,task_id,authority_digest,descriptor_json FROM source_analysis_views WHERE analysis_view_id=?")) {
            query.setString(1, viewId);
            try (var rows = query.executeQuery()) {
                return rows.next() ? obj("snapshotId", rows.getString(1), "taskId", rows.getString(2), "authorityDigest", rows.getString(3), "descriptorJson", rows.getString(4)) : null;
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 捕获终态只允许从 CAPTURING 按任务、修订号和 authority 摘要 CAS 写入。
     */
    synchronized boolean transitionSourceCapture(String captureId, String taskId, long expectedRevision, String expectedState, String expectedAuthorityDigest, String nextState) {
        requireSourceUuid(captureId, "captureId"); requireSourceTaskId(taskId);
        requireSourceCas(expectedRevision, expectedState, expectedAuthorityDigest, Set.of("CAPTURING", "PREPARED", "REJECTED", "FAILED", "UNKNOWN"));
        if (nextState == null || !Set.of("REJECTED", "FAILED", "UNKNOWN").contains(nextState)) throw new ApiException(400, "无效的 SOURCE 捕获终态");
        if (!"CAPTURING".equals(expectedState)) return false;
        int[] changed = {0};
        transaction(() -> {
            try (var update = connection.prepareStatement("UPDATE source_captures SET state=?,revision=revision+1,updated_at=? WHERE capture_id=? AND task_id=? AND revision=? AND state=? AND authority_digest=?")) {
                update.setString(1, nextState); update.setString(2, now()); update.setString(3, captureId); update.setString(4, taskId);
                update.setLong(5, expectedRevision); update.setString(6, expectedState); update.setString(7, expectedAuthorityDigest);
                changed[0] = update.executeUpdate();
            }
        });
        return changed[0] == 1;
    }

    /**
     * 元数据登记与准备事件共用 CAS 事务；调用方仍须另行证明活跃授权和对象完整性。
     */
    synchronized boolean prepareSourceSnapshot(String captureId, String taskId, long expectedRevision, String expectedState, String expectedAuthorityDigest,
                                                String snapshotId, String manifestJson, String coverageJson, String manifestDigest) {
        requireSourceUuid(captureId, "captureId"); requireSourceUuid(snapshotId, "snapshotId"); requireSourceTaskId(taskId);
        requireSourceCas(expectedRevision, expectedState, expectedAuthorityDigest, Set.of("CAPTURING", "PREPARED", "REJECTED", "FAILED", "UNKNOWN"));
        SourceSnapshotMetadata.Validated metadata = SourceSnapshotMetadata.validate(captureId, taskId, expectedAuthorityDigest, snapshotId, manifestJson, coverageJson, manifestDigest);
        if (!"CAPTURING".equals(expectedState)) return false;
        boolean[] prepared = {false}; String timestamp = now();
        transaction(() -> {
            try (var update = connection.prepareStatement("UPDATE source_captures SET state='PREPARED',revision=revision+1,updated_at=? WHERE capture_id=? AND snapshot_id=? AND task_id=? AND revision=? AND state=? AND authority_digest=?")) {
                update.setString(1, timestamp); update.setString(2, captureId); update.setString(3, snapshotId); update.setString(4, taskId);
                update.setLong(5, expectedRevision); update.setString(6, expectedState); update.setString(7, expectedAuthorityDigest);
                if (update.executeUpdate() != 1) return;
            }
            try (var insert = connection.prepareStatement("INSERT INTO source_snapshots(snapshot_id,capture_id,task_id,authority_digest,state,revision,manifest_json,coverage_json,manifest_digest,created_at,updated_at) VALUES(?,?,?,?,'PREPARED',0,?,?,?,?,?)")) {
                insert.setString(1, snapshotId); insert.setString(2, captureId); insert.setString(3, taskId); insert.setString(4, expectedAuthorityDigest);
                insert.setString(5, metadata.manifestJson()); insert.setString(6, metadata.coverageJson()); insert.setString(7, metadata.manifestDigest());
                insert.setString(8, timestamp); insert.setString(9, timestamp); insert.executeUpdate();
            }
            appendEvent(taskId, "SOURCE_SNAPSHOT_PREPARED", "SOURCE snapshot " + snapshotId + " prepared"); prepared[0] = true;
        });
        return prepared[0];
    }

    /**
     * 元数据快照终态不可恢复，撤销与损坏不会回落为可消费状态。
     */
    synchronized boolean transitionSourceSnapshot(String snapshotId, String taskId, long expectedRevision, String expectedAuthorityDigest, String nextState) {
        requireSourceUuid(snapshotId, "snapshotId"); requireSourceTaskId(taskId); requireSourceSha256(expectedAuthorityDigest);
        if (expectedRevision < 0 || expectedRevision == Long.MAX_VALUE || nextState == null || !Set.of("INVALIDATED", "CORRUPT", "DELETED").contains(nextState)) throw new ApiException(400, "无效的 SOURCE 快照 CAS 条件");
        int[] changed = {0};
        transaction(() -> {
            try (var update = connection.prepareStatement("UPDATE source_snapshots SET state=?,revision=revision+1,updated_at=? WHERE snapshot_id=? AND task_id=? AND revision=? AND state='PREPARED' AND authority_digest=?")) {
                update.setString(1, nextState); update.setString(2, now()); update.setString(3, snapshotId); update.setString(4, taskId);
                update.setLong(5, expectedRevision); update.setString(6, expectedAuthorityDigest); changed[0] = update.executeUpdate();
            }
            if (changed[0] == 1) appendEvent(taskId, "SOURCE_SNAPSHOT_" + nextState, "SOURCE snapshot " + snapshotId + " " + nextState);
        });
        return changed[0] == 1;
    }

    synchronized Map<String, Object> sourceCapture(String captureId) {
        requireSourceUuid(captureId, "captureId");
        try (var query = connection.prepareStatement("SELECT capture_id,snapshot_id,task_id,revision,state,authority_digest,created_at,updated_at FROM source_captures WHERE capture_id=?")) {
            query.setString(1, captureId);
            try (var rows = query.executeQuery()) {
                return rows.next() ? obj("captureId", rows.getString(1), "snapshotId", rows.getString(2), "taskId", rows.getString(3), "revision", rows.getLong(4),
                    "state", rows.getString(5), "authorityDigest", rows.getString(6), "createdAt", rows.getString(7), "updatedAt", rows.getString(8)) : null;
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 只回读并重验登记元数据；不提供 SOURCE 字节或证明当前 actor 有权消费。
     */
    synchronized Map<String, Object> sourceSnapshot(String snapshotId) {
        requireSourceUuid(snapshotId, "snapshotId");
        Map<String, Object> record;
        try (var query = connection.prepareStatement("SELECT snapshot_id,capture_id,task_id,authority_digest,state,revision,manifest_json,coverage_json,manifest_digest,created_at,updated_at FROM source_snapshots WHERE snapshot_id=?")) {
            query.setString(1, snapshotId);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) return null;
                record = obj("snapshotId", rows.getString(1), "captureId", rows.getString(2), "taskId", rows.getString(3), "authorityDigest", rows.getString(4),
                    "state", rows.getString(5), "revision", rows.getLong(6), "manifestJson", rows.getString(7), "coverageJson", rows.getString(8),
                    "manifestDigest", rows.getString(9), "createdAt", rows.getString(10), "updatedAt", rows.getString(11));
                requireSourceUuid(str(record, "captureId"), "captureId"); requireSourceTaskId(str(record, "taskId"));
                requireSourceSha256(str(record, "authorityDigest"));
                if (rows.getLong(6) < 0 || rows.getLong(6) == Long.MAX_VALUE || !Set.of("PREPARED", "INVALIDATED", "CORRUPT", "DELETED").contains(str(record, "state"))) throw new IllegalStateException("Invalid SOURCE snapshot identity");
            }
        } catch (Exception exception) { throw failure(exception); }
        try {
            SourceSnapshotMetadata.Validated metadata = SourceSnapshotMetadata.validate(str(record, "captureId"), str(record, "taskId"), str(record, "authorityDigest"), snapshotId,
                str(record, "manifestJson"), str(record, "coverageJson"), str(record, "manifestDigest"));
            if (!metadata.manifestJson().equals(record.get("manifestJson")) || !metadata.coverageJson().equals(record.get("coverageJson"))) throw new ApiException(400, "SOURCE 持久元数据字节已变化");
            return record;
        } catch (ApiException exception) {
            if (exception.status() != 400) throw exception;
            if ("PREPARED".equals(str(record, "state"))) {
                boolean changed = transitionSourceSnapshot(snapshotId, str(record, "taskId"), ((Number) record.get("revision")).longValue(), str(record, "authorityDigest"), "CORRUPT");
                if (!changed) throw new ApiException(409, "SOURCE 快照状态已变化，请重新核对");
            }
            throw new ApiException(409, "SOURCE 快照元数据损坏，已拒绝读取");
        }
    }

    synchronized RetrievalStart beginRetrievalQuery(String queryId, String requestId, dev.agentworkbench.publicsearch.QuerySubject subject,
                                                    dev.agentworkbench.publicsearch.PublicQueryCondition condition,
                                                    Map<String, Object> capabilities) {
        return beginRetrievalQuery(queryId, requestId, subject, condition, capabilities, subject.captureScope().digest());
    }

    synchronized RetrievalStart beginRetrievalQuery(String queryId, String requestId, dev.agentworkbench.publicsearch.QuerySubject subject,
                                                    dev.agentworkbench.publicsearch.PublicQueryCondition condition,
                                                    Map<String, Object> capabilities, String captureScopeDigest) {
        return beginRetrievalQuery(queryId, requestId, subject, condition, capabilities, captureScopeDigest, "QUERY_CREATED");
    }

    synchronized RetrievalStart beginRetrievalQuery(String queryId, String requestId, dev.agentworkbench.publicsearch.QuerySubject subject,
                                                    dev.agentworkbench.publicsearch.PublicQueryCondition condition,
                                                    Map<String, Object> capabilities, String captureScopeDigest, String creationReason) {
        if (subject.kind() != dev.agentworkbench.publicsearch.QuerySubject.Kind.PROJECT_USER
            && subject.kind() != dev.agentworkbench.publicsearch.QuerySubject.Kind.TASK_USER
            && subject.kind() != dev.agentworkbench.publicsearch.QuerySubject.Kind.PROJECT_GRANT) throw new ApiException(403, "公共检索需要已解析的项目或任务主体");
        if (captureScopeDigest == null || !captureScopeDigest.matches("[0-9a-f]{64}")) throw new ApiException(400, "查询捕获范围摘要无效");
        if (!Set.of("QUERY_CREATED", "SYNCHRONOUS_QUERY_CREATED", "ASYNC_QUERY_ENQUEUED").contains(creationReason)) throw new ApiException(400, "查询创建原因无效");
        if (requestId == null || !requestId.matches("[A-Za-z0-9_-]{8,160}")) throw new ApiException(400, "查询 requestId 必须为 8 至 160 个安全字符");
        String scope = RetrievalLedger.idempotencyScope(subject);
        Map<String, Object> existing;
        try { existing = RetrievalLedger.find(connection, scope, requestId); }
        catch (Exception exception) { throw failure(exception); }
        if (existing != null) {
            boolean legacyProjectPolicy = subject.kind() == dev.agentworkbench.publicsearch.QuerySubject.Kind.PROJECT_USER
                && subject.captureScope().digest().equals(existing.get("policyDigest"));
            if (!condition.digest().equals(existing.get("conditionDigest")) || !subject.authorityDigest().equals(existing.get("authorityDigest"))
                    || !subject.asMap().equals(existing.get("subject")) || !condition.toMap().equals(existing.get("condition"))
                    || (!captureScopeDigest.equals(existing.get("policyDigest")) && !legacyProjectPolicy)) {
                throw new ApiException(409, "查询 requestId 已用于不同条件或授权版本");
            }
            return new RetrievalStart(existing, false);
        }
        java.util.concurrent.atomic.AtomicReference<Map<String, Object>> created = new java.util.concurrent.atomic.AtomicReference<>();
        transaction(() -> {
            RetrievalLedger.create(connection, queryId, requestId, subject, condition, capabilities, captureScopeDigest, creationReason);
            created.set(RetrievalLedger.query(connection, queryId));
        });
        return new RetrievalStart(created.get(), true);
    }

    synchronized boolean transitionRetrievalQuery(String queryId, long revision, String from, String authorityDigest, String to, String reason) {
        java.util.concurrent.atomic.AtomicBoolean changed = new java.util.concurrent.atomic.AtomicBoolean();
        transaction(() -> changed.set(RetrievalLedger.transition(connection, queryId, revision, from, authorityDigest, to, reason)));
        return changed.get();
    }

    /**
     * 只扫描未领取的持久查询；宿主在实际领取前仍须重新核验当前授权。
     */
    synchronized List<Map<String, Object>> pendingRetrievalQueries(int limit) {
        if (limit < 1 || limit > 100) throw new ApiException(400, "查询队列扫描上限无效");
        try { return RetrievalLedger.pending(connection, limit); }
        catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 领取与取消竞争原修订和授权摘要；零行更新不产生捕获或状态事件。
     */
    synchronized boolean claimRetrievalQuery(String queryId, long revision, String authorityDigest) {
        requireRetrievalCas(revision, authorityDigest);
        return transitionRetrievalQuery(queryId, revision, "QUEUED", authorityDigest, "CAPTURING", "ASYNC_CAPTURE_CLAIMED");
    }

    /**
     * 未领取查询在同事务取消；已开始查询先记录请求，由原执行者返回后确认停止。
     * 调用方须在同一宿主授权临界区内核对查询归属。
     */
    synchronized boolean requestRetrievalCancellation(String queryId, long revision, String authorityDigest) {
        return requestRetrievalCancellation(queryId, revision, authorityDigest, "USER_QUERY_CANCEL_REQUESTED");
    }

    synchronized boolean requestRetrievalCancellation(String queryId, long revision, String authorityDigest, String reason) {
        requireRetrievalCas(revision, authorityDigest);
        if (reason == null || !reason.matches("[A-Z0-9_]{1,120}")) throw new ApiException(400, "查询取消原因代码无效");
        java.util.concurrent.atomic.AtomicBoolean changed = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean synchronousQuery = new java.util.concurrent.atomic.AtomicBoolean();
        transaction(() -> {
            Map<String, Object> current = RetrievalLedger.query(connection, queryId);
            if (current == null || ((Number) current.get("revision")).longValue() != revision
                    || !authorityDigest.equals(current.get("authorityDigest"))) return;
            if (!RetrievalLedger.asynchronous(connection, queryId)) {
                synchronousQuery.set(true);
                return;
            }
            String state = str(current, "status");
            if (!Set.of("QUEUED", "CAPTURING", "RUNNING").contains(state)) return;
            if (!RetrievalLedger.transition(connection, queryId, revision, state, authorityDigest, "CANCEL_REQUESTED", reason)) return;
            if ("QUEUED".equals(state)) {
                if (!RetrievalLedger.transition(connection, queryId, revision + 1, "CANCEL_REQUESTED", authorityDigest,
                        "CANCELLED", "QUERY_CANCELLED_BEFORE_CAPTURE")) throw new SQLException("retrieval cancellation CAS lost");
                RetrievalLedger.writeResult(connection, queryId, obj("scanComplete", false, "sourceSetComplete", false,
                    "candidateCount", 0, "returnedCount", 0, "resultLimitTruncated", false,
                    "reasonCounts", obj("QUERY_CANCELLED_BEFORE_CAPTURE", 1)), obj("completedAt", now()),
                    obj("errorCode", "QUERY_CANCELLED_BEFORE_CAPTURE"));
            }
            changed.set(true);
        });
        if (synchronousQuery.get()) throw new ApiException(409, "仅可取消异步检索查询");
        return changed.get();
    }

    private static void requireRetrievalCas(long revision, String authorityDigest) {
        if (revision < 0 || revision >= Long.MAX_VALUE - 1 || authorityDigest == null || !authorityDigest.matches("[0-9a-f]{64}")) {
            throw new ApiException(400, "查询修订或授权摘要无效");
        }
    }

    synchronized boolean publishRetrievalQuery(String queryId, long revision, String authorityDigest, String snapshotId,
                                               Map<String, Object> snapshot, List<Map<String, Object>> candidates,
                                               List<Map<String, Object>> omissions, Map<String, Object> coverage,
                                               Map<String, Object> timing, Map<String, Object> result, String finalStatus) {
        return publishRetrievalQuery(queryId, revision, authorityDigest,
            List.of(new RetrievalSourceBatch(snapshotId, snapshot, candidates, omissions, coverage)), coverage, timing, result, finalStatus);
    }

    /**
     * 各来源快照、全局候选序号、遗漏与查询终态在同一修订校验事务内发布。
     */
    synchronized boolean publishRetrievalQuery(String queryId, long revision, String authorityDigest, List<RetrievalSourceBatch> batches,
                                               Map<String, Object> coverage, Map<String, Object> timing, Map<String, Object> result,
                                               String finalStatus) {
        if (finalStatus == null || !Set.of("COMPLETED", "PARTIAL", "FAILED").contains(finalStatus)) throw new ApiException(400, "查询终态无效");
        requireRetrievalCas(revision, authorityDigest);
        RetrievalLedger.validatePublication(batches, coverage, timing, result);
        java.util.concurrent.atomic.AtomicBoolean published = new java.util.concurrent.atomic.AtomicBoolean();
        transaction(() -> {
            if (!RetrievalLedger.transition(connection, queryId, revision, "CAPTURING", authorityDigest, "RUNNING", "CAPTURE_COMPLETE_PUBLICATION_STARTED")) return;
            RetrievalLedger.publish(connection, queryId, batches, coverage, timing, result);
            if (!RetrievalLedger.transition(connection, queryId, revision + 1, "RUNNING", authorityDigest, finalStatus, "IMMUTABLE_RESULT_PUBLISHED")) throw new SQLException("retrieval publication CAS lost");
            published.set(true);
        });
        return published.get();
    }

    synchronized boolean finishRetrievalQuery(String queryId, long revision, String expectedState, String authorityDigest,
                                              String finalStatus, String reason, Map<String, Object> coverage,
                                              Map<String, Object> timing, Map<String, Object> result) {
        if (!Set.of("FAILED", "INTERRUPTED", "CANCELLED", "UNKNOWN").contains(finalStatus)) throw new ApiException(400, "查询失败终态无效");
        java.util.concurrent.atomic.AtomicBoolean changed = new java.util.concurrent.atomic.AtomicBoolean();
        transaction(() -> {
            if (!RetrievalLedger.transition(connection, queryId, revision, expectedState, authorityDigest, finalStatus, reason)) return;
            RetrievalLedger.writeResult(connection, queryId, coverage, timing, result); changed.set(true);
        });
        return changed.get();
    }

    synchronized Map<String, Object> retrievalQuery(String queryId) {
        try { return RetrievalLedger.query(connection, queryId); }
        catch (Exception exception) { throw failure(exception); }
    }

    synchronized Map<String, Object> retrievalQueryForRequest(String projectId, String requestId) {
        try { return RetrievalLedger.find(connection, "PROJECT_USER:" + projectId, requestId); }
        catch (Exception exception) { throw failure(exception); }
    }

    synchronized Map<String, Object> retrievalCandidatePage(String queryId, long afterOrdinal, int requestedLimit) {
        if (afterOrdinal < 0 || requestedLimit < 1 || requestedLimit > 100) throw new ApiException(400, "候选游标或每页上限无效");
        return readRetrievalSnapshot(() -> RetrievalLedger.candidates(connection, queryId, afterOrdinal, requestedLimit));
    }

    synchronized List<Map<String, Object>> selectedRetrievalCandidates(dev.agentworkbench.publicsearch.QuerySubject project,
                                                                       List<TaskRetrievalSelections.Reference> refs) {
        return readRetrievalSnapshot(() -> RetrievalLedger.selected(connection, project, refs));
    }

    synchronized Map<String, Object> retrievalCandidateReference(String queryId, String candidateId) {
        return readRetrievalSnapshot(() -> RetrievalLedger.reference(connection, queryId, candidateId));
    }

    synchronized List<Map<String, Object>> retrievalSnapshots(String queryId) {
        return readRetrievalSnapshot(() -> RetrievalLedger.snapshots(connection, queryId));
    }

    /**
     * 输入证明未变且原修订获胜时，结果证明、候选和终态共用一个 SQLite 提交。
     */
    synchronized boolean publishPublicSymbolResult(Map<String, Object> input, long revision, String authorityDigest,
                                                   RetrievalPublication publication, Map<String, Object> timing) {
        String queryId = str(input, "id");
        if (!RetrievalLedger.json(input).equals(RetrievalLedger.json(find("publicSymbolAnalysis", queryId)))) throw new ApiException(409, "PUBLIC_SYMBOL_INPUT_CHANGED");
        requireRetrievalCas(revision, authorityDigest);
        if (!Set.of("COMPLETED", "PARTIAL").contains(publication.status())) throw new ApiException(400, "公共符号发布终态无效");
        if (find("publicSymbolResult", queryId) != null) throw new ApiException(409, "PUBLIC_SYMBOL_RESULT_ALREADY_PUBLISHED");
        RetrievalLedger.validatePublication(publication.batches(), publication.coverage(), timing, publication.result());
        Map<String, Object> proof = PublicSymbolResultProof.create(input, publication);
        java.util.concurrent.atomic.AtomicBoolean published = new java.util.concurrent.atomic.AtomicBoolean();
        transaction(() -> {
            if (!RetrievalLedger.transition(connection, queryId, revision, "CAPTURING", authorityDigest, "RUNNING", "CAPTURE_COMPLETE_PUBLICATION_STARTED")) return;
            write("publicSymbolResult", proof);
            RetrievalLedger.publish(connection, queryId, publication.batches(), publication.coverage(), timing, publication.result());
            if (!RetrievalLedger.transition(connection, queryId, revision + 1, "RUNNING", authorityDigest, publication.status(), "IMMUTABLE_RESULT_PUBLISHED")) throw new SQLException("public symbol result publication CAS lost");
            published.set(true);
        });
        return published.get();
    }

    /**
     * SOURCE 调用诊断固定原成功请求，创建与终态均检查原归属，不把重开记录重新执行。
     */
    synchronized void beginSourceRetrievalDiagnostic(Map<String, Object> record) {
        Map<String, Object> run = get("agentRun", str(record, "agentRunId")), request = get("modelRequest", str(record, "modelRequestId"));
        if (!"PREPARED".equals(str(record, "status")) || !Set.of("RUNNING", "WAITING_TOOL").contains(str(run, "state"))
                || !str(record, "taskId").equals(str(run, "taskId")) || !str(record, "projectId").equals(str(run, "projectId"))
                || !str(record, "taskId").equals(str(request, "taskId")) || !str(record, "projectId").equals(str(request, "projectId"))
                || !str(run, "id").equals(str(request, "agentRunId")) || !"SUCCEEDED".equals(str(request, "state"))
                || !"MODEL_RESPONSE".equals(str(request, "requestKind")) || find("retrievalDiagnostic", str(record, "id")) != null) {
            throw new ApiException(409, "检索诊断缺少原成功模型工具来源");
        }
        transaction(() -> write("retrievalDiagnostic", record));
    }

    synchronized void finishSourceRetrievalDiagnostic(Map<String, Object> record) {
        Map<String, Object> current = get("retrievalDiagnostic", str(record, "id"));
        if (!"PREPARED".equals(str(current, "status")) || !Set.of("COMPLETED", "FAILED", "UNKNOWN").contains(str(record, "status"))) {
            throw new ApiException(409, "已结束的检索诊断不可覆盖");
        }
        for (String field : List.of("id", "projectId", "taskId", "agentRunId", "modelRequestId", "toolCallId", "queryDigest", "authorityDigest", "query", "readAuthorization", "operationId", "workerLeaseId")) {
            if (!RetrievalLedger.json(current.get(field)).equals(RetrievalLedger.json(record.get(field)))) throw new ApiException(409, "检索诊断的原始来源不可替换");
        }
        transaction(() -> write("retrievalDiagnostic", record));
    }

    synchronized List<Map<String, Object>> retrievalDiagnosticCalls(String runId) {
        return retrievalBounded("SELECT body FROM entities WHERE kind='retrievalDiagnostic' AND json_extract(body,'$.agentRunId')=? ORDER BY rowid LIMIT 1001", runId);
    }

    private List<Map<String, Object>> retrievalBounded(String sql, String owner) {
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, owner); List<Map<String, Object>> values = new ArrayList<>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    if (values.size() == 1000) throw new ApiException(409, "检索历史超过单次完整核对上限，请缩小运行范围");
                    values.add(decode(rows.getString(1)));
                }
            }
            return values;
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw failure(exception); }
    }

    synchronized Map<String, Object> retrievalHistoryPage(String kind, String scope, long before, int limit) {
        if (before < 0 || limit < 1 || limit > 100 || !Set.of("retrievalDiagnostic", "retrievalFeedback").contains(kind)) throw new ApiException(400, "检索历史游标或上限无效");
        String field = "retrievalDiagnostic".equals(kind) ? "taskId" : "feedbackScope";
        try (var query = connection.prepareStatement("SELECT rowid,body FROM entities WHERE kind=? AND json_extract(body,'$." + field + "')=?"
                + (before == 0 ? "" : " AND rowid<?") + " ORDER BY rowid DESC LIMIT ?")) {
            int index = 1; query.setString(index++, kind); query.setString(index++, scope); if (before > 0) query.setLong(index++, before); query.setInt(index, limit + 1);
            List<Map<String, Object>> records = new ArrayList<>(); long cursor = before; boolean more = false;
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    if (records.size() == limit) { more = true; break; }
                    cursor = rows.getLong(1); records.add(decode(rows.getString(2)));
                }
            }
            return obj("records", records, "cursor", cursor, "hasMore", more);
        } catch (Exception exception) { throw failure(exception); }
    }

    synchronized List<Map<String, Object>> retrievalRequestHistory(String taskId) {
        return retrievalBounded("SELECT body FROM entities WHERE kind='modelRequest' AND json_extract(body,'$.taskId')=? AND (json_type(body,'$.retrievalContext')='object' OR json_type(body,'$.toolRetrievalContext')='array') ORDER BY rowid LIMIT 1001", taskId);
    }

    synchronized Map<String, Object> retrievalFeedbackForRequest(String scope, String requestId) {
        try (var lookup = connection.prepareStatement("SELECT body FROM entities WHERE kind='retrievalFeedback' AND json_extract(body,'$.feedbackScope')=? AND json_extract(body,'$.requestId')=?")) {
            lookup.setString(1, scope); lookup.setString(2, requestId);
            try (var rows = lookup.executeQuery()) { return rows.next() ? decode(rows.getString(1)) : null; }
        }
        catch (Exception exception) { throw failure(exception); }
    }

    synchronized Map<String, Object> saveRetrievalFeedback(Map<String, Object> record) {
        String scope = str(record, "feedbackScope");
        Map<String, Object> replay = retrievalFeedbackForRequest(scope, str(record, "requestId"));
        if (replay != null) {
            for (String field : List.of("projectId", "taskId", "kind", "requestDigest", "target", "supersedesId")) {
                if (!java.util.Objects.equals(replay.get(field), record.get(field))) throw new ApiException(409, "同一反馈编号不能更改意见或目标");
            }
            return feedbackState(replay);
        }
        if (!str(record, "supersedesId").isBlank()) {
            Map<String, Object> previous = get("retrievalFeedback", str(record, "supersedesId"));
            if (!scope.equals(str(previous, "feedbackScope")) || !map(previous, "target").equals(map(record, "target"))
                    || !"CURRENT".equals(str(feedbackState(previous), "historyState"))) throw new ApiException(409, "只能更正当前范围中尚未撤回的原反馈");
            record.put("chainId", previous.get("chainId"));
        } else record.put("chainId", record.get("id"));
        transaction(() -> write("retrievalFeedback", record));
        return feedbackState(record);
    }

    synchronized Map<String, Object> feedbackState(Map<String, Object> record) {
        Map<String, Object> visible = new LinkedHashMap<>(record);
        try (var lookup = connection.prepareStatement("SELECT 1 FROM entities WHERE kind='retrievalFeedback' AND json_extract(body,'$.supersedesId')=? LIMIT 1")) {
            lookup.setString(1, str(record, "id"));
            try (var rows = lookup.executeQuery()) { visible.put("historyState", rows.next() ? "SUPERSEDED" : "WITHDRAWAL".equals(str(record, "kind")) ? "WITHDRAWN" : "CURRENT"); }
        } catch (Exception exception) { throw failure(exception); }
        visible.remove("feedbackScope"); return visible;
    }

    private void finishPendingRetrievalDiagnostics(String runId) throws SQLException {
        try (var update = connection.prepareStatement("UPDATE entities SET body=json_set(body,'$.status','UNKNOWN','$.reason','RUN_ENDED_NO_REPLAY','$.presentation','NO_MESSAGE') WHERE kind='retrievalDiagnostic' AND json_extract(body,'$.agentRunId')=? AND json_extract(body,'$.status')='PREPARED'")) {
            update.setString(1, runId); update.executeUpdate();
        }
    }

    synchronized List<RetrievalSourceBatch> captureDatabaseSources(String projectId, QueryCondition condition) {
        if (projectId == null || projectId.isBlank() || condition == null) throw new ApiException(400, "数据库查询缺少项目或查询条件");
        return readRetrievalSnapshot(() -> ProjectDatabaseSources.capture(connection, projectId, condition));
    }

    /**
     * 多个 SELECT 共用同一 SQLite 读事务，捕获及分页均使用一致的可见行版本。
     */
    private <T> T readRetrievalSnapshot(Callable<T> read) {
        if (!healthy) throw new ApiException(503, "持久存储不可用，无法读取检索来源");
        try {
            if (!connection.getAutoCommit()) return read.call();
            connection.setAutoCommit(false);
            try { return read.call(); }
            finally { connection.setAutoCommit(true); }
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw failure(exception); }
    }

    synchronized List<Map<String, Object>> retrievalQueryEvents(String queryId) {
        try (var query = connection.prepareStatement("SELECT sequence,from_status,to_status,revision,authority_digest,reason,observed_at FROM retrieval_query_events WHERE query_id=? ORDER BY sequence")) {
            query.setString(1, queryId); List<Map<String, Object>> result = new ArrayList<>();
            try (var rows = query.executeQuery()) { while (rows.next()) result.add(obj("sequence", rows.getLong(1), "fromStatus", rows.getString(2), "toStatus", rows.getString(3), "revision", rows.getLong(4), "authorityDigest", rows.getString(5), "reason", rows.getString(6), "observedAt", rows.getString(7))); }
            return result;
        } catch (Exception exception) { throw failure(exception); }
    }

    record RetrievalStart(Map<String, Object> query, boolean created) { }

    private static void requireSourceCas(long expectedRevision, String expectedState, String expectedAuthorityDigest, Set<String> states) {
        if (expectedRevision < 0 || expectedRevision == Long.MAX_VALUE || expectedState == null || !states.contains(expectedState)) throw new ApiException(400, "无效的 SOURCE 捕获 CAS 条件");
        requireSourceSha256(expectedAuthorityDigest);
    }

    private static void requireSourceUuid(String value, String field) {
        try {
            if (value == null || !java.util.UUID.fromString(value).toString().equals(value)) throw new IllegalArgumentException();
        } catch (IllegalArgumentException exception) { throw new ApiException(400, "无效的 SOURCE " + field); }
    }

    private static void requireSourceTaskId(String taskId) {
        if (taskId == null || !taskId.matches("[A-Za-z0-9._:-]{1,200}")) throw new ApiException(400, "无效的 SOURCE taskId");
    }

    private static void requireSourceSha256(String digest) {
        if (digest == null || !digest.matches("[0-9a-f]{64}")) throw new ApiException(400, "无效的 SOURCE authorityDigest");
    }

    synchronized boolean createScheduleOccurrenceIfAbsent(Map<String, Object> occurrence) {
        int[] inserted = {0};
        transaction(() -> {
            try (var statement = connection.prepareStatement("INSERT OR IGNORE INTO entities(kind,id,body) VALUES('scheduleOccurrence',?,?)")) {
                statement.setString(1, str(occurrence, "id")); statement.setString(2, mapper.writeValueAsString(occurrence)); inserted[0] = statement.executeUpdate();
            }
        });
        return inserted[0] == 1;
    }

    synchronized Map<String, Object> scheduleOccurrence(String scheduleId, String occurrenceKey) {
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind='scheduleOccurrence' AND json_extract(body,'$.scheduleId')=? AND json_extract(body,'$.occurrenceKey')=?")) {
            query.setString(1, scheduleId); query.setString(2, occurrenceKey);
            try (var rows = query.executeQuery()) { return rows.next() ? decode(rows.getString(1)) : null; }
        } catch (Exception exception) { throw failure(exception); }
    }

    synchronized Map<String, Object> scheduledTask(String occurrenceId) {
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind='task' AND json_extract(body,'$.scheduleOccurrenceId')=?")) {
            query.setString(1, occurrenceId);
            try (var rows = query.executeQuery()) { return rows.next() ? decode(rows.getString(1)) : null; }
        } catch (Exception exception) { throw failure(exception); }
    }

    synchronized Map<String, Object> scheduleOccurrenceRecovery(String occurrenceId, String requestId) {
        return find("scheduleOccurrenceRecovery", occurrenceId + ":" + requestId);
    }

    synchronized List<Map<String, Object>> scheduleOccurrenceRecoveries(String occurrenceId) {
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind='scheduleOccurrenceRecovery' AND json_extract(body,'$.occurrenceId')=? ORDER BY rowid")) {
            query.setString(1, occurrenceId);
            try (var rows = query.executeQuery()) {
                List<Map<String, Object>> result = new ArrayList<>();
                while (rows.next()) result.add(decode(rows.getString(1)));
                return result;
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    synchronized void updateScheduleOccurrenceRecovery(Map<String, Object> occurrence, Map<String, Object> recovery) {
        transaction(() -> { write("scheduleOccurrence", occurrence); write("scheduleOccurrenceRecovery", recovery); });
    }

    synchronized List<Map<String, Object>> pendingScheduleOccurrences(int requestedLimit) {
        int limit = Math.max(1, Math.min(500, requestedLimit));
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind='scheduleOccurrence' AND json_extract(body,'$.state')='PENDING' ORDER BY rowid LIMIT ?")) {
            query.setInt(1, limit);
            try (var rows = query.executeQuery()) {
                List<Map<String, Object>> result = new ArrayList<>();
                while (rows.next()) result.add(decode(rows.getString(1)));
                return result;
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    synchronized List<Map<String, Object>> scheduleRevisions(String scheduleId) {
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind='scheduleRevision' AND json_extract(body,'$.scheduleId')=? ORDER BY json_extract(body,'$.version')")) {
            query.setString(1, scheduleId);
            try (var rows = query.executeQuery()) {
                List<Map<String, Object>> result = new ArrayList<>();
                while (rows.next()) result.add(decode(rows.getString(1)));
                return result;
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    synchronized List<Map<String, Object>> scheduleOccurrences(String scheduleId, int requestedLimit) {
        int limit = Math.max(1, Math.min(100, requestedLimit));
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind='scheduleOccurrence' AND json_extract(body,'$.scheduleId')=? ORDER BY rowid DESC LIMIT ?")) {
            query.setString(1, scheduleId); query.setInt(2, limit);
            try (var rows = query.executeQuery()) {
                List<Map<String, Object>> result = new ArrayList<>();
                while (rows.next()) result.add(decode(rows.getString(1)));
                return result;
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    synchronized void createSchedule(Map<String, Object> schedule, Map<String, Object> revision) {
        transaction(() -> { write("schedule", schedule); write("scheduleRevision", revision); });
    }

    synchronized boolean updateScheduleVersion(String scheduleId, int expectedVersion, Map<String, Object> schedule,
                                                Map<String, Object> closedRevision, Map<String, Object> newRevision) {
        boolean[] changed = {false};
        transaction(() -> {
            try (var update = connection.prepareStatement("UPDATE entities SET body=? WHERE kind='schedule' AND id=? AND json_extract(body,'$.version')=?")) {
                update.setString(1, mapper.writeValueAsString(schedule)); update.setString(2, scheduleId); update.setInt(3, expectedVersion);
                if (update.executeUpdate() != 1) return;
            }
            write("scheduleRevision", closedRevision); write("scheduleRevision", newRevision); changed[0] = true;
        });
        return changed[0];
    }

    /**
     * 节点归属、租约和操作记录共用原事务，调用方在同一存储锁内完成版本预检。
     */
    synchronized void commitRecords(Map<String, List<Map<String, Object>>> records, String taskId, String eventType, String message) {
        commitRecords(records, taskId, eventType == null ? List.of() : List.of(obj("type", eventType, "message", message)));
    }

    /**
     * 根状态、执行尝试、队列动作及确认事件一起提交，任何写入失败均不派发。
     */
    synchronized void commitRecords(Map<String, List<Map<String, Object>>> records, String taskId, List<Map<String, Object>> events) {
        transaction(() -> {
            for (var entry : records.entrySet()) for (Map<String, Object> record : entry.getValue()) write(entry.getKey(), record);
            for (Map<String, Object> event : events) appendEvent(taskId, str(event, "type"), str(event, "message"));
        });
    }

    /**
     * 领取在 SQL 中再次限制原状态与版本；零行更新保留原记录，不写任务或执行尝试。
     */
    synchronized boolean claimDispatch(Map<String, Object> task, Map<String, Object> execution, Map<String, Object> action, int expectedVersion) {
        return claimDispatch(task, execution, action, expectedVersion, obj());
    }

    /**
     * 新写入意图与原根领取共用事务，任何一项失败都不留下可执行的归属。
     */
    synchronized boolean claimDispatch(Map<String, Object> task, Map<String, Object> execution, Map<String, Object> action, int expectedVersion, Map<String, Object> writeLease) {
        Map<String, Object> trial = str(action, "agentDefinitionTrialId").isBlank() ? obj() : get("agentDefinitionTrial", str(action, "agentDefinitionTrialId"));
        if (!trial.isEmpty()) {
            if (!"QUEUED".equals(str(trial, "state")) || !str(task, "id").equals(str(trial, "taskId"))
                    || !str(execution, "id").equals(str(trial, "taskExecutionId")) || !str(action, "id").equals(str(trial, "dispatchActionId"))) throw new ApiException(409, "试运行领取失去原根意图");
            copyTaskExecutionSource(trial, task);
        }
        boolean[] claimed = {false};
        transaction(() -> {
            try (var update = connection.prepareStatement("UPDATE entities SET body=? WHERE kind='dispatchAction' AND id=? AND json_extract(body,'$.state')='PENDING' AND json_extract(body,'$.version')=? AND json_extract(body,'$.dispatchCount')=0"
                    + " AND EXISTS(SELECT 1 FROM entities task WHERE task.kind='task' AND task.id=? AND json_extract(task.body,'$.state')='QUEUED' AND json_extract(task.body,'$.taskExecutionId')=? AND json_extract(task.body,'$.dispatchActionId')=?)"
                    + " AND EXISTS(SELECT 1 FROM entities execution WHERE execution.kind='taskExecution' AND execution.id=? AND json_extract(execution.body,'$.state')='QUEUED' AND json_extract(execution.body,'$.dispatchActionId')=?)")) {
                update.setString(1, mapper.writeValueAsString(action)); update.setString(2, str(action, "id")); update.setInt(3, expectedVersion);
                update.setString(4, str(task, "id")); update.setString(5, str(execution, "id")); update.setString(6, str(action, "id")); update.setString(7, str(execution, "id")); update.setString(8, str(action, "id"));
                claimed[0] = update.executeUpdate() == 1;
            }
            if (claimed[0]) {
                write("task", task); write("taskExecution", execution);
                if (!writeLease.isEmpty()) write("workspaceWriteLease", writeLease);
                if (!trial.isEmpty()) write("agentDefinitionTrial", trial);
                appendEvent(str(task, "id"), "TASK_DISPATCHED", "原动作 " + action.get("id") + " 已领取一次，根执行 " + execution.get("id"));
            }
        });
        return claimed[0];
    }

    /**
     * 尝试号按根任务累计，暂停、取消和重开均不重用历史编号。
     */
    synchronized int nextTaskExecutionAttempt(String taskId) {
        try (var query = connection.prepareStatement("SELECT COALESCE(MAX(json_extract(body,'$.attempt')),0)+1 FROM entities WHERE kind='taskExecution' AND json_extract(body,'$.taskId')=?")) {
            query.setString(1, taskId); try (var rows = query.executeQuery()) { return rows.next() ? rows.getInt(1) : 1; }
        } catch (SQLException exception) { throw failure(exception); }
    }

    /**
     * 持久动作按插入顺序有界扫描；被阻塞的旧动作不能遮住后续任务。
     */
    synchronized List<Map<String, Object>> pendingDispatchActions(long after, int requestedLimit) {
        int limit = Math.max(1, Math.min(100, requestedLimit));
        try (var query = connection.prepareStatement("SELECT rowid,body FROM entities WHERE kind='dispatchAction' AND json_extract(body,'$.state')='PENDING' AND rowid>? ORDER BY rowid LIMIT ?")) {
            query.setLong(1, after); query.setInt(2, limit);
            try (var rows = query.executeQuery()) {
                List<Map<String, Object>> actions = new ArrayList<>();
                while (rows.next()) { Map<String, Object> action = decode(rows.getString(2)); action.put("sequence", rows.getLong(1)); actions.add(action); }
                return actions;
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    synchronized List<Map<String, Object>> taskDispatchRecords(String kind, String taskId) {
        if (!Set.of("taskExecution", "dispatchAction", "workspaceWriteLease").contains(kind)) throw new IllegalArgumentException("Invalid dispatch record kind");
        get("task", taskId);
        return dispatchRecords(kind, taskId);
    }

    /**
     * 历史进程门禁保留孤立写入记录的原 Worker 关联，任务删除不代表原进程停止。
     */
    synchronized List<Map<String, Object>> workspaceWriteLeases(String taskId) { return dispatchRecords("workspaceWriteLease", taskId); }

    private List<Map<String, Object>> dispatchRecords(String kind, String taskId) {
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind=? AND json_extract(body,'$.taskId')=? ORDER BY rowid DESC")) {
            query.setString(1, kind); query.setString(2, taskId);
            try (var rows = query.executeQuery()) { List<Map<String, Object>> records = new ArrayList<>(); while (rows.next()) records.add(decode(rows.getString(1))); return records; }
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 根历史保留原 UNKNOWN；核对说明单独保存，只有未核对的未知记录阻止新尝试。
     */
    synchronized boolean hasUnknownTaskExecution(String taskId) {
        try (var query = connection.prepareStatement("SELECT 1 FROM entities WHERE kind IN ('taskExecution','dispatchAction') AND json_extract(body,'$.taskId')=? AND json_extract(body,'$.state')='UNKNOWN' AND json_extract(body,'$.reconciliation') IS NULL LIMIT 1")) {
            query.setString(1, taskId); try (var rows = query.executeQuery()) { return rows.next(); }
        } catch (SQLException exception) { throw failure(exception); }
    }

    public synchronized Map<String, Object> taskExecutionPage(String taskId, long before, int limit, String state) {
        if (!state.isBlank() && !TaskDispatchQueue.EXECUTION_STATES.contains(state)) throw new ApiException(400, "根执行状态无效");
        Map<String, Object> page = dispatchRecordPage("taskExecution", "executions", taskId, before, limit, state);
        for (Map<String, Object> execution : objects(page.get("executions"))) execution.put("dispatchAction", get("dispatchAction", str(execution, "dispatchActionId")));
        return page;
    }

    public synchronized Map<String, Object> dispatchActionPage(String taskId, long before, int limit, String state) {
        if (!state.isBlank() && !TaskDispatchQueue.ACTION_STATES.contains(state)) throw new ApiException(400, "派发动作状态无效");
        return dispatchRecordPage("dispatchAction", "actions", taskId, before, limit, state);
    }

    public synchronized Map<String, Object> workspaceWriteLeasePage(String taskId, long before, int limit, String state) {
        if (!state.isBlank() && !WorkspaceWriteLedger.STATES.contains(state)) throw new ApiException(400, "现场写入归属状态无效");
        return dispatchRecordPage("workspaceWriteLease", "leases", taskId, before, limit, state);
    }

    /**
     * 文件检查点使用稳定行游标；内部撤销预检快照不混入用户选择列表。
     */
    public synchronized Map<String, Object> checkpointPage(String taskId, long before, int requestedLimit) {
        get("task", taskId);
        if (before < 0) throw new ApiException(400, "检查点游标无效。");
        int limit = Math.max(1, Math.min(100, requestedLimit));
        try (var query = connection.prepareStatement("SELECT rowid,body FROM entities WHERE kind='checkpoint' AND json_extract(body,'$.taskId')=? AND COALESCE(json_extract(body,'$.visible'),1)=1"
                + (before > 0 ? " AND rowid<?" : "") + " ORDER BY rowid DESC LIMIT ?")) {
            int index = 1; query.setString(index++, taskId); if (before > 0) query.setLong(index++, before); query.setInt(index, limit + 1);
            List<Map<String, Object>> records = new ArrayList<>(); long cursor = before; boolean more = false;
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    if (records.size() == limit) { more = true; break; }
                    cursor = rows.getLong(1); Map<String, Object> record = decode(rows.getString(2)); record.put("sequence", cursor); records.add(record);
                }
            }
            return obj("checkpoints", records, "cursor", cursor, "hasMore", more);
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 原检查点与序号必须属于指定任务，不能以其他任务的编号恢复文件。
     */
    public synchronized Map<String, Object> checkpointRecord(String taskId, String id) {
        get("task", taskId);
        try (var query = connection.prepareStatement("SELECT rowid,body FROM entities WHERE kind='checkpoint' AND id=?")) {
            query.setString(1, id);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new ApiException(404, "检查点不存在。");
                Map<String, Object> record = decode(rows.getString(2));
                if (!taskId.equals(str(record, "taskId"))) throw new ApiException(403, "检查点不属于此任务。");
                record.put("sequence", rows.getLong(1)); return record;
            }
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 导出读取全部原引用和撤销历史，不使用界面分页上限。
     */
    synchronized List<Map<String, Object>> taskCheckpointRecords(String taskId, String kind) {
        get("task", taskId);
        if (!Set.of("checkpoint", "checkpointRestorePreview").contains(kind)) throw new ApiException(400, "无效检查点记录类型。");
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind=? AND json_extract(body,'$.taskId')=? ORDER BY rowid")) {
            query.setString(1, kind); query.setString(2, taskId);
            List<Map<String, Object>> records = new ArrayList<>();
            try (var rows = query.executeQuery()) { while (rows.next()) { if (records.size() >= 50_000) throw new ApiException(409, "检查点历史超过完整导出上限。"); records.add(decode(rows.getString(1))); } }
            return records;
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw failure(exception); }
    }

    private Map<String, Object> dispatchRecordPage(String kind, String key, String taskId, long before, int requestedLimit, String state) {
        requireTaskExists(taskId);
        if (before < 0) throw new ApiException(400, "根执行游标无效");
        int limit = Math.max(1, Math.min(100, requestedLimit));
        try (var query = connection.prepareStatement("SELECT rowid,body FROM entities WHERE kind=? AND json_extract(body,'$.taskId')=?"
                + (before > 0 ? " AND rowid<?" : "") + (state.isBlank() ? "" : " AND json_extract(body,'$.state')=?") + " ORDER BY rowid DESC LIMIT ?")) {
            int index = 1; query.setString(index++, kind); query.setString(index++, taskId); if (before > 0) query.setLong(index++, before); if (!state.isBlank()) query.setString(index++, state); query.setInt(index, limit + 1);
            List<Map<String, Object>> records = new ArrayList<>(); long cursor = before; boolean more = false;
            try (var rows = query.executeQuery()) {
                while (rows.next()) { if (records.size() == limit) { more = true; break; } cursor = rows.getLong(1); Map<String, Object> record = decode(rows.getString(2)); record.put("sequence", cursor); records.add(record); }
            }
            return obj(key, records, "cursor", cursor, "hasMore", more);
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 控制门禁查询原终端的未决动作，不把全部输入历史装入内存。
     */
    synchronized boolean terminalHasUnsettledAction(String terminalId) {
        try (var query = connection.prepareStatement("SELECT 1 FROM entities WHERE kind='terminalAction' AND json_extract(body,'$.terminalId')=? AND json_extract(body,'$.state') IN ('INTENT','DISPATCHED','UNKNOWN') LIMIT 1")) {
            query.setString(1, terminalId); try (var rows = query.executeQuery()) { return rows.next(); }
        } catch (SQLException exception) { throw failure(exception); }
    }

    synchronized int activeTerminalCount() {
        try (var query = connection.prepareStatement("SELECT count(*) FROM entities WHERE kind='terminalSession' AND json_extract(body,'$.state') IN ('QUEUED','STARTING','RUNNING','STOPPING')")) {
            try (var rows = query.executeQuery()) { return rows.next() ? rows.getInt(1) : 0; }
        } catch (SQLException exception) { throw failure(exception); }
    }

    synchronized boolean taskHasActiveTerminal(String taskId) {
        try (var query = connection.prepareStatement("SELECT 1 FROM entities WHERE kind='terminalSession' AND json_extract(body,'$.taskId')=? AND json_extract(body,'$.state') IN ('QUEUED','STARTING','RUNNING','STOPPING') LIMIT 1")) {
            query.setString(1, taskId); try (var rows = query.executeQuery()) { return rows.next(); }
        } catch (SQLException exception) { throw failure(exception); }
    }

    synchronized Map<String, Object> terminalStartRequest(String taskId, String requestId) {
        get("task", taskId);
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind='terminalSession' AND json_extract(body,'$.taskId')=? AND json_extract(body,'$.startRequestId')=? LIMIT 1")) {
            query.setString(1, taskId); query.setString(2, requestId);
            try (var rows = query.executeQuery()) { return rows.next() ? decode(rows.getString(1)) : obj(); }
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 核对只读取原任务未核对的未知终端记录，原 UNKNOWN 状态继续保留。
     */
    synchronized List<Map<String, Object>> unreconciledTerminalRecords(String kind, String taskId) {
        if (!Set.of("terminalSession", "terminalAction").contains(kind)) throw new IllegalArgumentException("Invalid terminal reconciliation kind");
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind=? AND json_extract(body,'$.taskId')=? AND json_extract(body,'$.state')='UNKNOWN' AND json_extract(body,'$.reconciliation') IS NULL ORDER BY rowid LIMIT 50001")) {
            query.setString(1, kind); query.setString(2, taskId);
            try (var rows = query.executeQuery()) {
                List<Map<String, Object>> records = new ArrayList<>();
                while (rows.next()) { if (records.size() >= 50_000) throw new ApiException(409, "未知终端记录超过完整核对边界"); records.add(decode(rows.getString(1))); }
                return records;
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    synchronized boolean hasUnknownTerminalEffects(String taskId) {
        try (var query = connection.prepareStatement("SELECT 1 FROM entities WHERE kind IN ('terminalSession','terminalAction') AND json_extract(body,'$.taskId')=? AND json_extract(body,'$.state')='UNKNOWN' AND json_extract(body,'$.reconciliation') IS NULL LIMIT 1")) {
            query.setString(1, taskId); try (var rows = query.executeQuery()) { return rows.next(); }
        } catch (SQLException exception) { throw failure(exception); }
    }

    /**
     * 字节游标按原终端和 epoch 找到包含该偏移的完整片段，保留长整数。
     */
    synchronized Map<String, Object> terminalOutputAt(String terminalId, String epoch, long after) {
        try (var query = connection.prepareStatement("SELECT candidate.body FROM (SELECT entity.body FROM entities AS entity WHERE entity.kind='terminalOutputSegment' AND json_extract(entity.body,'$.terminalId')=? AND json_extract(entity.body,'$.epoch')=? AND json_extract(entity.body,'$.offset')<=? ORDER BY json_extract(entity.body,'$.offset') DESC LIMIT 1) AS candidate WHERE json_extract(candidate.body,'$.next')>?")) {
            query.setString(1, terminalId); query.setString(2, epoch); query.setLong(3, after); query.setLong(4, after);
            try (var rows = query.executeQuery()) { return rows.next() ? decode(rows.getString(1)) : obj(); }
        } catch (Exception exception) { throw failure(exception); }
    }

    public synchronized Map<String, Object> terminalPage(String taskId, long before, int requestedLimit) {
        return dispatchRecordPage("terminalSession", "terminals", taskId, before, requestedLimit, "");
    }

    public synchronized Map<String, Object> terminalActionPage(String terminalId, long before, int requestedLimit) {
        Map<String, Object> terminal = get("terminalSession", terminalId); get("task", str(terminal, "taskId"));
        if (before < 0) throw new ApiException(400, "终端动作游标无效");
        int limit = Math.max(1, Math.min(100, requestedLimit));
        try (var query = connection.prepareStatement("SELECT rowid,body FROM entities WHERE kind='terminalAction' AND json_extract(body,'$.terminalId')=?" + (before > 0 ? " AND rowid<?" : "") + " ORDER BY rowid DESC LIMIT ?")) {
            int index = 1; query.setString(index++, terminalId); if (before > 0) query.setLong(index++, before); query.setInt(index, limit + 1);
            List<Map<String, Object>> actions = new ArrayList<>(); long cursor = before; boolean more = false;
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    if (actions.size() == limit) { more = true; break; }
                    Map<String, Object> action = decode(rows.getString(2)); cursor = rows.getLong(1); action.put("historyCursor", cursor); actions.add(action);
                }
            }
            return obj("actions", actions, "cursor", cursor, "hasMore", more);
        } catch (Exception exception) { throw failure(exception); }
    }

    public synchronized void delete(String kind, String id) {
        transaction(() -> {
            try (var statement = connection.prepareStatement("DELETE FROM entities WHERE kind=? AND id=?")) {
                statement.setString(1, kind); statement.setString(2, id); statement.executeUpdate();
            }
        });
    }

    /**
     * 更新任务及事件的原子边界，调用方不能持有过期任务覆盖新状态。
     */
    public synchronized Map<String, Object> editTask(String id, Consumer<Map<String, Object>> edit, String type, String message) {
        Map<String, Object> task = get("task", id);
        boolean hadTeam = !str(task, "teamId").isBlank();
        edit.accept(task);
        task.put("updatedAt", now());
        transaction(() -> {
            write("task", task);
            if (!hadTeam && !str(task, "teamId").isBlank()) writeTeam(task, 0);
            if (type != null) { appendEvent(id, type, message); }
        });
        return task;
    }

    public synchronized Map<String, Object> createTask(Map<String, Object> task) {
        Map<String, Object> session = null;
        if (!str(task, "sessionId").isBlank()) {
            session = get("session", str(task, "sessionId"));
            if (!str(task, "projectId").equals(str(session, "projectId"))) throw new ApiException(403, "会话不属于任务项目");
        } else if (!str(task, "projectId").isBlank() && task.containsKey("title") && task.containsKey("goal")) {
            session = obj("id", id(), "projectId", task.get("projectId"), "title", task.get("title"), "version", 1,
                "isOpen", true, "createdAt", now(), "updatedAt", now());
            task.put("sessionId", session.get("id"));
        }
        Map<String, Object> linkedSession = session;
        transaction(() -> {
            write("task", task); appendEvent(str(task, "id"), "TASK_CREATED", "需求、完成约定和策略快照已保存，等待确认计划");
            if (!str(task, "teamId").isBlank()) writeTeam(task, 0);
            if (linkedSession != null) {
                write("session", linkedSession);
                writeSessionMessage(linkedSession, "task:" + str(task, "id"), "TASK_GOAL", str(task, "goal"), str(task, "id"));
            }
        });
        return task;
    }

    private void writeTeam(Map<String, Object> task, int messageSequence) throws Exception {
        write("team", obj("id", task.get("teamId"), "taskId", task.get("id"), "projectId", task.get("projectId"),
            "sessionId", task.get("sessionId"), "name", task.get("title"), "createdAt", now(), "messageSequence", messageSequence, "version", 1));
    }

    public synchronized Map<String, Object> createSession(String projectId, String title) {
        get("project", projectId);
        Map<String, Object> session = obj("id", id(), "projectId", projectId, "title", title, "version", 1,
            "isOpen", true, "createdAt", now(), "updatedAt", now());
        transaction(() -> write("session", session));
        return session;
    }

    public synchronized Map<String, Object> editSession(String projectId, String sessionId, Map<String, Object> input) {
        Map<String, Object> session = session(projectId, sessionId);
        if (num(input, "expectedVersion", -1) != num(session, "version", 1)) throw new ApiException(409, "会话已变化，请刷新后重试");
        if (input.containsKey("title")) session.put("title", required(input, "title", 180));
        if (input.containsKey("isOpen")) {
            if (!(input.get("isOpen") instanceof Boolean)) throw new ApiException(400, "isOpen 必须为布尔值");
            session.put("isOpen", input.get("isOpen"));
        }
        session.put("version", num(session, "version", 1) + 1); session.put("updatedAt", now());
        transaction(() -> write("session", session));
        return session;
    }

    public synchronized Map<String, Object> session(String projectId, String sessionId) {
        get("project", projectId);
        Map<String, Object> session = get("session", sessionId);
        if (!projectId.equals(str(session, "projectId"))) throw new ApiException(404, "当前项目没有此会话");
        return session;
    }

    /**
     * 会话历史按稳定行游标分页，新会话插入不会造成旧页重复或遗漏。
     */
    public synchronized Map<String, Object> sessions(String projectId, long before, int requestedLimit, boolean openOnly) {
        get("project", projectId);
        int limit = Math.max(1, Math.min(100, requestedLimit));
        String sql = "SELECT rowid,body FROM entities WHERE kind='session' AND json_extract(body,'$.projectId')=? AND (?=0 OR rowid<?)"
            + (openOnly ? " AND json_extract(body,'$.isOpen')=1" : "") + " ORDER BY rowid DESC LIMIT ?";
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, projectId); query.setLong(2, Math.max(0, before)); query.setLong(3, Math.max(0, before)); query.setInt(4, limit + 1);
            List<Map<String, Object>> result = new ArrayList<>(); List<Long> cursors = new ArrayList<>();
            try (var rows = query.executeQuery()) { while (rows.next()) { cursors.add(rows.getLong(1)); result.add(decode(rows.getString(2))); } }
            boolean hasMore = result.size() > limit;
            if (hasMore) { result.removeLast(); cursors.removeLast(); }
            return obj("sessions", result, "cursor", cursors.isEmpty() ? before : cursors.getLast(), "hasMore", hasMore);
        } catch (Exception exception) { throw failure(exception); }
    }

    public synchronized Map<String, Object> appendSessionNote(String projectId, String sessionId, String requestId, String content) {
        Map<String, Object> session = session(projectId, sessionId);
        try (var query = connection.prepareStatement("SELECT body FROM session_messages WHERE session_id=? AND request_id=?")) {
            query.setString(1, sessionId); query.setString(2, requestId);
            try (var rows = query.executeQuery()) {
                if (rows.next()) {
                    Map<String, Object> existing = decode(rows.getString(1));
                    if (!"NOTE".equals(str(existing, "kind")) || !content.equals(str(existing, "content"))) throw new ApiException(409, "记录编号已用于其他内容");
                    return existing;
                }
            }
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw failure(exception); }
        Map<String, Object> message = obj("id", id(), "sessionId", sessionId, "projectId", projectId, "requestId", requestId,
            "role", "USER", "kind", "NOTE", "content", content, "createdAt", now());
        transaction(() -> insertSessionMessage(session, message));
        return message;
    }

    private void writeSessionMessage(Map<String, Object> session, String requestId, String kind, String content, String taskId) throws Exception {
        insertSessionMessage(session, obj("id", id(), "sessionId", session.get("id"), "projectId", session.get("projectId"), "requestId", requestId,
            "role", "USER", "kind", kind, "content", content, "taskId", taskId, "createdAt", now()));
    }

    private void insertSessionMessage(Map<String, Object> session, Map<String, Object> message) throws Exception {
        try (var statement = connection.prepareStatement("INSERT INTO session_messages(id,session_id,request_id,body) VALUES(?,?,?,?)")) {
            statement.setString(1, str(message, "id")); statement.setString(2, str(session, "id")); statement.setString(3, str(message, "requestId"));
            statement.setString(4, mapper.writeValueAsString(message)); statement.executeUpdate();
        }
        session.put("updatedAt", now()); write("session", session);
    }

    /**
     * 会话正文按字面子串检索；索引和短词回退共用 Unicode 单码点小写规则。
     */
    public synchronized Map<String, Object> searchSessionMessages(String projectId, String requestedQuery, int requestedLimit) {
        get("project", projectId);
        String queryText = requestedQuery == null ? "" : requestedQuery.trim();
        if (queryText.isEmpty() || queryText.length() > 120 || queryText.indexOf('\0') >= 0) throw new ApiException(400, "搜索词长度须为 1 到 120 个字符，且不得包含空字符");
        String foldedQuery = foldSearch(queryText);
        int limit = Math.max(1, Math.min(100, requestedLimit));
        boolean shortQuery = foldedQuery.codePointCount(0, foldedQuery.length()) < 3;
        String sql = "SELECT f.session_id,f.message_id,f.sequence,m.body,s.body FROM session_search f JOIN session_messages m ON m.sequence=f.rowid "
            + "JOIN entities s ON s.kind='session' AND s.id=m.session_id WHERE f.project_id=? AND "
            + (shortQuery ? "instr(f.content,?)>0" : "session_search MATCH ?")
            + " AND json_extract(s.body,'$.projectId')=? AND json_extract(m.body,'$.projectId')=? ORDER BY f.sequence DESC LIMIT ?";
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, projectId);
            statement.setString(2, shortQuery ? foldedQuery : "\"" + foldedQuery.replace("\"", "\"\"") + "\"");
            statement.setString(3, projectId); statement.setString(4, projectId); statement.setInt(5, limit + 1);
            List<Map<String, Object>> results = new ArrayList<>();
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    Map<String, Object> message = decode(rows.getString(4)); String content = str(message, "content");
                    String foldedContent = foldSearch(content); int foldedMatch = foldedContent.indexOf(foldedQuery);
                    if (foldedMatch < 0) continue;
                    int matchPoint = foldedContent.codePointCount(0, foldedMatch);
                    int endPoint = matchPoint + foldedQuery.codePointCount(0, foldedQuery.length());
                    int match = content.offsetByCodePoints(0, matchPoint); int matchEnd = content.offsetByCodePoints(0, endPoint);
                    int start = content.offsetByCodePoints(0, Math.max(0, matchPoint - 80));
                    int end = content.offsetByCodePoints(0, Math.min(content.codePointCount(0, content.length()), endPoint + 120));
                    results.add(obj("sessionId", rows.getString(1), "sessionTitle", str(decode(rows.getString(5)), "title"), "messageId", rows.getString(2),
                        "sequence", rows.getLong(3), "taskId", str(message, "taskId"), "content", content.substring(start, end),
                        "matchStart", match - start, "matchEnd", matchEnd - start, "createdAt", str(message, "createdAt")));
                }
            }
            boolean hasMore = results.size() > limit; if (hasMore) results.removeLast();
            return obj("results", results, "hasMore", hasMore);
        } catch (Exception exception) { throw failure(exception); }
    }

    private static String foldSearch(String value) {
        if (value == null) return "";
        StringBuilder folded = new StringBuilder(value.length());
        value.codePoints().forEach(point -> folded.appendCodePoint(Character.toLowerCase(point)));
        return folded.toString();
    }

    public synchronized Map<String, Object> sessionMessages(String projectId, String sessionId, long before, long after, int requestedLimit) {
        session(projectId, sessionId);
        if (before < 0 || after < 0 || (before > 0 && after > 0)) throw new ApiException(400, "消息游标不能同时指定 before 与 after，且不得为负");
        int limit = Math.max(1, Math.min(100, requestedLimit)); boolean ascending = after > 0;
        String sql = "SELECT sequence,body FROM session_messages WHERE session_id=? AND " + (ascending ? "sequence>? ORDER BY sequence" : "(?=0 OR sequence<?) ORDER BY sequence DESC") + " LIMIT ?";
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, sessionId); query.setLong(2, ascending ? after : before);
            if (!ascending) query.setLong(3, before);
            query.setInt(ascending ? 3 : 4, limit + 1);
            List<Map<String, Object>> result = new ArrayList<>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) { Map<String, Object> message = decode(rows.getString(2)); message.put("sequence", rows.getLong(1)); result.add(message); }
            }
            boolean hasMore = result.size() > limit; if (hasMore) result.removeLast();
            if (!ascending) java.util.Collections.reverse(result);
            long oldest = result.isEmpty() ? before : ((Number) result.getFirst().get("sequence")).longValue();
            long latest = result.isEmpty() ? after : ((Number) result.getLast().get("sequence")).longValue();
            return obj("messages", result, "cursor", ascending ? latest : oldest, "latestCursor", latest, "hasMore", hasMore);
        } catch (Exception exception) { throw failure(exception); }
    }

    public synchronized Map<String, Object> sessionEvents(String projectId, String sessionId, long after, int requestedLimit) {
        session(projectId, sessionId);
        int limit = Math.max(1, Math.min(200, requestedLimit));
        String sql = "SELECT e.id,e.task_id,e.type,e.message,e.created_at FROM events e JOIN entities t ON t.kind='task' AND t.id=e.task_id"
            + " WHERE json_extract(t.body,'$.sessionId')=? AND json_extract(t.body,'$.projectId')=? AND e.id>? ORDER BY e.id LIMIT ?";
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, sessionId); query.setString(2, projectId); query.setLong(3, Math.max(0, after)); query.setInt(4, limit + 1);
            List<Map<String, Object>> result = new ArrayList<>();
            try (var rows = query.executeQuery()) { while (rows.next()) result.add(obj("id", rows.getLong(1), "taskId", rows.getString(2), "type", rows.getString(3), "message", rows.getString(4), "createdAt", rows.getString(5))); }
            boolean hasMore = result.size() > limit; if (hasMore) result.removeLast();
            return obj("events", result, "cursor", result.isEmpty() ? after : result.getLast().get("id"), "hasMore", hasMore);
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 旧任务按稳定编号迁入独立会话，重启不重复生成目标记录或改动执行门禁。
     */
    public synchronized void migrateTaskSessions() {
        for (Map<String, Object> task : list("task")) {
            if (str(task, "sessionId").isBlank()) {
                String sessionId = "legacy-" + str(task, "id");
                Map<String, Object> session = obj("id", sessionId, "projectId", task.get("projectId"), "title", task.getOrDefault("title", "历史任务"), "version", 1,
                    "isOpen", false, "createdAt", task.getOrDefault("createdAt", now()), "updatedAt", task.getOrDefault("updatedAt", now()));
                task.put("sessionId", sessionId);
                transaction(() -> { write("session", session); write("task", task); writeSessionMessage(session, "task:" + str(task, "id"), "TASK_GOAL", str(task, "goal"), str(task, "id")); });
            }
            String teamId = str(task, "teamId");
            if (teamId.isBlank() || str(map(task, "workflow"), "snapshotDigest").isBlank() || find("team", teamId) != null) continue;
            transaction(() -> writeTeam(task, lastTeamMessageSequence(teamId)));
        }
    }

    private int lastTeamMessageSequence(String teamId) throws SQLException {
        try (var query = connection.prepareStatement("SELECT MAX(json_extract(body,'$.sequence')) FROM entities WHERE kind='teamMessage' AND json_extract(body,'$.teamId')=?")) {
            query.setString(1, teamId);
            try (var rows = query.executeQuery()) { return rows.next() ? rows.getInt(1) : 0; }
        }
    }

    /**
     * MCP 动作意图和保守预算承诺同时保存，恢复时不能遗漏未确认动作。
     */
    public synchronized void beginMcpOperation(String taskId, Map<String, Object> operation, int authorizationVersion, int timeoutMs) {
        Map<String, Object> task = get("task", taskId);
        if (num(map(task, "mcpAuthorization"), "version", 0) != authorizationVersion || !"RUNNING".equals(str(task, "state"))) { throw new ApiException(409, "任务授权或执行状态已变化"); }
        if (!str(operation, "agentDefinitionTrialId").isBlank()) {
            Map<String, Object> source = agentDefinitionTrialMcpSource(taskId, str(operation, "agentDefinitionTrialId"),
                str(operation, "agentRunId"), str(operation, "modelRequestId"), str(operation, "toolCallId"), str(operation, "alias"));
            if (source.entrySet().stream().anyMatch(entry -> !Objects.equals(entry.getValue(), operation.get(entry.getKey())))) {
                throw new ApiException(403, "职责试运行 MCP 意图与原工具来源不符");
            }
        }
        copyTaskExecutionSource(operation, str(operation, "agentRunId").isBlank() ? task : get("agentRun", str(operation, "agentRunId")));
        requireActiveTaskExecution(task, operation);
        if (list("mcpOperation").stream().anyMatch(value -> taskId.equals(str(value, "taskId")) && Set.of("PREPARED", "DISPATCHED", "UNKNOWN").contains(str(value, "state")))) { throw new ApiException(409, "存在未核对 MCP 动作"); }
        if (find("mcpOperation", str(operation, "id")) != null) { throw new ApiException(409, "固定 MCP 动作已登记，不能重新派发"); }
        Map<String, Object> budget = map(task, "mcpBudget");
        int calls = num(budget, "usedCalls", 0), duration = num(budget, "committedDurationMs", 0);
        if (calls >= num(budget, "maxCalls", 8) || duration + timeoutMs > num(budget, "maxDurationMs", 240000)) { throw new ApiException(409, "根任务 MCP 次数或超时承诺预算不足"); }
        budget.put("usedCalls", calls + 1); budget.put("committedDurationMs", duration + timeoutMs); task.put("mcpBudget", budget);
        transaction(() -> { write("task", task); write("mcpOperation", operation); appendEvent(taskId, "MCP_PREPARED", "已保存固定动作意图与根工具预算承诺"); });
    }

    /**
     * 外部操作开始前先保存意图和任务位置。崩溃后只核对，不重放。
     */
    public synchronized Map<String, Object> beginOperation(String taskId, String stage, String kind, String target) {
        return beginOperation(taskId, stage, kind, target, "");
    }

    public synchronized Map<String, Object> beginOperation(String taskId, String stage, String kind, String target, String agentRunId) {
        return beginOperation(taskId, stage, kind, target, agentRunId, Map.of());
    }

    /**
     * 同一根任务、命令和文件版本最多追加两次复现，已准备但未取得回执的尝试仍占用次数。
     */
    synchronized Map<String, Object> beginVerificationReproduction(String taskId, String evidenceId, String opposingEvidenceId) {
        var task = get("task", taskId);
        var parent = task.containsKey("integrationValidation") ? integrationValidationParent(task) : null;
        String rootTaskId = parent == null ? taskId : str(parent, "id");
        var source = get("evidence", evidenceId);
        var opposing = get("evidence", opposingEvidenceId);
        var evidence = objects(task.get("evidence"));
        String command = str(source, "command"), version = str(source, "version");
        if (!evidence.contains(source) || !evidence.contains(opposing) || command.isBlank() || version.isBlank() || str(source, "stage").isBlank()
            || !"VERIFICATION".equals(source.get("kind")) || !Set.of("BASELINE", "VERIFICATION").contains(str(opposing, "kind"))
            || !strings(map(task, "contract").get("commands")).contains(command)
            || !command.equals(opposing.get("command")) || !version.equals(opposing.get("version"))
            || !version.equals(source.get("resultVersion")) || !version.equals(opposing.get("resultVersion"))
            || !VerificationTimeline.sameRecordedEnvironment(source, opposing)
            || !VerificationTimeline.comparableExecutions(source, opposing)
            || !Set.of("PASSED", "FAILED").contains(str(source, "status"))
            || !Set.of("PASSED", "FAILED").contains(str(opposing, "status")) || source.get("status").equals(opposing.get("status"))) {
            throw new ApiException(409, "复现缺少同根、同命令和同版本的相反结果");
        }
        int count;
        try (var query = connection.prepareStatement("SELECT count(*) FROM entities operation_record "
            + "WHERE operation_record.kind='operation' AND json_extract(operation_record.body,'$.reproduction.rootTaskId')=? "
            + "AND json_extract(operation_record.body,'$.target')=? AND json_extract(operation_record.body,'$.reproduction.version')=?")) {
            query.setString(1, rootTaskId);
            query.setString(2, command);
            query.setString(3, version);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalStateException("无法核对原复现次数");
                count = rows.getInt(1);
            }
        } catch (SQLException exception) {
            throw failure(exception);
        }
        if (count >= 2) return Map.of();
        if (!str(task, "activeOperation").isBlank()) throw new ApiException(409, "原操作尚未收尾，不能并发追加复现");
        var reproduction = obj("rootTaskId", rootTaskId, "version", version, "attempt", count + 1, "limit", 2,
            "sourceEvidenceId", evidenceId, "opposingEvidenceId", opposingEvidenceId);
        return beginOperation(taskId, str(source, "stage"), "VERIFICATION", command, "", obj("reproduction", reproduction));
    }

    private Map<String, Object> beginOperation(String taskId, String stage, String kind, String target,
                                              String agentRunId, Map<String, Object> details) {
        Map<String, Object> operation = obj("id", id(), "taskId", taskId, "stage", stage, "kind", kind,
            "target", target, "state", "PREPARED", "createdAt", now());
        operation.putAll(details);
        Map<String, Object> task = get("task", taskId);
        Map<String, Object> run = agentRunId.isBlank() ? null : get("agentRun", agentRunId);
        copyTaskExecutionSource(operation, run == null ? task : run);
        if ("WORKSPACE".equals(kind) && task.containsKey("workspaceSelection")) operation.put("workspaceSelection", task.get("workspaceSelection"));
        if (run != null) {
            if (!taskId.equals(str(run, "taskId")) || !stage.equals(str(run, "stage")) || !"WAITING_RESOURCE".equals(str(run, "state"))) throw new ApiException(409, "Agent 运行归属或状态不匹配");
            operation.put("agentRunId", agentRunId); run.put("operationId", operation.get("id"));
            run.put("state", "RUNNING"); run.putIfAbsent("startedAt", now());
        }
        if (run == null || str(run, "subtaskId").isBlank()) task.put("activeOperation", operation.get("id"));
        task.put("updatedAt", now());
        transaction(() -> {
            write("operation", operation); write("task", task);
            if (run != null) {
                write("agentRun", run);
                workflowAgentState(run);
                if (!str(run, "subtaskId").isBlank()) {
                    Map<String, Object> child = subtask(taskId, str(run, "subtaskId")); child.put("state", "RUNNING"); write("subtask", child);
                }
            }
            appendEvent(taskId, "OPERATION_PREPARED", stage + "：已保存操作意图");
        });
        return operation;
    }

    /**
     * 每次实际 Agent 调度保留独立身份；排队也先落库，重跑不覆盖旧运行。
     */
    public synchronized Map<String, Object> queueAgentRun(String taskId, Map<String, Object> stage, String workspace, String inputVersion, boolean reserved) {
        Map<String, Object> task = get("task", taskId), route = map(task, "routeSnapshot");
        int attempt;
        try (var query = connection.prepareStatement("SELECT COUNT(*) FROM entities WHERE kind='agentRun' AND json_extract(body,'$.taskId')=? AND json_extract(body,'$.stage')=?")) {
            query.setString(1, taskId); query.setString(2, str(stage, "id"));
            try (var rows = query.executeQuery()) { attempt = rows.next() ? rows.getInt(1) + 1 : 1; }
        } catch (SQLException exception) { throw failure(exception); }
        Map<String, Object> run = obj("id", id(), "schemaVersion", 1, "taskId", taskId, "rootTaskId", taskId,
            "projectId", task.get("projectId"), "sessionId", task.getOrDefault("sessionId", ""),
            "stage", stage.get("id"), "kind", stage.get("kind"), "title", stage.get("title"), "role", stage.get("role"),
            "attempt", attempt, "state", "WAITING_RESOURCE", "createdAt", now(), "workspace", workspace, "inputVersion", inputVersion,
            "readOnly", bool(stage, "readOnly", true), "scope", map(task, "contract").getOrDefault("scope", List.of()),
            "routeId", task.get("routeId"), "routeVersion", route.getOrDefault("version", 1), "routeName", route.get("name"),
            "engine", route.get("engine"), "model", route.get("model"), "provider", route.get("provider"),
            "reserved", reserved, "calls", 0, "callUnit", "API".equals(str(route, "engine")) ? "API_REQUEST" : "CLI_SESSION",
            "usage", obj("cost", "UNKNOWN"));
        run.put("permissions", CollaborationPolicy.rootPermissions(task, stage));
        fixSharedModelCapacity(run, route);
        copyTaskExecutionSource(run, task);
        if (!str(task, "teamId").isBlank()) run.putAll(obj("teamId", task.get("teamId"), "depth", 0));
        run.put("profileVersions", objects(task.get("profileSnapshot")).stream().filter(profile -> str(stage, "role").equals(str(profile, "role")))
            .map(profile -> obj("id", profile.get("id"), "version", profile.get("version"))).toList());
        transaction(() -> { write("agentRun", run); appendEvent(taskId, "AGENT_QUEUED", str(stage, "id") + " · AgentRun " + str(run, "id")); });
        return run;
    }

    public synchronized void agentRunWaiting(String runId, String state) {
        if (!Set.of("WAITING_RESOURCE", "WAITING_TOOL", "WAITING_CHILDREN", "WAITING_DEPENDENCY", "RUNNING").contains(state)) throw new ApiException(400, "无效 Agent 等待状态");
        Map<String, Object> run = get("agentRun", runId);
        if (!Set.of("WAITING_RESOURCE", "WAITING_TOOL", "WAITING_CHILDREN", "WAITING_DEPENDENCY", "RUNNING").contains(str(run, "state"))) throw new ApiException(409, "已结束的 Agent 不可重新运行");
        if (state.equals(str(run, "state"))) return;
        run.put("state", state);
        transaction(() -> {
            write("agentRun", run);
            workflowAgentState(run);
            if (!str(run, "subtaskId").isBlank()) {
                Map<String, Object> child = subtask(str(run, "taskId"), str(run, "subtaskId"));
                if (child.containsKey("endedAt")) throw new ApiException(409, "已结束的副任务不可重新运行");
                child.put("state", state); child.put("updatedAt", now()); write("subtask", child);
            }
            appendEvent(str(run, "taskId"), "AGENT_STATE", str(run, "stage") + " · AgentRun " + runId + "：" + state);
        });
    }

    /**
     * 容量桶随实际运行的固定路由保存，后续路由编辑不能改变原请求的容量归属。
     */
    void fixSharedModelCapacity(Map<String, Object> run, Map<String, Object> route) {
        if (sharedModelCapacity != null && "API".equals(str(route, "engine"))) {
            run.put("modelCapacityKey", SharedModelCapacityLedger.capacityKey(route));
        }
    }

    /**
     * 运行调用数与根预算共用事务，失败或取消不退回已承诺的调用。
     */
    public synchronized boolean acquireAgentCall(String taskId, String agentRunId, boolean reserved) {
        Map<String, Object> task = get("task", taskId), run = get("agentRun", agentRunId);
        if (!taskId.equals(str(run, "taskId")) || !"RUNNING".equals(str(run, "state"))) throw new ApiException(409, "Agent 运行不可继续调用");
        if (!BudgetPolicy.acquire(map(task, "budget"), reserved)) return false;
        Map<String, Object> parent = chargeIntegrationReview(task, run, reserved);
        if (parent != null && parent.isEmpty()) return false;
        consumePendingRepair(task, run);
        run.put("calls", num(run, "calls", 0) + 1); task.put("updatedAt", now());
        transaction(() -> {
            if (parent != null) write("task", parent);
            write("task", task); write("agentRun", run);
            appendEvent(taskId, "MODEL_CALL", str(run, "stage") + " · AgentRun " + agentRunId + "：已计入根任务" + (reserved ? "验证预留" : "开发额度"));
        });
        return true;
    }

    /**
     * 复审调用同时计入本次验证与原任务。余额在每次请求前重读，多个组合共享一份上限。
     */
    private Map<String, Object> chargeIntegrationReview(Map<String, Object> task, Map<String, Object> run, boolean reserved) {
        if (!task.containsKey("integrationValidation")) return null;
        var parent = integrationValidationParent(task);
        if (!reserved || !"REVIEW".equals(run.get("kind")) || !Boolean.TRUE.equals(run.get("readOnly"))) {
            throw new ApiException(409, "组合复审缺少原任务、验收版本或只读派发归属");
        }
        if (!BudgetPolicy.acquire(map(parent, "budget"), true)) return Map.of();
        parent.put("updatedAt", now());
        return parent;
    }

    private Map<String, Object> integrationValidationParent(Map<String, Object> task) {
        Map<String, Object> link = map(task, "integrationValidation");
        Map<String, Object> parent = get("task", str(link, "parentTaskId"));
        Map<String, Object> candidate = get("repositoryIntegrationCandidate", str(link, "candidateId"));
        if (!"COMPLETED".equals(parent.get("state")) || !str(task, "id").equals(candidate.get("validationTaskId"))
                || !str(parent, "id").equals(candidate.get("taskId")) || !str(candidate, "id").equals(parent.get("repositoryIntegrationCandidateId"))
                || !map(parent, "contract").equals(task.get("contract")) || !map(parent, "execution").equals(task.get("execution"))
                || !map(parent, "routeSnapshot").equals(task.get("routeSnapshot")) || !map(parent, "acceptanceRecord").equals(candidate.get("acceptanceRecord"))) {
            throw new ApiException(409, "组合复审缺少原任务、验收版本或只读派发归属");
        }
        return parent;
    }

    /**
     * 首个修复请求与根预算同事务消费待发轮次。旧任务没有待发记录，按原调用路径计费。
     */
    private void consumePendingRepair(Map<String, Object> task, Map<String, Object> run) {
        if (!task.containsKey("pendingRepair") || !"REPAIR".equals(run.get("kind"))) return;
        Map<String, Object> repair = map(task, "pendingRepair");
        requireActiveTaskExecution(task, run);
        if (!str(task, "id").equals(run.get("rootTaskId")) || !str(run, "parentRunId").isBlank() || !str(run, "subtaskId").isBlank()
                || !("repair-" + task.get("repairRounds")).equals(run.get("stage")) || !str(run, "stage").equals(repair.get("stage"))
                || !str(run, "inputVersion").equals(repair.get("inputVersion")) || num(run, "calls", -1) != 0) {
            throw new ApiException(409, "当前请求与原待修复轮次或输入版本不符");
        }
        task.remove("pendingRepair");
    }

    public synchronized void finishAgentRun(String runId, String state, String reason) {
        recoverModelRequestsBeforeFinish();
        if (!Set.of("SUCCEEDED", "FAILED", "UNKNOWN", "CANCELLED", "PAUSED", "WAITING_INPUT", "BUDGET_EXHAUSTED").contains(state)) throw new ApiException(400, "无效 Agent 结束状态");
        Map<String, Object> run = get("agentRun", runId);
        if (!Set.of("WAITING_RESOURCE", "WAITING_TOOL", "WAITING_CHILDREN", "WAITING_DEPENDENCY", "RUNNING").contains(str(run, "state"))) throw new ApiException(409, "已结束的 Agent 运行不可覆盖");
        List<Map<String, Object>> pending;
        List<Map<String, Object>> pendingCompactions;
        try { pending = pendingModelRequests(runId); pendingCompactions = pendingContextCompactions(runId); }
        catch (Exception exception) { throw failure(exception); }
        if ("SUCCEEDED".equals(state) && !pendingCompactions.isEmpty()) throw new ApiException(409, "上下文摘要尚未确认应用，不能发布成功");
        run.put("state", state); run.put("reason", reason); run.put("endedAt", now());
        long elapsed = java.time.Duration.between(java.time.Instant.parse(str(run, "createdAt")), java.time.Instant.parse(str(run, "endedAt"))).toMillis();
        run.put("elapsedMs", Math.max(0, elapsed));
        if (!str(run, "startedAt").isBlank()) run.put("queueMs", Math.max(0, java.time.Duration.between(java.time.Instant.parse(str(run, "createdAt")), java.time.Instant.parse(str(run, "startedAt"))).toMillis()));
        transaction(() -> {
            for (Map<String, Object> request : pending) {
                endModelRequest(request, obj("state", "UNKNOWN", "remoteOutcome", "UNKNOWN", "errorType", "MISSING_OBSERVATION", "reason", "执行已结束但请求回执缺失，不推测成功或自动重试"));
            }
            for (Map<String, Object> request : pendingCompactions) finishContextCompactionUnknown(request, "AgentRun 在摘要验证或应用完成前结束");
            finishPendingRetrievalDiagnostics(runId);
            write("agentRun", run); appendEvent(str(run, "taskId"), "AGENT_FINISHED", str(run, "stage") + " · AgentRun " + runId + "：" + state);
        });
        if (modelReservations != null) modelReservations.project(pending.stream().map(request -> str(request, "id")).toList());
    }

    /**
     * 节点完成边界与实际 AgentRun 同事务发布，崩溃不能留下可复用的半个节点。
     */
    synchronized void finishWorkflowAttempt(Map<String, Object> attempt, Map<String, Object> workflow, String state, String reason) {
        recoverModelRequestsBeforeFinish();
        Map<String, Object> run = get("agentRun", str(attempt, "agentRunId")), current = get("workflowNodeAttempt", str(attempt, "id"));
        if (current.containsKey("endedAt") || !str(attempt, "workflowRunId").equals(str(workflow, "id"))
                || !str(attempt, "id").equals(str(run, "workflowNodeAttemptId")) || !WorkflowLedger.LIVE.contains(str(run, "state"))
                || !Set.of("SUCCEEDED", "FAILED", "UNKNOWN", "CANCELLED", "PAUSED", "WAITING_INPUT", "BUDGET_EXHAUSTED").contains(state)) throw new ApiException(409, "流程节点终态缺少原运行归属");
        List<Map<String, Object>> pending;
        List<Map<String, Object>> pendingCompactions;
        try { pending = pendingModelRequests(str(run, "id")); pendingCompactions = pendingContextCompactions(str(run, "id")); }
        catch (Exception exception) { throw failure(exception); }
        if ("SUCCEEDED".equals(state) && (!pending.isEmpty() || !pendingCompactions.isEmpty())) throw new ApiException(409, "节点原请求或上下文摘要仍待确认，不能发布成功");
        run.putAll(obj("state", state, "reason", reason, "endedAt", attempt.get("endedAt")));
        run.put("elapsedMs", Math.max(0, java.time.Duration.between(java.time.Instant.parse(str(run, "createdAt")), java.time.Instant.parse(str(run, "endedAt"))).toMillis()));
        transaction(() -> {
            for (Map<String, Object> request : pending) endModelRequest(request, obj("state", "UNKNOWN", "remoteOutcome", "UNKNOWN", "errorType", "MISSING_OBSERVATION", "reason", "节点结束但原请求缺少回执，不自动重试"));
            for (Map<String, Object> request : pendingCompactions) finishContextCompactionUnknown(request, "Workflow 节点在摘要验证或应用完成前结束");
            finishPendingRetrievalDiagnostics(str(run, "id"));
            write("agentRun", run); write("workflowNodeAttempt", attempt); write("workflowRun", workflow);
            appendEvent(str(run, "taskId"), "WORKFLOW_NODE_FINISHED", str(attempt, "nodeId") + " · 第 " + num(attempt, "attempt", 1) + " 次：" + state);
        });
        if (modelReservations != null) modelReservations.project(pending.stream().map(request -> str(request, "id")).toList());
    }

    /**
     * 请求身份、运行调用和根预算同事务保存；拒绝时不生成请求记录。
     */
    public synchronized String beginModelRequest(String taskId, String runId, boolean reserved, Map<String, Object> metadata) {
        return beginModelRequest(taskId, runId, reserved, metadata, Map.of(), null);
    }

    synchronized String beginSelectedModelRequest(String taskId, String runId, boolean reserved, SelectedRequestInput prepared) {
        return beginModelRequest(taskId, runId, reserved, prepared.metadata(), prepared.receipt(), null);
    }


    synchronized String beginModelRequest(String taskId, String runId, boolean reserved, Map<String, Object> metadata, ModelRequestLeases.GrantScope grant) {
        return beginModelRequest(taskId, runId, reserved, metadata, Map.of(), grant);
    }

    synchronized String beginSelectedModelRequest(String taskId, String runId, boolean reserved, SelectedRequestInput prepared, ModelRequestLeases.GrantScope grant) {
        return beginModelRequest(taskId, runId, reserved, prepared.metadata(), prepared.receipt(), grant);
    }

    private String beginModelRequest(String taskId, String runId, boolean reserved, Map<String, Object> metadata, Map<String, Object> retrievalContext, ModelRequestLeases.GrantScope grant) {
        Map<String, Object> task = get("task", taskId), run = get("agentRun", runId);
        if (!taskId.equals(str(run, "taskId")) || !"RUNNING".equals(str(run, "state"))) throw new ApiException(409, "Agent 运行不可继续调用");
        if ("API_REQUEST".equals(str(run, "callUnit")) && modelReservations != null && grant == null) throw new ApiException(409, "API 请求缺少原模型容量授予");
        if ("API_REQUEST".equals(str(run, "callUnit")) && grant != null) {
            requireActiveTaskExecution(task, run);
            if (!Set.of("RUNNING", "WAITING_RESOURCE").contains(str(task, "state"))) throw new ApiException(409, "原根任务已停止派发模型请求");
        }
        if (!BudgetPolicy.acquire(map(task, "budget"), reserved)) return "";
        Map<String, Object> parent = chargeIntegrationReview(task, run, reserved);
        if (parent != null && parent.isEmpty()) return "";
        Map<String, Object> request = obj("id", id(), "schemaVersion", 1, "taskId", taskId, "rootTaskId", run.get("rootTaskId"),
            "projectId", run.get("projectId"), "sessionId", run.get("sessionId"), "agentRunId", runId, "stage", run.get("stage"),
            "sequence", num(run, "calls", 0) + 1, "state", "DISPATCHING", "createdAt", now(), "attempt", 1,
            "routeId", run.get("routeId"), "routeVersion", run.get("routeVersion"), "engine", run.get("engine"), "model", run.get("model"),
            "unit", run.get("callUnit"), "usage", obj("cost", "UNKNOWN"));
        String requestKind = str(metadata, "requestKind");
        if (requestKind.isBlank()) requestKind = "CLI_SESSION".equals(str(run, "callUnit")) ? "CLI_SESSION" : "MODEL_RESPONSE";
        if (!Set.of("CLI_SESSION", "MODEL_RESPONSE", "CONTEXT_COMPACTION").contains(requestKind)) throw new ApiException(400, "模型请求类型无效");
        if ("CONTEXT_COMPACTION".equals(requestKind) && !"API_REQUEST".equals(str(run, "callUnit"))) throw new ApiException(400, "CLI_SESSION 无法声明可观测的上下文压缩轮次");
        request.put("requestKind", requestKind);
        if (!retrievalContext.isEmpty()) {
            if (!"API_REQUEST".equals(str(run, "callUnit")) || "CLI_SESSION".equals(requestKind)) throw new ApiException(403, "检索资料仅供原 API 请求使用");
            request.put("retrievalContext", retrievalContext);
        }
        if ("CONTEXT_COMPACTION".equals(requestKind)) {
            if (!(metadata.get("contextCompaction") instanceof Map<?, ?> rawCompaction)) throw new ApiException(400, "上下文压缩请求缺少来源记录");
            Map<String, Object> compaction = new LinkedHashMap<>();
            rawCompaction.forEach((key, value) -> { if (key instanceof String name) compaction.put(name, value); });
            if (!Set.of("TURN_LIMIT", "BYTE_LIMIT").contains(str(compaction, "trigger"))
                    || !str(compaction, "sourceDigest").matches("[0-9a-f]{64}")
                    || !(compaction.get("sourceRequestIds") instanceof List<?> sourceIds) || sourceIds.isEmpty() || sourceIds.size() > 1000
                    || !positiveInt(compaction.get("sourceMessageCount")) || !positiveInt(compaction.get("turnStart"))
                    || !positiveInt(compaction.get("turnEnd")) || !positiveInt(compaction.get("turnsSincePrevious"))
                    || num(compaction, "turnEnd", -1) < num(compaction, "turnStart", 0)
                    || num(compaction, "turnsSincePrevious", -1) != num(compaction, "turnEnd", 0) - num(compaction, "turnStart", 0) + 1) {
                throw new ApiException(400, "上下文压缩来源记录无效");
            }
            Set<String> uniqueSources = new java.util.LinkedHashSet<>();
            for (Object value : sourceIds) {
                if (!(value instanceof String sourceId) || !uniqueSources.add(sourceId)) throw new ApiException(400, "上下文压缩请求来源重复或无效");
                Map<String, Object> source = get("modelRequest", sourceId);
                if (!runId.equals(str(source, "agentRunId")) || !"MODEL_RESPONSE".equals(str(source, "requestKind"))
                        || !"SUCCEEDED".equals(str(source, "state")) || num(source, "sequence", Integer.MAX_VALUE) >= num(request, "sequence", 0)) {
                    throw new ApiException(400, "上下文压缩请求引用了当前 AgentRun 之外的模型结果");
                }
            }
            compaction.put("status", "PREPARED");
            request.put("contextCompaction", compaction);
        }
        for (String key : List.of("taskExecutionId", "dispatchActionId", "workspaceWriteLeaseId", "teamId", "subtaskId", "parentRunId", "definitionId", "definitionVersion", "depth", "workflowRunId", "workflowNodeId", "workflowNodeAttemptId", "workerLeaseId", "workerId", "workerEpoch", "executionNodeId", "repositoryBindingId", "bindingVersion", "deployment", "executorPid", "processStartedAt", "corePid", "processSessionId", "agentDefinitionTrialId", "candidateId", "candidateDigest", "expectedBaseVersion")) if (run.containsKey(key)) request.put(key, run.get(key));
        for (String key : List.of("round", "messageCount", "inputBytes", "inputDigest", "toolCount", "inputPreview", "inputTruncated", "toolRetrievalContext")) {
            if (metadata.containsKey(key)) request.put(key, metadata.get(key));
        }
        Map<String, Object> reservation = grant == null ? null : modelRequestLeases().prepare(request, run, grant);
        consumePendingRepair(task, run);
        run.put("calls", num(run, "calls", 0) + 1); task.put("updatedAt", now());
        transaction(() -> {
            if (parent != null) {
                write("task", parent);
                appendEvent(str(parent, "id"), "INTEGRATION_REVIEW_REQUEST", "组合复审请求 " + request.get("id") + " 已计入原任务预算");
                request.put("budgetOwnerTaskId", parent.get("id"));
            }
            write("task", task); write("agentRun", run); write("modelRequest", request);
            if (reservation != null) {
                write("modelRequestLease", reservation);
                appendEvent(taskId, "MODEL_RESERVATION_HELD", "原请求及双授予与根预算同事务保存");
            }
            appendEvent(taskId, "MODEL_REQUEST", str(run, "stage") + " · 请求 " + request.get("id") + "：已承诺根预算，准备派发");
        });
        if (reservation != null) modelRequestLeases().committed(grant, reservation);
        return str(request, "id");
    }

    public synchronized void finishModelRequest(String requestId, Map<String, Object> observation) {
        recoverModelRequestsBeforeFinish();
        Map<String, Object> request = get("modelRequest", requestId);
        if (!"DISPATCHING".equals(str(request, "state"))) throw new ApiException(409, "已结束的模型请求不可覆盖");
        if (!Set.of("SUCCEEDED", "FAILED", "CANCELLED", "UNKNOWN").contains(str(observation, "state"))) throw new ApiException(400, "无效模型请求状态");
        transaction(() -> endModelRequest(request, observation));
        if (modelReservations != null) modelReservations.project(List.of(requestId));
    }

    private void endModelRequest(Map<String, Object> request, Map<String, Object> observation) throws Exception {
        if (!str(request, "modelRequestLeaseId").isBlank() && modelReservations == null) throw new ApiException(503, "原模型预约尚未恢复，不能保存结束回执");
        Map<String, Object> reservation = str(request, "modelRequestLeaseId").isBlank() ? null : modelReservations.ended(request, observation);
        for (String key : List.of("state", "httpStatus", "providerRequestId", "responseId", "responseModel", "finishReason", "outputPreview", "outputTruncated", "errorType", "errorChain", "reason", "usage", "remoteOutcome", "assistantMessageDigest", "toolCallSources")) {
            if (observation.containsKey(key)) request.put(key, observation.get(key));
        }
        if (reservation != null && !"RESPONSE_RECEIVED".equals(str(observation, "remoteOutcome"))) {
            request.put("state", "UNKNOWN"); request.put("remoteOutcome", "UNKNOWN");
        }
        if (observation.containsKey("nativeReceipt")) request.put("nativeReceipt", NativeCliReceipt.metadata(observation.get("nativeReceipt")));
        Map<String, Object> compaction = map(request, "contextCompaction");
        if ("PREPARED".equals(str(compaction, "status")) && !"SUCCEEDED".equals(str(observation, "state"))) {
            compaction.put("status", "FAILED".equals(str(observation, "state")) ? "FAILED" : "UNKNOWN");
            compaction.put("reason", observation.getOrDefault("reason", "摘要请求未取得可验证响应"));
            compaction.put("finishedAt", now());
        }
        request.put("endedAt", now());
        request.put("elapsedMs", Math.max(0, java.time.Duration.between(java.time.Instant.parse(str(request, "createdAt")), java.time.Instant.parse(str(request, "endedAt"))).toMillis()));
        write("modelRequest", request);
        if (reservation != null) {
            write("modelRequestLease", reservation);
            appendEvent(str(request, "taskId"), "MODEL_RESERVATION_" + str(reservation, "state"), "原请求观测与远端容量事实同事务保存");
        }
        appendEvent(str(request, "taskId"), "MODEL_RESPONSE", str(request, "stage") + " · 请求 " + request.get("id") + "：" + request.get("state"));
    }

    synchronized void recoverModelRequestReservations(List<Map<String, Object>> records) {
        transaction(() -> {
            for (Map<String, Object> record : records) {
                if ("RELEASED".equals(str(record, "state"))) continue;
                Map<String, Object> request = get("modelRequest", str(record, "modelRequestId"));
                if ("DISPATCHING".equals(str(request, "state"))) {
                    endModelRequest(request, obj("state", "UNKNOWN", "remoteOutcome", "UNKNOWN", "errorType", "CORE_REOPENED", "reason", "核心重启，保留原预约且不重放"));
                } else if ("HELD".equals(str(record, "state"))) {
                    record.putAll(obj("state", "UNKNOWN", "version", num(record, "version", 0) + 1, "unknownAt", now(), "updatedAt", now()));
                    write("modelRequestLease", record);
                    appendEvent(str(record, "taskId"), "MODEL_RESERVATION_UNKNOWN", "恢复原请求的未决远端预约");
                }
            }
        });
    }

    public synchronized void finishContextCompaction(String requestId, String state, Map<String, Object> details) {
        if (!Set.of("APPLIED", "FAILED").contains(state)) throw new ApiException(400, "上下文压缩终态无效");
        Map<String, Object> request = get("modelRequest", requestId), compaction = map(request, "contextCompaction");
        if (!"CONTEXT_COMPACTION".equals(str(request, "requestKind")) || !"SUCCEEDED".equals(str(request, "state"))
                || !"PREPARED".equals(str(compaction, "status"))) throw new ApiException(409, "上下文摘要请求不再等待应用结果");
        if ("APPLIED".equals(state) && (!str(details, "summaryDigest").matches("[0-9a-f]{64}")
                || !(details.get("summary") instanceof String summary) || summary.isBlank() || summary.length() > dev.agentworkbench.runtime.ContextCompaction.MAX_SUMMARY_CHARS
                || !(details.get("retainedTurns") instanceof Number retained) || retained.intValue() < 0 || retained.intValue() > dev.agentworkbench.runtime.ContextCompaction.MAX_RECENT_TURNS)) {
            throw new ApiException(400, "已应用的上下文摘要缺少有效摘要、摘要摘要或近期轮次");
        }
        for (String field : List.of("summaryDigest", "summary", "retainedTurns", "reason")) if (details.containsKey(field)) compaction.put(field, details.get(field));
        compaction.put("status", state); compaction.put("finishedAt", now());
        transaction(() -> {
            write("modelRequest", request);
            appendEvent(str(request, "taskId"), "CONTEXT_COMPACTION", str(request, "stage") + " · 上下文压缩 " + state + " · 请求 " + requestId);
        });
    }

    private List<Map<String, Object>> pendingContextCompactions(String runId) throws Exception {
        List<Map<String, Object>> requests = new ArrayList<>();
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind='modelRequest' AND json_extract(body,'$.agentRunId')=? AND json_extract(body,'$.contextCompaction.status')='PREPARED'")) {
            query.setString(1, runId);
            try (var rows = query.executeQuery()) { while (rows.next()) requests.add(decode(rows.getString(1))); }
        }
        return requests;
    }

    private void finishContextCompactionUnknown(Map<String, Object> pending, String reason) throws Exception {
        Map<String, Object> request = get("modelRequest", str(pending, "id"));
        Map<String, Object> compaction = map(request, "contextCompaction");
        if (!"PREPARED".equals(str(compaction, "status"))) return;
        compaction.put("status", "UNKNOWN"); compaction.put("reason", reason); compaction.put("finishedAt", now());
        write("modelRequest", request);
    }

    private List<Map<String, Object>> pendingModelRequests(String runId) throws Exception {
        List<Map<String, Object>> requests = new ArrayList<>();
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind='modelRequest' AND json_extract(body,'$.agentRunId')=? AND json_extract(body,'$.state')='DISPATCHING'")) {
            query.setString(1, runId);
            try (var rows = query.executeQuery()) { while (rows.next()) requests.add(decode(rows.getString(1))); }
        }
        return requests;
    }

    /**
     * 文件回执按已有请求的持久行序关联来源，不用文件时间推断调用顺序。
     */
    public synchronized Map<String, Map<String, Object>> modelRequestSources(String taskId) {
        get("task", taskId);
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        try (var query = connection.prepareStatement("SELECT rowid,body FROM entities WHERE kind='modelRequest' AND json_extract(body,'$.taskId')=?")) {
            query.setString(1, taskId);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    Map<String, Object> source = decode(rows.getString(2));
                    result.put(str(source, "id"), obj("sequence", rows.getLong(1), "request", source));
                }
            }
            return result;
        } catch (Exception exception) { throw failure(exception); }
    }

    public synchronized Map<String, Object> modelRequestPage(String taskId, String runId, long before, int requestedLimit, String state, String queryText) {
        get("task", taskId);
        if (!runId.isBlank() && !taskId.equals(str(get("agentRun", runId), "taskId"))) throw new ApiException(404, "运行不属于此任务");
        if (before < 0 || (!state.isBlank() && !Set.of("DISPATCHING", "SUCCEEDED", "FAILED", "CANCELLED", "UNKNOWN").contains(state)) || queryText.length() > 200) throw new ApiException(400, "无效请求游标、状态或查询");
        int limit = Math.max(1, Math.min(100, requestedLimit));
        String sql = "SELECT rowid,body FROM entities WHERE kind='modelRequest' AND json_extract(body,'$.taskId')=?"
            + (runId.isBlank() ? "" : " AND json_extract(body,'$.agentRunId')=?")
            + (state.isBlank() ? "" : " AND json_extract(body,'$.state')=?")
            + (queryText.isBlank() ? "" : " AND instr(session_search_fold(body),session_search_fold(?))>0")
            + (before == 0 ? "" : " AND rowid<?") + " ORDER BY rowid DESC LIMIT ?";
        try (var query = connection.prepareStatement(sql)) {
            int index = 1; query.setString(index++, taskId);
            if (!runId.isBlank()) query.setString(index++, runId);
            if (!state.isBlank()) query.setString(index++, state);
            if (!queryText.isBlank()) query.setString(index++, queryText);
            if (before > 0) query.setLong(index++, before);
            query.setInt(index, limit + 1);
            List<Map<String, Object>> requests = new ArrayList<>(); long cursor = before;
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    if (requests.size() == limit) return obj("requests", requests, "cursor", cursor, "hasMore", true);
                    cursor = rows.getLong(1); requests.add(decode(rows.getString(2)));
                }
            }
            return obj("requests", requests, "cursor", cursor, "hasMore", false);
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 项目范围的持久请求趋势不推测缺失用量，也不累计 AgentRun 的重复汇总。
     */
    public synchronized Map<String, Object> usageTrends(String projectId, int days, String sessionId, String taskId) {
        return usageTrends(projectId, days, sessionId, taskId, java.time.Instant.now());
    }

    synchronized Map<String, Object> usageTrends(String projectId, int days, String sessionId, String taskId, java.time.Instant asOf) {
        UsageTrends.requireDays(days);
        get("project", projectId);
        if (!sessionId.isEmpty()) session(projectId, sessionId);
        if (!taskId.isEmpty()) {
            Map<String, Object> task = get("task", taskId);
            if (!projectId.equals(str(task, "projectId")) || !sessionId.isEmpty() && !sessionId.equals(str(task, "sessionId"))) {
                throw new ApiException(404, "当前范围没有此任务");
            }
        }
        try { return UsageTrends.query(connection, projectId, days, sessionId, taskId, asOf); }
        catch (Exception exception) { throw failure(exception); }
    }

    public synchronized Map<String, Object> agentRunPage(String projectId, String sessionId, String taskId, long before, int requestedLimit, String state) {
        get("project", projectId);
        if (!sessionId.isBlank()) session(projectId, sessionId);
        if (!taskId.isBlank() && !projectId.equals(str(get("task", taskId), "projectId"))) throw new ApiException(403, "任务不属于此项目");
        if (before < 0 || (!state.isBlank() && !Set.of("WAITING_RESOURCE", "WAITING_TOOL", "WAITING_CHILDREN", "WAITING_DEPENDENCY", "RUNNING", "SUCCEEDED", "FAILED", "UNKNOWN", "CANCELLED", "PAUSED", "WAITING_INPUT", "BUDGET_EXHAUSTED").contains(state))) throw new ApiException(400, "无效运行游标或状态");
        int limit = Math.max(1, Math.min(100, requestedLimit));
        String sql = "SELECT rowid,body FROM entities WHERE kind='agentRun' AND json_extract(body,'$.projectId')=?"
            + (sessionId.isBlank() ? "" : " AND json_extract(body,'$.sessionId')=?")
            + (taskId.isBlank() ? "" : " AND json_extract(body,'$.taskId')=?")
            + (state.isBlank() ? "" : " AND json_extract(body,'$.state')=?")
            + (before == 0 ? "" : " AND rowid<?") + " ORDER BY rowid DESC LIMIT ?";
        try (var query = connection.prepareStatement(sql)) {
            int index = 1; query.setString(index++, projectId);
            if (!sessionId.isBlank()) query.setString(index++, sessionId);
            if (!taskId.isBlank()) query.setString(index++, taskId);
            if (!state.isBlank()) query.setString(index++, state);
            if (before != 0) query.setLong(index++, before);
            query.setInt(index, limit + 1);
            List<Map<String, Object>> runs = new ArrayList<>(); long cursor = before;
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    if (runs.size() == limit) return obj("runs", runs, "cursor", cursor, "hasMore", true);
                    cursor = rows.getLong(1); runs.add(decode(rows.getString(2)));
                }
            }
            return obj("runs", runs, "cursor", cursor, "hasMore", false);
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 当前定义与历史在同一锁内读取，列表只返回实际存储的版本摘要。
     */
    public synchronized Map<String, Object> agentDefinitionVersionPage(String definitionId, int before, int limit) {
        if (before < 0 || limit < 1 || limit > 30) throw new ApiException(400, "职责历史游标或页大小无效");
        List<Map<String, Object>> entries = agentDefinitionVersionEntries(definitionId);
        Map<String, Object> current = map(entries.getFirst(), "record");
        List<Map<String, Object>> selected = entries.stream()
            .filter(entry -> before == 0 || num(map(entry, "record"), "version", 0) < before).toList();
        List<Map<String, Object>> page = new ArrayList<>();
        for (Map<String, Object> entry : selected.stream().limit(limit).toList()) {
            Map<String, Object> record = map(entry, "record");
            Map<String, Object> summary = obj("version", record.get("version"), "name", record.get("name"), "role", record.get("role"),
                "current", num(record, "version", 0) == num(current, "version", -1));
            for (String key : List.of("source", "sourceVersion")) {
                if (record.containsKey(key)) summary.put(key, record.get(key));
            }
            if (entry.containsKey("archivedAt")) summary.put("archivedAt", entry.get("archivedAt"));
            page.add(summary);
        }
        boolean hasMore = selected.size() > page.size();
        return obj("definition", current, "versions", page, "hasMore", hasMore,
            "next", hasMore ? num(page.getLast(), "version", 0) : 0);
    }

    /**
     * 历史详情必须存在且归属完整，不能以当前版本替代缺失记录。
     */
    public synchronized Map<String, Object> agentDefinitionVersion(String definitionId, int version) {
        if (version < 1) throw new ApiException(400, "职责版本必须为正整数");
        for (Map<String, Object> entry : agentDefinitionVersionEntries(definitionId)) {
            Map<String, Object> record = map(entry, "record");
            if (num(record, "version", -1) == version) return record;
        }
        throw new ApiException(404, "所选职责历史版本不存在");
    }

    private List<Map<String, Object>> agentDefinitionVersionEntries(String definitionId) {
        if (definitionId == null || !definitionId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")) throw new ApiException(400, "职责编号格式无效");
        Map<String, Object> current = get("agentDefinition", definitionId);
        validAgentDefinitionRecord(current, definitionId);
        int currentVersion = num(current, "version", -1);
        List<Map<String, Object>> entries = new ArrayList<>();
        entries.add(obj("record", current));
        Set<Integer> seen = new HashSet<>();
        seen.add(currentVersion);
        String sql = "SELECT revision.id,revision.body FROM entities revision WHERE revision.kind='agentDefinitionRevision' AND CASE WHEN json_valid(revision.body) THEN "
            + "(json_extract(revision.body,'$.definitionId')=? OR json_extract(revision.body,'$.record.id')=?) ELSE 0 END";
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, definitionId);
            query.setString(2, definitionId);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    Map<String, Object> revision;
                    try { revision = decode(rows.getString(2)); }
                    catch (Exception exception) { throw new ApiException(409, "职责历史记录无法解析，停止使用并保留原记录"); }
                    if (revision == null) throw new ApiException(409, "职责历史记录不是归档对象");
                    Map<String, Object> record = map(revision, "record");
                    if (!definitionId.equals(str(revision, "definitionId")) && !definitionId.equals(str(record, "id"))) continue;
                    if (!(revision.get("id") instanceof String revisionId) || !revisionId.equals(rows.getString(1)) || revisionId.isBlank()
                            || !definitionId.equals(revision.get("definitionId")) || !(revision.get("record") instanceof Map<?, ?>)
                            || !(revision.get("createdAt") instanceof String archivedAt) || archivedAt.isBlank() || archivedAt.length() > 100) {
                        throw new ApiException(409, "职责历史归档归属不完整");
                    }
                    validAgentDefinitionRecord(record, definitionId);
                    int number = num(record, "version", -1);
                    if (number >= currentVersion || !seen.add(number)) throw new ApiException(409, "职责历史存在重复或冲突的版本");
                    entries.add(obj("record", record, "archivedAt", archivedAt));
                }
            }
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw failure(exception); }
        entries.sort((left, right) -> Integer.compare(num(map(right, "record"), "version", 0), num(map(left, "record"), "version", 0)));
        return entries;
    }

    private static void validAgentDefinitionRecord(Map<String, Object> record, String definitionId) {
        if (!definitionId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}") || !definitionId.equals(record.get("id")) || !positiveInt(record.get("version")) || !positiveInt(record.get("maxCalls"))
                || num(record, "maxCalls", 0) > 1000 || !(record.get("enabled") instanceof Boolean)
                || !(record.get("projectId") instanceof String) || !(record.get("routeId") instanceof String)
                || !(record.get("scope") instanceof List<?> scope) || scope.isEmpty()) throw new ApiException(409, "职责版本身份或限制不完整");
        for (Map.Entry<String, Integer> textField : Map.of("name", 160, "role", 64, "instructions", 24000).entrySet()) {
            Object value = record.get(textField.getKey());
            if (!(value instanceof String text) || text.isBlank() || text.length() > textField.getValue() || text.indexOf('\0') >= 0) {
                throw new ApiException(409, "职责版本内容不完整");
            }
        }
        for (String key : List.of("createdAt", "updatedAt", "source")) {
            if (record.containsKey(key) && (!(record.get(key) instanceof String value) || value.isBlank() || value.length() > 100 || value.indexOf('\0') >= 0)) {
                throw new ApiException(409, "职责版本元数据不完整");
            }
        }
        if ((record.containsKey("builtin") && !(record.get("builtin") instanceof Boolean))
                || (record.containsKey("sourceVersion") && (!positiveInt(record.get("sourceVersion")) || !"ROLLBACK".equals(record.get("source"))
                    || num(record, "sourceVersion", 0) >= num(record, "version", 0)))
                || ("ROLLBACK".equals(record.get("source")) && !record.containsKey("sourceVersion"))) throw new ApiException(409, "职责版本来源不完整");
        try {
            AgentPermissions.capabilities(record.get("capabilities"));
            AgentPermissions.scope(record.get("scope"));
        } catch (ApiException exception) { throw new ApiException(409, "职责版本能力或范围不完整"); }
    }

    public synchronized Map<String, Object> saveAgentDefinition(Map<String, Object> definition, Map<String, Object> previous) {
        String definitionId = str(definition, "id");
        Map<String, Object> current = find("agentDefinition", definitionId);
        if ((current == null) != (previous == null) || (current != null && (!definitionId.equals(previous.get("id"))
                || !positiveInt(previous.get("version")) || num(current, "version", -1) != num(previous, "version", -2)))) throw new ApiException(409, "Agent 定义版本冲突");
        int actual = current == null ? 0 : num(current, "version", -1);
        if (actual == Integer.MAX_VALUE) throw new ApiException(409, "Agent 定义版本已达上限，不能继续保存");
        if (!positiveInt(definition.get("version")) || num(definition, "version", -1) != actual + 1) throw new ApiException(409, "Agent 定义新版本顺序无效");
        validAgentDefinitionRecord(definition, definitionId);
        if (current != null && !pureAgentDefinitionDisable(current, definition)) agentDefinitionVersionEntries(definitionId);
        transaction(() -> {
            if (current != null) write("agentDefinitionRevision", obj("id", id(), "definitionId", definitionId, "record", current, "createdAt", now()));
            write("agentDefinition", definition);
        });
        return definition;
    }

    /**
     * 历史损坏不能阻止撤权；例外只允许停用，不允许同时改动职责或宿主绑定。
     */
    static boolean pureAgentDefinitionDisable(Map<String, Object> current, Map<String, Object> definition) {
        if (!Boolean.TRUE.equals(current.get("enabled")) || !Boolean.FALSE.equals(definition.get("enabled"))) return false;
        for (String key : List.of("id", "projectId", "routeId", "name", "role", "instructions", "capabilities", "scope", "maxCalls", "createdAt", "builtin")) {
            if (!Objects.equals(current.get(key), definition.get(key))) return false;
        }
        return true;
    }

    /**
     * 正式职责、真实历史与候选发布回执在同一事务提交，重试不能创建第二个正式版本。
     */
    synchronized Map<String, Object> publishAgentDefinition(Map<String, Object> candidate, Map<String, Object> definition,
            int expectedVersion, Map<String, Object> receipt, String fingerprint) {
        String definitionId = str(definition, "id");
        Map<String, Object> storedCandidate = get("agentDefinitionCandidate", str(candidate, "id"));
        if (!"DRAFT".equals(str(storedCandidate, "state")) || !str(storedCandidate, "digest").equals(str(candidate, "digest"))) {
            throw new ApiException(409, "原职责候选已经发布或内容变化");
        }
        Map<String, Object> current = find("agentDefinition", definitionId);
        int actual = current == null ? 0 : num(current, "version", -1);
        if (actual != expectedVersion || actual == Integer.MAX_VALUE || num(definition, "version", -1) != actual + 1) {
            throw new ApiException(409, "职责基准版本变化或已达版本上限，请重新创建候选");
        }
        validAgentDefinitionRecord(definition, definitionId);
        if (current != null) agentDefinitionVersionEntries(definitionId);
        storedCandidate.putAll(obj("state", "PUBLISHED", "publishedAt", now(), "publicationFingerprint", fingerprint,
            "publicationRequestId", candidate.get("publicationRequestId"), "publicationReceipt", receipt,
            "publicationReceiptDigest", WorkflowDsl.digest(obj("value", receipt), mapper), "publishedVersion", definition.get("version")));
        transaction(() -> {
            if (current != null) write("agentDefinitionRevision", obj("id", id(), "definitionId", definitionId, "record", current, "createdAt", now()));
            write("agentDefinition", definition);
            write("agentDefinitionCandidate", storedCandidate);
        });
        return receipt;
    }

    /**
     * 试运行保留独立候选来源，正式职责尚未发布时不借用正式版本身份。
     */
    synchronized Map<String, Object> queueAgentDefinitionTrialRun(Map<String, Object> trial, Map<String, Object> candidate) {
        Map<String, Object> task = get("task", str(trial, "taskId")), route = map(trial, "routeSnapshot");
        String trialId = str(trial, "id");
        boolean delegateTrial = num(trial, "protocolVersion", 1) >= 3 && AgentPermissions.has(map(trial, "permissions"), "delegate");
        if (delegateTrial && (!bool(map(task, "collaboration"), "enabled", false) || str(task, "teamId").isBlank())) {
            throw new ApiException(403, "样例未启用协作团队，不能执行委派试运行");
        }
        Map<String, Object> run = obj("id", id(), "schemaVersion", 1, "taskId", task.get("id"), "rootTaskId", task.get("id"),
            "projectId", task.get("projectId"), "sessionId", task.getOrDefault("sessionId", ""), "stage", "agent-definition-trial", "kind", "AGENT_DEFINITION_TRIAL",
            "title", map(candidate, "definition").get("name"), "role", map(candidate, "definition").get("role"), "attempt", 1,
            "state", "WAITING_RESOURCE", "createdAt", now(), "workspace", task.get("workspace"), "inputVersion", trial.get("inputVersion"),
            "readOnly", !AgentPermissions.has(map(trial, "permissions"), "write"), "scope", trial.get("requestedScope"),
            "routeId", route.get("id"), "routeVersion", route.get("version"), "routeName", route.get("name"), "engine", "API", "model", route.get("model"),
            "provider", route.get("provider"), "reserved", false, "calls", 0, "callUnit", "API_REQUEST", "usage", obj("cost", "UNKNOWN"),
            "permissions", trial.get("permissions"), "agentDefinitionTrialId", trialId, "candidateId", candidate.get("id"),
            "candidateDigest", candidate.get("digest"), "expectedBaseVersion", candidate.get("expectedBaseVersion"));
        if (delegateTrial) {
            run.put("teamId", task.get("teamId"));
            run.put("depth", 0);
        }
        if (num(trial, "protocolVersion", 1) == 4) run.put("depth", 0);
        fixSharedModelCapacity(run, route);
        copyTaskExecutionSource(run, task);
        trial.putAll(obj("state", "RUNNING", "agentRunId", run.get("id"), "startedAt", now()));
        copyTaskExecutionSource(trial, task);
        commitRecords(Map.of("agentRun", List.of(run), "agentDefinitionTrial", List.of(trial)), str(task, "id"), "AGENT_DEFINITION_TRIAL_STARTED", "在独立副本试运行固定候选，调用计入原根开发预算");
        return run;
    }

    /**
     * 不可变流程版本与当前指针同事务保存，旧版本不被编辑或回退覆盖。
     */
    synchronized Map<String, Object> saveWorkflowVersion(Map<String, Object> definition, Map<String, Object> version, int expectedVersion) {
        return saveWorkflowVersion(definition, version, expectedVersion, Map.of());
    }

    synchronized Map<String, Object> saveWorkflowVersion(Map<String, Object> definition, Map<String, Object> version, int expectedVersion, Map<String, Object> publication) {
        String definitionId = str(definition, "id");
        Map<String, Object> current = find("workflowDefinition", definitionId);
        int actual = current == null ? 0 : num(current, "version", -1), next = num(definition, "version", -1);
        if (actual != expectedVersion || next != actual + 1) throw new ApiException(409, "Workflow 版本冲突，请刷新后编辑");
        if (!definitionId.equals(str(version, "definitionId")) || num(version, "version", -1) != next
                || !str(definition, "currentVersionId").equals(str(version, "id"))
                || !str(version, "id").equals(definitionId + ":v" + next)) throw new ApiException(400, "Workflow 版本归属无效");
        if (find("workflowVersion", str(version, "id")) != null) throw new ApiException(409, "Workflow 历史版本已经存在，不能覆盖");
        transaction(() -> {
            write("workflowVersion", version); write("workflowDefinition", definition);
            if (!publication.isEmpty()) {
                write("workflowProposal", publication);
                appendEvent(str(publication, "taskId"), "WORKFLOW_PROPOSAL_PUBLISHED", "用户已发布原候选的流程版本，现有任务的流程保持固定");
            }
        });
        return definition;
    }

    private Map<String, Object> agentRequest(String taskId, String runId, String requestId) {
        Map<String, Object> run = get("agentRun", runId), request = get("modelRequest", requestId);
        if (!taskId.equals(str(run, "taskId")) || !taskId.equals(str(request, "taskId")) || !runId.equals(str(request, "agentRunId")) || !"SUCCEEDED".equals(str(request, "state"))) throw new ApiException(403, "工具操作没有所属运行的成功模型回执");
        if (!Set.of("RUNNING", "WAITING_TOOL", "WAITING_CHILDREN").contains(str(run, "state"))) throw new ApiException(409, "来源 Agent 本轮已结束");
        return run;
    }

    private Map<String, Object> teamRequest(String taskId, String runId, String requestId) {
        Map<String, Object> run = agentRequest(taskId, runId, requestId);
        if (str(run, "teamId").isBlank()) throw new ApiException(403, "委派操作没有所属团队");
        if (Set.of("PROPOSAL", "REVIEW").contains(str(run, "kind")) || CollaborationPolicy.isolatedRoundtableCritique(get("task", taskId), run)) {
            throw new ApiException(403, "当前阶段不能使用共享团队工具");
        }
        return run;
    }

    /**
     * 试运行团队动作须在执行前绑定原模型工具名称、身份和未脱敏参数摘要。
     */
    synchronized String trialToolArgumentsDigest(String taskId, String runId, String requestId, String toolCallId, String toolName, Map<String, Object> arguments) {
        Map<String, Object> run = teamRequest(taskId, runId, requestId);
        String trialId = str(run, "agentDefinitionTrialId");
        if (!"AGENT_DEFINITION_TRIAL".equals(str(run, "kind")) || trialId.isBlank()) {
            throw new ApiException(403, "试运行团队动作缺少父运行来源");
        }
        Map<String, Object> trial = get("agentDefinitionTrial", trialId);
        if (num(trial, "protocolVersion", 1) < 3 || !"RUNNING".equals(str(trial, "state"))
                || !taskId.equals(str(trial, "taskId")) || !runId.equals(str(trial, "agentRunId"))) {
            throw new ApiException(409, "试运行团队动作的原授权已失效");
        }
        String argumentsDigest = SourceRetrievalDiagnostics.canonicalDigest(arguments);
        requireToolArgumentsSource(get("modelRequest", requestId), toolCallId, toolName, argumentsDigest);
        return argumentsDigest;
    }

    private void requireToolArgumentsSource(Map<String, Object> request, String toolCallId, String toolName, String argumentsDigest) {
        List<Map<String, Object>> sources = objects(request.get("toolCallSources")).stream()
            .filter(source -> toolCallId.equals(str(source, "toolCallId"))).toList();
        if (toolCallId.isBlank() || toolCallId.length() > 200 || !argumentsDigest.matches("[0-9a-f]{64}")
                || sources.size() != 1 || !toolName.equals(str(sources.getFirst(), "toolName"))
                || !argumentsDigest.equals(str(sources.getFirst(), "argumentsDigest"))) {
            throw new ApiException(403, "试运行团队动作与原模型工具调用参数不符");
        }
    }

    /**
     * 固定 MCP 动作的执行来源只由真实模型回执派生，不能用消息或参数伪造。
     */
    public synchronized Map<String, Object> agentToolSource(String taskId, String runId, String requestId, String toolCallId) {
        Map<String, Object> run = agentRequest(taskId, runId, requestId), permissions = map(run, "permissions");
        if (toolCallId.isBlank() || toolCallId.length() > 200 || bool(run, "readOnly", true) || Set.of("PROPOSAL", "REVIEW", "AGENT_DEFINITION_TRIAL").contains(str(run, "kind"))
                || !AgentPermissions.has(permissions, "mcp") || !AgentPermissions.has(permissions, "write")) throw new ApiException(403, "执行者没有固定 MCP 权限或原工具身份");
        boolean scopedActor = !str(run, "subtaskId").isBlank() || !str(run, "workflowNodeAttemptId").isBlank();
        if (scopedActor && (!AgentPermissions.unrestricted(permissions, "read") || !AgentPermissions.unrestricted(permissions, "write"))) throw new ApiException(403, "窄范围执行者不能证明外部 MCP 的文件访问边界，请交回根授权阶段");
        return agentToolSource(run, requestId, toolCallId);
    }

    /**
     * 候选固定动作只接受原 v4 父运行、成功模型的空参数别名及当前 Worker 来源。
     */
    public synchronized Map<String, Object> agentDefinitionTrialMcpSource(String taskId, String trialId, String runId,
            String requestId, String toolCallId, String alias) {
        Map<String, Object> run = agentRequest(taskId, runId, requestId), task = get("task", taskId);
        Map<String, Object> trial = get("agentDefinitionTrial", trialId);
        Map<String, Object> candidate = get("agentDefinitionCandidate", str(trial, "candidateId"));
        if (num(trial, "protocolVersion", 1) != 4 || num(candidate, "protocolVersion", 1) != 4
                || !"RUNNING".equals(str(trial, "state")) || !"RUNNING".equals(str(task, "state"))
                || !trialId.equals(str(task, "pendingAgentDefinitionTrialId")) || !trialId.equals(str(run, "agentDefinitionTrialId"))
                || !taskId.equals(str(trial, "taskId")) || !runId.equals(str(trial, "agentRunId"))
                || !"AGENT_DEFINITION_TRIAL".equals(str(run, "kind")) || num(run, "depth", -1) != 0
                || !taskId.equals(str(run, "rootTaskId")) || !str(run, "subtaskId").isBlank() || !str(run, "parentRunId").isBlank()
                || !str(run, "workflowNodeAttemptId").isBlank() || bool(run, "readOnly", true)
                || run.containsKey("definitionId") || run.containsKey("definitionVersion")
                || !str(candidate, "id").equals(str(run, "candidateId")) || !str(candidate, "digest").equals(str(trial, "candidateDigest"))
                || !str(candidate, "digest").equals(str(run, "candidateDigest"))) {
            throw new ApiException(403, "固定 MCP 动作缺少原 v4 职责试运行父身份");
        }
        for (Map<String, Object> permissions : List.of(map(run, "permissions"), map(trial, "permissions"))) {
            if (!strings(permissions.get("capabilities")).containsAll(List.of("read", "write", "mcp"))
                    || !AgentPermissions.unrestricted(permissions, "read") || !AgentPermissions.unrestricted(permissions, "write")) {
                throw new ApiException(403, "职责试运行 MCP 需要完整读写范围及原固定动作授权");
            }
        }
        if (num(trial, "mcpAuthorizationVersion", -1) != num(map(task, "mcpAuthorization"), "version", -2)) {
            throw new ApiException(409, "职责试运行的根 MCP 授权版本已变化");
        }
        List<Map<String, Object>> selected = objects(trial.get("mcpBindings")).stream().filter(binding -> alias.equals(str(binding, "alias"))).toList();
        if (selected.size() != 1 || !strings(trial.get("mcpActionKeys")).contains(str(selected.getFirst(), "actionKey"))
                || objects(map(task, "mcpAuthorization").get("bindings")).stream().noneMatch(selected.getFirst()::equals)) {
            throw new ApiException(403, "MCP 别名不属于本次试运行固定选择");
        }
        Map<String, Object> request = get("modelRequest", requestId);
        if (!"MODEL_RESPONSE".equals(str(request, "requestKind"))) {
            throw new ApiException(403, "职责试运行固定 MCP 动作必须来自成功模型响应");
        }
        for (String field : List.of("projectId", "taskExecutionId", "dispatchActionId", "workspaceWriteLeaseId", "agentDefinitionTrialId",
                "candidateId", "candidateDigest", "workerLeaseId", "workerId", "workerEpoch", "executionNodeId", "executorPid", "processStartedAt")) {
            if (str(run, field).isBlank() || !str(run, field).equals(str(request, field))) {
                throw new ApiException(403, "职责试运行模型请求的原执行来源不符：" + field);
            }
        }
        if (!str(task, "projectId").equals(str(run, "projectId"))) throw new ApiException(403, "职责试运行不属于原根项目");
        requireActiveTaskExecution(task, run);
        requireActiveTaskExecution(task, trial);
        requireTrialMcpWorker(task, run);
        String argumentsDigest = SourceRetrievalDiagnostics.canonicalDigest(Map.of());
        requireToolArgumentsSource(request, toolCallId, alias, argumentsDigest);
        Map<String, Object> source = agentToolSource(run, requestId, toolCallId);
        source.putAll(obj("agentDefinitionTrialId", trialId, "candidateId", candidate.get("id"), "candidateDigest", candidate.get("digest"),
            "alias", alias, "toolArgumentsDigest", argumentsDigest));
        return source;
    }

    private void requireTrialMcpWorker(Map<String, Object> task, Map<String, Object> run) {
        Map<String, Object> lease = get("workerLease", str(run, "workerLeaseId"));
        Map<String, Object> worker = get("worker", str(run, "workerId"));
        Map<String, Object> node = get("executionNode", str(run, "executionNodeId"));
        Map<String, Object> operation = get("operation", str(run, "operationId"));
        if (!"ACTIVE".equals(str(lease, "state")) || !"RUNNING".equals(str(worker, "state"))
                || !"operation".equals(str(lease, "operationKind")) || !str(run, "operationId").equals(str(lease, "operationId"))
                || !str(run, "agentDefinitionTrialId").equals(str(lease, "subjectId"))
                || !"AGENT_DEFINITION_TRIAL_MODEL".equals(str(lease, "operationType"))
                || !"AGENT_DEFINITION_TRIAL_MODEL".equals(str(operation, "kind"))
                || !str(task, "projectId").equals(str(lease, "projectId"))
                || !str(run, "id").equals(str(lease, "agentRunId")) || !"DISPATCHED".equals(str(operation, "state"))
                || !str(run, "id").equals(str(operation, "agentRunId")) || !str(lease, "id").equals(str(operation, "workerLeaseId"))
                || !str(worker, "id").equals(str(node, "workerId")) || num(worker, "epoch", -1) != num(node, "epoch", -2)
                || num(run, "workerEpoch", -1) != num(lease, "epoch", -2) || num(run, "workerEpoch", -1) != num(worker, "epoch", -2)
                || ExternalWaitDiagnostics.number(run, "executorPid") != ExternalWaitDiagnostics.number(worker, "pid")
                || !str(run, "processStartedAt").equals(str(worker, "processStartedAt"))) {
            throw new ApiException(409, "职责试运行 MCP 的原 Worker 领取已失效");
        }
        for (String field : List.of("taskId", "taskExecutionId", "dispatchActionId", "workspaceWriteLeaseId", "agentDefinitionTrialId",
                "candidateId", "candidateDigest", "workerId", "executionNodeId", "executorPid", "processStartedAt")) {
            if (!str(run, field).equals(str(lease, field)) || !str(run, field).equals(str(operation, field))) {
                throw new ApiException(403, "职责试运行 MCP 与原 Worker 操作来源不符：" + field);
            }
        }
        try {
            Instant time = Instant.now();
            if (!time.isBefore(Instant.parse(str(lease, "expiresAt"))) || !time.isBefore(Instant.parse(str(worker, "expiresAt")))) {
                throw new ApiException(409, "职责试运行 MCP 的原 Worker 租约已过期");
            }
        } catch (DateTimeException exception) { throw new ApiException(409, "职责试运行 MCP 的原 Worker 租约时间无效"); }
        requireActiveTaskExecution(task, lease);
        new WorkspaceWriteLedger(this).require(task, worker, false);
    }

    private Map<String, Object> agentToolSource(Map<String, Object> run, String requestId, String toolCallId) {
        Map<String, Object> source = obj("agentRunId", run.get("id"), "modelRequestId", requestId, "toolCallId", toolCallId, "rootTaskId", run.get("rootTaskId"), "actorKind", run.get("kind"));
        for (String key : List.of("taskExecutionId", "dispatchActionId", "workspaceWriteLeaseId", "teamId", "subtaskId", "parentRunId", "definitionId", "definitionVersion", "depth", "workflowRunId", "workflowNodeId", "workflowNodeAttemptId", "sessionId", "workerLeaseId", "workerId", "workerEpoch", "executionNodeId", "repositoryBindingId", "bindingVersion", "deployment", "executorPid", "processStartedAt", "corePid")) if (run.containsKey(key)) source.put(key, run.get(key));
        return source;
    }

    /**
     * 结束任务前核对所有尝试的在途记录，原资源仍受保护时保留恢复入口。
     */
    synchronized boolean hasOpenDeliveryResources(String taskId) {
        String sql = """
            SELECT 1 FROM entities AS record
            WHERE record.kind IN ('taskExecution','dispatchAction','agentRun','subtask','workerLease','workspaceWriteLease',
                'modelRequestLease','workflowResourceLease','terminalSession','terminalAction')
              AND json_extract(record.body,'$.taskId')=? AND (
                (record.kind='taskExecution' AND json_extract(record.body,'$.state') IN ('QUEUED','RUNNING'))
                OR (record.kind='dispatchAction' AND json_extract(record.body,'$.state') IN ('PENDING','CLAIMED'))
                OR (record.kind='agentRun' AND json_extract(record.body,'$.state') IN
                    ('RUNNING','WAITING_RESOURCE','WAITING_TOOL','WAITING_CHILDREN','WAITING_DEPENDENCY'))
                OR (record.kind='subtask' AND json_extract(record.body,'$.endedAt') IS NULL)
                OR (record.kind='workerLease' AND json_extract(record.body,'$.state') IN ('ACTIVE','UNKNOWN'))
                OR (record.kind='workspaceWriteLease' AND json_extract(record.body,'$.protectionReleased') IS NOT 1)
                OR (record.kind IN ('modelRequestLease','workflowResourceLease') AND json_extract(record.body,'$.state') IS NOT 'RELEASED')
                OR (record.kind='terminalSession' AND json_extract(record.body,'$.state') IN ('QUEUED','STARTING','RUNNING','STOPPING'))
                OR (record.kind='terminalAction' AND json_extract(record.body,'$.state')='DISPATCHED')
            ) LIMIT 1
            """;
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, taskId);
            try (var rows = query.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException exception) {
            throw failure(exception);
        }
    }

    public synchronized boolean hasUnknownEffects(String taskId) {
        try (var query = connection.prepareStatement("SELECT 1 FROM entities AS entity WHERE (entity.kind IN ('operation','mcpOperation','teamOperation','workflowResourceLease','modelRequestLease') OR (entity.kind IN ('terminalSession','terminalAction') AND json_extract(entity.body,'$.reconciliation') IS NULL) OR (entity.kind='workspaceWriteLease' AND json_extract(entity.body,'$.protectionReleased')=0)) AND json_extract(entity.body,'$.taskId')=? AND json_extract(entity.body,'$.state')='UNKNOWN' LIMIT 1")) {
            query.setString(1, taskId); try (var rows = query.executeQuery()) { return rows.next(); }
        } catch (SQLException exception) { throw failure(exception); }
    }

    /**
     * 副任务和排队运行同事务建立，数量限制按根累计，不随结束、重建或递归清零。
     */
    public synchronized Map<String, Object> enqueueSubtask(String taskId, String parentRunId, String requestId, String toolCallId, Map<String, Object> input) {
        return enqueueSubtask(taskId, parentRunId, requestId, toolCallId, input, "");
    }

    synchronized Map<String, Object> enqueueSubtask(String taskId, String parentRunId, String requestId, String toolCallId, Map<String, Object> input, String delegationArgumentsDigest) {
        Map<String, Object> parent = teamRequest(taskId, parentRunId, requestId), task = get("task", taskId), policy = map(task, "collaboration");
        if (!bool(policy, "enabled", false) || !AgentPermissions.has(map(parent, "permissions"), "delegate")) throw new ApiException(403, "当前阶段没有委派权限");
        if (!Set.of("RUNNING", "WAITING_RESOURCE").contains(str(task, "state"))) throw new ApiException(409, "根任务已停止新增委派");
        if (toolCallId.isBlank() || toolCallId.length() > 200) throw new ApiException(400, "工具调用身份无效");
        String trialId = str(parent, "agentDefinitionTrialId");
        if (!trialId.isBlank()) {
            if (!"AGENT_DEFINITION_TRIAL".equals(str(parent, "kind")) || num(parent, "depth", -1) != 0) {
                throw new ApiException(403, "职责候选试运行只允许单层受控委派");
            }
            Map<String, Object> trial = get("agentDefinitionTrial", trialId);
            if (!taskId.equals(str(trial, "taskId")) || !"RUNNING".equals(str(trial, "state"))
                    || num(trial, "protocolVersion", 1) < 3 || !parentRunId.equals(str(trial, "agentRunId"))
                    || !AgentPermissions.has(map(trial, "permissions"), "delegate")) {
                throw new ApiException(403, "原职责试运行未持有有效委派授权");
            }
            requireToolArgumentsSource(get("modelRequest", requestId), toolCallId, "delegate_agent", delegationArgumentsDigest);
        }
        for (Map<String, Object> old : list("subtask")) {
            if (parentRunId.equals(str(old, "parentRunId")) && requestId.equals(str(old, "requestId")) && toolCallId.equals(str(old, "toolCallId"))) {
                if (!map(old, "request").equals(input) || !trialId.isBlank() && !delegationArgumentsDigest.equals(str(old, "delegationArgumentsDigest"))) throw new ApiException(409, "同一委派身份的参数不能改变");
                return old;
            }
        }
        if (hasUnknownEffects(taskId)) throw new ApiException(409, "团队有未确认操作，停止新委派");
        int depth = num(parent, "depth", 0) + 1;
        if (depth > num(policy, "maxDepth", 3) || num(policy, "spawned", 0) >= num(policy, "maxTotal", 24)) throw new ApiException(409, "根委派数量或递归深度达到上限");
        long active = list("agentRun").stream().filter(run -> taskId.equals(str(run, "taskId")) && Set.of("WAITING_RESOURCE", "WAITING_TOOL", "WAITING_CHILDREN", "WAITING_DEPENDENCY", "RUNNING").contains(str(run, "state"))).count();
        if (active >= num(policy, "maxActive", 6)) throw new ApiException(409, "活动或排队 Agent 达到根上限");
        Map<String, Object> budget = map(task, "budget");
        if (num(budget, "usedCalls", 0) + Math.max(0, num(budget, "reserveCalls", 0) - num(budget, "usedReservedCalls", 0)) >= num(budget, "maxCalls", 0)) throw new ApiException(409, "根开发预算不足，不能创建新副任务");
        Map<String, Object> definition = objects(policy.get("definitions")).stream().filter(value -> str(input, "definitionId").equals(str(value, "id"))).findFirst().orElseThrow(() -> new ApiException(404, "Agent 定义不在任务固定版本中"));
        Map<String, Object> liveDefinition = find("agentDefinition", str(definition, "id")), liveRoute = find("route", str(map(definition, "routeSnapshot"), "id"));
        if (liveDefinition == null || !bool(liveDefinition, "enabled", false) || liveRoute == null || !bool(liveRoute, "enabled", false)) throw new ApiException(409, "副 Agent 定义或路由已停用");
        if (!trialId.isBlank()) {
            Map<String, Object> snapshot = map(definition, "routeSnapshot");
            if (num(liveDefinition, "version", -1) != num(definition, "version", -2)
                    || !"API".equals(str(snapshot, "engine")) || num(liveRoute, "version", -1) != num(snapshot, "version", -2)
                    || !BudgetPolicy.matchesLocks(snapshot, map(task, "locks"))) {
                throw new ApiException(409, "副 Agent 固定定义或路由已变化或不满足根锁定");
            }
        }
        if (!(input.get("scope") instanceof List<?>)) throw new ApiException(400, "委派需要明确文件范围清单");
        if (input.containsKey("dependsOn") && (!(input.get("dependsOn") instanceof List<?> values) || values.stream().anyMatch(value -> !(value instanceof String dependency) || dependency.isBlank() || dependency.length() > 100))) throw new ApiException(400, "依赖需要副任务身份清单");
        if (input.containsKey("maxCalls") && (!(input.get("maxCalls") instanceof Number number) || number.doubleValue() != number.intValue())) throw new ApiException(400, "副任务调用上限必须为整数");
        Map<String, Object> permissions = AgentPermissions.narrow(map(parent, "permissions"), definition, input);
        if (!trialId.isBlank()) {
            List<String> narrowedCapabilities = strings(permissions.get("capabilities")).stream()
                .filter(capability -> !Set.of("delegate", "mcp").contains(capability))
                .toList();
            permissions.put("capabilities", narrowedCapabilities);
        }
        if (strings(permissions.get("capabilities")).isEmpty()) throw new ApiException(403, "副 Agent 没有可用的实际能力交集");
        List<String> dependencies = strings(input.get("dependsOn")).stream().distinct().toList();
        if (dependencies.size() > 12) throw new ApiException(400, "依赖最多 12 项");
        for (String dependency : dependencies) {
            Map<String, Object> sibling = subtask(taskId, dependency);
            if (!parentRunId.equals(str(sibling, "parentRunId"))) throw new ApiException(409, "等待依赖必须为同一父运行中已创建的副任务，避免父子等待环");
        }
        int maxCalls = num(input, "maxCalls", num(definition, "maxCalls", 8));
        if (maxCalls < 1 || maxCalls > num(definition, "maxCalls", 8)) throw new ApiException(400, "副任务调用上限不得增加定义的限制");
        String subtaskId = id(), runId = id(), state = dependencies.isEmpty() ? "WAITING_RESOURCE" : "WAITING_DEPENDENCY";
        Map<String, Object> route = map(definition, "routeSnapshot");
        Map<String, Object> child = obj("id", subtaskId, "taskId", taskId, "rootTaskId", taskId, "teamId", parent.get("teamId"), "projectId", task.get("projectId"), "sessionId", task.get("sessionId"),
            "parentRunId", parentRunId, "parentSubtaskId", parent.getOrDefault("subtaskId", ""), "agentRunId", runId, "requestId", requestId, "toolCallId", toolCallId,
            "title", required(input, "title", 180), "goal", required(input, "goal", 12000), "definitionId", definition.get("id"), "definitionVersion", definition.get("version"), "role", definition.get("role"),
            "permissions", permissions, "depth", depth, "dependsOn", dependencies, "state", state, "createdAt", now(), "maxCalls", maxCalls, "request", input,
            "routeId", route.get("id"), "routeVersion", route.getOrDefault("version", 1), "engine", route.get("engine"), "model", route.get("model"), "integrationState", "NOT_ADOPTED");
        if (!trialId.isBlank()) child.put("delegationArgumentsDigest", delegationArgumentsDigest);
        Map<String, Object> run = obj("id", runId, "schemaVersion", 1, "taskId", taskId, "rootTaskId", taskId, "subtaskId", subtaskId, "teamId", parent.get("teamId"), "parentRunId", parentRunId,
            "projectId", task.get("projectId"), "sessionId", task.get("sessionId"), "stage", "subagent-" + subtaskId, "kind", "SUBAGENT", "title", child.get("title"), "role", definition.get("role"),
            "attempt", 1, "depth", depth, "state", state, "createdAt", now(), "permissions", permissions, "readOnly", !AgentPermissions.has(permissions, "write"), "scope", AgentPermissions.layers(permissions, "write"),
            "routeId", route.get("id"), "routeVersion", route.getOrDefault("version", 1), "routeName", route.get("name"), "engine", "API", "model", route.get("model"), "provider", route.get("provider"),
            "definitionId", definition.get("id"), "definitionVersion", definition.get("version"), "reserved", false, "calls", 0, "callUnit", "API_REQUEST", "usage", obj("cost", "UNKNOWN"));
        fixSharedModelCapacity(run, route);
        copyTaskExecutionSource(child, parent); copyTaskExecutionSource(run, parent);
        policy.put("spawned", num(policy, "spawned", 0) + 1); task.put("updatedAt", now());
        transaction(() -> { write("task", task); write("subtask", child); write("agentRun", run); appendEvent(taskId, "SUBAGENT_CREATED", str(child, "title") + " · " + subtaskId + "，继承根预算和权限交集"); });
        return child;
    }

    /**
     * 工具列表仅引用当前父运行的直接副任务，按根任务和父运行索引读取。
     */
    synchronized List<Map<String, Object>> directSubtasks(String taskId, String parentRunId) {
        String sql = "SELECT body FROM entities WHERE kind='subtask' AND json_extract(body,'$.taskId')=? AND json_extract(body,'$.parentRunId')=? ORDER BY rowid";
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, taskId);
            query.setString(2, parentRunId);
            try (var rows = query.executeQuery()) {
                List<Map<String, Object>> children = new ArrayList<>();
                while (rows.next()) children.add(decode(rows.getString(1)));
                return children;
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    public synchronized Map<String, Object> subtask(String taskId, String subtaskId) {
        Map<String, Object> child = get("subtask", subtaskId);
        if (!taskId.equals(str(child, "taskId"))) throw new ApiException(404, "副任务不属于此根任务");
        return child;
    }

    public synchronized Map<String, Object> updateSubtask(String taskId, String subtaskId, Map<String, Object> facts) {
        Map<String, Object> child = subtask(taskId, subtaskId), run = get("agentRun", str(child, "agentRunId"));
        if (child.containsKey("endedAt") || !Set.of("WAITING_RESOURCE", "WAITING_TOOL", "WAITING_CHILDREN", "WAITING_DEPENDENCY", "RUNNING").contains(str(run, "state"))) throw new ApiException(409, "副任务结束后的执行事实不可覆盖");
        if (!Set.of("workspace", "baseWorkspace", "inputVersion", "error").containsAll(facts.keySet())) throw new ApiException(400, "副任务状态来自实际运行，采纳事实来自操作回执");
        child.putAll(facts);
        for (String key : List.of("workspace", "inputVersion")) if (facts.containsKey(key)) run.put(key, facts.get(key));
        child.put("updatedAt", now());
        transaction(() -> { write("subtask", child); write("agentRun", run); });
        return child;
    }

    public synchronized void finishSubtask(String taskId, String subtaskId, String state, String reason) {
        Map<String, Object> child = subtask(taskId, subtaskId), run = get("agentRun", str(child, "agentRunId"));
        if (child.containsKey("endedAt")) throw new ApiException(409, "副任务终态不可覆盖");
        if (!Set.of("SUCCEEDED", "FAILED", "UNKNOWN", "CANCELLED", "PAUSED", "WAITING_INPUT", "BUDGET_EXHAUSTED").contains(state) || !state.equals(str(run, "state"))) throw new ApiException(409, "副任务必须使用实际 AgentRun 的结束事实");
        child.putAll(obj("state", state, "reason", reason, "endedAt", now(), "evidenceId", run.getOrDefault("evidenceId", ""), "resultVersion", run.getOrDefault("resultVersion", "")));
        transaction(() -> { write("subtask", child); appendEvent(taskId, "SUBAGENT_FINISHED", str(child, "title") + "：" + state); });
    }

    /**
     * 保存父模型等待直接副任务的完成回执，同一工具调用重复记录保持幂等。
     */
    public synchronized Map<String, Object> recordSubtaskWait(String taskId, String parentRunId, String subtaskId, String requestId, String toolCallId) {
        teamRequest(taskId, parentRunId, requestId);
        if (toolCallId.isBlank() || toolCallId.length() > 200) {
            throw new ApiException(400, "工具调用身份无效");
        }
        Map<String, Object> child = subtask(taskId, subtaskId);
        if (!parentRunId.equals(str(child, "parentRunId")) || !child.containsKey("endedAt")) {
            throw new ApiException(409, "只能登记已结束直接副任务的等待回执");
        }
        List<Map<String, Object>> receipts = new ArrayList<>(objects(child.get("waitReceipts")));
        for (Map<String, Object> existing : receipts) {
            if (requestId.equals(str(existing, "requestId")) && toolCallId.equals(str(existing, "toolCallId"))) {
                return existing;
            }
        }
        Map<String, Object> receipt = obj("requestId", requestId, "toolCallId", toolCallId,
            "agentState", child.get("state"), "resultVersion", child.getOrDefault("resultVersion", ""),
            "evidenceId", child.getOrDefault("evidenceId", ""), "createdAt", now());
        receipts.add(receipt);
        child.put("waitReceipts", receipts);
        transaction(() -> write("subtask", child));
        return receipt;
    }

    public synchronized Map<String, Object> team(String taskId) {
        Map<String, Object> task = get("task", taskId);
        if (str(task, "teamId").isBlank()) return obj("team", null, "agents", List.of(), "runs", List.of());
        Map<String, Object> team = get("team", str(task, "teamId")); team.put("taskState", task.get("state"));
        List<Map<String, Object>> agents = list("subtask").stream().filter(child -> taskId.equals(str(child, "taskId"))).map(child -> {
            Map<String, Object> visible = new java.util.LinkedHashMap<>(child); visible.remove("request"); visible.remove("baseWorkspace");
            if (!child.containsKey("endedAt")) visible.put("state", get("agentRun", str(child, "agentRunId")).get("state"));
            return visible;
        }).toList();
        return obj("team", team, "agents", agents, "runs", list("agentRun").stream().filter(run -> taskId.equals(str(run, "taskId"))).toList(),
            "limits", obj("maxActive", map(task, "collaboration").get("maxActive"), "maxDepth", map(task, "collaboration").get("maxDepth"), "maxTotal", map(task, "collaboration").get("maxTotal"), "spawned", map(task, "collaboration").get("spawned")));
    }

    public synchronized Map<String, Object> beginTeamOperation(String taskId, String runId, String requestId, String toolCallId, String kind, String target, Map<String, Object> facts) {
        Map<String, Object> run = teamRequest(taskId, runId, requestId);
        if (toolCallId.isBlank() || toolCallId.length() > 200) throw new ApiException(400, "工具调用身份无效");
        for (Map<String, Object> old : list("teamOperation")) if (runId.equals(str(old, "agentRunId")) && requestId.equals(str(old, "requestId")) && toolCallId.equals(str(old, "toolCallId"))) {
            if (!kind.equals(str(old, "kind")) || !target.equals(str(old, "target")) || !facts.equals(map(old, "facts"))) throw new ApiException(409, "团队操作身份不能复用或改变参数");
            return old;
        }
        if (list("teamOperation").stream().anyMatch(old -> taskId.equals(str(old, "taskId")) && "UNKNOWN".equals(str(old, "state")))) throw new ApiException(409, "未确认团队操作不能通过新编号重放");
        Map<String, Object> operation = obj("id", id(), "taskId", taskId, "teamId", run.get("teamId"), "agentRunId", runId, "requestId", requestId, "toolCallId", toolCallId, "kind", kind, "target", target, "state", "PREPARED", "createdAt", now(), "facts", facts);
        copyTaskExecutionSource(operation, run);
        transaction(() -> write("teamOperation", operation)); return operation;
    }

    public synchronized void finishTeamOperation(String operationId, String state, Map<String, Object> facts) {
        finishTeamOperation(operationId, state, facts, null);
    }

    synchronized void finishWorkerTeamOperation(String operationId, String state, Map<String, Object> facts, Map<String, Object> lease) {
        finishTeamOperation(operationId, state, facts, lease);
    }

    private void finishTeamOperation(String operationId, String state, Map<String, Object> facts, Map<String, Object> lease) {
        Map<String, Object> operation = get("teamOperation", operationId);
        requireLeaseReceipt(operation, state, lease);
        if (!Set.of("PREPARED", "DISPATCHED").contains(str(operation, "state"))) throw new ApiException(409, "团队操作终态不可覆盖");
        if (!Set.of("DISPATCHED", "ACKNOWLEDGED", "REJECTED", "UNKNOWN", "CANCELLED").contains(state)
                || (state.equals("DISPATCHED") && !"PREPARED".equals(str(operation, "state")))
                || (state.equals("ACKNOWLEDGED") && !"DISPATCHED".equals(str(operation, "state")))) throw new ApiException(409, "团队操作必须遵守准备、派发和回执顺序");
        Map<String, Object> child = null;
        if ("ACKNOWLEDGED".equals(state) && "ADOPT_SUBAGENT".equals(str(operation, "kind"))) {
            child = subtask(str(operation, "taskId"), str(operation, "target"));
            if (!"SUCCEEDED".equals(str(child, "state")) || !AgentPermissions.has(map(child, "permissions"), "write") || !str(operation, "agentRunId").equals(str(child, "parentRunId"))
                    || !str(map(operation, "facts"), "resultVersion").equals(str(child, "resultVersion")) || str(facts, "resultVersion").isBlank()) throw new ApiException(409, "采纳回执必须对应成功直接副任务的原成果");
            List<Map<String, Object>> integrations = new ArrayList<>(objects(child.get("integrations")));
            integrations.add(obj("operationId", operationId, "agentRunId", operation.get("agentRunId"), "resultVersion", facts.get("resultVersion"), "createdAt", now()));
            child.putAll(obj("integrationState", "ADOPTED", "integrationVersion", facts.get("resultVersion"), "integrations", integrations));
        }
        operation.put("state", state); operation.put("observation", facts); operation.put("updatedAt", now());
        Map<String, Object> adopted = child;
        transaction(() -> { write("teamOperation", operation); if (lease != null) write("workerLease", lease); if (adopted != null) write("subtask", adopted); appendEvent(str(operation, "taskId"), "TEAM_OPERATION", str(operation, "kind") + "：" + state); });
    }

    /**
     * 发件身份由认证用户或真实模型回执派生；重复编号不能改变收件人和正文。
     */
    public synchronized Map<String, Object> teamMessage(String taskId, String sender, String recipient, String key, String content, String requestId, String toolCallId) {
        Map<String, Object> task = get("task", taskId), team = get("team", str(task, "teamId"));
        if (!sender.equals("USER")) {
            Map<String, Object> senderRun = teamRequest(taskId, sender, requestId);
            if (!str(senderRun, "agentDefinitionTrialId").isBlank()) {
                throw new ApiException(403, "职责候选试运行不发送共享团队消息");
            }
            if (!AgentPermissions.has(map(senderRun, "permissions"), "delegate")) {
                throw new ApiException(403, "发送团队消息需要委派权限");
            }
            if (toolCallId.isBlank() || toolCallId.length() > 200) throw new ApiException(400, "团队消息缺少原工具调用身份");
        }
        if (!recipient.isBlank()) {
            Map<String, Object> target = get("agentRun", recipient);
            if (!str(team, "id").equals(str(target, "teamId"))) throw new ApiException(404, "收件人不属于此团队");
            if (!str(target, "agentDefinitionTrialId").isBlank()) {
                throw new ApiException(403, "职责候选试运行不接收共享团队消息");
            }
        }
        if (key.isBlank() || key.length() > 200 || content.isBlank() || content.length() > 6000) throw new ApiException(400, "团队消息编号或正文无效");
        for (Map<String, Object> old : list("teamMessage")) if (str(team, "id").equals(str(old, "teamId")) && sender.equals(str(old, "sender")) && key.equals(str(old, "key"))) {
            if (!recipient.equals(str(old, "recipient")) || !content.equals(str(old, "content"))) throw new ApiException(409, "重复消息不能改变内容");
            return old;
        }
        if (num(team, "messageSequence", 0) >= 2000) throw new ApiException(409, "本团队消息达到保留上限");
        int sequence = num(team, "messageSequence", 0) + 1; team.put("messageSequence", sequence);
        Map<String, Object> message = obj("id", id(), "teamId", team.get("id"), "taskId", taskId, "projectId", task.get("projectId"), "sessionId", task.get("sessionId"), "sequence", sequence,
            "sender", sender, "recipient", recipient, "key", key, "content", content, "requestId", requestId, "toolCallId", toolCallId, "createdAt", now());
        transaction(() -> { write("team", team); write("teamMessage", message); appendEvent(taskId, "TEAM_MESSAGE", "团队消息 #" + sequence + " · " + sender); }); return message;
    }

    public synchronized Map<String, Object> teamMessages(String taskId, long after, long before, int requestedLimit, String reader) {
        Map<String, Object> task = get("task", taskId);
        if (!reader.isBlank() && !str(task, "teamId").equals(str(get("agentRun", reader), "teamId"))) throw new ApiException(404, "读者不属于此团队");
        if (after < 0 || before < 0 || (after > 0 && before > 0)) throw new ApiException(400, "消息游标无效");
        int limit = Math.max(1, Math.min(100, requestedLimit));
        List<Map<String, Object>> messages = list("teamMessage").stream().filter(message -> str(task, "teamId").equals(str(message, "teamId")))
            .filter(message -> reader.isBlank() || str(message, "recipient").isBlank() || reader.equals(str(message, "recipient")) || reader.equals(str(message, "sender")))
            .filter(message -> (after == 0 || num(message, "sequence", 0) > after) && (before == 0 || num(message, "sequence", 0) < before))
            .sorted(java.util.Comparator.comparingInt(message -> (after > 0 ? 1 : -1) * num(message, "sequence", 0))).limit(limit + 1L).toList();
        boolean more = messages.size() > limit; if (more) messages = messages.subList(0, limit);
        return obj("messages", messages, "cursor", messages.isEmpty() ? (after > 0 ? after : before) : messages.getLast().get("sequence"), "hasMore", more);
    }

    /**
     * 成员收件箱从序号零正向读取，避免第一轮静默跳过较早的待收消息。
     */
    public synchronized List<Map<String, Object>> teamInbox(String taskId, long after, String reader) {
        Map<String, Object> task = get("task", taskId), run = get("agentRun", reader);
        if (after < 0 || !str(task, "teamId").equals(str(run, "teamId")) || str(run, "teamId").isBlank()) throw new ApiException(404, "收件箱不属于此团队");
        if (Set.of("PROPOSAL", "REVIEW").contains(str(run, "kind")) || !str(run, "agentDefinitionTrialId").isBlank()) return List.of();
        boolean userMessagesOnly = CollaborationPolicy.isolatedRoundtableCritique(task, run);
        return list("teamMessage").stream().filter(message -> str(task, "teamId").equals(str(message, "teamId")) && num(message, "sequence", 0) > after)
            .filter(message -> !userMessagesOnly || "USER".equals(str(message, "sender")))
            .filter(message -> workflowMessageVisible(run, message))
            .filter(message -> str(message, "recipient").isBlank() || reader.equals(str(message, "recipient")) || reader.equals(str(message, "sender")))
            .sorted(java.util.Comparator.comparingInt(message -> num(message, "sequence", 0))).limit(40).toList();
    }

    private boolean workflowMessageVisible(Map<String, Object> reader, Map<String, Object> message) {
        if (str(reader, "workflowRunId").isBlank() || "USER".equals(str(message, "sender"))) return true;
        Map<String, Object> sender = find("agentRun", str(message, "sender"));
        return sender != null && str(reader, "workflowRunId").equals(str(sender, "workflowRunId"))
            && (str(reader, "workflowNodeId").equals(str(sender, "workflowNodeId")) || strings(reader.get("workflowAncestorNodeIds")).contains(str(sender, "workflowNodeId")));
    }

    private void workflowAgentState(Map<String, Object> run) throws Exception {
        if (str(run, "workflowNodeAttemptId").isBlank() || !str(run, "subtaskId").isBlank()) return;
        Map<String, Object> attempt = get("workflowNodeAttempt", str(run, "workflowNodeAttemptId"));
        if (!str(run, "id").equals(str(attempt, "agentRunId")) || attempt.containsKey("endedAt")) throw new ApiException(409, "流程节点状态缺少原尝试归属");
        Map<String, Object> workflow = get("workflowRun", str(attempt, "workflowRunId"));
        if (!str(workflow, "id").equals(str(get("task", str(attempt, "taskId")), "workflowRunId"))) throw new ApiException(409, "旧节点状态不能进入新流程");
        attempt.put("state", run.get("state")); map(map(workflow, "nodes"), str(attempt, "nodeId")).put("state", run.get("state"));
        write("workflowNodeAttempt", attempt); write("workflowRun", workflow);
    }

    public synchronized void markOperation(String operationId, String state, Map<String, Object> details) {
        markOperation(operationId, state, details, null);
    }

    synchronized void markWorkerOperation(String operationId, String state, Map<String, Object> details, Map<String, Object> lease) {
        markOperation(operationId, state, details, lease);
    }

    private void markOperation(String operationId, String state, Map<String, Object> details, Map<String, Object> lease) {
        Map<String, Object> operation = get("operation", operationId);
        requireLeaseReceipt(operation, state, lease);
        Map<String, Object> recoveryLease = lease;
        if (lease == null && !str(operation, "workerLeaseId").isBlank()) {
            recoveryLease = get("workerLease", str(operation, "workerLeaseId"));
            if ("UNKNOWN".equals(state) && "ACTIVE".equals(str(recoveryLease, "state"))) recoveryLease.putAll(obj("state", "UNKNOWN", "stopState", "UNKNOWN", "endedAt", now()));
            if ("RECONCILED".equals(state) && "UNKNOWN".equals(str(recoveryLease, "state"))) recoveryLease.putAll(obj("state", "RECONCILED", "stopState", "USER_CONFIRMED", "reconciliation", details));
        }
        operation.put("state", state); operation.put("updatedAt", now());
        operation.putAll(details);
        Map<String, Object> persistedLease = recoveryLease;
        Map<String, Object> writeGrant = obj();
        if (!map(details, "workspaceWriteGrant").isEmpty()) {
            if (!"ACKNOWLEDGED".equals(state)) throw new ApiException(403, "现场写入锁需要原操作的完整成功回执");
            writeGrant = new WorkspaceWriteLedger(this).granted(operation, details);
        }
        Map<String, Object> persistedGrant = writeGrant;
        transaction(() -> { write("operation", operation); if (persistedLease != null) write("workerLease", persistedLease); if (!persistedGrant.isEmpty()) write("workspaceWriteLease", persistedGrant); });
    }

    private void requireLeaseReceipt(Map<String, Object> operation, String state, Map<String, Object> lease) {
        if (str(operation, "workerLeaseId").isBlank()) return;
        if (lease == null && !Set.of("UNKNOWN", "RECONCILED").contains(state)) throw new ApiException(403, "操作回执必须由原 Worker 租约确认");
        if (lease != null && (!str(operation, "workerLeaseId").equals(str(lease, "id")) || !str(operation, "id").equals(str(lease, "operationId"))
                || !str(operation, "workerId").equals(str(lease, "workerId")) || num(operation, "workerEpoch", -1) != num(lease, "epoch", -2))) throw new ApiException(403, "操作与 Worker 回执归属不匹配");
        if (!Set.of("PREPARED", "DISPATCHED").contains(str(operation, "state")) && !("UNKNOWN".equals(str(operation, "state")) && Set.of("UNKNOWN", "RECONCILED").contains(state))) throw new ApiException(409, "已结束的 Worker 操作事实不可覆盖");
    }

    /**
     * 证据只允许追加，结果和任务状态在同一事务中保存。
     */
    public synchronized void recordEvidence(String taskId, String operationId, Map<String, Object> evidence) {
        recordEvidence(taskId, operationId, evidence, null);
    }

    synchronized void recordWorkerEvidence(String taskId, String operationId, Map<String, Object> evidence, Map<String, Object> lease) {
        recordEvidence(taskId, operationId, evidence, lease);
    }

    private void recordEvidence(String taskId, String operationId, Map<String, Object> evidence, Map<String, Object> lease) {
        if (lease == null && !str(get("operation", operationId), "workerLeaseId").isBlank()) throw new ApiException(403, "证据必须来自该次 Worker 执行租约");
        Map<String, Object> task = get("task", taskId);
        List<Map<String, Object>> evidenceList = new ArrayList<>(objects(task.get("evidence")));
        evidenceList.add(evidence); task.put("evidence", evidenceList);
        if (operationId.equals(str(task, "activeOperation"))) task.remove("activeOperation"); task.put("updatedAt", now());
        Map<String, Object> operation = get("operation", operationId);
        copyTaskExecutionSource(evidence, operation);
        requireLeaseReceipt(operation, "UNKNOWN".equals(str(evidence, "status")) ? "UNKNOWN" : "ACKNOWLEDGED", lease);
        operation.put("state", "UNKNOWN".equals(str(evidence, "status")) ? "UNKNOWN" : "ACKNOWLEDGED");
        operation.put("evidenceId", evidence.get("id")); operation.put("updatedAt", now());
        Map<String, Object> run = str(operation, "agentRunId").isBlank() ? null : get("agentRun", str(operation, "agentRunId"));
        if (run != null) {
            evidence.put("agentRunId", run.get("id")); run.put("evidenceId", evidence.get("id"));
            for (String key : List.of("taskExecutionId", "dispatchActionId", "teamId", "subtaskId", "parentRunId", "definitionId", "definitionVersion", "depth")) if (run.containsKey(key)) evidence.put(key, run.get(key));
            if (lease != null) for (String key : List.of("workerLeaseId", "workerId", "executionNodeId", "repositoryBindingId", "bindingVersion", "workerEpoch")) run.put(key, evidence.get(key));
            run.put("resultVersion", evidence.getOrDefault("resultVersion", evidence.get("version"))); run.put("usage", evidence.getOrDefault("usage", obj("cost", "UNKNOWN")));
        }
        transaction(() -> {
            if (find("evidence", str(evidence, "id")) != null) { throw new IllegalStateException("证据不可覆盖"); }
            write("evidence", evidence); write("task", task); write("operation", operation);
            if (lease != null) write("workerLease", lease);
            if (run != null) write("agentRun", run);
            appendEvent(taskId, "EVIDENCE", str(evidence, "stage") + "：" + str(evidence, "status"));
        });
    }

    public synchronized void event(String taskId, String type, String message) {
        transaction(() -> appendEvent(taskId, type, message));
    }

    /**
     * 登记后代只需要本会话的条数。会话索引包含已退出和未核验的原始记录。
     */
    synchronized int processObservationCount(String sessionId) {
        try (var query = connection.prepareStatement("SELECT count(*) FROM entities WHERE kind='processObservation' AND json_extract(body,'$.sessionId')=?")) {
            query.setString(1, sessionId);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalStateException("无法核对原会话的进程观察数量");
                return rows.getInt(1);
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 同一编号可能对应多次进程启动，调用方须继续核对出生证据。
     */
    synchronized List<Map<String, Object>> processObservationsForPid(String sessionId, long pid) {
        try (var query = connection.prepareStatement("""
                SELECT body FROM entities WHERE kind='processObservation' AND json_extract(body,'$.sessionId')=?
                AND json_extract(body,'$.pid')=? ORDER BY rowid DESC
                """)) {
            query.setString(1, sessionId);
            query.setLong(2, pid);
            try (var rows = query.executeQuery()) {
                List<Map<String, Object>> records = new ArrayList<>();
                while (rows.next()) records.add(decode(rows.getString(1)));
                return records;
            }
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 按原会话查询完整进程清单；显示截断不能减少停止门禁检查的记录。
     */
    synchronized List<Map<String, Object>> processObservations(String sessionId) {
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind='processObservation' AND json_extract(body,'$.sessionId')=? ORDER BY rowid DESC")) {
            query.setString(1, sessionId);
            try (var rows = query.executeQuery()) { List<Map<String, Object>> result = new ArrayList<>(); while (rows.next()) result.add(decode(rows.getString(1))); return result; }
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 心跳和根停止查询走租约索引，不扫描全部历史执行。
     */
    synchronized List<Map<String, Object>> workerLeases(String workerId, String taskId, String state) {
        String owner = workerId.isBlank() ? "json_extract(body,'$.taskId')=?" : "json_extract(body,'$.workerId')=?";
        boolean scopedTask = !workerId.isBlank() && !taskId.isBlank();
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind='workerLease' AND " + owner + (scopedTask ? " AND json_extract(body,'$.taskId')=?" : "") + (state.isBlank() ? "" : " AND json_extract(body,'$.state')=?") + " ORDER BY rowid DESC")) {
            int index = 1; query.setString(index++, workerId.isBlank() ? taskId : workerId); if (scopedTask) query.setString(index++, taskId); if (!state.isBlank()) query.setString(index, state);
            try (var rows = query.executeQuery()) { List<Map<String, Object>> leases = new ArrayList<>(); while (rows.next()) leases.add(decode(rows.getString(1))); return leases; }
        } catch (Exception exception) { throw failure(exception); }
    }

    synchronized Map<String, Object> workerLeaseForOperation(String kind, String operationId) {
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind='workerLease' AND json_extract(body,'$.operationKind')=? AND json_extract(body,'$.operationId')=?")) {
            query.setString(1, kind); query.setString(2, operationId); try (var rows = query.executeQuery()) { return rows.next() ? decode(rows.getString(1)) : null; }
        } catch (Exception exception) { throw failure(exception); }
    }

    /**
     * 同一规范目录的未释放归属通过索引查询，UNKNOWN 核对前仍阻止新根领取。
     */
    synchronized Map<String, Object> protectedWorkspaceWriteLease(String scopeKey) {
        try (var query = connection.prepareStatement("SELECT body FROM entities WHERE kind='workspaceWriteLease' AND json_extract(body,'$.scopeKey')=? AND json_extract(body,'$.protectionReleased')=0 LIMIT 1")) {
            query.setString(1, scopeKey); try (var rows = query.executeQuery()) { return rows.next() ? decode(rows.getString(1)) : null; }
        } catch (Exception exception) { throw failure(exception); }
    }

    synchronized Map<String, Object> workerLeasePage(String taskId, long before, int requestedLimit, String state) {
        get("task", taskId);
        if (before < 0 || (!state.isBlank() && !Set.of("ACTIVE", "RELEASED", "UNKNOWN", "RECONCILED").contains(state))) throw new ApiException(400, "Worker 租约游标或状态无效");
        int limit = Math.max(1, Math.min(100, requestedLimit));
        try (var query = connection.prepareStatement("SELECT rowid,body FROM entities WHERE kind='workerLease' AND json_extract(body,'$.taskId')=?"
                + (before > 0 ? " AND rowid<?" : "") + (state.isBlank() ? "" : " AND json_extract(body,'$.state')=?") + " ORDER BY rowid DESC LIMIT ?")) {
            int index = 1; query.setString(index++, taskId); if (before > 0) query.setLong(index++, before); if (!state.isBlank()) query.setString(index++, state); query.setInt(index, limit + 1);
            List<Map<String, Object>> leases = new ArrayList<>(); long cursor = before; boolean more = false;
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    if (leases.size() == limit) { more = true; break; }
                    cursor = rows.getLong(1); Map<String, Object> lease = WorkerLedger.publicLease(decode(rows.getString(2))); lease.put("sequence", cursor);
                    Map<String, Object> operation = get(str(lease, "operationKind"), str(lease, "operationId"));
                    lease.put("kind", operation.get("kind")); lease.put("operationState", operation.get("state")); lease.put("evidenceId", operation.getOrDefault("evidenceId", "")); leases.add(lease);
                }
            }
            return obj("leases", leases, "cursor", cursor, "hasMore", more);
        } catch (Exception exception) { throw failure(exception); }
    }

    public synchronized Map<String, Object> events(String taskId, long after, int requestedLimit) {
        int limit = Math.max(1, Math.min(200, requestedLimit));
        boolean all = taskId == null;
        String sql = "SELECT id,task_id,type,message,created_at FROM events WHERE id>?" + (all ? "" : " AND task_id=?") + " ORDER BY id LIMIT ?";
        try (var query = connection.prepareStatement(sql)) {
            query.setLong(1, Math.max(0, after));
            if (!all) { query.setString(2, taskId); }
            query.setInt(all ? 2 : 3, limit + 1);
            List<Map<String, Object>> result = new ArrayList<>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    result.add(obj("id", rows.getLong(1), "taskId", rows.getString(2), "type", rows.getString(3), "message", rows.getString(4), "createdAt", rows.getString(5)));
                }
            }
            boolean hasMore = result.size() > limit;
            if (hasMore) { result.removeLast(); }
            long cursor = result.isEmpty() ? after : ((Number) result.getLast().get("id")).longValue();
            return obj("events", result, "cursor", cursor, "hasMore", hasMore);
        } catch (Exception exception) { throw failure(exception); }
    }

    public synchronized long latestEvent() {
        try (var statement = connection.createStatement(); var result = statement.executeQuery("SELECT COALESCE(MAX(id),0) FROM events")) {
            return result.next() ? result.getLong(1) : 0;
        } catch (Exception exception) { throw failure(exception); }
    }

    public synchronized Path backup() {
        Path target = directory.resolve("backup-" + System.currentTimeMillis() + ".sqlite");
        try (var statement = connection.prepareStatement("VACUUM INTO ?")) {
            statement.setString(1, target.toString()); statement.execute(); return target;
        } catch (Exception exception) { throw failure(exception); }
    }

    private Map<String, Object> decode(String text) throws Exception { return mapper.readValue(text, new TypeReference<>() { }); }

    private static boolean positiveInt(Object value) {
        return value instanceof Number number && Double.isFinite(number.doubleValue())
            && number.doubleValue() == number.intValue() && number.intValue() > 0;
    }

    /**
     * 根尝试来源从原任务或父运行传递；历史记录没有来源时不推测补造。
     */
    static void copyTaskExecutionSource(Map<String, Object> target, Map<String, Object> source) {
        for (String key : List.of("taskExecutionId", "dispatchActionId", "workspaceWriteLeaseId", "workflowRunId", "workflowNodeId", "workflowNodeAttemptId", "workflowAncestorNodeIds", "agentDefinitionTrialId", "candidateId", "candidateDigest", "expectedBaseVersion")) if (!str(source, key).isBlank()) target.put(key, source.get(key));
    }

    /**
     * 实际操作只能属于本次核心已领取的原根尝试，历史无来源记录继续使用原门禁。
     */
    synchronized void requireActiveTaskExecution(Map<String, Object> task, Map<String, Object> source) {
        if (str(task, "taskExecutionId").isBlank()) return;
        if (!str(task, "taskExecutionId").equals(str(source, "taskExecutionId")) || !str(task, "dispatchActionId").equals(str(source, "dispatchActionId"))) throw new ApiException(409, "操作缺少当前根执行来源");
        if (!str(task, "workspaceWriteLeaseId").isBlank() && !str(task, "workspaceWriteLeaseId").equals(str(source, "workspaceWriteLeaseId"))) throw new ApiException(409, "操作缺少原根现场写入归属");
        Map<String, Object> execution = get("taskExecution", str(source, "taskExecutionId")), action = get("dispatchAction", str(source, "dispatchActionId"));
        if (!"RUNNING".equals(str(execution, "state")) || !"CLAIMED".equals(str(action, "state")) || num(action, "dispatchCount", 0) != 1
                || !str(task, "id").equals(str(execution, "taskId")) || !str(execution, "id").equals(str(action, "taskExecutionId")) || !str(action, "id").equals(str(execution, "dispatchActionId"))
                || !coreSessionId.equals(str(action, "ownerCoreSessionId")) || !coreSessionId.equals(str(execution, "ownerCoreSessionId"))) throw new ApiException(409, "原根尝试尚未领取、已结束或不属于本次核心");
        if (!map(task, "workspaceSelection").equals(map(execution, "workspaceSelection"))) throw new ApiException(409, "启动选择已变化，旧根尝试不能继续派发");
    }

    private void write(String kind, Map<String, Object> entity) throws Exception {
        try (var statement = connection.prepareStatement("INSERT INTO entities(kind,id,body) VALUES(?,?,?) ON CONFLICT(kind,id) DO UPDATE SET body=excluded.body")) {
            statement.setString(1, kind); statement.setString(2, str(entity, "id")); statement.setString(3, mapper.writeValueAsString(entity)); statement.executeUpdate();
        }
    }

    private void appendEvent(String taskId, String type, String message) throws SQLException {
        try (var statement = connection.prepareStatement("INSERT INTO events(task_id,type,message,created_at) VALUES(?,?,?,?)")) {
            statement.setString(1, taskId); statement.setString(2, type); statement.setString(3, message == null ? "" : message); statement.setString(4, now()); statement.executeUpdate();
        }
    }

    private void transaction(SqlAction action) {
        if (!healthy) { throw new ApiException(503, "持久存储不可用，自动执行已停止"); }
        try {
            connection.setAutoCommit(false); action.run(); connection.commit();
        } catch (Exception exception) {
            try { connection.rollback(); } catch (SQLException ignored) { }
            throw failure(exception);
        } finally {
            try { connection.setAutoCommit(true); } catch (SQLException exception) { healthy = false; }
        }
    }

    private ApiException failure(Exception exception) {
        healthy = false;
        return new ApiException(503, "持久存储失败，已封闭新派发：" + exception.getClass().getSimpleName());
    }

    @PreDestroy
    public synchronized void close() throws Exception {
        healthy = false;
        try { connection.close(); }
        finally {
            try { if (ownershipLock.isValid()) { ownershipLock.release(); } }
            finally { ownershipChannel.close(); }
        }
    }

    @FunctionalInterface
    private interface SqlAction { void run() throws Exception; }
}
