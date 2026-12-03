package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TaskQueryPolicy;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.agentworkbench.Json.*;
import static dev.agentworkbench.publicsearch.QueryCondition.SourceKind.*;
import static org.junit.jupiter.api.Assertions.*;

class TaskRetrievalSelectionsTest {
    private static final String PROJECT = "project-a", TASK = "task-a", FILE = "src/Choice.java";
    private static final String FILE_TEXT = "needle selected file", MEMORY_TEXT = "needle selected memory", NOTE_TEXT = "needle selected note";
    private static final Map<String, Object> RECEIVER = obj("capabilities", List.of("read", "search"), "readScopeLayers", List.of(List.of("src/**")));
    @TempDir Path directory;
    private Path source;
    private ExecutionStore store;
    private WorkspaceRuntime runtime;
    private PublicQueryService search;
    private TaskRetrievalSelections selections;
    private Map<String, Object> contract, execution, memory, session;

    @BeforeEach
    void open() throws Exception {
        source = Files.createDirectories(directory.resolve("source")).toRealPath();
        Files.createDirectories(source.resolve("src")); Files.writeString(source.resolve(FILE), FILE_TEXT + "\n");
        Files.writeString(source.resolve("outside.txt"), "needle outside scope\n");
        Path data = Files.createDirectories(directory.resolve("data")).toRealPath();
        var mapper = new ObjectMapper();
        store = new ExecutionStore(mapper, data.toString()); runtime = new WorkspaceRuntime(mapper, data.toString());
        store.put("executionNode", obj("id", "node-a", "version", 1, "enabled", true));
        execution = project(PROJECT, "binding-a");
        contract = obj("id", "contract-a", "version", 1, "permissions", List.of("read", "search", "write", "verify"), "scope", List.of("src/**"), "confirmed", false);
        execution.put("queryPermissions", TaskQueryPolicy.snapshot(contract, 1));
        memory = obj("id", "memory-a", "kind", "FACT", "status", "ACTIVE", "source", "private source caption", "projectId", PROJECT, "version", 1, "content", MEMORY_TEXT);
        store.put("memory", memory); session = store.createSession(PROJECT, "private session caption");
        store.appendSessionNote(PROJECT, str(session, "id"), "note-fixture", NOTE_TEXT);
        search = new PublicQueryService(store, runtime); selections = new TaskRetrievalSelections(store, runtime);
    }

    @AfterEach
    void close() throws Exception { if (search != null) search.close(); if (store != null) store.close(); }

    @Test
    void keepsOnlyServerProvenanceUntilAReceiverUsesTheReadyClone() throws Exception {
        var results = query(PROJECT, Set.of(PROJECT_FILES, PROJECT_MEMORY, SESSION_MESSAGES));
        var refs = List.of(ref(results, NOTE_TEXT), ref(results, FILE_TEXT), ref(results, MEMORY_TEXT));
        var frozen = freeze(refs);
        assertEquals(List.of("SESSION_MESSAGES", "PROJECT_FILES", "PROJECT_MEMORY"), frozen.stream().map(row -> str(row, "sourceKind")).toList());
        String metadata = RetrievalLedger.json(frozen);
        for (var privateValue : List.of(FILE_TEXT, NOTE_TEXT, MEMORY_TEXT, "private source caption", "private session caption", source.toString())) assertFalse(metadata.contains(privateValue));
        store.put("task", obj("id", TASK, "projectId", PROJECT, "execution", execution, "contract", contract, "retrievalSelection", frozen));
        assertEquals(409, assertThrows(ApiException.class, () -> selections.materialize(TASK, RECEIVER)).status());
        Path workspace = prepare(frozen);
        var packet = selections.materialize(TASK, RECEIVER);
        assertEquals(List.of(NOTE_TEXT, FILE_TEXT, MEMORY_TEXT), packet.stream().map(row -> row.get("excerpt")).toList());
        assertEquals(refs.getFirst().get("candidateId"), packet.getFirst().get("candidateId"));
        Files.writeString(workspace.resolve(FILE), "needle different isolated content\n");
        assertEquals(FILE_TEXT + "\n", Files.readString(source.resolve(FILE)));
        assertEquals(409, assertThrows(ApiException.class, () -> selections.materialize(TASK, RECEIVER)).status());
        assertEquals(frozen, store.get("task", TASK).get("retrievalSelection"));
    }

    @Test
    void rejectsForgedReferencesDifferentProjectOrBindingAndFilesOutsideContractBeforeReading() {
        var results = query(PROJECT, Set.of(PROJECT_FILES, PROJECT_MEMORY));
        var file = ref(results, FILE_TEXT); var outside = ref(results, "needle outside scope");
        var forged = new LinkedHashMap<>(file); forged.put("excerpt", "client text");
        for (Object malformed : List.of(List.of(forged), List.of(file, file), Collections.nCopies(9, file), List.of(obj("queryId", "bad", "candidateId", file.get("candidateId"))))) {
            assertEquals(400, assertThrows(ApiException.class, () -> freeze(malformed)).status());
        }
        assertEquals(400, assertThrows(ApiException.class, () -> freeze(null)).status());
        var unknown = new LinkedHashMap<>(file); unknown.put("candidateId", "0".repeat(64));
        assertEquals(404, assertThrows(ApiException.class, () -> freeze(List.of(unknown))).status());
        var otherExecution = project("project-b", "binding-b");
        assertEquals(404, assertThrows(ApiException.class, () -> selections.freeze("project-b", contract, otherExecution, List.of(file))).status());
        assertEquals(409, assertThrows(ApiException.class, () -> selections.freeze(PROJECT, contract, otherExecution, List.of(file))).status());
        var read = new HashSet<String>();
        var tracked = observed(new TextSnapshotCapture.Observation() { @Override public void beforeRead(String path) { read.add(path); } });
        assertEquals(403, assertThrows(ApiException.class, () -> tracked.freeze(PROJECT, contract, execution, List.of(outside))).status());
        assertTrue(read.isEmpty());
        tracked.freeze(PROJECT, contract, execution, List.of(file)); assertEquals(Set.of(FILE), read);
    }

    @Test
    void checksReceiverLayersAndRevokedDatabaseRowsOnEveryUse() throws Exception {
        var results = query(PROJECT, Set.of(PROJECT_FILES, PROJECT_MEMORY, SESSION_MESSAGES));
        var memoryRef = ref(results, MEMORY_TEXT);
        var frozen = freeze(List.of(ref(results, FILE_TEXT), memoryRef, ref(results, NOTE_TEXT)));
        prepare(frozen);
        for (var policy : List.of(obj("capabilities", List.of("read"), "readScopeLayers", List.of(List.of("**"))),
                obj("capabilities", List.of("read", "search")), obj("capabilities", List.of("read", "search"), "readScopeLayers", List.of()),
                obj("capabilities", List.of("read", "search"), "readScopeLayers", List.of(List.of("src/**")), "searchScopeLayers", List.of(List.of("docs/**"))))) {
            assertEquals(403, assertThrows(ApiException.class, () -> selections.materialize(TASK, policy)).status());
        }
        assertEquals(3, selections.materialize(TASK, RECEIVER).size());
        withdraw();
        assertEquals(409, assertThrows(ApiException.class, () -> selections.materialize(TASK, RECEIVER)).status());
        assertEquals(409, assertThrows(ApiException.class, () -> freeze(List.of(memoryRef))).status());
        var modified = store.get("session", str(session, "id")); modified.put("version", 2); modified.put("title", "new name"); store.put("session", modified);
        assertEquals(409, assertThrows(ApiException.class, () -> freeze(List.of(ref(results, NOTE_TEXT)))).status());
    }

    @Test
    void deniesTheWholePacketIfMemoryIsWithdrawnDuringFileValidation() throws Exception {
        var results = query(PROJECT, Set.of(PROJECT_FILES, PROJECT_MEMORY));
        prepare(freeze(List.of(ref(results, MEMORY_TEXT), ref(results, FILE_TEXT))));
        var changed = new AtomicBoolean();
        var tracked = observed(new TextSnapshotCapture.Observation() {
            @Override public void afterRead(String path) { if (changed.compareAndSet(false, true)) withdraw(); }
        });
        assertEquals(409, assertThrows(ApiException.class, () -> tracked.materialize(TASK, RECEIVER)).status());
        assertTrue(changed.get());
    }

    @Test
    void cannotSubstituteAFrozenVersionOrAnIdenticalPathInAnotherBinding() throws Exception {
        var results = query(PROJECT, Set.of(PROJECT_MEMORY));
        var frozen = freeze(List.of(ref(results, MEMORY_TEXT)));
        prepare(frozen);
        var tampered = new LinkedHashMap<>(frozen.getFirst()); tampered.put("contentVersion", "f".repeat(64));
        var task = store.get("task", TASK); task.put("retrievalSelection", List.of(tampered)); store.put("task", task);
        assertEquals(409, assertThrows(ApiException.class, () -> selections.materialize(TASK, RECEIVER)).status());
        var otherBinding = new LinkedHashMap<>(store.get("repositoryBinding", "binding-a")); otherBinding.put("id", "same-directory"); store.put("repositoryBinding", otherBinding);
        var alternative = new LinkedHashMap<>(execution); alternative.put("repositoryBindingId", "same-directory");
        task.put("execution", alternative); task.put("retrievalSelection", frozen); store.put("task", task);
        assertEquals(409, assertThrows(ApiException.class, () -> selections.materialize(TASK, RECEIVER)).status());
    }

    private Map<String, Object> project(String projectId, String bindingId) {
        store.put("repositoryBinding", obj("id", bindingId, "version", 1, "enabled", true, "projectId", projectId, "executionNodeId", "node-a", "path", source.toString()));
        store.put("project", obj("id", projectId, "path", source.toString(), "repositoryBindingId", bindingId, "enabled", true));
        return obj("version", 1, "sourcePath", source.toString(), "repositoryBindingId", bindingId, "bindingVersion", 1, "executionNodeId", "node-a", "nodeVersion", 1);
    }

    private Map<String, Object> query(String project, Set<QueryCondition.SourceKind> kinds) {
        return search.create(QuerySubject.localOwner(), project, obj("requestId", id(), "condition", QueryCondition.keyword("needle", kinds, 40).toMap()));
    }

    private Map<String, Object> ref(Map<String, Object> results, String excerpt) {
        var candidate = objects(map(results, "page").get("candidates")).stream().filter(row -> excerpt.equals(row.get("excerpt"))).findFirst().orElseThrow();
        return obj("queryId", map(results, "query").get("id"), "candidateId", candidate.get("id"));
    }

    private List<Map<String, Object>> freeze(Object refs) { return selections.freeze(PROJECT, contract, execution, refs); }
    private void withdraw() { memory.put("status", "DISABLED"); memory.put("version", 2); store.put("memory", memory); }

    private TaskRetrievalSelections observed(TextSnapshotCapture.Observation hook) {
        return new TaskRetrievalSelections(store, QueryAuthorities.host(store, runtime), new TextSnapshotCapture(TextSnapshotCapture.Limits.defaults(), hook));
    }

    private Path prepare(List<Map<String, Object>> frozen) throws Exception {
        git("init"); git("add", "."); git("commit", "-m", "selection fixture");
        var prepared = runtime.prepare(source.toString(), TASK, false);
        contract.put("confirmed", true);
        var task = obj("id", TASK, "projectId", PROJECT, "execution", execution, "contract", contract, "retrievalSelection", frozen);
        task.putAll(prepared); store.put("task", task); return Path.of(str(prepared, "workspace"));
    }

    private void git(String... args) throws Exception {
        var command = new ArrayList<>(List.of("git", "-c", "core.hooksPath=/dev/null", "-c", "user.name=fixture", "-c", "user.email=fixture@localhost"));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).directory(source.toFile()).redirectErrorStream(true).start();
        assertTrue(process.waitFor(20, TimeUnit.SECONDS)); assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }
}
