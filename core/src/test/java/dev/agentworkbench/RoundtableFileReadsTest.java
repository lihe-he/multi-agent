package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceContentSnapshot;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static dev.agentworkbench.Json.id;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RoundtableFileReadsTest {
    private static final String VERSION = "7".repeat(64);
    private static final String SHA256 = "a".repeat(64);
    private static final String PATH = "src/讨论.txt";
    private final WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);
    private final List<Map<String, Object>> entries = new ArrayList<>();
    private final Map<String, WorkspaceContentSnapshot.File> files = new HashMap<>();
    private final Map<String, Object> operation = obj("id", id(), "taskId", id(), "agentRunId", id(), "kind", "MODEL",
        "state", "DISPATCHED", "stage", "proposal-architect", "workerLeaseId", id(), "workerId", id(), "workerEpoch", 1);
    private final Map<String, Object> permissions = obj("capabilities", List.of("read"), "readScopeLayers", List.of(List.of("**")));
    private ExecutionStore store;
    private String workspace;
    private Map<String, Object> run;

    @BeforeEach
    void open(@TempDir Path directory) throws Exception {
        workspace = directory.resolve("work").toString();
        store = new ExecutionStore(new ObjectMapper(), directory.toString());
        store.put("task", obj("id", operation.get("taskId"), "mode", "ROUNDTABLE", "roundtableHandoffVersion", 3, "workspace", workspace));
        operation.putAll(obj("target", workspace, "workingDirectory", workspace));
        run = obj("id", operation.get("agentRunId"), "operationId", operation.get("id"), "taskId", operation.get("taskId"),
            "rootTaskId", operation.get("taskId"), "workspace", workspace, "state", "RUNNING", "readOnly", true, "inputVersion", VERSION,
            "engine", "API", "kind", "PROPOSAL", "stage", operation.get("stage"), "permissions", permissions,
            "workerLeaseId", operation.get("workerLeaseId"), "workerId", operation.get("workerId"), "workerEpoch", 1);
        when(runtime.fileToolJournal(workspace)).thenReturn(obj("journalPresent", true, "workspace", workspace, "operations", entries));
        when(runtime.contentSnapshot(workspace)).thenAnswer(call -> new WorkspaceContentSnapshot(VERSION, "sha1", files));
    }

    @AfterEach
    void close() throws Exception { store.close(); }

    @ParameterizedTest
    @CsvSource({"PROPOSAL,proposal-architect", "CRITIQUE,critique-tester", "SYNTHESIS,synthesis"})
    void bindsOneOriginalReceiptPerPathWithoutExposingContentOrWorkspace(String kind, String stage) {
        operation.put("stage", stage);
        run.putAll(obj("stage", stage, "kind", kind));
        read(PATH);
        read(PATH);
        var first = entries.getFirst();
        first.put("journalWorkspace", workspace);
        var expected = obj("fileOperationId", first.get("id"), "modelRequestId", first.get("modelRequestId"), "sha256", SHA256,
            "receiptDigest", SourceRetrievalDiagnostics.canonicalDigest(first));
        entries.addFirst(entries.removeLast());
        assertEquals(Map.of(PATH, expected), verified());
        verify(runtime, times(1)).contentSnapshot(workspace);
    }

    @Test
    void handoffRechecksTheExactOriginalEvenWhenAnotherReadHasTheSameContent() {
        var original = read(PATH);
        var reads = verified();
        assertEquals(Set.of(PATH), reads.keySet());
        read(PATH);
        operation.put("state", "ACKNOWLEDGED");
        store.put("operation", operation);
        var inputs = List.of(obj("operationId", operation.get("id"), "agentRunId", run.get("id"), "stage", run.get("stage"),
            "roundtable", obj("fileReads", reads)));
        assertTrue(RoundtableFileReads.originalsMatch(store, runtime, workspace, VERSION, inputs));
        entries.remove(original);
        assertFalse(RoundtableFileReads.originalsMatch(store, runtime, workspace, VERSION, inputs));
        entries.add(original);
        original.put("toolReturned", false);
        assertFalse(RoundtableFileReads.originalsMatch(store, runtime, workspace, VERSION, inputs));
        original.remove("toolReturned");
        assertFalse(RoundtableFileReads.originalsMatch(store, runtime, workspace, "different", inputs));
        var request = store.get("modelRequest", str(original, "modelRequestId"));
        request.put("state", "UNKNOWN");
        store.put("modelRequest", request);
        assertFalse(RoundtableFileReads.originalsMatch(store, runtime, workspace, VERSION, inputs));
    }

    @Test
    void excludesRestrictedSensitiveAndNonCanonicalPathsWithoutDroppingAllowedReads() {
        for (String path : List.of(PATH, "docs/other.md", "src/private.md", "src/.env", "src/../outside", "src//alias", "src/./file",
                "src/file\nother", "src/" + "a".repeat(297), "C:/private", "/outside", "\\\\host\\share")) read(path);
        assertEquals(Set.of(PATH, "docs/other.md", "src/private.md"), verified().keySet());
        permissions.put("readScopeLayers", List.of(List.of("src/"), List.of(PATH, "docs/other.md")));
        assertEquals(Set.of(PATH), verified().keySet());
        permissions.remove("readScopeLayers");
        assertTrue(verified().isEmpty());
        permissions.put("readScopeLayers", List.of(Arrays.asList(null, "**")));
        assertTrue(verified().isEmpty());
        permissions.put("readScopeLayers", List.of(List.of("**")));
        permissions.put("capabilities", List.of("search"));
        assertTrue(verified().isEmpty());
    }

    @Test
    void rejectsForeignOrUnboundModelCallsAndIncompleteReceipts() {
        var entry = read(PATH);
        var request = store.get("modelRequest", str(entry, "modelRequestId"));
        for (String field : List.of("taskId", "agentRunId", "workerId", "workerLeaseId", "workerEpoch", "stage", "engine", "requestKind", "state", "toolCallSources")) {
            var altered = new LinkedHashMap<>(request);
            altered.remove(field);
            store.put("modelRequest", altered);
            assertTrue(verified().isEmpty(), field);
        }
        store.put("modelRequest", request);
        assertEquals(Set.of(PATH), verified().keySet());
        for (String field : List.of("tool", "state", "toolOrdinal", "toolCallId", "modelRequestId", "fileReceipt")) {
            Object saved = entry.remove(field);
            assertTrue(verified().isEmpty(), field);
            entry.put(field, saved);
        }
        var receipt = map(entry, "fileReceipt");
        receipt.put("contentRead", false);
        assertTrue(verified().isEmpty());
        receipt.remove("contentRead");
        var version = map(receipt, "fileVersion");
        version.put("sha256", "0".repeat(64));
        assertTrue(verified().isEmpty());
        version.putAll(obj("sha256", SHA256, "bytes", 4));
        assertTrue(verified().isEmpty());
        version.put("bytes", 3);
        objects(request.get("toolCallSources")).getFirst().put("argumentsDigest", SourceRetrievalDiagnostics.canonicalDigest(obj("path", "other")));
        store.put("modelRequest", request);
        assertTrue(verified().isEmpty());
    }

    @Test
    void requiresSameReadOnlyRootRunAndOriginalContentVersion() {
        read(PATH);
        for (String field : List.of("rootTaskId", "operationId", "workerEpoch", "inputVersion", "readOnly", "workspace", "kind", "stage")) {
            Object saved = run.remove(field);
            assertTrue(verified().isEmpty(), field);
            run.put(field, saved);
        }
        operation.put("state", "PREPARED");
        assertTrue(verified().isEmpty());
        operation.put("state", "DISPATCHED");
        when(runtime.contentSnapshot(workspace)).thenReturn(new WorkspaceContentSnapshot("other", "sha1", files))
            .thenThrow(new ApiException(409, "现场变化"));
        assertTrue(verified().isEmpty());
        assertTrue(verified().isEmpty());
    }

    @Test
    void skipsMissingLegacyOrForeignJournalsBeforeSnapshot() {
        read(PATH);
        when(runtime.fileToolJournal(workspace)).thenReturn(obj("workspace", workspace, "operations", entries))
            .thenReturn(obj("workspace", workspace + "-other", "journalPresent", true, "operations", entries))
            .thenThrow(new IllegalStateException("原件不可用"));
        for (int index = 0; index < 3; index++) assertTrue(verified().isEmpty());
        verify(runtime, never()).contentSnapshot(workspace);
    }

    @Test
    void boundsReturnedFilesAndLooksUpOnlyRecentSuccessfulRequestsFromThisRun() {
        for (int index = 0; index < 13; index++) read("file-" + index);
        assertEquals(entries.subList(0, 12).stream().map(entry -> entry.get("path")).toList(), List.copyOf(verified().keySet()));
        for (int index = 0; index < 100; index++) {
            store.put("modelRequest", obj("id", id(), "taskId", run.get("taskId"), "agentRunId", run.get("id"), "state", "SUCCEEDED"));
        }
        assertTrue(verified().isEmpty());
        verify(runtime, times(1)).fileToolJournal(workspace);
    }

    private Map<String, Object> read(String path) {
        String operationId = "00000000-0000-0000-0000-%012d".formatted(entries.size());
        String requestId = id(), callId = id();
        var call = obj("toolCallId", callId, "toolName", "read_file", "argumentsDigest", SourceRetrievalDiagnostics.canonicalDigest(obj("path", path)));
        store.put("modelRequest", obj("id", requestId, "taskId", run.get("taskId"), "agentRunId", run.get("id"),
            "workerLeaseId", run.get("workerLeaseId"), "workerId", run.get("workerId"), "workerEpoch", 1,
            "engine", "API", "requestKind", "MODEL_RESPONSE", "stage", run.get("stage"), "state", "SUCCEEDED", "toolCallSources", List.of(call)));
        var version = obj("exists", true, "sha256", SHA256, "bytes", 3);
        var receipt = obj("sourceOperationId", operationId, "path", path, "readVersion", "file-read-" + id(), "fileVersion", version);
        var entry = obj("id", operationId, "modelRequestId", requestId, "toolCallId", callId, "toolOrdinal", 1, "state", "CONFIRMED",
            "tool", "read_file", "path", path, "fileReceipt", receipt);
        entries.add(entry);
        files.put(path, new WorkspaceContentSnapshot.File(path, true, "100644", false, 3, SHA256, ""));
        return entry;
    }

    private Map<String, Object> verified() {
        store.put("agentRun", run);
        return RoundtableFileReads.verified(store, runtime, operation, VERSION);
    }
}
