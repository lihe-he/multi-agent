package dev.agentworkbench;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

/**
 * 公共查询监管测试的真实子进程；只排空输入、输出固定回执或等待取消。
 */
public final class QueryAnalysisFixtureMain {
    public static void main(String[] args) throws Exception {
        System.in.readAllBytes();
        if ("hold".equals(args[0])) {
            Files.writeString(Path.of(args[2]), Long.toString(ProcessHandle.current().pid()));
            Thread.sleep(120_000);
            return;
        }
        System.out.print(new String(Base64.getDecoder().decode(args[1]), StandardCharsets.UTF_8));
        System.out.print('\n');
        System.out.flush();
    }
}
