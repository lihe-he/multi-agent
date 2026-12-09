package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SharedModelCapacityUpgradeTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    @ParameterizedTest
    @CsvSource({"DISPATCHING,UNKNOWN", "DISPATCHING,RESPONSE_RECEIVED", "UNKNOWN,UNKNOWN"})
    void legacyUnresolvedRequestRejectsUpgradeAndKeepsOriginalVersionAndFacts(String state, String outcome) throws Exception {
        Path data = directory.resolve("data");
        Map<String, Object> request = obj("id", "request", "engine", "API", "unit", "API_REQUEST", "state", state, "remoteOutcome", outcome);
        try (ExecutionStore store = new ExecutionStore(mapper, data.toString())) { store.put("modelRequest", request); }
        setVersion(data, 19);
        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> new ExecutionStore(mapper, data.toString(), directory.resolve("shared").toString()));
        assertTrue(failure.getMessage().contains("先使用原版本"));
        assertEquals(19, version(data));
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite"));
             var query = database.prepareStatement("SELECT entity.body FROM entities AS entity WHERE entity.kind='modelRequest' AND entity.id='request'")) {
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(request, mapper.readValue(rows.getString(1), Map.class));
            }
        }
    }

    @Test
    void legacyUnknownLeaseRequiresOriginalVersionReconciliationBeforeUpgrade() throws Exception {
        Path data = directory.resolve("data");
        try (ExecutionStore store = new ExecutionStore(mapper, data.toString())) {
            store.put("modelRequest", obj("id", "request", "engine", "API", "state", "UNKNOWN", "modelRequestLeaseId", "lease"));
            store.put("modelRequestLease", obj("id", "lease", "state", "UNKNOWN", "modelRequestId", "request"));
        }
        setVersion(data, 19);
        assertThrows(IllegalStateException.class, () -> new ExecutionStore(mapper, data.toString(), directory.resolve("shared").toString()));
        assertEquals(19, version(data));
    }

    @Test
    void completedLegacyFactsUpgradeWithoutRewritingTheirOutcomeOrBudget() throws Exception {
        Path data = directory.resolve("data");
        Map<String, Object> complete = obj("id", "complete", "engine", "API", "state", "FAILED");
        Map<String, Object> unknownWithResponse = obj("id", "unknown-response", "engine", "API", "state", "UNKNOWN", "remoteOutcome", "RESPONSE_RECEIVED");
        Map<String, Object> task = obj("id", "task", "budget", obj("usedCalls", 4, "usedDevelopmentCalls", 3, "usedReservedCalls", 1));
        try (ExecutionStore store = new ExecutionStore(mapper, data.toString())) {
            store.put("modelRequest", complete);
            store.put("modelRequest", unknownWithResponse);
            store.put("task", task);
        }
        setVersion(data, 19);
        try (ExecutionStore store = new ExecutionStore(mapper, data.toString(), directory.resolve("shared").toString())) {
            assertEquals(complete, store.get("modelRequest", "complete"));
            assertEquals(unknownWithResponse, store.get("modelRequest", "unknown-response"));
            assertEquals(task, store.get("task", "task"));
            assertEquals(20, version(data));
        }
    }

    private void setVersion(Path data, int version) throws Exception {
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var sql = database.createStatement()) {
            sql.execute("PRAGMA user_version=" + version);
        }
    }

    private int version(Path data) throws Exception {
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + data.resolve("workbench.sqlite")); var sql = database.createStatement();
             var rows = sql.executeQuery("PRAGMA user_version")) {
            assertTrue(rows.next());
            return rows.getInt(1);
        }
    }
}
