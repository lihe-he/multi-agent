package dev.agentworkbench.runtime;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompletionFollowupTest {
    @Test
    void requiresAnExplicitLocalApiProvider() {
        var route = obj("engine", "API", "provider", "oLLaMa", "baseUrl", "http://127.0.0.1:11434/v1");
        assertTrue(WorkspaceRuntime.localOllama(route));
        for (String address : List.of("http://[::1]/v1", "https://localhost/v1")) {
            route.put("baseUrl", address);
            assertTrue(WorkspaceRuntime.localOllama(route));
        }
        for (String address : List.of("", "https://localhost.example.org", "http://bad host", "https://example.org/v1")) {
            route.put("baseUrl", address);
            assertFalse(WorkspaceRuntime.localOllama(route));
        }
        route.put("baseUrl", "http://localhost");
        route.put("provider", "local");
        assertFalse(WorkspaceRuntime.localOllama(route));
    }

    @Test
    void bindsRequestedLabelsAndRequiresAllThreeCritiqueFields() {
        var correction = CompletionFollowup.parse(obj("followupPrompt", "补充", "correctionFields", List.of("P3", "T1")));
        assertNotNull(correction);
        var schema = map(map(correction.responseFormat(), "json_schema"), "schema");
        var fields = map(map(schema, "properties"), "corrections");
        assertEquals(List.of("P3", "T1"), fields.get("required"));
        var opinion = map(map(fields, "properties"), "P3");
        assertEquals(List.of("quote", "test", "source"), opinion.get("required"));
        assertEquals(false, opinion.get("additionalProperties"));
        assertEquals(3, map(opinion, "properties").size());
        assertNotNull(CompletionFollowup.parse(obj("followupPrompt", "补充", "correctionFields", List.of("C1", "unknowns", "T11"))));
    }

    @Test
    void rejectsAmbiguousOrUnboundedDecisionsAndPreservesPlainChecks() {
        assertEquals(Map.of(), CompletionFollowup.parse(obj("followupPrompt", "核实")).responseFormat());
        assertNull(CompletionFollowup.parse(obj("followupPrompt", " ")));
        assertNull(CompletionFollowup.parse(obj("followupPrompt", "核实", "response_format", Map.of())));
        for (var fields : List.of(List.of(), List.of("P1", "P1"), List.of("T0"), List.of("P1", "C2"), List.of("answer"),
                List.of(3), List.of("T1000000"), IntStream.rangeClosed(1, 129).mapToObj(i -> "T" + i).toList())) {
            assertNull(CompletionFollowup.parse(obj("followupPrompt", "核实", "correctionFields", fields)));
        }
    }
}
