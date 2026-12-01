package dev.agentworkbench.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.ApiException;
import dev.agentworkbench.ApiErrors;
import dev.agentworkbench.ExecutionStore;
import dev.agentworkbench.LocalAccessFilter;
import dev.agentworkbench.PublicQueryService;
import dev.agentworkbench.WorkbenchCatalog;
import dev.agentworkbench.WorkbenchEngine;
import dev.agentworkbench.publicsearch.QuerySubject;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpProjectQueryTest {
    private static final String DESKTOP_TOKEN = "mcp-project-query-desktop-token-over-24";
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private ExecutionStore store;
    private McpAccessRegistry grants;
    private PublicQueryService queries;
    private MockMvc mvc;
    private String token;
    private String grantId;

    @BeforeEach
    void open() throws Exception {
        Path source = Files.createDirectories(directory.resolve("project")).toRealPath();
        Files.writeString(source.resolve("main.ts"), "needle one\nNEEDLE two\nneedle three\n");
        Path data = Files.createDirectories(directory.resolve("data")).toRealPath();
        store = new ExecutionStore(mapper, data.toString());
        WorkspaceRuntime runtime = new WorkspaceRuntime(mapper, data.toString());
        store.put("executionNode", obj("id", "node-a", "version", 1, "enabled", true));
        store.put("repositoryBinding", obj("id", "binding-a", "version", 1, "enabled", true,
            "projectId", "project-a", "executionNodeId", "node-a", "path", source.toString()));
        store.put("project", obj("id", "project-a", "path", source.toString(), "repositoryBindingId", "binding-a", "enabled", true));
        grants = new McpAccessRegistry();
        Map<String, Object> issued = grants.issue("project-a");
        token = str(issued, "token"); grantId = str(issued, "id");
        queries = new PublicQueryService(store, runtime, grants);
        McpManager manager = mock(McpManager.class);
        WorkbenchCatalog catalog = mock(WorkbenchCatalog.class);
        when(catalog.redact(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        McpController controller = new McpController(manager, store, catalog, mapper, grants, queries);
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiErrors())
            .addFilters(new LocalAccessFilter(DESKTOP_TOKEN, grants)).build();
    }

    @AfterEach
    void close() throws Exception { if (store != null) store.close(); }

    @Test
    void toolsListAndProjectQueryUseGrantLedger() throws Exception {
        Map<String, Object> listed = rpc("project-a", "tools/list", obj(), 1);
        List<Map<String, Object>> tools = objects(map(listed, "result").get("tools"));
        assertTrue(tools.stream().anyMatch(tool -> "project_query".equals(str(tool, "name"))));

        Map<String, Object> response = rpc("project-a", "tools/call", obj("name", "project_query",
            "arguments", obj("requestId", "mcp-query-01", "query", "needle", "limit", 3)), 2);
        String text = str(objects(map(response, "result").get("content")).getFirst(), "text");
        Map<String, Object> queryResponse = mapper.readValue(text, new TypeReference<>() { });
        Map<String, Object> query = map(queryResponse, "query");
        assertEquals("COMPLETED", str(query, "status"));
        assertEquals("PROJECT_GRANT", str(map(query, "subject"), "kind"));
        assertEquals(grantId, str(map(query, "subject"), "grantId"));
        assertEquals(3, objects(map(queryResponse, "page").get("candidates")).size());
        assertFalse(text.contains(directory.toString()));

        Map<String, Object> replay = rpc("project-a", "tools/call", obj("name", "project_query",
            "arguments", obj("requestId", "mcp-query-01", "query", "needle", "limit", 3)), 3);
        String replayText = str(objects(map(replay, "result").get("content")).getFirst(), "text");
        Map<String, Object> replayResponse = mapper.readValue(replayText, new TypeReference<>() { });
        assertEquals(str(query, "id"), str(map(replayResponse, "query"), "id"));
    }

    @Test
    void unknownArgumentsAndRevokedGrantAreRejected() throws Exception {
        Map<String, Object> invalid = rpc("project-a", "tools/call", obj("name", "project_query",
            "arguments", obj("requestId", "mcp-query-02", "query", "needle", "limit", 1, "taskId", "unexpected")), 4);
        assertEquals(-32602, num(map(invalid, "error"), "code", 0));
        grants.revoke(grantId);
        mvc.perform(post("/api/mcp/rpc/project-a").with(request -> { request.setRemoteAddr("127.0.0.1"); return request; })
                .header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(obj("jsonrpc", "2.0", "id", 5, "method", "tools/list", "params", obj()))))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void fractionalLimitRetainsPrecisionAndCaptureBindingIsPartOfQueryPolicy() throws Exception {
        Map<String, Object> rounded = rpc("project-a", "tools/call", obj("name", "project_query",
            "arguments", obj("requestId", "mcp-query-precision-01", "query", "needle", "limit", new java.math.BigDecimal("1.00000000000000001"))), 6);
        assertEquals(-32602, num(map(rounded, "error"), "code", 0));

        Map<String, Object> valid = rpc("project-a", "tools/call", obj("name", "project_query",
            "arguments", obj("requestId", "mcp-query-decimal-integer-01", "query", "needle", "limit", new java.math.BigDecimal("1.0"))), 7);
        Map<String, Object> payload = mapper.readValue(str(objects(map(valid, "result").get("content")).getFirst(), "text"), new TypeReference<>() { });
        String queryId = str(map(payload, "query"), "id");

        Path redirected = Files.createDirectories(directory.resolve("redirected-project")).toRealPath();
        Files.writeString(redirected.resolve("main.ts"), "different source\n");
        store.put("repositoryBinding", obj("id", "binding-a", "version", 1, "enabled", true,
            "projectId", "project-a", "executionNodeId", "node-a", "path", redirected.toString()));
        assertThrows(ApiException.class, () -> queries.get(QuerySubject.projectGrant("project-a", grantId), "project-a", queryId));
    }

    @Test
    void jsonNullIsRejectedAsAnInvalidRpcRequest() throws Exception {
        mvc.perform(post("/api/mcp/rpc/project-a").with(request -> { request.setRemoteAddr("127.0.0.1"); return request; })
                .header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON).content("null"))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/mcp/rpc/project-a").with(request -> { request.setRemoteAddr("127.0.0.1"); return request; })
                .header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"} null"))
            .andExpect(status().isBadRequest());
    }

    private Map<String, Object> rpc(String projectId, String method, Map<String, Object> params, int id) throws Exception {
        String content = mvc.perform(post("/api/mcp/rpc/" + projectId)
                .with(request -> { request.setRemoteAddr("127.0.0.1"); return request; })
                .header("Authorization", "Bearer " + token).header("MCP-Protocol-Version", "2025-06-18")
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(obj("jsonrpc", "2.0", "id", id, "method", method, "params", params))))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return mapper.readValue(content, new TypeReference<>() { });
    }

}
