package dev.agentworkbench.publicsearch;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.ApiException;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.*;

class TaskQueryWorkspaceVerifierTest {
    @TempDir Path directory;
    private static final ObjectMapper JSON = new ObjectMapper();

    @BeforeEach
    void canonicalTemporaryRoot() throws Exception { directory = directory.toRealPath(); }

    @Test
    void verifiesDefaultPreparedCloneWithoutInventingOwnership() throws Exception {
        Fixture fixture = new Fixture(""); int prior = fixture.fingerprints.get();
        Map<String, Object> first = fixture.verify();
        assertEquals("LEGACY_READY_CLONE", first.get("kind")); assertEquals(fixture.workspace.toString(), first.get("path"));
        assertEquals(QueryAuthorityJson.digest(first), QueryAuthorityJson.digest(fixture.verify()));
        assertEquals(prior, fixture.fingerprints.get(), "query authority must not fingerprint files outside query scope");
    }

    @Test
    void verifiesSelectedCloneAndRejectsChangedOwnershipReceipt() throws Exception {
        Fixture fixture = new Fixture("CLONE"); assertEquals("SELECTED", fixture.verify().get("kind"));
        Map<String, Object> ownership = new java.util.LinkedHashMap<>(QueryAuthorityJson.object(fixture.task.get("workspaceOwnership"), "workspaceOwnership"));
        ownership.put("owner", "forged-owner"); fixture.task.put("workspaceOwnership", ownership);
        assert409(fixture::verify);
    }

    @Test
    void verifiesLockedDetachedWorktreeAndRejectsLostLock() throws Exception {
        Fixture fixture = new Fixture("WORKTREE"); assertEquals("SELECTED", fixture.verify().get("kind"));
        git(fixture.source, "worktree", "unlock", fixture.workspace.toString()); assert409(fixture::verify);
    }

    @Test
    void missingOrNonReadyReceiptCannotFallBackToSourceRoot() throws Exception {
        Fixture fixture = new Fixture(""); Path receipt = fixture.workspace.getParent().resolve("preparation.json");
        Map<String, Object> changed = JSON.readValue(Files.readString(receipt), new com.fasterxml.jackson.core.type.TypeReference<>() { });
        changed.put("state", "PREPARED"); Files.writeString(receipt, JSON.writeValueAsString(changed)); assert409(fixture::verify);
        Files.delete(receipt); assert409(fixture::verify);
        assert409(() -> fixture.verifier.verify(new QueryAuthorityResolver.TaskWorkspace("task", fixture.source.toString(), fixture.source.toString(), fixture.task)));
    }

    @Test
    void defaultCloneRejectsCrossTaskAndSharedGitMarker() throws Exception {
        Fixture fixture = new Fixture("");
        assert409(() -> fixture.verifier.verify(new QueryAuthorityResolver.TaskWorkspace("another", fixture.workspace.toString(), fixture.source.toString(), fixture.task)));
        Path marker = fixture.workspace.resolve(".git"); Path displaced = fixture.workspace.resolve(".saved-git");
        Files.move(marker, displaced); Files.writeString(marker, "gitdir: " + fixture.source.resolve(".git") + "\n");
        assert409(fixture::verify);
    }

    private final class Fixture {
        final Path source = Files.createDirectories(directory.resolve("source")).toRealPath();
        final Path data = Files.createDirectories(directory.resolve("data")).toRealPath();
        final AtomicInteger fingerprints = new AtomicInteger();
        final WorkspaceRuntime runtime = new WorkspaceRuntime(JSON, data.toString()) {
            @Override public String fingerprint(String workspace) { fingerprints.incrementAndGet(); return super.fingerprint(workspace); }
        };
        final Map<String, Object> task;
        final Path workspace;
        final TaskQueryWorkspaceVerifier verifier = new TaskQueryWorkspaceVerifier(data, runtime);

        Fixture(String strategy) throws Exception {
            Files.createDirectories(source.resolve("src")); Files.writeString(source.resolve("src/main.java"), "class Main {}\n");
            git(source, "init"); git(source, "config", "user.name", "task-query-fixture"); git(source, "config", "user.email", "task-query-fixture@localhost");
            git(source, "add", "."); git(source, "commit", "-m", "query fixture");
            if (strategy.isEmpty()) task = runtime.prepare(source.toString(), "task", false);
            else {
                Map<String, Object> selected = runtime.selectWorkspace(source.toString(), obj("strategy", strategy, "ref", "HEAD"), false, 1);
                task = runtime.prepareSelected(source.toString(), "task", false, selected);
            }
            task.put("id", "task"); workspace = Path.of((String) task.get("workspace"));
        }

        Map<String, Object> verify() { return verifier.verify(new QueryAuthorityResolver.TaskWorkspace("task", workspace.toString(), source.toString(), task)); }
    }

    private static void git(Path cwd, String... args) throws Exception {
        var command = new java.util.ArrayList<>(java.util.List.of("git", "-c", "core.longpaths=true", "-c", "core.hooksPath=/dev/null")); command.addAll(java.util.List.of(args));
        Process process = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true).start();
        byte[] output = process.getInputStream().readAllBytes(); assertTrue(process.waitFor(20, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), new String(output, StandardCharsets.UTF_8));
    }

    private static void assert409(org.junit.jupiter.api.function.Executable action) { assertEquals(409, assertThrows(ApiException.class, action).status()); }
}
