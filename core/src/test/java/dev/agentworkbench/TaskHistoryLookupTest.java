package dev.agentworkbench;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.mcp.McpAccessRegistry;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 任务历史通过编号核对记录存在性，并保留原游标和错误语义。
 */
class TaskHistoryLookupTest {
    private static final String TOKEN = "task-history-lookup-http-token-over-24-characters";
    private static final String TASK_ID = "history-task";
    private static final String EVIDENCE_MARKER = "retained-history-evidence-payload:";
    @TempDir Path directory;
    private final TaskBodyCountingMapper mapper = new TaskBodyCountingMapper();
    private ExecutionStore store;
    private MockMvc mvc;

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(mapper, directory.toString());
        writeTask("UNKNOWN");
        WorkbenchEngine engine = mock(WorkbenchEngine.class);
        when(engine.terminalPage(anyString(), anyLong(), anyInt())).thenAnswer(invocation -> {
            String taskId = invocation.getArgument(0);
            long before = invocation.getArgument(1);
            int limit = invocation.getArgument(2);
            return store.terminalPage(taskId, before, limit);
        });
        WorkspaceRuntime runtime = mock(WorkspaceRuntime.class);
        ResourceManager resources = new ResourceManager();
        PlanValidator validator = new PlanValidator();
        WorkbenchCatalog catalog = new WorkbenchCatalog(store, runtime, validator);
        WorkbenchController controller = new WorkbenchController(store, catalog, engine, runtime, resources, validator, mapper,
            mock(ConfigurableApplicationContext.class));
        mvc = MockMvcBuilders.standaloneSetup(controller, new TerminalController(engine))
            .setControllerAdvice(new ApiErrors())
            .addFilters(new LocalAccessFilter(TOKEN, new McpAccessRegistry())).build();
    }

    @AfterEach
    void close() throws Exception {
        if (store != null) store.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUNNING", "PAUSED", "UNKNOWN"})
    void eventPagesReadOriginalEventsWithoutDecodingLargeTaskEvidence(String taskState) throws Exception {
        writeTask(taskState);
        store.event(TASK_ID, "LOG", "original event");
        mapper.taskBodyReadCount = 0;

        mvc.perform(authenticated(TASK_ID, "events"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.events.length()").value(1))
            .andExpect(jsonPath("$.events[0].taskId").value(TASK_ID))
            .andExpect(jsonPath("$.events[0].message").value("original event"))
            .andExpect(jsonPath("$.cursor").value(store.latestEvent()))
            .andExpect(jsonPath("$.hasMore").value(false));

        assertEquals(0, mapper.taskBodyReadCount);
        assertTrue(store.healthy());
    }

    @ParameterizedTest
    @CsvSource({
        "task-executions,executions,UNKNOWN,execution-",
        "dispatch-actions,actions,SETTLED,action-",
        "workspace-write-leases,leases,RELEASED,write-"
    })
    void historyStateFiltersKeepOriginalRowsWithoutDecodingTaskEvidence(String route, String recordsKey, String recordState,
                                                                 String idPrefix) throws Exception {
        writeHistory(2);
        store.commitRecords(Map.of(
            "taskExecution", List.of(obj("id", "execution-other", "taskId", TASK_ID, "attempt", 3, "state", "PAUSED",
                "dispatchActionId", "action-other")),
            "dispatchAction", List.of(obj("id", "action-other", "taskId", TASK_ID, "taskExecutionId", "execution-other",
                "state", "WITHDRAWN")),
            "workspaceWriteLease", List.of(obj("id", "write-other", "taskId", TASK_ID, "taskExecutionId", "execution-other",
                "state", "UNKNOWN", "protectionReleased", true))), TASK_ID, List.of());
        mapper.taskBodyReadCount = 0;

        mvc.perform(authenticated(TASK_ID, route).param("state", recordState).param("limit", "1"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$." + recordsKey + ".length()").value(1))
            .andExpect(jsonPath("$." + recordsKey + "[0].id").value(idPrefix + "2"))
            .andExpect(jsonPath("$." + recordsKey + "[0].state").value(recordState))
            .andExpect(jsonPath("$.hasMore").value(true));

        assertEquals(0, mapper.taskBodyReadCount);
        assertTrue(store.healthy());
    }

    @Test
    void terminalHistoryReadsUnknownSessionsWithoutDecodingTaskEvidence() throws Exception {
        writeHistory(2);
        mapper.taskBodyReadCount = 0;

        mvc.perform(authenticated(TASK_ID, "terminals").param("limit", "1"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.terminals.length()").value(1))
            .andExpect(jsonPath("$.terminals[0].id").value("terminal-2"))
            .andExpect(jsonPath("$.terminals[0].state").value("UNKNOWN"))
            .andExpect(jsonPath("$.hasMore").value(true));

        assertEquals(0, mapper.taskBodyReadCount);
        assertTrue(store.healthy());
    }

    @ParameterizedTest
    @ValueSource(strings = {"events", "task-executions", "dispatch-actions", "workspace-write-leases", "terminals"})
    void missingTaskRemainsNotFoundWithoutDegradingStorage(String route) throws Exception {
        mvc.perform(authenticated("missing-task", route))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.status").value(404))
            .andExpect(jsonPath("$.error").value("记录不存在：task"));
        assertTrue(store.healthy());
    }

    @ParameterizedTest
    @ValueSource(strings = {"task-executions", "dispatch-actions", "workspace-write-leases", "terminals"})
    void taskExistenceStillPrecedesNegativeHistoryCursorValidation(String route) throws Exception {
        mvc.perform(authenticated(TASK_ID, route).param("before", "-1"))
            .andExpect(status().isBadRequest());
        mvc.perform(authenticated("missing-task", route).param("before", "-1"))
            .andExpect(status().isNotFound());
        assertEquals(0, mapper.taskBodyReadCount);
        assertTrue(store.healthy());
    }

    @ParameterizedTest
    @ValueSource(strings = {"task-executions", "dispatch-actions", "workspace-write-leases"})
    void invalidHistoryStateStillPrecedesTaskLookup(String route) throws Exception {
        mvc.perform(authenticated("missing-task", route).param("state", "INVALID_STATE").param("before", "-1"))
            .andExpect(status().isBadRequest());
        assertEquals(0, mapper.taskBodyReadCount);
        assertTrue(store.healthy());
    }

    @ParameterizedTest
    @CsvSource({
        "task-executions,executions,execution-",
        "dispatch-actions,actions,action-",
        "workspace-write-leases,leases,write-",
        "terminals,terminals,terminal-"
    })
    void historicalPageLimitsAndCursorsRemainBounded(String route, String recordsKey, String idPrefix) throws Exception {
        writeHistory(101);
        mapper.taskBodyReadCount = 0;

        String first = mvc.perform(authenticated(TASK_ID, route).param("limit", "10000"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$." + recordsKey + ".length()").value(100))
            .andExpect(jsonPath("$.hasMore").value(true))
            .andReturn().getResponse().getContentAsString();
        long cursor = mapper.readTree(first).get("cursor").longValue();
        mvc.perform(authenticated(TASK_ID, route).param("before", Long.toString(cursor)).param("limit", "10000"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$." + recordsKey + ".length()").value(1))
            .andExpect(jsonPath("$." + recordsKey + "[0].id").value(idPrefix + "1"))
            .andExpect(jsonPath("$.hasMore").value(false));
        mvc.perform(authenticated(TASK_ID, route).param("limit", "0"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$." + recordsKey + ".length()").value(1))
            .andExpect(jsonPath("$.hasMore").value(true));

        assertEquals(0, mapper.taskBodyReadCount);
        assertTrue(store.healthy());
    }

    @Test
    void eventPageLimitsAndCursorContinueThroughAllOriginalEvents() throws Exception {
        List<Map<String, Object>> events = new ArrayList<>();
        for (int index = 1; index <= 201; index++) {
            events.add(obj("type", "LOG", "message", "original event " + index));
        }
        store.commitRecords(Map.of(), TASK_ID, events);
        mapper.taskBodyReadCount = 0;

        String first = mvc.perform(authenticated(TASK_ID, "events").param("limit", "10000"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.events.length()").value(200))
            .andExpect(jsonPath("$.hasMore").value(true))
            .andReturn().getResponse().getContentAsString();
        JsonNode firstPage = mapper.readTree(first);
        mvc.perform(authenticated(TASK_ID, "events").param("after", firstPage.get("cursor").asText()).param("limit", "10000"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.events.length()").value(1))
            .andExpect(jsonPath("$.events[0].message").value("original event 201"))
            .andExpect(jsonPath("$.hasMore").value(false));
        mvc.perform(authenticated(TASK_ID, "events").param("limit", "0"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.events.length()").value(1))
            .andExpect(jsonPath("$.hasMore").value(true));

        assertEquals(0, mapper.taskBodyReadCount);
        assertTrue(store.healthy());
    }

    @ParameterizedTest
    @ValueSource(strings = {"events", "task-executions", "dispatch-actions", "workspace-write-leases", "terminals"})
    void failedDatabaseConnectionRemainsServiceUnavailable(String route) throws Exception {
        Field connectionField = ExecutionStore.class.getDeclaredField("connection");
        connectionField.setAccessible(true);
        Connection connection = (Connection) connectionField.get(store);
        connection.close();

        mvc.perform(authenticated(TASK_ID, route))
            .andExpect(status().isServiceUnavailable())
            .andExpect(jsonPath("$.status").value(503));
        assertFalse(store.healthy());
    }

    private void writeTask(String state) {
        store.put("task", obj("id", TASK_ID, "state", state, "evidence", List.of(obj("id", "retained-evidence",
            "stage", "verify", "status", "CANCELLED", "output", EVIDENCE_MARKER + "v".repeat(512_000)))));
        mapper.taskBodyReadCount = 0;
    }

    private void writeHistory(int count) {
        List<Map<String, Object>> executions = new ArrayList<>();
        List<Map<String, Object>> actions = new ArrayList<>();
        List<Map<String, Object>> writeLeases = new ArrayList<>();
        List<Map<String, Object>> terminals = new ArrayList<>();
        for (int index = 1; index <= count; index++) {
            String executionId = "execution-" + index;
            String actionId = "action-" + index;
            executions.add(obj("id", executionId, "taskId", TASK_ID, "attempt", index, "state", "UNKNOWN", "dispatchActionId", actionId));
            actions.add(obj("id", actionId, "taskId", TASK_ID, "taskExecutionId", executionId, "state", "SETTLED"));
            writeLeases.add(obj("id", "write-" + index, "taskId", TASK_ID, "taskExecutionId", executionId,
                "state", "RELEASED", "protectionReleased", true));
            terminals.add(obj("id", "terminal-" + index, "taskId", TASK_ID, "state", "UNKNOWN"));
        }
        store.commitRecords(Map.of("taskExecution", executions, "dispatchAction", actions, "workspaceWriteLease", writeLeases,
            "terminalSession", terminals), TASK_ID, List.of());
    }

    private MockHttpServletRequestBuilder authenticated(String taskId, String route) {
        return get("/api/tasks/" + taskId + "/" + route).header("Authorization", "Bearer " + TOKEN)
            .with(request -> { request.setRemoteAddr("127.0.0.1"); return request; });
    }

    /**
     * 仅统计含原任务证据标记的持久化正文解析。
     */
    private static final class TaskBodyCountingMapper extends ObjectMapper {
        private int taskBodyReadCount;

        @Override
        public <T> T readValue(String content, TypeReference<T> valueTypeRef) throws JsonProcessingException {
            if (content.contains(EVIDENCE_MARKER)) taskBodyReadCount++;
            return super.readValue(content, valueTypeRef);
        }
    }
}
