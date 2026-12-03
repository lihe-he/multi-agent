package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
import dev.agentworkbench.runtime.SourceCaptureFiles;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import static dev.agentworkbench.Json.obj;

/**
 * 公共符号捕获只接已解析的项目或任务只读主体，不构造 ROOT operation 或模型来源。
 */
final class PublicSymbolCaptureAccess {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final QuerySubject subject;
    private final TextSnapshotCapture.Scope scope;
    private final String queryId;
    private final Path root;

    private PublicSymbolCaptureAccess(QuerySubject subject, String queryId) {
        this.subject = Objects.requireNonNull(subject);
        if (subject.kind() != QuerySubject.Kind.PROJECT_USER && subject.kind() != QuerySubject.Kind.TASK_USER) throw rejected();
        try { if (!UUID.fromString(queryId).toString().equals(queryId)) throw rejected(); }
        catch (RuntimeException invalid) { throw rejected(); }
        this.queryId = queryId;
        scope = subject.captureScope();
        if (!scope.digest().matches("[0-9a-f]{64}") || !subject.authorityDigest().matches("[0-9a-f]{64}")
                || subject.projectId().isBlank() || subject.bindingId().isBlank() || subject.nodeId().isBlank()
                || subject.bindingVersion() < 1 || subject.nodeVersion() < 1 || !scope.mayDescend("")) throw rejected();
        if (subject.kind() == QuerySubject.Kind.TASK_USER && (subject.taskId().isBlank() || !scope.digest().equals(subject.scopeDigest())
                || !subject.workspaceIdentityDigest().matches("[0-9a-f]{64}"))) throw rejected();
        root = Path.of(subject.sourcePath());
        if (!root.isAbsolute() || !root.normalize().equals(root)) throw rejected();
    }

    static PublicSymbolCaptureAccess from(QuerySubject resolved, String queryId) {
        try { return new PublicSymbolCaptureAccess(resolved, queryId); }
        catch (ApiException exception) { throw exception; }
        catch (RuntimeException invalid) { throw rejected(); }
    }

    Path root() { return root; }
    String scopeDigest() { return scope.digest(); }
    boolean permits(String relative) { return scope.permits(relative) && subject.permits(relative); }
    boolean mayDescend(String relative) { return scope.mayDescend(relative) && subject.mayDescend(relative); }

    Map<String, Object> manifest(String captureId, String snapshotId, SourceCaptureFiles.Directory physical) {
        Map<String, Object> identity = obj("path", physical.path().toString(), "fileKey", physical.key(), "nativeKey", physical.nativeKey());
        String identityDigest;
        try { identityDigest = SourceSnapshotMetadata.digest(SourceSnapshotMetadata.canonicalJson(JSON.writeValueAsString(identity))); }
        catch (Exception invalid) { throw rejected(); }
        Map<String, Object> workspace = subject.kind() == QuerySubject.Kind.PROJECT_USER
            ? obj("kind", "REPOSITORY_BINDING", "bindingId", subject.bindingId(), "identityDigest", identityDigest)
            : obj("kind", "TASK_WORKSPACE", "taskId", subject.taskId(), "identityDigest", identityDigest);
        Map<String, Object> view = obj("protocolVersion", 2, "engine", "typescript", "engineVersion", TypeScriptAnalysisLauncher.TYPESCRIPT_VERSION,
            "optionsDigest", SourceAnalysisService.optionsDigest(JSON), "libraryManifestDigest", TypeScriptAnalysisLauncher.LIBRARY_MANIFEST_SHA256);
        return obj("schemaVersion", 2, "kind", "PUBLIC_TYPESCRIPT_CAPTURE_V1", "queryId", queryId, "captureId", captureId, "snapshotId", snapshotId,
            "actorKind", subject.kind().name(), "projectId", subject.projectId(), "taskId", subject.taskId(), "subjectAuthorityDigest", subject.authorityDigest(),
            "workspace", workspace, "workspaceIdentity", identity, "scopeDigest", scope.digest(), "view", view);
    }

    private static ApiException rejected() { return new ApiException(409, "PUBLIC_SYMBOL_CAPTURE_REJECTED"); }
}
