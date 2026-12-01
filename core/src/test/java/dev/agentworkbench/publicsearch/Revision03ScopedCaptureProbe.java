package dev.agentworkbench.publicsearch;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.agentworkbench.Json.obj;

/**
 * 独立探针核对范围外属性故障、必要祖先和授权文件边界。
 */
public final class Revision03ScopedCaptureProbe {
    private Revision03ScopedCaptureProbe() { }

    public static void verify(Path root) throws Exception {
        Path work = Files.createDirectories(root);
        write(work, "src/A.java", "class A {}\n");
        TaskQueryPolicy glob = policy("**/*.java");
        TextSnapshotCapture.Snapshot baseline = new TextSnapshotCapture().capture(work, glob);
        write(work, ".env", "private\n");
        write(work, "notes.txt", "private\n");
        AtomicBoolean env = new AtomicBoolean(), note = new AtomicBoolean();
        TextSnapshotCapture.Snapshot projected = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) throws IOException {
                if (path.equals(".env")) { env.set(true); throw new IOException("hidden"); }
                if (path.equals("notes.txt")) { note.set(true); throw new IOException("hidden"); }
            }
        }).capture(work, glob);
        require(env.get() && note.get(), "ordinary path attribute failures were not injected");
        require(baseline.status().equals(projected.status()) && baseline.coverage().equals(projected.coverage()), "ordinary file changed scoped coverage");
        require(baseline.gaps().equals(projected.gaps()) && baseline.manifestDigest().equals(projected.manifestDigest()), "ordinary file changed the public manifest");

        Path ancestor = Files.createDirectories(root.resolve("ancestor/src/deep"));
        write(ancestor.getParent().getParent(), "src/deep/A.java", "class A {}\n");
        TextSnapshotCapture.Snapshot missing = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) throws IOException { if (path.equals("src")) throw new IOException("hidden"); }
        }).capture(root.resolve("ancestor"), policy("src/deep/A.java"));
        require(!missing.coverage().enumerationComplete() && missing.gaps().contains("READ_ATTRIBUTES_FAILED"), "required directory failure was not retained");
        require(missing.entries().isEmpty(), "required directory failure disclosed a path");

        Path exact = Files.createDirectories(root.resolve("exact"));
        write(exact, "src/A.java", "class A {}\n");
        TextSnapshotCapture.Snapshot failed = new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), new TextSnapshotCapture.Observation() {
            @Override public void beforeAttributes(String path) throws IOException { if (path.equals("src/A.java")) throw new IOException("hidden"); }
        }).capture(exact, policy("src/A.java"));
        require(failed.coverage().enumerationComplete() && failed.coverage().failedCount() == 1, "authorized file failure semantics changed");
        require(failed.entries().getFirst().state() == TextSnapshotCapture.State.FAILED, "authorized failure entry is missing");
        System.out.println("REVISION03_PROBE_OK outOfScope=INVARIANT ancestor=ENUMERATION_GAP authorized=FAILED_ENTRY");
    }

    private static TaskQueryPolicy policy(String pattern) {
        Map<String, Object> contract = obj("id", "revision03-probe", "version", 1, "confirmed", true,
            "scope", List.of(pattern), "permissions", List.of("read", "search"));
        return TaskQueryPolicy.resolve(contract, obj("version", 1,
            "queryPermissions", TaskQueryPolicy.snapshot(contract, 1)));
    }

    private static void write(Path root, String relative, String value) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, value, StandardCharsets.UTF_8);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
