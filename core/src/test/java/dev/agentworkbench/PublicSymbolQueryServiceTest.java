package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryAuthorities;
import dev.agentworkbench.publicsearch.QueryCondition;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.publicsearch.TextSnapshotCapture;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class PublicSymbolQueryServiceTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private ExecutionStore store;
    private PublicQueryService queries;
    private WorkspaceRuntime runtime;

    @BeforeEach
    void open() throws Exception {
        Path source = Files.createDirectories(directory.resolve("project")).toRealPath();
        Files.writeString(source.resolve("main.ts"), "export const Foo = 1;\n");
        Path data = Files.createDirectories(directory.resolve("data")).toRealPath();
        store = new ExecutionStore(mapper, data.toString()); runtime = new WorkspaceRuntime(mapper, data.toString());
        store.put("executionNode", obj("id", "node-a", "version", 1, "enabled", true));
        store.put("repositoryBinding", obj("id", "binding-a", "version", 1, "enabled", true, "projectId", "project-a", "executionNodeId", "node-a", "path", source.toString()));
        store.put("project", obj("id", "project-a", "path", source.toString(), "repositoryBindingId", "binding-a", "enabled", true));
        queries = new PublicQueryService(store, runtime);
    }

    @AfterEach
    void close() throws Exception { if (queries != null) queries.close(); if (store != null) store.close(); }

    private Map<String, Object> request(String requestId) {
        return obj("requestId", requestId, "condition", obj("kind", QueryCondition.TYPESCRIPT_SYMBOL_V1, "query", "Foo", "sourceKinds", List.of("PROJECT_FILES"), "limit", 100));
    }

    @Test
    void missingRuntimeIsDurableNotEvaluatedAndCannotCreateTaskOrModelProvenance() {
        Map<String, Object> body = request("public-symbol-missing-01");
        var response = queries.create(QuerySubject.localOwner(), "project-a", body); var query = map(response, "query");
        assertEquals("FAILED", query.get("status")); assertEquals("TYPESCRIPT_SYMBOL_V1", map(query, "condition").get("kind"));
        assertEquals("SYMBOL_RUNTIME_NOT_CONFIGURED", map(query, "result").get("errorCode"));
        assertEquals("NOT_EVALUATED", map(query, "result").get("emptyMeaning"));
        assertTrue(objects(map(response, "page").get("candidates")).isEmpty());
        assertEquals("NOT_CONFIGURED", objects(map(query, "capabilities").get("items")).stream().filter(item -> "SYMBOL".equals(item.get("name"))).findFirst().orElseThrow().get("state"));
        assertEquals(query.get("id"), map(queries.create(QuerySubject.localOwner(), "project-a", body), "query").get("id"));
        for (String kind : List.of("task", "modelRequest", "agentRun", "operation", "processSession", "publicSymbolAnalysis")) assertTrue(store.list(kind).isEmpty(), kind);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PROJECT_MEMORY", "SESSION_MESSAGES", "TASK_WORKSPACE", "mixed", "forged-path", "forged-snapshot", "forged-root"})
    void symbolDtoCannotExpandTheCurrentActorOrSource(String mode) {
        var body = request("public-symbol-invalid-01"); var condition = map(body, "condition");
        switch (mode) {
            case "mixed" -> condition.put("sourceKinds", List.of("PROJECT_FILES", "PROJECT_MEMORY"));
            case "forged-path" -> condition.put("path", "../private.ts");
            case "forged-snapshot" -> condition.put("snapshotId", id());
            case "forged-root" -> condition.put("actorKind", "ROOT_STAGE");
            default -> condition.put("sourceKinds", List.of(mode));
        }
        assertEquals(400, assertThrows(ApiException.class, () -> queries.create(QuerySubject.localOwner(), "project-a", body)).status());
        assertTrue(store.pendingRetrievalQueries(100).isEmpty()); assertTrue(store.list("processSession").isEmpty());
    }

    @Test
    void grantSymbolIsRejectedWhileKeywordKeepsGrantCapability() {
        queries.close(); queries = new PublicQueryService(store, runtime, grant -> "project-a");
        var grant = QuerySubject.projectGrant("project-a", "grant-a");
        assertEquals(403, assertThrows(ApiException.class, () -> queries.create(grant, "project-a", request("public-symbol-grant-01"))).status());
        var body = request("public-symbol-grant-keyword"); map(body, "condition").put("kind", QueryCondition.KEYWORD_V1);
        var response = queries.create(grant, "project-a", body);
        assertEquals("COMPLETED", map(response, "query").get("status"));
        assertEquals("ACTOR_UNSUPPORTED", objects(map(map(response, "query"), "capabilities").get("items")).stream().filter(item -> "SYMBOL".equals(item.get("name"))).findFirst().orElseThrow().get("state"));
        assertTrue(store.list("publicSymbolAnalysis").isEmpty());
    }

    @Test
    void asyncMissingRuntimeEndsWithTheSameFailureAndDoesNotBecomeEmptySuccess() throws Exception {
        String queryId = str(map(queries.enqueue(QuerySubject.localOwner(), "project-a", request("public-symbol-async-missing")), "query"), "id");
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (List.of("QUEUED", "CAPTURING").contains(str(store.retrievalQuery(queryId), "status")) && System.nanoTime() < end) Thread.sleep(10);
        var response = queries.get(QuerySubject.localOwner(), "project-a", queryId);
        assertEquals("FAILED", map(response, "query").get("status"));
        assertEquals("NOT_EVALUATED", map(map(response, "query"), "result").get("emptyMeaning"));
        assertTrue(store.list("processSession").isEmpty());
    }

    @Test
    void idempotencyCannotChangeKindNameLimitOrAuthority() {
        var original = request("public-symbol-replay-01"); queries.create(QuerySubject.localOwner(), "project-a", original);
        for (String field : List.of("kind", "query", "limit")) {
            var changed = request("public-symbol-replay-01"); map(changed, "condition").put(field, switch (field) { case "kind" -> QueryCondition.KEYWORD_V1; case "query" -> "Bar"; default -> 99; });
            assertEquals(409, assertThrows(ApiException.class, () -> queries.create(QuerySubject.localOwner(), "project-a", changed)).status());
        }
        var binding = store.get("repositoryBinding", "binding-a"); binding.put("version", 2); store.put("repositoryBinding", binding);
        assertEquals(409, assertThrows(ApiException.class, () -> queries.create(QuerySubject.localOwner(), "project-a", original)).status());
    }
}
