package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.SourceObjectStore;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import static dev.agentworkbench.Json.*;

/**
 * 以原 operation 为唯一授权入口，连接持久 envelope、捕获 CAS 与逐次复验的只读对象。
 */
final class SourceSnapshotRegistry {
    private final ExecutionStore store;
    private final SourceAuthorityResolver authority;
    private final SourceObjectStore objects;
    private final ObjectMapper mapper = new ObjectMapper();

    SourceSnapshotRegistry(ExecutionStore store, SourceAuthorityResolver authority, SourceObjectStore objects) {
        this.store = Objects.requireNonNull(store);
        this.authority = Objects.requireNonNull(authority);
        this.objects = Objects.requireNonNull(objects);
    }

    /**
     * 预留对象由此实例私有构造，不能用请求参数自报 task、路径或 scope。
     */
    static final class Reservation {
        private final SourceSnapshotRegistry owner;
        private final SourceAuthorityResolver.Envelope authority;
        private final String captureId = UUID.randomUUID().toString();
        private final String snapshotId = UUID.randomUUID().toString();

        private Reservation(SourceSnapshotRegistry owner, SourceAuthorityResolver.Envelope authority) {
            this.owner = owner; this.authority = authority;
        }

        SourceAuthorityResolver.Envelope authority() { return authority; }
        String captureId() { return captureId; }
        String snapshotId() { return snapshotId; }
    }

    record CapturedFile(String namespace, String role, String path, String sourceId, String sha256, long byteLength, String text) { }

    record AnalysisView(String id, String descriptorJson) { }

    /**
     * 实例只在授权、元数据和每个对象都复验后生成；reference 不含源码或物理路径。
     */
    static final class Snapshot {
        private final SourceAuthorityResolver.Envelope authority;
        private final String id;
        private final String manifestJson;
        private final String coverageJson;
        private final String digest;
        private final List<CapturedFile> files;

        private Snapshot(SourceAuthorityResolver.Envelope authority, String id, String manifestJson, String coverageJson, String digest, List<CapturedFile> files) {
            this.authority = authority; this.id = id; this.manifestJson = manifestJson;
            this.coverageJson = coverageJson; this.digest = digest; this.files = List.copyOf(files);
        }

        String id() { return id; }
        String manifestJson() { return manifestJson; }
        String coverageJson() { return coverageJson; }
        String digest() { return digest; }
        List<CapturedFile> files() { return files; }
        SourceAuthorityResolver.Envelope authority() { return authority; }
        Map<String, Object> reference() { return obj("schemaVersion", 2, "snapshotId", id, "manifestDigest", digest, "authorityDigest", authority.digest()); }
    }

    Reservation reserve(String operationId) {
        outsideStore();
        SourceAuthorityResolver.Envelope current = authority.resolve(operationId);
        if (num(current.view(), "protocolVersion", 0) != 2) throw new ApiException(409, "SOURCE 产品捕获要求显式协议 v2");
        Reservation reservation = new Reservation(this, current);
        synchronized (store) {
            authority.requireCurrentFacts(current);
            if (!store.beginAuthorizedSourceCapture(current, reservation.captureId(), reservation.snapshotId())) throw new ApiException(409, "SOURCE 捕获 UUID 已存在");
        }
        return reservation;
    }

    /**
     * 对象写入和当前物理身份核验均在锁外；锁内只复查事实并提交原捕获的准备 CAS。
     */
    Snapshot publish(Reservation reservation, String manifestJson, String coverageJson, String digest) {
        outsideStore(); own(reservation);
        SourceAuthorityResolver.Envelope original = reservation.authority();
        SourceSnapshotMetadata.Validated metadata = SourceSnapshotMetadata.validate(reservation.captureId(), original.taskId(), original.digest(), reservation.snapshotId(), manifestJson, coverageJson, digest);
        Map<String, Object> manifest = manifest(metadata.manifestJson());
        requireManifestAuthority(manifest, original);
        List<CapturedFile> files = readObjects(reservation.snapshotId(), manifest);
        authority.requireCurrent(original);
        synchronized (store) {
            authority.requireCurrentFacts(original);
            requireBinding(store.sourceSnapshotAuthority(reservation.snapshotId()), reservation.captureId(), reservation.snapshotId(), original);
            if (!store.prepareSourceSnapshot(reservation.captureId(), original.taskId(), 0, "CAPTURING", original.digest(), reservation.snapshotId(), metadata.manifestJson(), metadata.coverageJson(), metadata.manifestDigest())) throw new ApiException(409, "SOURCE 捕获已结束，不能重复发布");
        }
        return new Snapshot(original, reservation.snapshotId(), metadata.manifestJson(), metadata.coverageJson(), metadata.manifestDigest(), files);
    }

    Snapshot read(String snapshotId) {
        outsideStore();
        Map<String, Object> binding = store.sourceSnapshotAuthority(snapshotId);
        if (binding == null) throw new ApiException(403, "SOURCE 快照缺少原宿主授权引用");
        SourceAuthorityResolver.Envelope current = authority.resolveStored(str(binding, "envelopeJson"), str(binding, "authorityDigest"));
        Map<String, Object> record = store.sourceSnapshot(snapshotId);
        requirePrepared(record, binding, current);
        Map<String, Object> manifest = manifest(str(record, "manifestJson"));
        requireManifestAuthority(manifest, current);
        List<CapturedFile> files = readObjects(snapshotId, manifest);
        authority.requireCurrent(current);
        synchronized (store) {
            authority.requireCurrentFacts(current);
            requireBinding(store.sourceSnapshotAuthority(snapshotId), str(record, "captureId"), snapshotId, current);
            Map<String, Object> after = store.sourceSnapshot(snapshotId);
            if (!record.equals(after)) throw new ApiException(409, "SOURCE 对象读取期间登记状态已变化");
        }
        return new Snapshot(current, snapshotId, str(record, "manifestJson"), str(record, "coverageJson"), str(record, "manifestDigest"), files);
    }

    /**
     * stageInput 的锁内回调只核对登记引用，不能重新捕获、读对象或等待分析进程。
     */
    Map<String, Object> requireRegisteredFacts(Snapshot snapshot) {
        synchronized (store) {
            authority.requireCurrentFacts(snapshot.authority());
            Map<String, Object> binding = store.sourceSnapshotAuthority(snapshot.id());
            Map<String, Object> record = store.sourceSnapshot(snapshot.id());
            if (record == null || !snapshot.digest().equals(record.get("manifestDigest"))) throw new ApiException(409, "SOURCE 登记引用已变化");
            requirePrepared(record, binding, snapshot.authority());
            return snapshot.reference();
        }
    }

    /**
     * 原生输入只统计已捕获的项目源码，覆盖缺口按原因归并，避免传出被排除的文件路径。
     */
    Map<String, Object> nativeSourceSummary(Snapshot snapshot) {
        outsideStore();
        Map<String, Object> manifest = manifest(snapshot.manifestJson());
        Map<String, Object> coverage = map(manifest, "coverage");
        TreeSet<String> reasons = new TreeSet<>();
        int projectSourceCount = 0;
        for (Map<String, Object> file : objects(manifest.get("files"))) {
            if ("OMITTED".equals(file.get("state"))) {
                reasons.add(str(file, "reason"));
            } else if ("CAPTURED".equals(file.get("state")) && "PROJECT".equals(file.get("namespace")) && "SOURCE".equals(file.get("role"))) {
                projectSourceCount++;
            }
        }
        for (Map<String, Object> gap : objects(coverage.get("gaps"))) {
            reasons.add(str(gap, "reason"));
        }
        Map<String, Object> view = snapshot.authority().view();
        return obj("engine", view.get("engine"), "engineVersion", view.get("engineVersion"), "projectSourceCount", projectSourceCount,
            "captureCoverage", obj("status", coverage.get("status"), "enumerationComplete", coverage.get("enumerationComplete"),
                "sourceSetComplete", coverage.get("sourceSetComplete"), "dependencyClosureComplete", coverage.get("dependencyClosureComplete"),
                "omissionCount", coverage.get("omissionCount"), "reasons", List.copyOf(reasons)));
    }

    /**
     * view 身份只由原快照投影与宿主固定选项构造，查询和单次期限不会改变持久 view。
     */
    AnalysisView registerAnalysisView(Snapshot snapshot, Map<String, Object> options) {
        String canonicalOptions = canonical(options);
        if (!SourceSnapshotMetadata.digest(canonicalOptions).equals(snapshot.authority().view().get("optionsDigest"))) throw new ApiException(403, "SOURCE 选项不属于原固定分析视图");
        Map<String, Object> fixedOptions = manifest(canonicalOptions);
        List<Map<String, Object>> fileIdentities = snapshot.files().stream()
            .sorted(java.util.Comparator.comparing(CapturedFile::namespace).thenComparing(CapturedFile::path))
            .map(file -> obj("sourceId", file.sourceId(), "namespace", file.namespace(), "path", file.path(), "role", file.role(),
                "contentVersion", "sha256:" + file.sha256(), "sha256", file.sha256(), "byteLength", file.byteLength())).toList();
        Map<String, Object> descriptor = obj("schemaVersion", 2, "snapshotId", snapshot.id(), "libraryManifestSha256", snapshot.authority().view().get("libraryManifestDigest"),
            "files", fileIdentities, "options", fixedOptions, "captureCoverage", manifest(snapshot.coverageJson()));
        String json = canonical(descriptor), viewId = "sha256:" + SourceSnapshotMetadata.digest(json);
        synchronized (store) {
            requireRegisteredFacts(snapshot);
            if (!store.bindSourceAnalysisView(snapshot.id(), snapshot.authority().taskId(), snapshot.authority().digest(), viewId, json)) throw new ApiException(409, "SOURCE 快照已失效，不能登记分析视图");
        }
        return new AnalysisView(viewId, json);
    }

    void requireAnalysisViewFacts(Snapshot snapshot, String viewId) {
        synchronized (store) {
            requireRegisteredFacts(snapshot);
            Map<String, Object> stored = store.sourceAnalysisView(viewId);
            if (stored == null || !snapshot.id().equals(stored.get("snapshotId")) || !snapshot.authority().taskId().equals(stored.get("taskId"))
                    || !snapshot.authority().digest().equals(stored.get("authorityDigest"))) throw new ApiException(403, "SOURCE 分析视图不属于原登记快照");
            String json = str(stored, "descriptorJson");
            if (!json.equals(SourceSnapshotMetadata.canonicalJson(json)) || !viewId.equals("sha256:" + SourceSnapshotMetadata.digest(json))) throw new ApiException(409, "SOURCE 持久分析视图字节损坏");
        }
    }

    void abandon(Reservation reservation, String state) {
        own(reservation);
        store.transitionSourceCapture(reservation.captureId(), reservation.authority().taskId(), 0, "CAPTURING", reservation.authority().digest(), state);
    }

    private List<CapturedFile> readObjects(String snapshotId, Map<String, Object> manifest) {
        List<CapturedFile> files = new ArrayList<>();
        try (SourceObjectStore.ReadSession reader = objects.openReadSession(snapshotId)) {
            for (Map<String, Object> file : objects(manifest.get("files"))) {
                if (!"CAPTURED".equals(str(file, "state"))) continue;
                byte[] bytes = reader.readVerified(str(file, "contentSha256"), ((Number) file.get("byteLength")).longValue());
                try {
                    String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString();
                    files.add(new CapturedFile(str(file, "namespace"), str(file, "role"), str(file, "path"), str(file, "sourceId"), str(file, "contentSha256"), bytes.length, text));
                } catch (java.nio.charset.CharacterCodingException exception) { throw new ApiException(409, "SOURCE 对象不是原 UTF-8 文本"); }
            }
        }
        return List.copyOf(files);
    }

    private void requireManifestAuthority(Map<String, Object> manifest, SourceAuthorityResolver.Envelope current) {
        if (num(manifest, "schemaVersion", 0) != 2 || !current.workspace().equals(map(manifest, "workspace"))
                || !current.view().equals(map(manifest, "view")) || !current.scopeDigest().equals(str(manifest, "scopeDigest"))) throw new ApiException(403, "SOURCE 清单不属于原授权范围与分析视图");
        for (Map<String, Object> file : objects(manifest.get("files"))) {
            if ("PROJECT".equals(str(file, "namespace")) && !current.permitsRead(str(file, "path"))) throw new ApiException(403, "SOURCE 清单越过原读取范围");
        }
    }

    private static void requirePrepared(Map<String, Object> record, Map<String, Object> binding, SourceAuthorityResolver.Envelope current) {
        if (record == null || !"PREPARED".equals(record.get("state"))) throw new ApiException(409, "SOURCE 快照尚未准备或已经失效");
        requireBinding(binding, str(record, "captureId"), str(record, "snapshotId"), current);
        if (!current.taskId().equals(record.get("taskId")) || !current.digest().equals(record.get("authorityDigest"))) throw new ApiException(403, "SOURCE 快照归属与原宿主不符");
    }

    private static void requireBinding(Map<String, Object> binding, String captureId, String snapshotId, SourceAuthorityResolver.Envelope current) {
        if (binding == null || !captureId.equals(binding.get("captureId")) || !snapshotId.equals(binding.get("snapshotId"))
                || !current.taskId().equals(binding.get("taskId")) || !current.operationId().equals(binding.get("operationId"))
                || !current.digest().equals(binding.get("authorityDigest")) || !current.canonicalJson().equals(binding.get("envelopeJson"))) throw new ApiException(403, "SOURCE 持久引用与原宿主不符");
    }

    private Map<String, Object> manifest(String json) {
        try { return mapper.readValue(json, new TypeReference<>() { }); }
        catch (Exception exception) { throw new ApiException(409, "SOURCE canonical 清单无法读取"); }
    }

    private String canonical(Object value) {
        try { return SourceSnapshotMetadata.canonicalJson(mapper.writeValueAsString(value)); }
        catch (Exception exception) { throw new ApiException(400, "SOURCE 描述不满足 canonical 契约"); }
    }

    private void own(Reservation reservation) {
        if (reservation == null || reservation.owner != this) throw new ApiException(403, "SOURCE 捕获不属于此登记器");
    }

    private void outsideStore() {
        if (Thread.holdsLock(store)) throw new ApiException(409, "SOURCE 物理读取必须在 store 锁外");
    }
}
