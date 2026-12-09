package dev.agentworkbench.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.ApiException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 使用真实 Git 与内容检查点核对原项目局部采纳、暂存保全和未知写入边界。
 */
class RepositoryIntegrationRuntimeTest {
    @TempDir Path temporary;

    @Test
    void selectedFileAdoptionPreservesUserStagingAndUnselectedContent() throws Exception {
        Fixture fixture = fixture(true);
        Files.writeString(fixture.work.resolve("a.txt"), "agent a\n");
        Files.writeString(fixture.work.resolve("b.txt"), "agent b\n");
        List<Map<String, Object>> changes = fixture.changes();
        byte[] index = fixture.index();
        String staged = fixture.git("diff", "--cached", "--binary");
        Map<String, Object> expected = fixture.snapshot();
        List<Map<String, Object>> progress = new ArrayList<>();
        Map<String, Object> result = fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes, List.of("a.txt"), expected, event -> {
            if (progress.isEmpty()) assertEquals("user working a\n", read(fixture.source.resolve("a.txt")));
            progress.add(event);
        });
        assertEquals("agent a\n", Files.readString(fixture.source.resolve("a.txt")));
        assertEquals("original b\n", Files.readString(fixture.source.resolve("b.txt")));
        assertArrayEquals(index, fixture.index());
        assertEquals(staged, fixture.git("diff", "--cached", "--binary"));
        assertEquals(List.of("a.txt"), result.get("writtenPaths"));
        assertEquals(List.of(), progress.getFirst().get("writtenPaths"));
        assertEquals(List.of("a.txt"), progress.getLast().get("writtenPaths"));
        assertEquals(fixture.snapshot(), result.get("snapshot"));
        assertNotEquals(map(expected, "source").get("version"), result.get("version"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"HEAD", "BRANCH", "INDEX", "CONTENT", "UNTRACKED"})
    void staleTargetRejectsBeforeProgressOrAnyWrite(String mutation) throws Exception {
        Fixture fixture = fixture(false);
        Files.writeString(fixture.work.resolve("a.txt"), "agent a\n");
        List<Map<String, Object>> changes = fixture.changes();
        Map<String, Object> expected = fixture.snapshot();
        switch (mutation) {
            case "HEAD" -> fixture.git("commit", "--allow-empty", "-m", "user commit");
            case "BRANCH" -> fixture.git("symbolic-ref", "HEAD", "refs/heads/another");
            case "INDEX" -> fixture.git("update-index", "--assume-unchanged", "a.txt");
            case "CONTENT" -> Files.writeString(fixture.source.resolve("b.txt"), "user b\n");
            case "UNTRACKED" -> Files.writeString(fixture.source.resolve("new.txt"), "user new\n");
            default -> throw new IllegalArgumentException(mutation);
        }
        List<Map<String, Object>> progress = new ArrayList<>();
        assertThrows(RuntimeException.class, () -> fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes, List.of("a.txt"), expected, progress::add));
        assertTrue(progress.isEmpty());
        assertEquals("original a\n", Files.readString(fixture.source.resolve("a.txt")));
    }

    @Test
    void invalidLastObjectRejectsAllSelectedFilesBeforeAnyWriteIntent() throws Exception {
        Fixture fixture = fixture(false);
        Files.writeString(fixture.work.resolve("a.txt"), "agent a\n");
        Files.writeString(fixture.work.resolve("b.txt"), "agent b\n");
        List<Map<String, Object>> changes = fixture.changes();
        changes.getLast().put("afterSha256", "0".repeat(64));
        List<Map<String, Object>> progress = new ArrayList<>();
        assertThrows(ApiException.class, () -> fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes, List.of("a.txt", "b.txt"), fixture.snapshot(), progress::add));
        assertTrue(progress.isEmpty());
        assertEquals("original a\n", Files.readString(fixture.source.resolve("a.txt")));
        assertEquals("original b\n", Files.readString(fixture.source.resolve("b.txt")));
    }

    @Test
    void previewValidatesOriginalFileStateWithoutWritingOrChangingIndex() throws Exception {
        Fixture fixture = fixture(true);
        Files.writeString(fixture.work.resolve("a.txt"), "agent a\n");
        List<Map<String, Object>> changes = fixture.changes();
        Map<String, Object> expected = fixture.snapshot();
        byte[] index = fixture.index();
        Map<String, Object> preview = fixture.runtime.previewIntegrationFiles(fixture.source.toString(), changes, List.of("a.txt"), expected);
        assertTrue(bool(preview, "canApply", false));
        assertEquals(List.of("a.txt"), preview.get("paths"));
        assertEquals(expected, fixture.snapshot());
        assertEquals("user working a\n", Files.readString(fixture.source.resolve("a.txt")));
        assertArrayEquals(index, fixture.index());
        changes.getFirst().put("beforeSha256", "0".repeat(64));
        assertThrows(ApiException.class, () -> fixture.runtime.previewIntegrationFiles(fixture.source.toString(), changes, List.of("a.txt"), expected));
        assertEquals(expected, fixture.snapshot());
        assertArrayEquals(index, fixture.index());
    }

    @Test
    void fileToDirectoryReplacementKeepsOriginalIndexAndTracksOnlySelectedChanges() throws Exception {
        Fixture fixture = fixture(false);
        Files.delete(fixture.work.resolve("a.txt"));
        Files.createDirectory(fixture.work.resolve("a.txt"));
        Files.writeString(fixture.work.resolve("a.txt/child.txt"), "new nested content\n");
        List<Map<String, Object>> changes = fixture.changes();
        byte[] index = fixture.index();
        Map<String, Object> result = fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes,
            List.of("a.txt/child.txt", "a.txt"), fixture.snapshot(), ignored -> {});
        assertEquals("new nested content\n", Files.readString(fixture.source.resolve("a.txt/child.txt")));
        assertArrayEquals(index, fixture.index());
        assertEquals(List.of("a.txt", "a.txt/child.txt"), result.get("writtenPaths"));
        assertEquals(result.get("version"), fixture.runtime.fingerprint(fixture.source.toString()));
    }

    @Test
    void directoryToFileReplacementDeletesOnlySelectedLeavesAndPreservesIndex() throws Exception {
        Fixture fixture = fixture(false);
        Files.delete(fixture.work.resolve("tree/child.txt"));
        Files.delete(fixture.work.resolve("tree"));
        Files.writeString(fixture.work.resolve("tree"), "replacement file\n");
        List<Map<String, Object>> changes = fixture.changes();
        byte[] index = fixture.index();
        fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes, List.of("tree", "tree/child.txt"), fixture.snapshot(), ignored -> {});
        assertEquals("replacement file\n", Files.readString(fixture.source.resolve("tree")));
        assertArrayEquals(index, fixture.index());
    }

    @Test
    void partialDirectoryReplacementCannotDiscardUnselectedOrIgnoredFiles() throws Exception {
        Fixture fixture = fixture(false);
        Files.delete(fixture.work.resolve("tree/child.txt"));
        Files.delete(fixture.work.resolve("tree"));
        Files.writeString(fixture.work.resolve("tree"), "replacement file\n");
        List<Map<String, Object>> changes = fixture.changes();
        Map<String, Object> expected = fixture.snapshot();
        assertThrows(ApiException.class, () -> fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes, List.of("tree"), expected, ignored -> {}));
        Files.writeString(fixture.source.resolve("tree/ignored.tmp"), "ignored user file\n");
        assertEquals(expected, fixture.snapshot());
        assertThrows(ApiException.class, () -> fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes,
            List.of("tree/child.txt", "tree"), expected, ignored -> {}));
        assertEquals("original child\n", Files.readString(fixture.source.resolve("tree/child.txt")));
        assertEquals("ignored user file\n", Files.readString(fixture.source.resolve("tree/ignored.tmp")));
    }

    @Test
    void deletionRemovesEmptyParentsWithoutRemovingUnselectedSiblings() throws Exception {
        Fixture fixture = fixture(false);
        Files.delete(fixture.work.resolve("tree/child.txt"));
        List<Map<String, Object>> changes = fixture.changes();
        fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes, List.of("tree/child.txt"), fixture.snapshot(), ignored -> {});
        assertFalse(Files.exists(fixture.source.resolve("tree")));
        assertEquals("original b\n", Files.readString(fixture.source.resolve("b.txt")));
    }

    @Test
    void changedTargetAfterDurableIntentReportsAttemptedButUnwrittenPath() throws Exception {
        Fixture fixture = fixture(false);
        Files.writeString(fixture.work.resolve("a.txt"), "agent a\n");
        List<Map<String, Object>> changes = fixture.changes();
        WorkspaceRuntime.IntegrationWriteException failure = assertThrows(WorkspaceRuntime.IntegrationWriteException.class,
            () -> fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes, List.of("a.txt"), fixture.snapshot(), event -> {
                write(fixture.source.resolve("b.txt"), "concurrent user b\n");
            }));
        assertEquals("UNKNOWN", failure.progress().get("state"));
        assertEquals(List.of("a.txt"), failure.progress().get("attemptedPaths"));
        assertEquals(List.of(), failure.progress().get("writtenPaths"));
        assertEquals("original a\n", Files.readString(fixture.source.resolve("a.txt")));
        assertEquals("concurrent user b\n", Files.readString(fixture.source.resolve("b.txt")));
    }

    @Test
    void missingReceiptAfterFirstWriteKeepsPartialProgressAndDoesNotReplay() throws Exception {
        Fixture fixture = fixture(false);
        Files.writeString(fixture.work.resolve("a.txt"), "agent a\n");
        Files.writeString(fixture.work.resolve("b.txt"), "agent b\n");
        List<Map<String, Object>> changes = fixture.changes();
        WorkspaceRuntime.IntegrationWriteException failure = assertThrows(WorkspaceRuntime.IntegrationWriteException.class,
            () -> fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes, List.of("a.txt", "b.txt"), fixture.snapshot(), event -> {
                if (List.of("a.txt").equals(event.get("writtenPaths"))) throw new IllegalStateException("persist receipt unavailable");
            }));
        assertEquals(List.of("a.txt"), failure.progress().get("writtenPaths"));
        assertEquals(List.of("a.txt"), failure.progress().get("attemptedPaths"));
        assertEquals("agent a\n", Files.readString(fixture.source.resolve("a.txt")));
        assertEquals("original b\n", Files.readString(fixture.source.resolve("b.txt")));
    }

    @Test
    void externalChangeAfterLastWriteCannotBeReportedAsSuccessfulAdoption() throws Exception {
        Fixture fixture = fixture(false);
        Files.writeString(fixture.work.resolve("a.txt"), "agent a\n");
        List<Map<String, Object>> changes = fixture.changes();
        WorkspaceRuntime.IntegrationWriteException failure = assertThrows(WorkspaceRuntime.IntegrationWriteException.class,
            () -> fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes, List.of("a.txt"), fixture.snapshot(), event -> {
                if (List.of("a.txt").equals(event.get("writtenPaths"))) write(fixture.source.resolve("b.txt"), "user concurrent b\n");
            }));
        assertEquals(List.of("a.txt"), failure.progress().get("writtenPaths"));
        assertEquals("agent a\n", Files.readString(fixture.source.resolve("a.txt")));
        assertEquals("user concurrent b\n", Files.readString(fixture.source.resolve("b.txt")));
    }

    @Test
    void replacingRepositoryDirectoryWithEquivalentCopyFailsOriginalIdentity() throws Exception {
        Fixture fixture = fixture(false);
        Files.writeString(fixture.work.resolve("a.txt"), "agent a\n");
        List<Map<String, Object>> changes = fixture.changes();
        Map<String, Object> expected = fixture.snapshot();
        Path old = fixture.source.resolveSibling("original-source");
        Files.move(fixture.source, old);
        Files.createDirectory(fixture.source);
        try (var files = Files.walk(old)) {
            for (Path path : files.toList()) {
                if (path.equals(old)) continue;
                Path copied = fixture.source.resolve(old.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectory(copied); else Files.copy(path, copied);
            }
        }
        assertEquals(map(expected, "source"), map(fixture.snapshot(), "source"));
        assertNotEquals(expected.get("sourceDirectoryIdentity"), fixture.snapshot().get("sourceDirectoryIdentity"));
        assertThrows(ApiException.class, () -> fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes, List.of("a.txt"), expected, ignored -> {}));
        assertEquals("original a\n", Files.readString(fixture.source.resolve("a.txt")));
    }

    @Test
    void workspaceSelectionRejectsEquivalentRepositoryReplacementBeforePreparation() throws Exception {
        Fixture fixture = fixture(false);
        Map<String, Object> selection = fixture.runtime.selectWorkspace(fixture.source.toString(), obj("strategy", "CLONE"), false, 1);
        Map<String, Object> identity = map(selection, "sourceIdentity");
        assertEquals(fixture.snapshot().get("sourceDirectoryIdentity"), identity.get("sourceDirectoryIdentity"));
        copyRepositoryToNewDirectory(fixture);
        assertEquals(map(selection, "source"), map(fixture.snapshot(), "source"));
        assertThrows(WorkspaceSelectionConflict.class, () -> fixture.runtime.prepareSelected(fixture.source.toString(), "replaced-source-task", false, selection));
        assertThrows(WorkspaceSelectionConflict.class, () -> fixture.runtime.requireWorkspaceSelectionCurrent(fixture.source.toString(), selection));
    }

    @Test
    void legacySelectionWithoutPhysicalIdentityRetainsExistingPreparationCompatibility() throws Exception {
        Fixture fixture = fixture(false);
        Map<String, Object> selection = fixture.runtime.selectWorkspace(fixture.source.toString(), obj("strategy", "CLONE"), false, 1);
        selection.remove("sourceIdentity");
        Map<String, Object> prepared = fixture.runtime.prepareSelected(fixture.source.toString(), "legacy-selection-task", false, selection);
        assertEquals("original a\n", Files.readString(Path.of(str(prepared, "workspace")).resolve("a.txt")));
    }

    @Test
    void linkedWorktreesSharePhysicalRepositoryIdentityAndRetainOwnWorkingDirectories() throws Exception {
        Fixture fixture = fixture(false);
        Map<String, Object> selection = fixture.runtime.selectWorkspace(fixture.source.toString(), obj("strategy", "WORKTREE"), false, 1);
        Map<String, Object> prepared = fixture.runtime.prepareSelected(fixture.source.toString(), "linked-source-task", false, selection);
        Map<String, Object> source = fixture.snapshot(), linked = fixture.runtime.integrationSnapshot(str(prepared, "workspace"));
        assertEquals(source.get("commonDirectoryIdentity"), linked.get("commonDirectoryIdentity"));
        assertEquals(source.get("commonDirectory"), linked.get("commonDirectory"));
        assertNotEquals(source.get("sourceDirectoryIdentity"), linked.get("sourceDirectoryIdentity"));
        assertNotEquals(source.get("gitDirectoryIdentity"), linked.get("gitDirectoryIdentity"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"../outside.txt", ".git/config", ".env", ".", "a.txt/../renamed.txt"})
    void unsafeOrUnnormalizedCandidatePathNeverSavesWriteIntent(String path) throws Exception {
        Fixture fixture = fixture(false);
        Files.writeString(fixture.work.resolve("a.txt"), "agent a\n");
        List<Map<String, Object>> changes = fixture.changes();
        changes.getFirst().put("path", path);
        List<Map<String, Object>> progress = new ArrayList<>();
        assertThrows(RuntimeException.class, () -> fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes, List.of(path), fixture.snapshot(), progress::add));
        assertTrue(progress.isEmpty());
        assertEquals("original a\n", Files.readString(fixture.source.resolve("a.txt")));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void windowsExecutableChangeCannotSilentlyRewriteIndexOrLoseMode() throws Exception {
        Fixture fixture = fixture(false);
        Files.writeString(fixture.work.resolve("a.txt"), "agent a\n");
        List<Map<String, Object>> changes = fixture.changes();
        changes.getFirst().put("afterExecutable", true);
        byte[] index = fixture.index();
        List<Map<String, Object>> progress = new ArrayList<>();
        assertThrows(ApiException.class, () -> fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes, List.of("a.txt"), fixture.snapshot(), progress::add));
        assertTrue(progress.isEmpty());
        assertEquals("original a\n", Files.readString(fixture.source.resolve("a.txt")));
        assertArrayEquals(index, fixture.index());
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void sourceDirectoryJunctionCannotBorrowPhysicalRepositoryIdentity() throws Exception {
        Fixture fixture = fixture(false);
        Path alias = temporary.resolve("source-alias");
        Process process = new ProcessBuilder("node", "-e", "require('node:fs').symlinkSync(process.argv[1], process.argv[2], 'junction')",
            fixture.source.toString(), alias.toString()).redirectErrorStream(true).start();
        assertTrue(process.waitFor(20, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
        assertThrows(IllegalArgumentException.class, () -> fixture.runtime.integrationSnapshot(alias.toString()));
        assertEquals("original a\n", Files.readString(fixture.source.resolve("a.txt")));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void sourceDirectorySymbolicLinkCannotBorrowPhysicalRepositoryIdentity() throws Exception {
        Fixture fixture = fixture(false);
        Path alias = temporary.resolve("source-alias");
        Files.createSymbolicLink(alias, fixture.source);
        assertThrows(IllegalArgumentException.class, () -> fixture.runtime.integrationSnapshot(alias.toString()));
    }

    @Test
    void ordinarySourceUnderParentDirectoryAliasUsesCanonicalPhysicalIdentity() throws Exception {
        Fixture fixture = fixture(false);
        Path alias = temporary.resolve("parent-alias");
        createDirectoryAlias(fixture.source.getParent(), alias);
        Path supplied = alias.resolve(fixture.source.getFileName());
        Map<String, Object> expected = fixture.snapshot();
        assertEquals(expected, fixture.runtime.integrationSnapshot(supplied.toString()));
        Files.writeString(fixture.work.resolve("a.txt"), "agent a\n");
        List<Map<String, Object>> changes = fixture.changes();
        byte[] index = fixture.index();
        fixture.runtime.applyIntegrationFiles(supplied.toString(), changes, List.of("a.txt"), expected, ignored -> {});
        assertEquals("agent a\n", Files.readString(fixture.source.resolve("a.txt")));
        assertArrayEquals(index, fixture.index());
    }

    @Test
    void redirectedParentDirectoryAliasCannotApplyToAnotherPhysicalRepository() throws Exception {
        Fixture fixture = fixture(false);
        Path alias = temporary.resolve("parent-alias");
        createDirectoryAlias(fixture.source.getParent(), alias);
        Path supplied = alias.resolve(fixture.source.getFileName());
        Map<String, Object> expected = fixture.runtime.integrationSnapshot(supplied.toString());
        Files.writeString(fixture.work.resolve("a.txt"), "agent a\n");
        List<Map<String, Object>> changes = fixture.changes();
        Path replacementParent = Files.createDirectory(temporary.resolve("replacement-parent"));
        Path replacementSource = replacementParent.resolve(fixture.source.getFileName());
        copyDirectory(fixture.source, replacementSource);
        Files.delete(alias);
        createDirectoryAlias(replacementParent, alias);
        Map<String, Object> redirected = fixture.runtime.integrationSnapshot(supplied.toString());
        assertEquals(map(expected, "source"), map(redirected, "source"));
        assertNotEquals(expected.get("sourceDirectoryIdentity"), redirected.get("sourceDirectoryIdentity"));
        List<Map<String, Object>> progress = new ArrayList<>();
        assertThrows(ApiException.class, () -> fixture.runtime.applyIntegrationFiles(supplied.toString(), changes, List.of("a.txt"), expected, progress::add));
        assertTrue(progress.isEmpty());
        assertEquals("original a\n", Files.readString(fixture.source.resolve("a.txt")));
        assertEquals("original a\n", Files.readString(replacementSource.resolve("a.txt")));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void executableRemovalIsAppliedWithoutMutatingIndex() throws Exception {
        Fixture fixture = fixture(false);
        Set<PosixFilePermission> executable = new HashSet<>(Files.getPosixFilePermissions(fixture.source.resolve("a.txt")));
        executable.add(PosixFilePermission.OWNER_EXECUTE);
        Files.setPosixFilePermissions(fixture.source.resolve("a.txt"), executable);
        Files.setPosixFilePermissions(fixture.work.resolve("a.txt"), executable);
        Map<String, Object> before = fixture.runtime.captureCheckpoint(fixture.work.toString(), fixture.task, obj("kind", "BASELINE"));
        fixture.baseline = fixture.runtime.checkpointManifest(fixture.task, str(before, "id"), str(before, "manifestSha256"));
        Set<PosixFilePermission> normal = new HashSet<>(executable);
        normal.remove(PosixFilePermission.OWNER_EXECUTE);
        Files.setPosixFilePermissions(fixture.work.resolve("a.txt"), normal);
        List<Map<String, Object>> changes = fixture.changes();
        byte[] index = fixture.index();
        fixture.runtime.applyIntegrationFiles(fixture.source.toString(), changes, List.of("a.txt"), fixture.snapshot(), ignored -> {});
        assertFalse(Files.isExecutable(fixture.source.resolve("a.txt")));
        assertArrayEquals(index, fixture.index());
    }

    private Fixture fixture(boolean dirty) throws Exception {
        Path base = Files.createTempDirectory(temporary, "integration-");
        Path source = Files.createDirectory(base.resolve("source")).toRealPath();
        WorkspaceRuntime runtime = new WorkspaceRuntime(new ObjectMapper(), base.resolve("data").toString());
        runtime.git(source, "init", "--initial-branch=main");
        runtime.git(source, "config", "user.name", "Integration Fixture");
        runtime.git(source, "config", "user.email", "fixture@example.invalid");
        Files.writeString(source.resolve("a.txt"), "original a\n");
        Files.writeString(source.resolve("b.txt"), "original b\n");
        Files.createDirectory(source.resolve("tree"));
        Files.writeString(source.resolve("tree/child.txt"), "original child\n");
        Files.writeString(source.resolve(".gitignore"), "*.tmp\n");
        runtime.git(source, "add", ".");
        runtime.git(source, "commit", "-m", "baseline");
        if (dirty) {
            Files.writeString(source.resolve("a.txt"), "user staged a\n");
            runtime.git(source, "add", "a.txt");
            Files.writeString(source.resolve("a.txt"), "user working a\n");
        }
        String task = UUID.randomUUID().toString();
        Map<String, Object> selection = runtime.selectWorkspace(source.toString(), obj("strategy", "CLONE"), dirty, 1);
        Map<String, Object> prepared = runtime.prepareSelected(source.toString(), task, dirty, selection);
        Path work = Path.of(str(prepared, "workspace"));
        Map<String, Object> checkpoint = runtime.captureCheckpoint(work.toString(), task, obj("kind", "BASELINE"));
        Map<String, Object> baseline = runtime.checkpointManifest(task, str(checkpoint, "id"), str(checkpoint, "manifestSha256"));
        return new Fixture(runtime, source, work, task, baseline);
    }

    private static final class Fixture {
        final WorkspaceRuntime runtime;
        final Path source;
        final Path work;
        final String task;
        Map<String, Object> baseline;

        Fixture(WorkspaceRuntime runtime, Path source, Path work, String task, Map<String, Object> baseline) {
            this.runtime = runtime;
            this.source = source;
            this.work = work;
            this.task = task;
            this.baseline = baseline;
        }

        String git(String... arguments) { return runtime.git(source, arguments); }
        Map<String, Object> snapshot() { return runtime.integrationSnapshot(source.toString()); }
        byte[] index() throws Exception { return Files.readAllBytes(source.resolve(git("rev-parse", "--git-path", "index").strip())); }

        List<Map<String, Object>> changes() {
            Map<String, Object> checkpoint = runtime.captureCheckpoint(work.toString(), task, obj("kind", "RESULT"));
            Map<String, Object> result = runtime.checkpointManifest(task, str(checkpoint, "id"), str(checkpoint, "manifestSha256"));
            List<Map<String, Object>> changes = new ArrayList<>();
            Set<String> names = new TreeSet<>();
            for (Map<String, Object> file : objects(baseline.get("files"))) names.add(str(file, "path"));
            for (Map<String, Object> file : objects(result.get("files"))) names.add(str(file, "path"));
            for (String path : names) {
                Map<String, Object> before = file(baseline, path), after = file(result, path);
                if (bool(before, "exists", false) == bool(after, "exists", false) && str(before, "sha256").equals(str(after, "sha256"))
                        && bool(before, "executable", false) == bool(after, "executable", false)) continue;
                changes.add(obj("path", path, "beforeExists", bool(before, "exists", false), "beforeSha256", str(before, "sha256"),
                    "beforeExecutable", bool(before, "executable", false), "afterExists", bool(after, "exists", false),
                    "afterSha256", str(after, "sha256"), "afterExecutable", bool(after, "executable", false), "afterBlob", str(after, "blob")));
            }
            return changes;
        }

        private Map<String, Object> file(Map<String, Object> manifest, String path) {
            return objects(manifest.get("files")).stream().filter(value -> path.equals(str(value, "path"))).findFirst().orElse(Map.of());
        }
    }

    private static String read(Path path) {
        try { return Files.readString(path); }
        catch (Exception exception) { throw new IllegalStateException(exception); }
    }

    private static void copyRepositoryToNewDirectory(Fixture fixture) throws Exception {
        Path old = fixture.source.resolveSibling("copy-source-original");
        Files.move(fixture.source, old);
        copyDirectory(old, fixture.source);
    }

    private static void copyDirectory(Path source, Path target) throws Exception {
        Files.createDirectory(target);
        try (var files = Files.walk(source)) {
            for (Path path : files.toList()) {
                if (path.equals(source)) continue;
                Path copied = target.resolve(source.relativize(path));
                if (Files.isDirectory(path)) Files.createDirectory(copied); else Files.copy(path, copied);
            }
        }
    }

    private static void createDirectoryAlias(Path target, Path alias) throws Exception {
        if (!System.getProperty("os.name", "").startsWith("Windows")) {
            Files.createSymbolicLink(alias, target);
            return;
        }
        Process process = new ProcessBuilder("node", "-e", "require('node:fs').symlinkSync(process.argv[1], process.argv[2], 'junction')",
            target.toString(), alias.toString()).redirectErrorStream(true).start();
        assertTrue(process.waitFor(20, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
    }

    private static void write(Path path, String value) {
        try { Files.writeString(path, value); }
        catch (Exception exception) { throw new IllegalStateException(exception); }
    }
}
