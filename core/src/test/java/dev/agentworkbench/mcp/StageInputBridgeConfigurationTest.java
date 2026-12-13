package dev.agentworkbench.mcp;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.*;

class StageInputBridgeConfigurationTest {
    private static final String TOKEN = "stage_" + "a".repeat(43);
    private static final String ENDPOINT = "http://127.0.0.1:18765/api/mcp/stage-input/bridge_1";

    @Test
    void parsesTheExactBridgeShapeAndRedactsTheToken() {
        StageInputBridgeConfiguration configuration = StageInputBridgeConfiguration.required(obj("endpoint", ENDPOINT, "token", TOKEN));

        assertEquals(URI.create(ENDPOINT), configuration.endpoint());
        assertEquals(TOKEN, configuration.token());
        assertEquals(Map.of("endpoint", ENDPOINT, "tokenConfigured", true), configuration.redactedMetadata());
        assertFalse(configuration.toString().contains(TOKEN));
        assertFalse(configuration.redactedMetadata().toString().contains(TOKEN));
    }

    @Test
    void absentBridgeIsAllowedOnlyThroughTheOptionalParser() {
        assertEquals(Optional.empty(), StageInputBridgeConfiguration.optional(null));
        assertEquals(Optional.empty(), StageInputBridgeConfiguration.optional(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> StageInputBridgeConfiguration.required(null));
    }

    @Test
    void rejectsUnknownFieldsWrongTypesAndNonObjectValues() {
        List<Object> invalid = List.of(
            "bridge",
            List.of(),
            obj("endpoint", ENDPOINT),
            obj("token", TOKEN),
            obj("endpoint", ENDPOINT, "token", TOKEN, "extra", true),
            obj("endpoint", ENDPOINT, "token", TOKEN, 7, "invalid"),
            obj("endpoint", 7, "token", TOKEN),
            obj("endpoint", ENDPOINT, "token", 7));

        for (Object value : invalid) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> StageInputBridgeConfiguration.optional(value), String.valueOf(value));
            assertFalse(error.getMessage().contains(TOKEN));
        }
    }

    @Test
    void acceptsOnlyARealLoopbackStageInputEndpoint() {
        for (String endpoint : List.of(
            "http://localhost:18765/api/mcp/stage-input/bridge_1",
            "http://[::1]:18765/api/mcp/stage-input/bridge_1")) {
            assertDoesNotThrow(() -> StageInputBridgeConfiguration.required(obj("endpoint", endpoint, "token", TOKEN)));
        }

        for (String endpoint : List.of(
            "/api/mcp/stage-input/bridge_1",
            "https://127.0.0.1:18765/api/mcp/stage-input/bridge_1",
            "http://example.invalid:18765/api/mcp/stage-input/bridge_1",
            "http://127.0.0.1/api/mcp/stage-input/bridge_1",
            "http://127.0.0.1:18765/api/mcp/stage-input/bridge_1/child",
            "http://127.0.0.1:18765/api/mcp/stage-input/",
            "http://127.0.0.1:18765/api/mcp/stage-input/bridge%2F1",
            "http://user:password@127.0.0.1:18765/api/mcp/stage-input/bridge_1",
            "http://127.0.0.1:18765/api/mcp/stage-input/bridge_1?token=secret",
            "http://127.0.0.1:18765/api/mcp/stage-input/bridge_1#secret")) {
            assertThrows(IllegalArgumentException.class,
                () -> StageInputBridgeConfiguration.required(obj("endpoint", endpoint, "token", TOKEN)), endpoint);
        }
    }

    @Test
    void validatesTheOpaqueShortLivedBearerTokenWithoutEchoingIt() {
        for (String token : List.of(
            "stage_" + "a".repeat(42),
            "stage_" + "a".repeat(44),
            "mcp_" + "a".repeat(43),
            "stage_" + "a".repeat(42) + "/",
            " stage_" + "a".repeat(43),
            "stage_" + "a".repeat(43) + " ")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> StageInputBridgeConfiguration.required(obj("endpoint", ENDPOINT, "token", token)));
            assertFalse(error.getMessage().contains(token));
        }
    }

    @Test
    void directConstructionUsesTheSameSecurityValidation() {
        assertThrows(IllegalArgumentException.class,
            () -> new StageInputBridgeConfiguration(URI.create(ENDPOINT), "secret"));
        assertThrows(IllegalArgumentException.class,
            () -> new StageInputBridgeConfiguration(URI.create("http://10.0.0.1:18765/api/mcp/stage-input/bridge_1"), TOKEN));
    }
}
