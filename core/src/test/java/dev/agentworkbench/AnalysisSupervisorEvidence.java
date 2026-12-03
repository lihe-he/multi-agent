package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinNT;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import static dev.agentworkbench.Json.*;

/**
 * 原后代清理用例的有界只读现场；输出位于 target，不移动或删除被测目录。
 */
final class AnalysisSupervisorEvidence {
    private final ObjectMapper mapper = new ObjectMapper();
    private final Path output;
    private final Path temporary;
    private final Path ready;
    private final Path release;
    private final Map<String, ObservedProcess> processes = new LinkedHashMap<>();
    private int sequence;

    private record ObservedProcess(long pid, String birth, ProcessHandle handle, CompletableFuture<ProcessHandle> onExit) { }

    AnalysisSupervisorEvidence(Path temporary, Path ready, Path release) throws Exception {
        this.temporary = temporary; this.ready = ready; this.release = release;
        Path testClasses = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
        Path target = testClasses.getParent();
        if (!"test-classes".equals(testClasses.getFileName().toString()) || !"target".equals(target.getFileName().toString())) throw new IOException("无法确定独立测试证据目录");
        output = Files.createTempDirectory(target, "analysis-supervisor-evidence-").toRealPath();
        write("start", obj("schemaVersion", 1, "test", "LanguageAnalysisSupervisorTest.observedChildOutlivingRootCannotDeliverAnEarlyResponse",
            "temporaryDirectory", temporary.toString(), "ready", ready.toString(), "release", release.toString(),
            "javaVersion", System.getProperty("java.version"), "osName", System.getProperty("os.name"),
            "scope", "READ_ONLY_BOUNDED_OBSERVATIONS; ORIGINAL_CWD_TIMEOUT_ASSERTIONS_AND_JUNIT_CLEANUP_UNCHANGED; NO_LOCK_OWNER_INFERRED"));
    }

    void capture(String phase, ExecutionStore store, ResourceManager resources, LanguageAnalysisSupervisor.Run run, boolean storeOpen) throws Exception {
        Map<String, Object> evidence = obj("schemaVersion", 1, "phase", phase, "recordedAt", now(), "corePid", ProcessHandle.current().pid(),
            "resourceSnapshot", resources.snapshot(), "temporaryDirectory", directory(temporary), "ready", file(ready), "release", file(release), "storeOpen", storeOpen);
        List<Map<String, Object>> sessions = new ArrayList<>();
        if (storeOpen) {
            if (run != null && !run.sessionId().isBlank()) sessions.add(store.get("processSession", run.sessionId()));
            else sessions.addAll(store.list("processSession"));
            List<Map<String, Object>> sessionFacts = new ArrayList<>();
            for (Map<String, Object> session : sessions.stream().limit(4).toList()) {
                List<Map<String, Object>> observations = store.processObservations(str(session, "id"));
                observe("root", numeric(session, "pid"), str(session, "processStartedAt"));
                sessionFacts.add(obj("session", session, "observations", observations.stream().limit(32).toList(),
                    "observationCount", observations.size(), "observationsTruncated", observations.size() > 32));
            }
            evidence.put("processSessions", sessionFacts);
        }
        if (Files.isRegularFile(ready, LinkOption.NOFOLLOW_LINKS) && Files.size(ready) > 0 && Files.size(ready) <= 128) {
            String value = Files.readString(ready).trim(); evidence.put("readyValue", value);
            if (value.matches("[1-9][0-9]{0,10}")) {
                long pid = Long.parseLong(value);
                String birth = ProcessHandle.of(pid).flatMap(handle -> handle.info().startInstant()).map(Instant::toString).orElse("");
                observe("exactReadyChild", pid, birth);
            }
        }
        evidence.put("processes", processes.entrySet().stream().map(entry -> process(entry.getKey(), entry.getValue())).toList());
        Path analysis = store.directory().resolve("analysis");
        evidence.put("analysisDirectory", directory(analysis));
        List<Map<String, Object>> operationDirectories = new ArrayList<>();
        if (Files.isDirectory(analysis, LinkOption.NOFOLLOW_LINKS)) {
            try (var entries = Files.newDirectoryStream(analysis)) {
                for (Path path : entries) {
                    if (operationDirectories.size() == 8) { evidence.put("operationDirectoriesTruncated", true); break; }
                    operationDirectories.add(directory(path));
                }
            }
        }
        evidence.put("operationDirectories", operationDirectories);
        if (run != null) {
            var future = run.result(); evidence.put("resultDone", future.isDone()); evidence.put("sessionId", run.sessionId());
            if (future.isDone() && !future.isCompletedExceptionally()) {
                var result = future.getNow(null);
                if (result != null) evidence.put("result", obj("outcome", result.outcome(), "cleanup", result.cleanup(), "responsePresent", !result.response().isEmpty(), "receipt", result.receipt()));
            }
            evidence.put("resultCompletedExceptionally", future.isCompletedExceptionally());
        }
        write(phase, evidence);
    }

    private void observe(String role, long pid, String birth) {
        if (pid < 1) return;
        ObservedProcess previous = processes.get(role);
        if (previous != null && previous.pid() == pid) return;
        ProcessHandle handle = ProcessHandle.of(pid).orElse(null);
        String currentBirth = handle == null ? "" : handle.info().startInstant().map(Instant::toString).orElse("");
        if (birth.isBlank()) birth = currentBirth;
        CompletableFuture<ProcessHandle> exit = handle != null && !birth.isBlank() && birth.equals(currentBirth) ? handle.onExit() : null;
        processes.put(role, new ObservedProcess(pid, birth, handle, exit));
    }

    private Map<String, Object> process(String role, ObservedProcess original) {
        ProcessHandle current = ProcessHandle.of(original.pid()).orElse(null);
        String birth = current == null ? "" : current.info().startInstant().map(Instant::toString).orElse("");
        Map<String, Object> facts = obj("role", role, "pid", original.pid(), "originalBirth", original.birth(),
            "currentHandlePresent", current != null, "currentAlive", current != null && current.isAlive(), "currentBirth", birth,
            "originalBirthMatchesCurrent", !original.birth().isBlank() && original.birth().equals(birth),
            "originalHandleAlive", original.handle() != null && original.handle().isAlive(), "originalOnExitRegistered", original.onExit() != null);
        if (original.onExit() != null) facts.putAll(obj("originalOnExitDone", original.onExit().isDone(), "originalOnExitExceptional", original.onExit().isCompletedExceptionally()));
        if (System.getProperty("os.name", "").startsWith("Windows")) facts.put("windowsOriginalHandle", windows(original));
        return facts;
    }

    private Map<String, Object> windows(ObservedProcess original) {
        WinNT.HANDLE handle = null;
        try {
            handle = Kernel32.INSTANCE.OpenProcess(0x00100000 | 0x1000, false, (int) original.pid());
            if (handle == null) return obj("state", "NOT_OPENED", "error", Kernel32.INSTANCE.GetLastError());
            var creation = new WinBase.FILETIME(); var exit = new WinBase.FILETIME(); var kernel = new WinBase.FILETIME(); var user = new WinBase.FILETIME();
            if (!Kernel32.INSTANCE.GetProcessTimes(handle, creation, exit, kernel, user)) return obj("state", "BIRTH_UNAVAILABLE", "error", Kernel32.INSTANCE.GetLastError());
            String birth = Instant.ofEpochMilli(creation.toTime()).toString();
            if (original.birth().isBlank() || !original.birth().equals(birth)) return obj("state", "ORIGINAL_BIRTH_NOT_CONFIRMED", "handleBirth", birth);
            int wait = Kernel32.INSTANCE.WaitForSingleObject(handle, 0);
            return obj("state", "ORIGINAL_BIRTH_CONFIRMED", "handleBirth", birth, "waitMillis", 0, "waitResult", Integer.toUnsignedLong(wait), "signaled", wait == 0,
                "error", wait == -1 ? Kernel32.INSTANCE.GetLastError() : 0);
        } catch (RuntimeException | LinkageError unavailable) {
            return obj("state", "UNAVAILABLE", "errorType", unavailable.getClass().getName());
        } finally { if (handle != null) Kernel32.INSTANCE.CloseHandle(handle); }
    }

    private Map<String, Object> directory(Path path) throws IOException {
        Map<String, Object> facts = obj("path", path.toString(), "exists", Files.exists(path, LinkOption.NOFOLLOW_LINKS));
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return facts;
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        facts.putAll(obj("fileKey", String.valueOf(attributes.fileKey()), "lastModifiedAt", attributes.lastModifiedTime().toString()));
        List<String> children = new ArrayList<>();
        try (var entries = Files.newDirectoryStream(path)) {
            for (Path child : entries) { if (children.size() == 32) { facts.put("childrenTruncated", true); break; } children.add(child.getFileName().toString()); }
        }
        facts.put("children", children); return facts;
    }

    private Map<String, Object> file(Path path) throws IOException {
        return obj("path", path.toString(), "exists", Files.exists(path, LinkOption.NOFOLLOW_LINKS),
            "bytes", Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ? Files.size(path) : -1);
    }

    private long numeric(Map<String, Object> value, String field) { return value.get(field) instanceof Number number ? number.longValue() : 0; }

    private void write(String phase, Map<String, Object> evidence) throws IOException {
        evidence.putIfAbsent("recordedAt", now());
        Files.write(output.resolve(String.format("%02d-%s.json", ++sequence, phase)), mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(evidence), StandardOpenOption.CREATE_NEW);
    }
}
