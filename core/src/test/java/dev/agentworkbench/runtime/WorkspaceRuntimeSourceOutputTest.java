package dev.agentworkbench.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class WorkspaceRuntimeSourceOutputTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void sourceResponsePreservesOriginalStatusAndAllCoverageBelowTheLimit() throws Exception {
        var runtime = new WorkspaceRuntime(mapper, directory.toString());
        Map<String, Object> response = Map.of("state", "ACKNOWLEDGED", "analysis", Map.of("status", "PARTIAL",
            "captureCoverage", Map.of("status", "PARTIAL"), "analyzerCoverage", Map.of("status", "OK"),
            "coverage", Map.of("status", "PARTIAL", "dependencyClosureComplete", false)));
        assertEquals(mapper.writeValueAsString(response), runtime.sessionToolResult("source_symbols", response));
    }

    @Test
    void oversizedSourceResponseIsCompleteJsonWithOriginalSupervisorReferences() throws Exception {
        var runtime = new WorkspaceRuntime(mapper, directory.toString());
        Map<String, Object> reference = Map.of("analysisRequestId", "request-original", "supervisorRunId", "run-original",
            "processSessionId", "process-original", "snapshotId", "snapshot-original", "generationId", "generation-original", "inputSha256", "a".repeat(64));
        Map<String, Object> response = Map.of("state", "ACKNOWLEDGED", "analysis", Map.of("status", "PARTIAL", "results", "x".repeat(512_001)),
            "supervisor", Map.of("receipt", reference));
        String serialized = runtime.sessionToolResult("source_symbols", response);
        Map<String, Object> delivered = mapper.readValue(serialized, new TypeReference<>() { });
        assertEquals(Map.of("state", "REJECTED", "error", "SOURCE_RESULT_LIMIT_REACHED", "analysisOmitted", true,
            "supervisorReference", reference), delivered);
        assertTrue(serialized.length() < 1024);
        assertFalse(delivered.containsKey("analysis"));
    }
}
