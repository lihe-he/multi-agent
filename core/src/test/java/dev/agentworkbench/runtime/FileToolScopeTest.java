package dev.agentworkbench.runtime;

import dev.agentworkbench.AgentPermissions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.*;

class FileToolScopeTest {
    @Test
    void combinesParentDefinitionAndRequestWithoutMutatingThePolicy() {
        var parent = obj("capabilities", List.of("read", "write", "verify"),
            "readScopeLayers", List.of(List.of("docs/", "src/")), "writeScopeLayers", List.of(List.of("src/")));
        var definition = obj("capabilities", List.of("read", "write", "verify"), "scope", List.of("**/*.md", "src/*.java"));
        var request = obj("scope", List.of("docs/中文 文件.md", "src/Worker.java", "src/Test.java", "work.txt", "notes/a.md"));
        var policy = AgentPermissions.narrow(parent, definition, request);
        var read = FileToolScope.resolve(policy, "read", List.of(), name -> false);
        var write = FileToolScope.resolve(policy, "write", List.of("src/Worker.java"), name -> false);
        assertEquals(List.of("docs/中文 文件.md", "src/Worker.java", "src/Test.java"), read.parameter().get("enum"));
        assertEquals(List.of("src/Worker.java"), write.parameter().get("enum"));
        assertEquals(AgentPermissions.narrow(parent, definition, request), policy);
        assertFalse(AgentPermissions.toolAvailable(policy, "run_command"));
        assertTrue(AgentPermissions.toolAvailable(policy, "write_file"));
        assertThrows(IllegalArgumentException.class, () -> AgentPermissions.requireTool(policy, "write_file", obj("path", "docs/中文 文件.md")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"src/", "src/*.ts", "src/?ile.md", "src/[ab].json", "src/{a,b}.json", "**/*.txt"})
    void preservesNonLiteralPatternsWithoutOfferingThemAsFileNames(String pattern) {
        var policy = obj("readScopeLayers", List.of(List.of("**"), List.of(pattern), List.of(pattern), List.of(".", "unused")));
        var scope = FileToolScope.resolve(policy, "read", null, name -> false);
        assertEquals(List.of(List.of(pattern)), scope.layers());
        assertFalse(scope.parameter().containsKey("enum"));
        assertFalse(scope.empty());
    }

    @Test
    void anEmptyIntersectionIsDistinctFromUnrestrictedAccess() {
        var none = obj("readScopeLayers", List.of(List.of("src/"), List.of("docs/a.md", "src/private.txt")));
        var empty = FileToolScope.resolve(none, "read", List.of(), "src/private.txt"::equals);
        assertTrue(empty.empty());
        assertEquals(List.of(List.of()), empty.layers());
        var unrestricted = FileToolScope.resolve(Map.of(), "write", List.of("**"), name -> false);
        assertFalse(unrestricted.empty());
        assertTrue(unrestricted.layers().isEmpty());
        assertFalse(unrestricted.parameter().containsKey("enum"));
    }

    @Test
    void commandAvailabilityRequiresAllOfTheExecutionChecks() {
        for (var capabilities : List.of(List.of("verify"), List.of("write"), List.of("verify", "write"))) {
            for (var layers : List.of(List.of(List.of("**")), List.of(List.of("src/")))) {
                var policy = obj("capabilities", capabilities, "writeScopeLayers", layers);
                boolean allowed = capabilities.size() == 2 && layers.getFirst().contains("**");
                assertEquals(allowed, AgentPermissions.toolAvailable(policy, "run_command"));
                if (allowed) AgentPermissions.requireTool(policy, "run_command", Map.of());
                else assertThrows(IllegalArgumentException.class, () -> AgentPermissions.requireTool(policy, "run_command", Map.of()));
            }
        }
    }
}
