package dev.agentworkbench.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GitCommandStreamTest {
    /**
     * Git 已返回时，原子进程可能仍持有两条输出管道。等待其自然关闭并核对最后一段输出。
     */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    void waitsForInheritedGitPipesWithoutReplayingTheCommand(@TempDir Path directory) throws Exception {
        WorkspaceRuntime runtime = new WorkspaceRuntime(new ObjectMapper(), directory.resolve("data").toString());
        Path root = Files.createDirectory(directory.resolve("project"));
        runtime.git(root, "init", "--quiet");
        Files.writeString(root.resolve("parent.cjs"), """
            const { spawn } = require('node:child_process');
            require('node:fs').appendFileSync('runs', 'x');
            process.stdout.write('first');
            const child = spawn(process.execPath, ['tail.cjs'], {
                detached: true, windowsHide: true, stdio: ['ignore', 'inherit', 'inherit']
            });
            child.unref();
            """);
        Files.writeString(root.resolve("tail.cjs"), """
            setTimeout(() => {
                process.stderr.write('finished');
                process.stdout.write('-last');
            }, 5000);
            """);

        String output = runtime.git(root, "-c", "alias.delayed=!node parent.cjs", "delayed");
        assertEquals("first-last", output);
        assertEquals("x", Files.readString(root.resolve("runs")));
    }
}
