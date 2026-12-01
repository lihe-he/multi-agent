package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ApiException;
import dev.agentworkbench.runtime.SourceWorkspaceIdentity;
import dev.agentworkbench.runtime.WorkspaceRuntime;

import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.publicsearch.QueryAuthorityJson.denied;

/**
 * 任务用户只读取已准备的实际隔离现场；旧 clone 仍须核对 READY 回执，不回退项目目录。
 */
public final class TaskQueryWorkspaceVerifier implements QueryAuthorityResolver.TaskWorkspaceVerifier {
    private final Path dataDirectory;
    private final WorkspaceRuntime runtime;

    public TaskQueryWorkspaceVerifier(Path dataDirectory, WorkspaceRuntime runtime) {
        this.dataDirectory = dataDirectory.toAbsolutePath().normalize(); this.runtime = java.util.Objects.requireNonNull(runtime);
    }

    @Override
    public Map<String, Object> verify(QueryAuthorityResolver.TaskWorkspace supplied) {
        try {
            QueryAuthorityJson.id(supplied.taskId(), "taskId");
            Path data = dataDirectory.toRealPath();
            Path expected = data.resolve("workspaces").resolve(supplied.taskId()).resolve("work");
            Path workspace = Path.of(supplied.workspace()).toAbsolutePath().normalize();
            if (!workspace.equals(expected) || !workspace.toRealPath().equals(expected)) throw denied("查询现场不是原任务隔离目录");
            Path source = Path.of(supplied.sourcePath());
            if (!source.isAbsolute() || !source.toRealPath().equals(source) || source.startsWith(workspace) || workspace.startsWith(source)) throw denied("查询源目录与任务现场身份无效");
            Map<String, String> directoryKeys = new LinkedHashMap<>();
            directoryKeys.put(data.toString(), SourceWorkspaceIdentity.directoryKey(data));
            directoryKeys.put(source.toString(), SourceWorkspaceIdentity.directoryKey(source));
            for (Path current = workspace; !current.equals(data); current = current.getParent()) {
                if (current == null || !current.startsWith(data)) throw denied("任务查询目录越界");
                directoryKeys.put(current.toString(), SourceWorkspaceIdentity.directoryKey(current));
            }
            Map<String, Object> task = supplied.taskFacts();
            Map<String, Object> selection = optionalObject(task, "workspaceSelection");
            Map<String, Object> ownership = optionalObject(task, "workspaceOwnership");
            boolean selected = !selection.isEmpty();
            Path receiptPath = workspace.getParent().resolve(selected ? "selection.json" : "preparation.json");
            String receiptKey = SourceWorkspaceIdentity.regularFileKey(receiptPath);
            byte[] receiptBytes = readReceipt(receiptPath);
            Map<String, Object> receipt = QueryAuthorityJson.parseObject(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(receiptBytes)).toString());
            equal("READY", QueryAuthorityJson.text(receipt, "state")); equal(supplied.taskId(), QueryAuthorityJson.id(receipt, "taskId"));
            String baseline = QueryAuthorityJson.text(task, "baseline");
            if (!baseline.matches("[0-9a-f]{40}|[0-9a-f]{64}")) throw denied("任务查询基线无效");
            QueryAuthorityJson.hash(QueryAuthorityJson.text(receipt, "version"), "preparation.version");
            if (selected) {
                if (ownership.isEmpty()) throw denied("所选任务现场缺少 ownership");
                if (!QueryAuthorityJson.canonical(selection).equals(QueryAuthorityJson.canonical(QueryAuthorityJson.object(receipt.get("selection"), "receipt.selection")))) throw denied("任务现场启动选择已变化");
                Map<String, Object> original = QueryAuthorityJson.object(receipt.get("facts"), "receipt.facts");
                equal(supplied.taskId(), QueryAuthorityJson.id(ownership, "taskId")); QueryAuthorityJson.id(ownership, "owner");
                if (QueryAuthorityJson.version(ownership, "schemaVersion") != 1) throw denied("任务现场归属版本无效");
                equal(workspace.toString(), QueryAuthorityJson.text(original, "workspace")); equal(baseline, QueryAuthorityJson.text(original, "baseline"));
                equal(supplied.sourcePath(), QueryAuthorityJson.text(ownership, "sourcePath"));
                if (!QueryAuthorityJson.canonical(ownership).equals(QueryAuthorityJson.canonical(QueryAuthorityJson.object(original.get("workspaceOwnership"), "receipt.workspaceOwnership")))) throw denied("任务现场归属已变化");
                runtime.requireWorkspaceOwnership(supplied.taskId(), workspace.toString(), task);
            } else {
                if (!ownership.isEmpty()) throw denied("旧 clone 含不一致的所选现场归属");
                equal(supplied.sourcePath(), QueryAuthorityJson.text(receipt, "source")); equal(baseline, QueryAuthorityJson.text(receipt, "baseline"));
            }
            Path marker = workspace.resolve(".git");
            boolean markerDirectory = Files.isDirectory(marker, LinkOption.NOFOLLOW_LINKS);
            String markerKey = markerDirectory ? SourceWorkspaceIdentity.directoryKey(marker) : SourceWorkspaceIdentity.regularFileKey(marker);
            Map<String, Object> git = runtime.queryWorkspaceGitIdentity(workspace.toString());
            equal(workspace.toString(), QueryAuthorityJson.text(git, "topLevel")); equal("false", QueryAuthorityJson.text(git, "bare"));
            Path gitDirectory = Path.of(QueryAuthorityJson.text(git, "gitDirectory"));
            Path commonDirectory = Path.of(QueryAuthorityJson.text(git, "commonDirectory"));
            if (selected) {
                equal(gitDirectory.toString(), QueryAuthorityJson.text(ownership, "gitDirectory")); equal(commonDirectory.toString(), QueryAuthorityJson.text(ownership, "commonDirectory"));
            } else if (!markerDirectory || !gitDirectory.equals(marker) || !commonDirectory.equals(marker)) throw denied("旧任务现场不再是独立 clone");
            directoryKeys.put(gitDirectory.toString(), SourceWorkspaceIdentity.directoryKey(gitDirectory));
            directoryKeys.put(commonDirectory.toString(), SourceWorkspaceIdentity.directoryKey(commonDirectory));
            if (!receiptKey.equals(SourceWorkspaceIdentity.regularFileKey(receiptPath)) || !java.util.Arrays.equals(receiptBytes, readReceipt(receiptPath))) throw denied("任务查询准备回执在核验期间已变化");
            if (!markerKey.equals(markerDirectory ? SourceWorkspaceIdentity.directoryKey(marker) : SourceWorkspaceIdentity.regularFileKey(marker))) throw denied("任务查询 Git 身份在核验期间已变化");
            for (var entry : directoryKeys.entrySet()) if (!entry.getValue().equals(SourceWorkspaceIdentity.directoryKey(Path.of(entry.getKey())))) throw denied("任务查询目录在核验期间已变化");
            return QueryAuthorityJson.freeze(obj("taskId", supplied.taskId(), "path", workspace.toString(), "sourcePath", source.toString(),
                "kind", selected ? "SELECTED" : "LEGACY_READY_CLONE", "directoryKeys", directoryKeys, "receiptFileKey", receiptKey,
                "receiptDigest", QueryAuthorityJson.digestBytes(receiptBytes), "gitMarkerFileKey", markerKey, "git", git,
                "selection", selection, "ownership", ownership));
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw denied("任务查询物理归属无法核验"); }
    }

    private static byte[] readReceipt(Path receipt) throws java.io.IOException {
        if (Files.size(receipt) > QueryAuthorityJson.MAX_BYTES) throw denied("任务查询准备回执超过限额");
        try (var input = Files.newInputStream(receipt)) {
            byte[] bytes = input.readNBytes(QueryAuthorityJson.MAX_BYTES + 1);
            if (bytes.length > QueryAuthorityJson.MAX_BYTES) throw denied("任务查询准备回执超过限额");
            return bytes;
        }
    }

    private static Map<String, Object> optionalObject(Map<String, Object> task, String field) {
        return task.containsKey(field) ? QueryAuthorityJson.object(task.get(field), field) : Map.of();
    }

    private static void equal(String expected, String actual) { if (!expected.equals(actual)) throw denied("任务查询物理归属字段不一致"); }
}
