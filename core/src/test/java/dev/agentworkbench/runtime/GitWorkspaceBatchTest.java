package dev.agentworkbench.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 只统计运行时直接启动的 Git 命令，排除平台启动器及其后代。
 */
class GitWorkspaceBatchTest {
    @TempDir Path directory;
    private WorkspaceRuntime runtime;
    private Path source;
    private final AtomicInteger commands = new AtomicInteger();

    @BeforeEach
    void open() throws Exception {
        runtime = new WorkspaceRuntime(new ObjectMapper(), directory.resolve("data").toString());
        source = Files.createDirectory(directory.resolve("中文 project")).toRealPath();
        runtime.git(source, "init", "--initial-branch=main");
        runtime.git(source, "config", "user.name", "Workspace Test");
        runtime.git(source, "config", "user.email", "workspace@example.invalid");
        Files.writeString(source.resolve("first.txt"), "original\n");
        Files.writeString(source.resolve("old.txt"), "deleted\n");
        Files.writeString(source.resolve(".gitignore"), "*.tmp\n");
        runtime.git(source, "add", ".");
        runtime.git(source, "commit", "-m", "baseline");
        long owner = ProcessHandle.current().pid();
        runtime.observeProcesses(process -> {
            if (process.get("observedFromPid").equals(owner)) commands.incrementAndGet();
        });
    }

    @Test
    void snapshotReadsRootAndIndexTwiceForMainAndDetachedWorktrees() throws Exception {
        Path linked = directory.resolve("linked project");
        runtime.git(source, "worktree", "add", "--detach", "--", linked.toString(), "HEAD");
        for (Path root : List.of(source, linked)) {
            Files.writeString(root.resolve("first.txt"), "staged in " + root.getFileName());
            runtime.git(root, "add", "first.txt");
            Files.writeString(root.resolve("first.txt"), "working copy\n");
            String head = runtime.git(root, "rev-parse", "HEAD").strip();
            Path index = root.resolve(runtime.git(root, "rev-parse", "--git-path", "index").strip());
            byte[] original = Files.readAllBytes(index);
            String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original));
            commands.set(0);
            var snapshot = map(runtime.integrationSnapshot(root.toString()), "source");
            int count = commands.get();
            assertEquals(expected, snapshot.get("index"));
            assertEquals(head, snapshot.get("head"));
            assertEquals(root.equals(source) ? "main" : "", snapshot.get("branch"));
            assertEquals(true, snapshot.get("dirty"));
            assertEquals(runtime.fingerprint(root.toString()), snapshot.get("version"));
            assertArrayEquals(original, Files.readAllBytes(index));
            assertTrue(count > 0 && count <= 12, "snapshot commands: " + count);
        }
    }

    @Test
    void nonRootAndGitlinksCannotEnterTheIntegrationQueue() throws Exception {
        Path nested = Files.createDirectory(source.resolve("nested"));
        assertThrows(IllegalArgumentException.class, () -> runtime.integrationSnapshot(nested.toString()));
        String head = runtime.git(source, "rev-parse", "HEAD").strip();
        runtime.git(source, "update-index", "--add", "--cacheinfo", "160000", head, "module");
        assertThrows(IllegalArgumentException.class, () -> runtime.integrationSnapshot(source.toString()));
    }

    @Test
    void copyingManyTrackedChangesPreservesModesAndUsesAtMostTwoIndexUpdates() throws Exception {
        var regular = new ArrayList<>(List.of("first.txt", "-leading.txt", "空 格.txt", "Q[1].txt"));
        if (!System.getProperty("os.name").startsWith("Windows")) regular.add("tab\tand\nnewline.txt");
        var executable = List.of("run script.sh", "-second.sh", "脚本.sh");
        for (String name : regular) Files.writeString(source.resolve(name), "staged\n");
        for (String name : executable) Files.writeString(source.resolve(name), "echo ok\n");
        runtime.git(source, "add", ".");
        for (String name : executable) runtime.git(source, "update-index", "--chmod=+x", "--", name);
        Files.writeString(source.resolve("first.txt"), "working copy\n");
        Files.writeString(source.resolve("untracked.txt"), "new file\n");
        Files.writeString(source.resolve("ignored.tmp"), "excluded\n");
        Files.delete(source.resolve("old.txt"));
        byte[] original = Files.readAllBytes(source.resolve(".git/index"));
        Path target = Files.createDirectory(directory.resolve("copy"));
        runtime.git(target, "init", "--quiet");
        Files.writeString(target.resolve("old.txt"), "deleted\n");
        commands.set(0);
        runtime.copyChanges(source, target);
        int count = commands.get();
        for (String name : regular) assertTrue(runtime.git(target, "ls-files", "--stage", "-z", "--", name).startsWith("100644 "), name);
        for (String name : executable) assertTrue(runtime.git(target, "ls-files", "--stage", "-z", "--", name).startsWith("100755 "), name);
        assertEquals("working copy\n", runtime.git(target, "show", ":first.txt"));
        assertEquals("new file\n", Files.readString(target.resolve("untracked.txt")));
        assertEquals("", runtime.git(target, "ls-files", "--", "untracked.txt"));
        assertFalse(Files.exists(target.resolve("old.txt")));
        assertFalse(Files.exists(target.resolve("ignored.tmp")));
        assertArrayEquals(original, Files.readAllBytes(source.resolve(".git/index")));
        assertTrue(count > 0 && count <= 6, "copy commands: " + count);
    }

    @Test
    void delegationReadsOneListingPerWorkspaceAndKeepsTheWriteScope() throws Exception {
        Path child = directory.resolve("child");
        runtime.git(source, "worktree", "add", "--detach", "--", child.toString(), "HEAD");
        Files.writeString(child.resolve("new.txt"), "new\n");
        Files.writeString(child.resolve("ignored.tmp"), "ignored\n");
        Files.delete(child.resolve("old.txt"));
        runtime.git(child, "update-index", "--chmod=+x", "--", "first.txt");
        var permissions = obj("capabilities", List.of("write"), "writeScopeLayers", List.of(List.of("**")));
        commands.set(0);
        assertEquals(List.of("first.txt", "new.txt", "old.txt"), runtime.delegationChanges(source.toString(), child.toString(), permissions));
        assertEquals(2, commands.get());
        permissions.put("writeScopeLayers", List.of(List.of("first.txt", "old.txt")));
        assertThrows(IllegalArgumentException.class, () -> runtime.delegationChanges(source.toString(), child.toString(), permissions));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CLONE", "WORKTREE"})
    void selectedWorkspaceAndReviewRespectStagedRenamesAndDeletions(String strategy) throws Exception {
        runtime.git(source, "config", "diff.renames", "true");
        Files.writeString(source.resolve("tracked.tmp"), "baseline\n");
        runtime.git(source, "add", "--force", "tracked.tmp");
        runtime.git(source, "commit", "-m", "track one ignored name");
        runtime.git(source, "mv", "old.txt", "renamed 文件.txt");
        runtime.git(source, "rm", "--cached", "--", "first.txt", "tracked.tmp");
        Files.writeString(source.resolve("first.txt"), "now untracked\n");
        Files.writeString(source.resolve("tracked.tmp"), "now ignored\n");
        byte[] original = Files.readAllBytes(source.resolve(".git/index"));
        String version = runtime.fingerprint(source.toString());
        var selection = runtime.selectWorkspace(source.toString(), obj("strategy", strategy), true, 1);
        var task = runtime.prepareSelected(source.toString(), "rename-task", true, selection);
        Path work = Path.of(task.get("workspace").toString());
        assertFalse(Files.exists(work.resolve("old.txt")));
        assertEquals(version, task.get("version"));
        Path review = Path.of(runtime.reviewCopy(work.toString(), "rename-task", version));
        for (Path copy : List.of(work, review)) {
            assertEquals("deleted\n", Files.readString(copy.resolve("renamed 文件.txt")));
            assertEquals("now untracked\n", Files.readString(copy.resolve("first.txt")));
            assertFalse(Files.exists(copy.resolve("tracked.tmp")));
            assertFalse(Files.exists(copy.resolve("old.txt")));
            assertEquals("", runtime.git(copy, "ls-files", "--", "old.txt", "tracked.tmp", "first.txt"));
            assertEquals(version, runtime.fingerprint(copy.toString()));
        }
        assertArrayEquals(original, Files.readAllBytes(source.resolve(".git/index")));
        assertEquals("now ignored\n", Files.readString(source.resolve("tracked.tmp")));
        assertEquals(version, runtime.fingerprint(source.toString()));
    }

    @Test
    void missingChangesInGitDiffCannotProduceAReadyWorkspace() throws Exception {
        runtime.git(source, "update-index", "--assume-unchanged", "first.txt");
        Files.writeString(source.resolve("first.txt"), "local only\n");
        Files.writeString(source.resolve("visible.txt"), "visible change\n");
        byte[] original = Files.readAllBytes(source.resolve(".git/index"));
        var selection = runtime.selectWorkspace(source.toString(), obj(), true, 1);
        assertThrows(WorkspaceSelectionConflict.class,
            () -> runtime.prepareSelected(source.toString(), "hidden-current", true, selection));
        assertThrows(WorkspaceSelectionConflict.class,
            () -> runtime.prepare(source.toString(), "hidden-legacy", true));
        for (String file : List.of("hidden-current/selection.json", "hidden-legacy/preparation.json")) {
            Path manifest = directory.resolve("data/workspaces").resolve(file);
            assertEquals("PREPARED", new ObjectMapper().readTree(manifest.toFile()).path("state").asText());
        }
        assertArrayEquals(original, Files.readAllBytes(source.resolve(".git/index")));
        assertEquals("local only\n", Files.readString(source.resolve("first.txt")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nestedFileAndDirectoryReplacementsReachReviewWithOriginalIndexIntact(boolean staged) throws Exception {
        Path tree = source.resolve("tree");
        Files.createDirectories(tree.resolve("nested"));
        Files.writeString(tree.resolve("nested/leaf.txt"), "nested\n");
        Files.writeString(tree.resolve("second.txt"), "other\n");
        runtime.git(source, "add", "tree");
        runtime.git(source, "commit", "-m", "tree baseline");
        Files.delete(tree.resolve("nested/leaf.txt"));
        Files.delete(tree.resolve("nested"));
        Files.delete(tree.resolve("second.txt"));
        Files.delete(tree);
        Files.writeString(tree, "replacement file\n");
        Path previous = source.resolve("old.txt");
        Files.delete(previous);
        Files.createDirectory(previous);
        Files.writeString(previous.resolve("new.txt"), "replacement directory\n");
        if (staged) runtime.git(source, "add", "--all");
        byte[] original = Files.readAllBytes(source.resolve(".git/index"));
        String version = runtime.fingerprint(source.toString());
        var selection = runtime.selectWorkspace(source.toString(), obj(), true, 1);
        var task = runtime.prepareSelected(source.toString(), "tree-task", true, selection);
        Path work = Path.of(task.get("workspace").toString());
        Path review = Path.of(runtime.reviewCopy(work.toString(), "tree-task", version));
        for (Path root : List.of(work, review, source)) {
            assertEquals(version, runtime.fingerprint(root.toString()));
            assertEquals("replacement file\n", Files.readString(root.resolve("tree")));
            assertEquals("replacement directory\n", Files.readString(root.resolve("old.txt/new.txt")));
        }
        assertArrayEquals(original, Files.readAllBytes(source.resolve(".git/index")));
    }
}
