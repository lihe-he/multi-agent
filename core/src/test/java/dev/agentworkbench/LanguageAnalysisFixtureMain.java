package dev.agentworkbench;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 固定测试进程只实现受控管道行为，不接收可执行命令。
 */
public final class LanguageAnalysisFixtureMain {
    public static void main(String[] args) throws Exception {
        String mode = args[0];
        if ("no-read".equals(mode)) { Thread.sleep(120_000); return; }
        if ("child".equals(mode)) {
            Path ready = Path.of(args[1]);
            Path pending = ready.resolveSibling(ready.getFileName() + ".pending");
            Files.writeString(pending, Long.toString(ProcessHandle.current().pid()));
            Files.move(pending, ready, StandardCopyOption.ATOMIC_MOVE);
            Thread.sleep(120_000); return;
        }
        byte[] input = System.in.readAllBytes();
        switch (mode) {
            case "echo" -> System.out.write(input);
            case "stderr" -> { System.err.write(new byte[256 * 1024]); System.err.flush(); System.out.write(input); }
            case "nonzero" -> { System.out.write(input); System.out.write('\n'); System.out.flush(); System.exit(7); }
            case "invalid-utf8" -> System.out.write(new byte[] {(byte) 0xc3, 0x28});
            case "duplicate" -> System.out.print("{\"schemaVersion\":1,\"schemaVersion\":1,\"requestId\":\"request-1\",\"snapshotId\":\"snapshot-1\",\"generationId\":\"generation-1\"}");
            case "trailing" -> { System.out.write(input); System.out.print("{}"); }
            case "wrong-identity" -> System.out.print(new String(input, StandardCharsets.UTF_8).replace("request-1", "request-2"));
            case "no-newline" -> { System.out.write(input); System.out.flush(); return; }
            case "response-hang" -> { System.out.write(input); System.out.write('\n'); System.out.flush(); Thread.sleep(120_000); return; }
            case "flood" -> { while (true) { System.out.write(new byte[8192]); System.out.flush(); } }
            case "descendant" -> {
                Path ready = Path.of(args[1]), release = Path.of(args[2]);
                String java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
                String classes = Path.of(LanguageAnalysisFixtureMain.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
                new ProcessBuilder(List.of(java, "-cp", classes, LanguageAnalysisFixtureMain.class.getName(), "child", ready.toString())).inheritIO().start();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (!Files.exists(release)) {
                    if (System.nanoTime() >= deadline) throw new IllegalStateException("Fixture release was not delivered");
                    Thread.sleep(10);
                }
                System.out.write(input);
            }
            default -> throw new IllegalArgumentException("Unknown fixed fixture mode");
        }
        System.out.write('\n'); System.out.flush();
    }
}
