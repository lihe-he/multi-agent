package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 原仓库接口只向本机桌面令牌开放，项目工具令牌不能读取或采纳仓库成果。
 */
class RepositoryIntegrationRoutesTest {
    private static final String TOKEN = "repository-integration-local-token-over-24-characters";
    private static final String QUEUE = "/api/repository-integration-queue";
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final WorkbenchEngine engine = mock(WorkbenchEngine.class);
    private final McpAccessRegistry grants = new McpAccessRegistry();
    private ExecutionStore store;
    private MockMvc mvc;

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(mapper, directory.toString());
        WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);
        PlanValidator validator = new PlanValidator();
        WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, validator);
        mvc = MockMvcBuilders.standaloneSetup(new WorkbenchController(store, catalog, engine, runtime,
            new ResourceManager(), validator, mapper, mock(ConfigurableApplicationContext.class)))
            .setControllerAdvice(new ApiErrors()).addFilters(new LocalAccessFilter(TOKEN, grants)).build();
    }

    @AfterEach
    void close() throws Exception { if (store != null) store.close(); }

    @Test
    void allQueueMappingsRejectProjectTokensRemotePeersAndForeignOrigins() throws Exception {
        String projectToken = str(grants.issue("project-a"), "token");
        for (String suffix : List.of("", "/one/preview", "/one/files", "/one/reconciliation-preview", "/one/selection-preview", "/one/validate", "/one/validation", "/one/adopt", "/one/skip", "/one/reconcile")) {
            boolean mutation = List.of("/one/selection-preview", "/one/validate", "/one/adopt", "/one/skip", "/one/reconcile").contains(suffix);
            mvc.perform(request(suffix, mutation)).andExpect(status().isUnauthorized());
            mvc.perform(request(suffix, mutation).param("token", TOKEN)).andExpect(status().isUnauthorized());
            mvc.perform(request(suffix, mutation).header("Authorization", "Bearer " + projectToken)).andExpect(status().isUnauthorized());
            mvc.perform(authenticated(suffix, mutation).header("Origin", "https://foreign.example")).andExpect(status().isForbidden());
            mvc.perform(authenticated(suffix, mutation).with(value -> { value.setRemoteAddr("192.0.2.1"); return value; })).andExpect(status().isForbidden());
        }
        verifyNoInteractions(engine);
    }

    @Test
    void queueCursorAndCandidateFilePathsReachTheOriginalServiceUnchanged() throws Exception {
        when(engine.integrationCandidatePage("bound", 12, 3)).thenReturn(obj("bindingId", "bound", "nextPosition", 15));
        when(engine.integrationPreview("one")).thenReturn(obj("candidate", obj("id", "one")));
        when(engine.integrationFilePreview("one", "src/中文 a.txt")).thenReturn(obj("path", "src/中文 a.txt"));
        when(engine.integrationReconciliationPreview("one", "bound")).thenReturn(obj("candidateId", "one", "state", "ADOPTION_UNKNOWN"));
        mvc.perform(authenticated("", false).param("bindingId", "bound").param("after", "12").param("limit", "3"))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(jsonPath("$.nextPosition").value(15));
        mvc.perform(authenticated("/one/preview", false)).andExpect(status().isOk()).andExpect(jsonPath("$.candidate.id").value("one"));
        mvc.perform(authenticated("/one/files", false).param("path", "src/中文 a.txt")).andExpect(status().isOk())
            .andExpect(jsonPath("$.path").value("src/中文 a.txt"));
        mvc.perform(authenticated("/one/reconciliation-preview", false).param("bindingId", "bound")).andExpect(status().isOk())
            .andExpect(jsonPath("$.state").value("ADOPTION_UNKNOWN"));
        verify(engine).integrationCandidatePage("bound", 12, 3);
        verify(engine).integrationFilePreview("one", "src/中文 a.txt");
        verify(engine).integrationReconciliationPreview("one", "bound");
    }

    @Test
    void adoptionSkipAndReconciliationPassOnlyTheSubmittedPayloadToTheirOwnAction() throws Exception {
        Map<String, Object> adoption = obj("paths", List.of("a.txt"), "expectedTargetVersion", "fixed-version", "confirmReview", true);
        Map<String, Object> selection = obj("paths", List.of("a.txt"), "expectedTargetVersion", "fixed-version");
        when(engine.integrationSelectionPreview("one", selection)).thenReturn(obj("selectedPaths", selection.get("paths")));
        mvc.perform(authenticated("/one/selection-preview", true).content(mapper.writeValueAsBytes(selection)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.selectedPaths[0]").value("a.txt"));
        verify(engine).integrationSelectionPreview("one", selection);
        Map<String, Object> validation = obj("paths", List.of("a.txt"), "expectedTargetVersion", "fixed-version", "selectionDigest", "a".repeat(64));
        when(engine.integrationValidate("one", validation)).thenReturn(obj("status", "QUEUED"));
        when(engine.integrationValidationStatus("one", "a".repeat(64))).thenReturn(obj("status", "APPROVED"));
        mvc.perform(authenticated("/one/validate", true).content(mapper.writeValueAsBytes(validation)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("QUEUED"));
        mvc.perform(authenticated("/one/validation", false).param("selectionDigest", "a".repeat(64)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
        Map<String, Object> skip = obj("note", "Keep the remaining result for a separate task");
        Map<String, Object> reconcile = obj("bindingId", "bound", "expectedBindingVersion", 7,
            "expectedAttemptId", "original-attempt", "expectedTargetSnapshot", obj("source", obj("version", "current")),
            "filesChecked", true, "note", "Original partial file effects checked");
        when(engine.integrationAdopt("one", adoption)).thenReturn(obj("state", "PARTIALLY_ADOPTED"));
        when(engine.integrationSkip("one", skip)).thenReturn(obj("state", "SKIPPED"));
        when(engine.integrationReconcile("one", reconcile)).thenReturn(obj("state", "SKIPPED", "filesWritten", false));
        mvc.perform(authenticated("/one/adopt", true).content(mapper.writeValueAsBytes(adoption))).andExpect(status().isOk())
            .andExpect(jsonPath("$.state").value("PARTIALLY_ADOPTED"));
        mvc.perform(authenticated("/one/skip", true).content(mapper.writeValueAsBytes(skip))).andExpect(status().isOk());
        mvc.perform(authenticated("/one/reconcile", true).content(mapper.writeValueAsBytes(reconcile))).andExpect(status().isOk())
            .andExpect(jsonPath("$.filesWritten").value(false));
        verify(engine).integrationAdopt("one", adoption);
        verify(engine).integrationSkip("one", skip);
        verify(engine).integrationReconcile("one", reconcile);
    }

    @Test
    void malformedJsonAndMissingRequiredReadParametersNeverReachTheQueue() throws Exception {
        for (String suffix : List.of("/one/selection-preview", "/one/validate", "/one/adopt", "/one/skip", "/one/reconcile")) {
            for (String content : List.of("null", "[]", "{", "\"text\"")) {
                mvc.perform(authenticated(suffix, true).content(content)).andExpect(status().isBadRequest());
            }
        }
        mvc.perform(authenticated("", false)).andExpect(status().isBadRequest());
        mvc.perform(authenticated("", false).param("bindingId", "bound").param("after", "1.5")).andExpect(status().isBadRequest());
        mvc.perform(authenticated("/one/files", false)).andExpect(status().isBadRequest());
        mvc.perform(authenticated("/one/reconciliation-preview", false)).andExpect(status().isBadRequest());
        verifyNoInteractions(engine);
    }

    @Test
    void settledExportContainsTheExactIntegrationHistory() throws Exception {
        store.put("task", obj("id", "export-task", "state", "COMPLETED", "version", "accepted-version"));
        Map<String, Object> history = obj("candidates", List.of(obj("id", "candidate", "state", "PARTIALLY_ADOPTED")),
            "attempts", List.of(obj("id", "attempt", "state", "APPLIED")));
        when(engine.integrationHistory("export-task")).thenReturn(history);

        byte[] archive = mvc.perform(get("/api/tasks/export-task/export").header("Authorization", "Bearer " + TOKEN)
                .with(value -> { value.setRemoteAddr("127.0.0.1"); return value; }))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();

        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive), StandardCharsets.UTF_8)) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if ("repository-integrations.json".equals(entry.getName())) {
                    assertEquals(mapper.valueToTree(history), mapper.readTree(zip.readAllBytes()));
                    return;
                }
            }
        }
        fail("Delivery archive is missing repository integration history");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ADOPTED", "SKIPPED", "ADOPTION_UNKNOWN"})
    void exportRefusesIntegrationChangesEvenWhenTaskAndWorkspaceRemainSettled(String laterState) throws Exception {
        store.put("task", obj("id", "export-task", "state", "COMPLETED", "version", "accepted-version"));
        when(engine.integrationHistory("export-task")).thenReturn(
            obj("candidates", List.of(obj("id", "candidate", "state", "PENDING")), "attempts", List.of()),
            obj("candidates", List.of(obj("id", "candidate", "state", laterState)), "attempts", List.of()));

        mvc.perform(get("/api/tasks/export-task/export").header("Authorization", "Bearer " + TOKEN)
                .with(value -> { value.setRemoteAddr("127.0.0.1"); return value; }))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("导出期间仓库整合记录发生变化，请读取当前状态后重试"))
            .andExpect(jsonPath("$.status").value(409));
        assertEquals("COMPLETED", store.get("task", "export-task").get("state"));
    }

    private MockHttpServletRequestBuilder request(String suffix, boolean mutation) {
        return (mutation ? post(QUEUE + suffix).contentType(MediaType.APPLICATION_JSON) : get(QUEUE + suffix))
            .with(value -> { value.setRemoteAddr("127.0.0.1"); return value; });
    }

    private MockHttpServletRequestBuilder authenticated(String suffix, boolean mutation) {
        return request(suffix, mutation).header("Authorization", "Bearer " + TOKEN);
    }
}
