package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.SourceObjectStore;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkbenchEngineSourceRootTest {
    @TempDir Path directory;

    @Test
    void productionEngineResolvesTheOwnedDataRootAliasWithoutWeakeningObjectStoreChecks() throws Exception {
        Path temporary = directory.toRealPath();
        Path data = Files.createDirectory(temporary.resolve("data")).toRealPath();
        Path alias = temporary.resolve("data-alias");
        try {
            createDirectoryAlias(alias, data);
            assertNotEquals(data, alias);
            assertEquals(data, alias.toRealPath());
            var rejected = assertThrows(SourceObjectStore.StorageException.class, () -> new SourceObjectStore(alias));
            assertEquals(SourceObjectStore.Reason.CORRUPT_OR_UNAVAILABLE, rejected.reason());
            Path snapshots = data.resolve("source-snapshots");
            assertFalse(Files.exists(snapshots, LinkOption.NOFOLLOW_LINKS));

            ObjectMapper mapper = new ObjectMapper();
            try (ExecutionStore store = new ExecutionStore(mapper, alias.toString())) {
                assertEquals(alias, store.directory());
                assertEquals(data, store.directory().toRealPath());
                WorkspaceRuntime runtime = new WorkspaceRuntime(mapper, alias.toString());
                WorkbenchEngine engine = null;
                try {
                    WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
                    catalog.defaults();
                    engine = new WorkbenchEngine(store, catalog, runtime, new ResourceManager(), mapper);
                    assertTrue(Files.isDirectory(snapshots, LinkOption.NOFOLLOW_LINKS));
                    assertEquals(snapshots, snapshots.toRealPath());
                    assertEquals(snapshots, alias.resolve("source-snapshots").toRealPath());
                    assertTrue(store.list("task").isEmpty());
                    assertTrue(store.list("taskExecution").isEmpty());
                    assertTrue(store.list("dispatchAction").isEmpty());
                } finally {
                    try { if (engine != null) engine.shutdown(); }
                    finally { runtime.closeWorkspaceWrites(); }
                }
            }
        } finally { Files.deleteIfExists(alias); }
    }

    /**
     * 必须实建目录别名；权限或命令故障直接使回归失败。
     */
    private static void createDirectoryAlias(Path alias, Path target) throws Exception {
        if (System.getProperty("os.name", "").startsWith("Windows")) {
            Process process = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", alias.toString(), target.toString())
                .redirectErrorStream(true).start();
            try {
                assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Directory junction fixture creation timed out");
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertEquals(0, process.exitValue(), output);
            } finally { if (process.isAlive()) process.destroyForcibly(); }
        } else Files.createSymbolicLink(alias, target);
        assertTrue(Files.exists(alias, LinkOption.NOFOLLOW_LINKS));
        assertEquals(target, alias.toRealPath());
    }
}
