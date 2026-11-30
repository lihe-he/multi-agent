package dev.agentworkbench;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.mcp.StageInputMcpRegistry;
import dev.agentworkbench.publicsearch.QuerySubject;
import java.time.Duration;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class LocalAccessFilterTest {
    private static final String TOKEN = "test-token-with-more-than-24-characters";

    @Test
    void tokenIsRequiredEvenOnLoopback() throws Exception {
        var filter = new LocalAccessFilter(TOKEN); var request = new MockHttpServletRequest("GET", "/api/state");
        request.setRemoteAddr("127.0.0.1"); var response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain()); assertEquals(401, response.getStatus());
    }

    @Test
    void arbitraryWebOriginCannotReachLocalApi() throws Exception {
        var filter = new LocalAccessFilter(TOKEN); var request = new MockHttpServletRequest("POST", "/api/tasks");
        request.setRemoteAddr("127.0.0.1"); request.addHeader("Authorization", "Bearer " + TOKEN); request.addHeader("Origin", "https://other.example");
        var response = new MockHttpServletResponse(); filter.doFilter(request, response, new MockFilterChain()); assertEquals(403, response.getStatus());
    }

    @Test
    void authenticatedLocalClientCanProceed() throws Exception {
        var filter = new LocalAccessFilter(TOKEN); var request = new MockHttpServletRequest("GET", "/api/state");
        request.setRemoteAddr("127.0.0.1"); request.addHeader("Authorization", "Bearer " + TOKEN); request.addHeader("Origin", "http://127.0.0.1:5173");
        var response = new MockHttpServletResponse(); var chain = new MockFilterChain();
        filter.doFilter(request, response, chain); assertNotNull(chain.getRequest()); assertEquals(200, response.getStatus());
    }

    @Test
    void electronFileOriginRequiresTheSameToken() throws Exception {
        var filter = new LocalAccessFilter(TOKEN); var request = new MockHttpServletRequest("GET", "/api/state");
        request.setRemoteAddr("127.0.0.1"); request.addHeader("Origin", "null"); request.addHeader("Authorization", "Bearer " + TOKEN);
        var response = new MockHttpServletResponse(); var chain = new MockFilterChain();
        filter.doFilter(request, response, chain); assertNotNull(chain.getRequest()); assertEquals("null", response.getHeader("Access-Control-Allow-Origin"));
    }

    @Test
    void fileOriginWithoutTokenStillFails() throws Exception {
        var filter = new LocalAccessFilter(TOKEN); var request = new MockHttpServletRequest("GET", "/api/state");
        request.setRemoteAddr("127.0.0.1"); request.addHeader("Origin", "null");
        var response = new MockHttpServletResponse(); filter.doFilter(request, response, new MockFilterChain()); assertEquals(401, response.getStatus());
    }

    @Test
    void scopedMcpTokenCanReadOnlyItsExactProjectRpc() throws Exception {
        var registry = new McpAccessRegistry(); var grant = registry.issue("project-a");
        var filter = new LocalAccessFilter(TOKEN, registry);
        assertEquals(200, invoke(filter, "POST", "/api/mcp/rpc/project-a", str(grant, "token")));
        assertEquals(401, invoke(filter, "POST", "/api/mcp/rpc/project-b", str(grant, "token")));
        assertEquals(401, invoke(filter, "POST", "/api/mcp/rpc/project-a/extra", str(grant, "token")));
    }

    @Test
    void authenticatedRequestsCarryTypedQuerySubject() throws Exception {
        var desktop = new LocalAccessFilter(TOKEN); var request = new MockHttpServletRequest("GET", "/api/state");
        request.setRemoteAddr("127.0.0.1"); request.addHeader("Authorization", "Bearer " + TOKEN);
        desktop.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        assertEquals(QuerySubject.Kind.LOCAL_OWNER, ((QuerySubject) request.getAttribute(QuerySubject.REQUEST_ATTRIBUTE)).kind());

        var registry = new McpAccessRegistry(); var grant = registry.issue("project-a");
        var mcp = new LocalAccessFilter(TOKEN, registry); var rpc = new MockHttpServletRequest("POST", "/api/mcp/rpc/project-a");
        rpc.setRemoteAddr("127.0.0.1"); rpc.addHeader("Authorization", "Bearer " + str(grant, "token"));
        mcp.doFilter(rpc, new MockHttpServletResponse(), new MockFilterChain());
        QuerySubject subject = (QuerySubject) rpc.getAttribute(QuerySubject.REQUEST_ATTRIBUTE);
        assertEquals(QuerySubject.Kind.PROJECT_GRANT, subject.kind());
        assertEquals("project-a", subject.projectId());
    }

    @Test
    void scopedMcpTokenCannotCallDesktopReadOrMutationApis() throws Exception {
        var registry = new McpAccessRegistry(); var grant = registry.issue("project-a");
        var filter = new LocalAccessFilter(TOKEN, registry);
        assertEquals(401, invoke(filter, "GET", "/api/state", str(grant, "token")));
        assertEquals(401, invoke(filter, "POST", "/api/tasks", str(grant, "token")));
        assertEquals(401, invoke(filter, "POST", "/api/shutdown", str(grant, "token")));
    }

    @Test
    void scopedMcpTokenCannotMintOrRevokeOtherGrants() throws Exception {
        var registry = new McpAccessRegistry(); var grant = registry.issue("project-a");
        var filter = new LocalAccessFilter(TOKEN, registry);
        assertEquals(401, invoke(filter, "POST", "/api/mcp/access", str(grant, "token")));
        assertEquals(401, invoke(filter, "DELETE", "/api/mcp/access/" + str(grant, "id"), str(grant, "token")));
        assertEquals(200, invoke(filter, "POST", "/api/mcp/access", TOKEN));
    }

    @Test
    void revokedAndRestartedMcpTokensAreRejected() throws Exception {
        var registry = new McpAccessRegistry(); var grant = registry.issue("project-a");
        var filter = new LocalAccessFilter(TOKEN, registry); registry.revoke(str(grant, "id"));
        assertEquals(401, invoke(filter, "POST", "/api/mcp/rpc/project-a", str(grant, "token")));
        var next = registry.issue("project-a");
        assertEquals(401, invoke(new LocalAccessFilter(TOKEN, new McpAccessRegistry()), "POST", "/api/mcp/rpc/project-a", str(next, "token")));
    }

    @Test
    void mcpGrantListingNeverReturnsSecretMaterial() {
        var registry = new McpAccessRegistry(); var issued = registry.issue("project-a");
        assertTrue(str(issued, "token").startsWith("mcp_"));
        assertFalse(registry.list().toString().contains(str(issued, "token")));
        assertFalse(registry.list().getFirst().containsKey("token")); assertFalse(registry.list().getFirst().containsKey("tokenHash"));
    }

    @Test
    void stageGrantRequiresItsOwnCredentialAndCannotReachProjectOrManagementApis() throws Exception {
        var projectAccess = new McpAccessRegistry(); var project = projectAccess.issue("project-a");
        var stageAccess = new StageInputMcpRegistry();
        var stage = stageAccess.open(obj("invocationId", "original-call"), () -> obj("inputs", obj("goal", "approved")), Duration.ofMinutes(1));
        var other = stageAccess.open(obj("invocationId", "other-call"), () -> obj(), Duration.ofMinutes(1));
        var filter = new LocalAccessFilter(TOKEN, projectAccess, stageAccess);
        assertEquals(200, invoke(filter, "POST", stage.endpoint(), stage.token()));
        assertEquals(200, invoke(filter, "GET", stage.endpoint(), stage.token()));
        assertEquals(401, invoke(filter, "POST", other.endpoint(), stage.token()));
        assertEquals(401, invoke(filter, "POST", stage.endpoint(), TOKEN));
        assertEquals(401, invoke(filter, "POST", stage.endpoint(), str(project, "token")));
        for (String path : new String[]{"/api/state", "/api/tasks", "/api/shutdown", "/api/mcp/access", "/api/mcp/rpc/project-a"}) {
            assertEquals(401, invoke(filter, "POST", path, stage.token()));
        }
        assertEquals(401, invoke(filter, "DELETE", stage.endpoint(), stage.token()));
        stageAccess.revoke(stage.id());
        assertEquals(401, invoke(filter, "POST", stage.endpoint(), stage.token()));
    }

    private int invoke(LocalAccessFilter filter, String method, String path, String token) throws Exception {
        var request = new MockHttpServletRequest(method, path); request.setRemoteAddr("127.0.0.1"); request.addHeader("Authorization", "Bearer " + token);
        var response = new MockHttpServletResponse(); filter.doFilter(request, response, new MockFilterChain()); return response.getStatus();
    }
}
