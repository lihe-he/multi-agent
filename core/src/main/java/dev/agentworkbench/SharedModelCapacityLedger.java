package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.jna.Memory;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef.DWORD;
import com.sun.jna.platform.win32.WinNT;
import dev.agentworkbench.ResourceManager.LeaseSnapshot;
import dev.agentworkbench.ResourceManager.ResourceOwner;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;

/**
 * 同机核心共享模型容量；未确认的远端预约不会随连接或核心退出释放。
 */
final class SharedModelCapacityLedger {
    private static final int SCHEMA_VERSION = 1;
    private static final int MODEL_CAPACITY = 2;
    private static final int SERVICE_CAPACITY = 1;
    private static final Set<String> INITIALIZING = ConcurrentHashMap.newKeySet();
    private static final Set<String> STATES = Set.of("PREPARED", "HELD", "UNKNOWN", "RELEASED");
    private static final Set<String> REFERENCE_FIELDS = Set.of("ledgerId", "capacityKey", "dataIdentity", "ownerCoreSessionId");
    private static final Set<String> REMOTE_FIELDS = Set.of("leaseId", "requestId", "owner", "resources", "sequence", "grantedAt");
    private static final Set<String> OWNER_FIELDS = Set.of("ownerId", "taskId", "taskExecutionId", "agentRunId", "operationId");
    private static final Set<String> MARKER_FIELDS = Set.of("schemaVersion", "ledgerId", "databaseIdentity");
    private static final Set<String> RECORD_FIELDS = Set.of("schemaVersion", "version", "ledgerId", "leaseId", "requestId", "dataIdentity", "ownerCoreSessionId",
        "capacityKey", "routeId", "routeVersion", "remoteLease", "state", "createdAt", "updatedAt", "localVersion", "modelRequestId", "bindingDigest");
    private static final List<String> BINDING_FIELDS = List.of("id", "modelRequestId", "taskId", "rootTaskId", "projectId", "taskExecutionId",
        "dispatchActionId", "agentRunId", "routeId", "routeVersion", "engine", "unit", "source", "remoteLease", "localProcessLease", "sharedCapacity");
    private final ObjectMapper mapper;
    private final Path directory;
    private final Path database;
    private final Path marker;
    private final Path initializationMarker;
    private final String directoryFileKey;
    private final String ledgerIdentity;
    private final String databaseFileKey;

    SharedModelCapacityLedger(ObjectMapper mapper, Path ledgerDirectory) {
        this.mapper = Objects.requireNonNull(mapper, "共享账本缺少 JSON 解析器");
        if (ledgerDirectory == null || !ledgerDirectory.isAbsolute()) throw invalid("共享账本目录必须使用绝对路径");
        try {
            Path configured = ledgerDirectory.normalize();
            Files.createDirectories(configured);
            if (Files.isSymbolicLink(configured)) throw invalid("共享账本目录不能是符号链接");
            directory = configured.toRealPath();
            directoryFileKey = physicalDirectoryIdentity(directory);
            database = directory.resolve("model-capacity.sqlite");
            marker = directory.resolve("ledger-id");
            initializationMarker = directory.resolve("initialization.lock");
            Map<String, Object> identity = initialize();
            ledgerIdentity = str(identity, "ledgerId");
            databaseFileKey = str(identity, "databaseIdentity");
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw unavailable(); }
    }

    /**
     * 首次创建身份文件前先取得目录启动锁。身份文件也会被普通事务读取，独立锁文件避免关闭读取通道时释放进程锁。
     */
    private Map<String, Object> initialize() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!INITIALIZING.add(directoryFileKey)) waitForInitialization(deadline);
        try {
            Path guard = directory.resolve("initialization.guard");
            if (Files.exists(guard, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(guard, LinkOption.NOFOLLOW_LINKS)) throw unavailable();
            try (FileChannel channel = FileChannel.open(guard, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 FileLock held = initializationLock(channel, deadline)) {
                if (!directoryFileKey.equals(physicalDirectoryIdentity(directory)) || !Files.isRegularFile(guard, LinkOption.NOFOLLOW_LINKS)) throw unavailable();
                return initializeLedger(deadline);
            }
        } finally {
            INITIALIZING.remove(directoryFileKey);
        }
    }

    private Map<String, Object> initializeLedger(long deadline) throws Exception {
        boolean lockExisted = Files.exists(initializationMarker, LinkOption.NOFOLLOW_LINKS);
        if (lockExisted && !Files.isRegularFile(initializationMarker, LinkOption.NOFOLLOW_LINKS)) throw unavailable();
        if (!lockExisted && (Files.exists(database, LinkOption.NOFOLLOW_LINKS) || Files.exists(marker, LinkOption.NOFOLLOW_LINKS))) throw unavailable();
        // 旧版核心仍使用身份文件的第 4096 字节协调启动。
        try (FileChannel channel = FileChannel.open(initializationMarker, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             FileLock held = initializationLock(channel, deadline)) {
            if (!directoryFileKey.equals(physicalDirectoryIdentity(directory)) || !Files.isRegularFile(initializationMarker, LinkOption.NOFOLLOW_LINKS)) throw unavailable();
            boolean existed = Files.exists(database, LinkOption.NOFOLLOW_LINKS);
            boolean marked = Files.exists(marker, LinkOption.NOFOLLOW_LINKS);
            if (existed != marked) throw unavailable();
            if (!existed && (lockExisted || channel.size() != 0)) throw unavailable();
            if (existed && (!Files.isRegularFile(database, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(database)
                    || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(marker))) throw unavailable();
            if (!existed) Files.createFile(database);
            String physicalIdentity = physicalFileIdentity(database, false);
            Map<String, Object> markerIdentity = existed ? readMarker() : obj("schemaVersion", SCHEMA_VERSION, "ledgerId", UUID.randomUUID().toString(), "databaseIdentity", physicalIdentity);
            if (!physicalIdentity.equals(str(markerIdentity, "databaseIdentity"))) throw unavailable();
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=rw"); Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA busy_timeout=5000");
                statement.execute("PRAGMA journal_mode=WAL");
                statement.execute("PRAGMA synchronous=FULL");
                statement.execute("BEGIN IMMEDIATE");
                try {
                    if (!existed) {
                        statement.execute("CREATE TABLE shared_capacity_metadata(id INTEGER PRIMARY KEY CHECK(id=1),schema_version INTEGER NOT NULL,ledger_id TEXT NOT NULL,database_identity TEXT NOT NULL,model_capacity INTEGER NOT NULL,service_capacity INTEGER NOT NULL)");
                        statement.execute("CREATE TABLE shared_model_reservations(lease_id TEXT PRIMARY KEY,request_id TEXT NOT NULL UNIQUE,data_identity TEXT NOT NULL,capacity_key TEXT NOT NULL,state TEXT NOT NULL CHECK(state IN ('PREPARED','HELD','UNKNOWN','RELEASED')),body TEXT NOT NULL)");
                        statement.execute("CREATE INDEX shared_reservations_owner ON shared_model_reservations(data_identity,state)");
                        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO shared_capacity_metadata(id,schema_version,ledger_id,database_identity,model_capacity,service_capacity) VALUES(1,?,?,?,?,?)")) {
                            insert.setInt(1, SCHEMA_VERSION);
                            insert.setString(2, str(markerIdentity, "ledgerId"));
                            insert.setString(3, physicalIdentity);
                            insert.setInt(4, MODEL_CAPACITY);
                            insert.setInt(5, SERVICE_CAPACITY);
                            insert.executeUpdate();
                        }
                    }
                    if (!existed) {
                        ByteBuffer anchor = ByteBuffer.wrap(canonical(markerIdentity).getBytes(StandardCharsets.UTF_8));
                        channel.position(0);
                        while (anchor.hasRemaining()) channel.write(anchor);
                        channel.force(true);
                        Files.writeString(marker, canonical(markerIdentity), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
                    }
                    if (!str(markerIdentity, "ledgerId").equals(readIdentity(connection))) throw unavailable();
                    readRecords(connection);
                    statement.execute("COMMIT");
                    if (!physicalIdentity.equals(physicalFileIdentity(database, false)) || !canonical(markerIdentity).equals(canonical(readMarker()))) throw unavailable();
                    return markerIdentity;
                } catch (Exception exception) {
                    try { statement.execute("ROLLBACK"); } catch (SQLException ignored) { }
                    throw exception;
                }
            }
        }
    }

    private FileLock initializationLock(FileChannel channel, long deadline) throws IOException {
        while (true) {
            try {
                FileLock held = channel.tryLock(4096, 1, false);
                if (held != null) return held;
            } catch (OverlappingFileLockException ignored) { }
            waitForInitialization(deadline);
        }
    }

    private void waitForInitialization(long deadline) {
        if (System.nanoTime() - deadline >= 0) throw unavailable();
        try { Thread.sleep(10); }
        catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw unavailable();
        }
    }

    String ledgerId() { return ledgerIdentity; }

    /**
     * 服务桶跟随真实 API 端点和模型，不采用目录内的路由编号、显示名或凭据。
     */
    static String capacityKey(Map<String, Object> route) {
        if (route == null || !"API".equals(str(route, "engine")) || !(route.get("baseUrl") instanceof String)
                || !(route.get("model") instanceof String) || str(route, "model").isBlank()) throw invalid("共享预约缺少固定 API 端点或模型");
        try {
            String base = str(route, "baseUrl").trim().replaceAll("/+$", "");
            URI endpoint = URI.create(base + (base.endsWith("/chat/completions") ? "" : "/chat/completions")).normalize();
            String scheme = endpoint.getScheme() == null ? "" : endpoint.getScheme().toLowerCase(Locale.ROOT);
            String host = endpoint.getHost() == null ? "" : endpoint.getHost().toLowerCase(Locale.ROOT);
            if (host.isBlank() || endpoint.getRawUserInfo() != null || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                    || !Set.of("http", "https").contains(scheme)
                    || "http".equals(scheme) && !Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(host)) throw invalid("共享预约的 API 端点无效");
            int port = endpoint.getPort();
            if ("https".equals(scheme) && port == 443 || "http".equals(scheme) && port == 80) port = -1;
            String authority = host + (port < 0 ? "" : ":" + port);
            String normalizedEndpoint = scheme + "://" + authority + endpoint.getRawPath();
            String identity = "API_ENDPOINT_MODEL_V1\n" + normalizedEndpoint + "\n" + str(route, "model");
            return "service:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw invalid("共享预约的 API 端点无法规范化"); }
    }

    /**
     * 只有完整容量可用才写入预留；满容量返回空值，不留下部分占用。
     */
    Map<String, Object> tryPrepare(String dataIdentity, String coreSessionId, String capacityKey, LeaseSnapshot remote, String routeId, int routeVersion) {
        requireIdentity(dataIdentity);
        requireIdentity(coreSessionId);
        requireCapacityKey(capacityKey);
        validateSnapshot(remote, routeId);
        if (routeVersion < 1) throw invalid("共享预约缺少固定路由版本");
        return transaction(false, true, connection -> {
            List<Map<String, Object>> records = readRecords(connection);
            Map<String, Object> original = find(records, remote.leaseId());
            if (original != null) {
                requireOriginal(original, dataIdentity, coreSessionId, capacityKey, remote, routeId, routeVersion);
                if (!"PREPARED".equals(str(original, "state"))) throw invalid("原共享预约已经绑定或结束，不能重新申请");
                return reference(original);
            }
            if (records.stream().anyMatch(record -> remote.requestId().equals(str(record, "requestId")))) throw invalid("共享预约的原申请编号重复");
            List<Map<String, Object>> occupied = records.stream().filter(record -> !"RELEASED".equals(str(record, "state"))).toList();
            if (occupied.size() >= MODEL_CAPACITY || occupied.stream().anyMatch(record -> capacityKey.equals(str(record, "capacityKey")))) return null;
            String now = Instant.now().toString();
            Map<String, Object> record = obj("schemaVersion", SCHEMA_VERSION, "version", 1, "ledgerId", ledgerIdentity,
                "leaseId", remote.leaseId(), "requestId", remote.requestId(), "dataIdentity", dataIdentity, "ownerCoreSessionId", coreSessionId,
                "capacityKey", capacityKey, "routeId", routeId, "routeVersion", routeVersion, "remoteLease", serialized(remote),
                "state", "PREPARED", "createdAt", now, "updatedAt", now, "localVersion", 0, "modelRequestId", "", "bindingDigest", "");
            write(connection, record);
            return reference(record);
        });
    }

    /**
     * 本地请求事务提交后绑定原身份，成功返回前不允许发送 HTTP。
     */
    void bind(String dataIdentity, String coreSessionId, Map<String, Object> localRecord) {
        transaction(false, connection -> {
            Map<String, Object> record = requireLocal(connection, dataIdentity, localRecord);
            if (!coreSessionId.equals(str(record, "ownerCoreSessionId")) || !"HELD".equals(str(localRecord, "state"))) throw invalid("共享预约绑定不属于原核心或原持有状态");
            if (!Set.of("PREPARED", "HELD").contains(str(record, "state"))) throw invalid("共享预约已离开绑定边界");
            int version = localVersion(localRecord);
            String projection = projectionDigest(localRecord);
            if (version < number(record, "localVersion") || version == number(record, "localVersion") && record.containsKey("projectionDigest")
                    && !projection.equals(str(record, "projectionDigest"))) throw invalid("共享预约绑定的原本地版本已经变化");
            bindIdentity(record, localRecord);
            record.put("projectionDigest", projection);
            update(record, "HELD", version);
            write(connection, record);
            return null;
        });
    }

    /**
     * 只撤销尚未绑定的原预留，不能以本地作用域结束释放远端请求。
     */
    void abort(String dataIdentity, String coreSessionId, String leaseId, LeaseSnapshot remote) {
        requireIdentity(dataIdentity);
        requireIdentity(coreSessionId);
        requireIdentity(leaseId);
        transaction(false, connection -> {
            Map<String, Object> record = find(readRecords(connection), leaseId);
            if (record == null) return null;
            if (!dataIdentity.equals(str(record, "dataIdentity")) || !coreSessionId.equals(str(record, "ownerCoreSessionId"))
                    || !canonical(serialized(remote)).equals(canonical(map(record, "remoteLease")))) throw invalid("共享预留撤销与原所有者或授予不一致");
            if ("RELEASED".equals(str(record, "state")) && "UNBOUND_ABORTED".equals(str(record, "releaseReason"))) return null;
            if (!"PREPARED".equals(str(record, "state")) || !str(record, "bindingDigest").isEmpty()) throw invalid("已经绑定的共享预约不能撤销");
            update(record, "RELEASED", 0);
            record.put("releaseReason", "UNBOUND_ABORTED");
            write(connection, record);
            return null;
        });
    }

    void project(String dataIdentity, Map<String, Object> localRecord) {
        transaction(false, connection -> {
            Map<String, Object> record = requireLocal(connection, dataIdentity, localRecord);
            projectRecord(record, localRecord, false);
            write(connection, record);
            return null;
        });
    }

    /**
     * 调用方持有原 DATA_DIR 排他锁并已核验全部本地请求；恢复不会接管其他目录。
     */
    void recover(String dataIdentity, String currentCoreSessionId, List<Map<String, Object>> validatedLocalRecords) {
        requireIdentity(dataIdentity);
        requireIdentity(currentCoreSessionId);
        if (validatedLocalRecords == null) throw invalid("共享预约恢复缺少完整本地集合");
        transaction(false, connection -> {
            List<Map<String, Object>> records = readRecords(connection);
            Map<String, Map<String, Object>> locals = new LinkedHashMap<>();
            for (Map<String, Object> local : validatedLocalRecords) {
                if (!local.containsKey("sharedCapacity")) continue;
                if (locals.putIfAbsent(str(local, "id"), local) != null) throw invalid("共享预约恢复的本地编号重复");
                Map<String, Object> record = find(records, str(local, "id"));
                if (record == null) throw invalid("共享账本缺少原本地预约，禁止补造授予");
                checkLocal(record, dataIdentity, local);
            }
            List<Map<String, Object>> changed = new ArrayList<>();
            for (Map<String, Object> record : records) {
                if (!dataIdentity.equals(str(record, "dataIdentity"))) continue;
                Map<String, Object> local = locals.get(str(record, "leaseId"));
                if (local == null) {
                    if ("PREPARED".equals(str(record, "state")) && str(record, "bindingDigest").isEmpty()) {
                        update(record, "RELEASED", 0);
                        record.put("releaseReason", "OWNER_RECOVERY_UNBOUND");
                        changed.add(record);
                    } else if (!"RELEASED".equals(str(record, "state")) || !str(record, "bindingDigest").isEmpty()) {
                        throw invalid("共享账本的原绑定缺少本地请求，禁止清理容量");
                    }
                } else {
                    projectRecord(record, local, true);
                    changed.add(record);
                }
            }
            for (Map<String, Object> record : changed) write(connection, record);
            return null;
        });
    }

    Map<String, Object> diagnostics(int limit) {
        if (limit < 1 || limit > 200) throw new ApiException(400, "共享预约条数应为 1 至 200");
        return transaction(true, connection -> {
            List<Map<String, Object>> occupied = readRecords(connection).stream().filter(record -> !"RELEASED".equals(str(record, "state"))).toList();
            List<Map<String, Object>> items = occupied.stream().limit(limit).map(record -> obj("leaseId", record.get("leaseId"),
                "requestId", record.get("requestId"), "modelRequestId", record.get("modelRequestId"), "capacityKey", record.get("capacityKey"),
                "dataIdentity", record.get("dataIdentity"), "ownerCoreSessionId", record.get("ownerCoreSessionId"), "state", record.get("state"),
                "version", record.get("version"), "localVersion", record.get("localVersion"), "routeId", record.get("routeId"),
                "routeVersion", record.get("routeVersion"), "remoteLease", record.get("remoteLease"), "createdAt", record.get("createdAt"), "updatedAt", record.get("updatedAt"))).toList();
            return obj("protocolVersion", 1, "scope", "SAME_HOST_SHARED_API_CAPACITY", "ledgerId", ledgerIdentity, "capturedAt", Instant.now().toString(),
                "modelCapacity", MODEL_CAPACITY, "serviceCapacity", SERVICE_CAPACITY, "usedModel", occupied.size(),
                "total", occupied.size(), "returned", items.size(), "hasMore", occupied.size() > items.size(), "items", items);
        });
    }

    private void projectRecord(Map<String, Object> record, Map<String, Object> local, boolean recovery) throws Exception {
        String localState = str(local, "state");
        if (!Set.of("HELD", "UNKNOWN", "RELEASED").contains(localState) || !recovery && "HELD".equals(localState)) throw invalid("共享预约投影缺少本地终态");
        int version = localVersion(local);
        int previousVersion = number(record, "localVersion");
        if (version < previousVersion) throw invalid("共享预约的本地版本已经回退");
        String projection = projectionDigest(local);
        if (version == previousVersion && record.containsKey("projectionDigest") && !projection.equals(str(record, "projectionDigest"))) throw invalid("共享预约的同版本本地事实已经变化");
        bindIdentity(record, local);
        String nextState = "RELEASED".equals(localState) ? "RELEASED" : "UNKNOWN";
        if ("RELEASED".equals(str(record, "state")) && !"RELEASED".equals(nextState)) throw invalid("已经释放的共享预约不能恢复持有");
        if ("RELEASED".equals(nextState)) {
            String reason = str(local, "releaseReason");
            if (!Set.of("RESPONSE_RECEIVED", "USER_RECONCILED").contains(reason)
                    || "USER_RECONCILED".equals(reason) && (!Boolean.TRUE.equals(map(local, "reconciliation").get("remoteExecutionChecked"))
                    || str(map(local, "reconciliation"), "note").isBlank())) throw invalid("共享预约释放缺少原请求回执或逐项核对依据");
            record.put("releaseReason", reason);
        }
        record.put("projectionDigest", projection);
        update(record, nextState, version);
    }

    private Map<String, Object> requireLocal(Connection connection, String dataIdentity, Map<String, Object> localRecord) throws Exception {
        Map<String, Object> record = find(readRecords(connection), str(localRecord, "id"));
        if (record == null) throw invalid("共享账本缺少原预约，禁止补造授予");
        checkLocal(record, dataIdentity, localRecord);
        return record;
    }

    private void checkLocal(Map<String, Object> record, String dataIdentity, Map<String, Object> local) throws Exception {
        Map<String, Object> shared = map(local, "sharedCapacity");
        if (!shared.keySet().equals(REFERENCE_FIELDS) || !canonical(reference(record)).equals(canonical(shared))
                || !dataIdentity.equals(str(record, "dataIdentity")) || !str(record, "leaseId").equals(str(local, "id"))
                || !str(record, "routeId").equals(str(local, "routeId")) || number(record, "routeVersion") != localVersionField(local, "routeVersion")
                || !canonical(map(record, "remoteLease")).equals(canonical(map(local, "remoteLease")))
                || !str(record, "ownerCoreSessionId").equals(str(map(local, "source"), "ownerCoreSessionId"))
                || str(local, "modelRequestId").isBlank()) throw invalid("共享预约与原本地绑定、所有者或授予不一致");
        Map<String, Object> owner = map(map(record, "remoteLease"), "owner");
        for (String field : List.of("taskId", "taskExecutionId", "agentRunId")) {
            if (!str(owner, field).equals(str(local, field))) throw invalid("共享预约的原执行主体不一致");
        }
        if (!str(owner, "operationId").isBlank() && !str(owner, "operationId").equals(str(map(local, "source"), "operationId"))) throw invalid("共享预约的原操作不一致");
        if (!str(record, "bindingDigest").isEmpty() && !str(record, "bindingDigest").equals(bindingDigest(local))) throw invalid("共享预约的不可变本地绑定已经变化");
    }

    private void bindIdentity(Map<String, Object> record, Map<String, Object> local) throws Exception {
        String digest = bindingDigest(local);
        if (!str(record, "bindingDigest").isEmpty() && !digest.equals(str(record, "bindingDigest"))) throw invalid("共享预约的原请求绑定不能变化");
        if ("RELEASED".equals(str(record, "state")) && str(record, "bindingDigest").isEmpty()) throw invalid("已撤销的共享预留不能绑定请求");
        record.put("bindingDigest", digest);
        record.put("modelRequestId", local.get("modelRequestId"));
    }

    private String bindingDigest(Map<String, Object> local) throws Exception {
        Map<String, Object> binding = new LinkedHashMap<>();
        for (String field : BINDING_FIELDS) {
            if (!local.containsKey(field)) throw invalid("原本地预约缺少完整绑定字段");
            binding.put(field, local.get(field));
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical(binding).getBytes(StandardCharsets.UTF_8)));
    }

    private String projectionDigest(Map<String, Object> local) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical(obj("state", local.get("state"), "version", local.get("version"),
            "releaseReason", local.getOrDefault("releaseReason", ""), "reconciliation", local.getOrDefault("reconciliation", Map.of()))).getBytes(StandardCharsets.UTF_8)));
    }

    private void requireOriginal(Map<String, Object> record, String dataIdentity, String coreSessionId, String capacityKey,
                                 LeaseSnapshot remote, String routeId, int routeVersion) throws Exception {
        if (!dataIdentity.equals(str(record, "dataIdentity")) || !coreSessionId.equals(str(record, "ownerCoreSessionId"))
                || !capacityKey.equals(str(record, "capacityKey")) || !routeId.equals(str(record, "routeId")) || routeVersion != number(record, "routeVersion")
                || !canonical(serialized(remote)).equals(canonical(map(record, "remoteLease")))) throw invalid("共享预约的原申请身份冲突");
    }

    private Map<String, Object> reference(Map<String, Object> record) {
        return obj("ledgerId", record.get("ledgerId"), "capacityKey", record.get("capacityKey"), "dataIdentity", record.get("dataIdentity"),
            "ownerCoreSessionId", record.get("ownerCoreSessionId"));
    }

    private void update(Map<String, Object> record, String state, int localVersion) {
        if (state.equals(str(record, "state")) && localVersion == number(record, "localVersion")) return;
        int version = number(record, "version");
        if (version == Integer.MAX_VALUE) throw invalid("共享预约版本已达到上限");
        record.put("state", state);
        record.put("version", version + 1);
        record.put("localVersion", localVersion);
        record.put("updatedAt", Instant.now().toString());
    }

    private List<Map<String, Object>> readRecords(Connection connection) throws Exception {
        List<Map<String, Object>> records = new ArrayList<>();
        Set<String> leaseIds = new HashSet<>(), requestIds = new HashSet<>();
        Map<String, Integer> occupied = new LinkedHashMap<>();
        int total = 0;
        try (PreparedStatement query = connection.prepareStatement("SELECT reservation.lease_id,reservation.request_id,reservation.data_identity,reservation.capacity_key,reservation.state,reservation.body FROM shared_model_reservations AS reservation ORDER BY reservation.rowid"); ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                Map<String, Object> record = mapper.readValue(rows.getString(6), new TypeReference<Map<String, Object>>() { });
                if (number(record, "schemaVersion") != SCHEMA_VERSION || number(record, "version") < 1 || number(record, "localVersion") < 0
                        || !ledgerIdentityOrCurrent(connection).equals(str(record, "ledgerId")) || !STATES.contains(str(record, "state"))
                        || !rows.getString(1).equals(str(record, "leaseId")) || !rows.getString(2).equals(str(record, "requestId"))
                        || !rows.getString(3).equals(str(record, "dataIdentity")) || !rows.getString(4).equals(str(record, "capacityKey"))
                        || !rows.getString(5).equals(str(record, "state")) || !leaseIds.add(str(record, "leaseId")) || !requestIds.add(str(record, "requestId"))) throw unavailable();
                validateStoredRecord(record);
                if (!"RELEASED".equals(str(record, "state"))) {
                    total++;
                    occupied.merge(str(record, "capacityKey"), 1, Integer::sum);
                }
                records.add(record);
            }
        } catch (ApiException exception) { throw unavailable(); }
        if (total > MODEL_CAPACITY || occupied.values().stream().anyMatch(count -> count > SERVICE_CAPACITY)) throw unavailable();
        return records;
    }

    private void validateStoredRecord(Map<String, Object> record) throws Exception {
        Set<String> allowed = new HashSet<>(RECORD_FIELDS);
        allowed.addAll(Set.of("projectionDigest", "releaseReason"));
        if (!record.keySet().containsAll(RECORD_FIELDS) || !allowed.containsAll(record.keySet())) throw unavailable();
        for (String field : List.of("ledgerId", "leaseId", "requestId", "dataIdentity", "ownerCoreSessionId", "capacityKey", "routeId", "state",
                "createdAt", "updatedAt", "modelRequestId", "bindingDigest")) {
            if (!(record.get(field) instanceof String)) throw unavailable();
        }
        for (String field : List.of("leaseId", "requestId", "dataIdentity", "ownerCoreSessionId", "routeId")) requireIdentity(str(record, field));
        requireCapacityKey(str(record, "capacityKey"));
        if (number(record, "routeVersion") < 1) throw unavailable();
        Instant.parse(str(record, "createdAt"));
        Instant.parse(str(record, "updatedAt"));
        Map<String, Object> snapshot = map(record, "remoteLease"), owner = map(snapshot, "owner");
        if (!snapshot.keySet().equals(REMOTE_FIELDS) || !owner.keySet().equals(OWNER_FIELDS)) throw unavailable();
        for (String field : REMOTE_FIELDS) {
            if (Set.of("leaseId", "requestId", "grantedAt").contains(field) && !(snapshot.get(field) instanceof String)) throw unavailable();
        }
        for (String field : OWNER_FIELDS) if (!(owner.get(field) instanceof String)) throw unavailable();
        Object rawSequence = snapshot.get("sequence");
        if (!(rawSequence instanceof Number sequence) || sequence.longValue() < 1 || !Double.isFinite(sequence.doubleValue())
                || sequence.doubleValue() != sequence.longValue()) throw unavailable();
        LeaseSnapshot remote = new LeaseSnapshot(str(snapshot, "leaseId"), str(snapshot, "requestId"), new ResourceOwner(str(owner, "ownerId"), str(owner, "taskId"),
            str(owner, "taskExecutionId"), str(owner, "agentRunId"), str(owner, "operationId")),
            Map.of("model", 1, "route:" + str(record, "routeId"), 1), sequence.longValue(), Instant.parse(str(snapshot, "grantedAt")));
        validateSnapshot(remote, str(record, "routeId"));
        if (!str(record, "leaseId").equals(remote.leaseId()) || !str(record, "requestId").equals(remote.requestId())
                || !canonical(snapshot).equals(canonical(serialized(remote)))) throw unavailable();
        String state = str(record, "state"), binding = str(record, "bindingDigest"), modelRequestId = str(record, "modelRequestId");
        boolean bound = !binding.isEmpty();
        if (bound) {
            requireIdentity(modelRequestId);
            if (!binding.matches("[0-9a-f]{64}") || number(record, "localVersion") < 1 || number(record, "version") < 2
                    || !(record.get("projectionDigest") instanceof String) || !str(record, "projectionDigest").matches("[0-9a-f]{64}")
                    || "PREPARED".equals(state)) throw unavailable();
        } else if (!modelRequestId.isEmpty() || number(record, "localVersion") != 0 || record.containsKey("projectionDigest")
                || !Set.of("PREPARED", "RELEASED").contains(state)) {
            throw unavailable();
        }
        if ("PREPARED".equals(state) && number(record, "version") != 1) throw unavailable();
        if ("RELEASED".equals(state)) {
            Set<String> reasons = bound ? Set.of("RESPONSE_RECEIVED", "USER_RECONCILED") : Set.of("UNBOUND_ABORTED", "OWNER_RECOVERY_UNBOUND");
            if (number(record, "version") < 2 || !(record.get("releaseReason") instanceof String) || !reasons.contains(str(record, "releaseReason"))) throw unavailable();
        } else if (record.containsKey("releaseReason")) {
            throw unavailable();
        }
    }

    private String ledgerIdentityOrCurrent(Connection connection) throws Exception {
        return ledgerIdentity == null ? readIdentity(connection) : ledgerIdentity;
    }

    private String readIdentity(Connection connection) throws Exception {
        Map<String, Object> markerIdentity = readMarker();
        String physicalIdentity = physicalFileIdentity(database, false);
        if (!physicalIdentity.equals(str(markerIdentity, "databaseIdentity")) || databaseFileKey != null && !databaseFileKey.equals(physicalIdentity)
                || ledgerIdentity != null && !ledgerIdentity.equals(str(markerIdentity, "ledgerId"))) throw unavailable();
        try (PreparedStatement query = connection.prepareStatement("SELECT metadata.schema_version,metadata.ledger_id,metadata.model_capacity,metadata.service_capacity,metadata.database_identity FROM shared_capacity_metadata AS metadata WHERE metadata.id=1"); ResultSet rows = query.executeQuery()) {
            if (!rows.next() || rows.getInt(1) != SCHEMA_VERSION || rows.getString(2) == null || !rows.getString(2).matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                    || !rows.getString(2).equals(str(markerIdentity, "ledgerId")) || rows.getInt(3) != MODEL_CAPACITY || rows.getInt(4) != SERVICE_CAPACITY
                    || !physicalIdentity.equals(rows.getString(5))) throw unavailable();
            return rows.getString(2);
        }
    }

    private Map<String, Object> readMarker() throws Exception {
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(marker) || Files.size(marker) < 1 || Files.size(marker) > 4096) throw unavailable();
        String content = Files.readString(marker, StandardCharsets.UTF_8);
        if (!Files.isRegularFile(initializationMarker, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(initializationMarker)
                || Files.size(initializationMarker) < 1 || Files.size(initializationMarker) > 4096
                || !content.equals(Files.readString(initializationMarker, StandardCharsets.UTF_8))) throw unavailable();
        Map<String, Object> identity = mapper.readValue(content, new TypeReference<Map<String, Object>>() { });
        if (!identity.keySet().equals(MARKER_FIELDS) || number(identity, "schemaVersion") != SCHEMA_VERSION || !(identity.get("ledgerId") instanceof String)
                || !str(identity, "ledgerId").matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                || !(identity.get("databaseIdentity") instanceof String) || str(identity, "databaseIdentity").isBlank() || str(identity, "databaseIdentity").length() > 2048) throw unavailable();
        return identity;
    }

    private void write(Connection connection, Map<String, Object> record) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO shared_model_reservations(lease_id,request_id,data_identity,capacity_key,state,body) VALUES(?,?,?,?,?,?) ON CONFLICT(lease_id) DO UPDATE SET state=excluded.state,body=excluded.body")) {
            statement.setString(1, str(record, "leaseId"));
            statement.setString(2, str(record, "requestId"));
            statement.setString(3, str(record, "dataIdentity"));
            statement.setString(4, str(record, "capacityKey"));
            statement.setString(5, str(record, "state"));
            statement.setString(6, canonical(record));
            statement.executeUpdate();
        }
    }

    private <T> T transaction(boolean readOnly, LedgerAction<T> action) {
        return transaction(readOnly, false, action);
    }

    private <T> T transaction(boolean readOnly, boolean nonBlocking, LedgerAction<T> action) {
        try {
            verifyFiles();
            String mode = readOnly ? "ro" : "rw";
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=" + mode);
                 Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA busy_timeout=" + (nonBlocking ? 0 : 5000));
                if (!readOnly) statement.execute("PRAGMA synchronous=FULL");
                statement.execute(readOnly ? "BEGIN" : "BEGIN IMMEDIATE");
                try {
                    if (!ledgerIdentity.equals(readIdentity(connection))) throw unavailable();
                    verifyFiles();
                    T result = action.run(connection);
                    statement.execute("COMMIT");
                    verifyFiles();
                    return result;
                } catch (Exception exception) {
                    try { statement.execute("ROLLBACK"); } catch (SQLException ignored) { }
                    throw exception;
                }
            }
        } catch (ApiException exception) { throw exception; }
        catch (SQLException exception) {
            if (nonBlocking && (exception.getErrorCode() == 5 || exception.getErrorCode() == 6)) {
                try { verifyFiles(); }
                catch (Exception invalidFiles) { throw unavailable(); }
                return null;
            }
            throw unavailable();
        }
        catch (Exception exception) { throw unavailable(); }
    }

    private void verifyFiles() throws Exception {
        Map<String, Object> identity = readMarker();
        if (!directoryFileKey.equals(physicalDirectoryIdentity(directory)) || !directory.toRealPath().equals(directory)
                || !Files.isRegularFile(database, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(database)
                || !databaseFileKey.equals(physicalFileIdentity(database, false)) || !databaseFileKey.equals(str(identity, "databaseIdentity"))
                || !ledgerIdentity.equals(str(identity, "ledgerId"))) throw unavailable();
    }

    static String physicalDirectoryIdentity(Path path) throws IOException {
        return physicalFileIdentity(path, true);
    }

    static String physicalFileIdentity(Path path, boolean expectedDirectory) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.isDirectory() != expectedDirectory || !expectedDirectory && !attributes.isRegularFile()
                || attributes.isSymbolicLink() || attributes.isOther() || !path.toRealPath().equals(path)) throw unavailable();
        if (attributes.fileKey() != null) return "NIO:" + attributes.fileKey();
        if (!System.getProperty("os.name", "").startsWith("Windows")) throw unavailable();
        Kernel32 api = Kernel32.INSTANCE;
        String supplied = path.toString();
        String nativePath = supplied.startsWith("\\\\?\\") ? supplied : supplied.startsWith("\\\\") ? "\\\\?\\UNC\\" + supplied.substring(2) : "\\\\?\\" + supplied;
        WinNT.HANDLE handle = api.CreateFile(nativePath, WinNT.FILE_READ_ATTRIBUTES, WinNT.FILE_SHARE_READ | WinNT.FILE_SHARE_WRITE | WinNT.FILE_SHARE_DELETE,
            null, WinNT.OPEN_EXISTING, WinNT.FILE_FLAG_OPEN_REPARSE_POINT | WinNT.FILE_FLAG_BACKUP_SEMANTICS, null);
        if (handle == null || WinBase.INVALID_HANDLE_VALUE.equals(handle)) throw unavailable();
        try (Memory flags = new Memory(8); Memory identity = new Memory(24)) {
            if (!api.GetFileInformationByHandleEx(handle, WinBase.FileAttributeTagInfo, flags, new DWORD(flags.size()))
                    || (flags.getInt(0) & WinNT.FILE_ATTRIBUTE_REPARSE_POINT) != 0 || ((flags.getInt(0) & WinNT.FILE_ATTRIBUTE_DIRECTORY) != 0) != expectedDirectory
                    || !api.GetFileInformationByHandleEx(handle, WinBase.FileIdInfo, identity, new DWORD(identity.size()))) throw unavailable();
            byte[] identifier = identity.getByteArray(8, 16);
            boolean empty = true;
            for (byte value : identifier) if (value != 0) empty = false;
            if (empty) throw unavailable();
            return "WINDOWS:" + Long.toUnsignedString(identity.getLong(0), 16) + ":" + HexFormat.of().formatHex(identifier);
        } finally {
            if (!api.CloseHandle(handle)) throw unavailable();
        }
    }

    private static void validateSnapshot(LeaseSnapshot remote, String routeId) {
        requireIdentity(routeId);
        if (remote == null || remote.owner() == null || remote.grantedAt() == null || remote.sequence() < 1
                || !remote.resources().equals(Map.of("model", 1, "route:" + routeId, 1))) throw invalid("共享预约缺少原远端授予");
        requireIdentity(remote.leaseId());
        requireIdentity(remote.requestId());
        ResourceOwner owner = remote.owner();
        requireIdentity(owner.taskId());
        requireIdentity(owner.taskExecutionId());
        requireIdentity(owner.agentRunId());
        if (!owner.ownerId().equals("agent:" + owner.taskId() + ":" + owner.agentRunId())) throw invalid("共享预约缺少原 Agent 主体");
    }

    private static void requireIdentity(String value) {
        if (value == null || value.isBlank() || value.length() > 4096 || value.codePoints().anyMatch(Character::isWhitespace)) throw invalid("共享预约的原身份无效");
    }

    private static void requireCapacityKey(String value) {
        if (value == null || !value.matches("service:[0-9a-f]{64}")) throw invalid("共享预约的服务容量键无效");
    }

    private static Map<String, Object> find(List<Map<String, Object>> records, String leaseId) {
        return records.stream().filter(record -> leaseId.equals(str(record, "leaseId"))).findFirst().orElse(null);
    }

    private static Map<String, Object> serialized(LeaseSnapshot remote) {
        if (remote == null) throw invalid("共享预约缺少原远端授予");
        ResourceOwner owner = remote.owner();
        return obj("leaseId", remote.leaseId(), "requestId", remote.requestId(), "owner", obj("ownerId", owner.ownerId(), "taskId", owner.taskId(),
            "taskExecutionId", owner.taskExecutionId(), "agentRunId", owner.agentRunId(), "operationId", owner.operationId()),
            "resources", remote.resources(), "sequence", remote.sequence(), "grantedAt", remote.grantedAt().toString());
    }

    private int localVersion(Map<String, Object> local) { return localVersionField(local, "version"); }

    private static int localVersionField(Map<String, Object> local, String field) {
        int value = number(local, field);
        if (value < 1) throw invalid("共享预约缺少原本地版本");
        return value;
    }

    private static int number(Map<String, Object> value, String field) {
        Object raw = value.get(field);
        if (!(raw instanceof Number number) || number.longValue() < 0 || number.longValue() > Integer.MAX_VALUE
                || !Double.isFinite(number.doubleValue()) || number.doubleValue() != number.longValue()) throw invalid("共享预约的版本或数量无效");
        return number.intValue();
    }

    private String canonical(Object value) throws Exception { return mapper.writeValueAsString(ordered(value)); }

    private Object ordered(Object value) {
        if (value instanceof Map<?, ?> source) {
            Map<String, Object> result = new TreeMap<>();
            source.forEach((key, item) -> result.put(String.valueOf(key), ordered(item)));
            return result;
        }
        if (value instanceof List<?> list) return list.stream().map(this::ordered).toList();
        return value;
    }

    private static ApiException invalid(String message) { return new ApiException(409, message); }
    private static ApiException unavailable() { return new ApiException(503, "共享模型容量账本未通过核对，停止新准入"); }

    @FunctionalInterface
    private interface LedgerAction<T> {
        T run(Connection connection) throws Exception;
    }
}
