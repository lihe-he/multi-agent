package dev.agentworkbench.publicsearch;

import dev.agentworkbench.ApiException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.*;

class TaskQueryPolicyTest {
    @Test
    void freezesExplicitTaskUserPolicyAndAppliesContractScope() {
        Map<String, Object> contract = contract();
        Map<String, Object> saved = TaskQueryPolicy.snapshot(contract, 2);
        TaskQueryPolicy policy = TaskQueryPolicy.resolve(contract, obj("version", 2, "queryPermissions", saved));
        assertEquals("TASK_USER", saved.get("actorKind"));
        assertEquals(List.of("read", "search"), saved.get("capabilities"));
        assertTrue(policy.permits("src/main.java")); assertFalse(policy.permits("docs/guide.md"));
        assertFalse(policy.permits("../src/main.java")); assertFalse(policy.permits("C:\\outside\\main.java"));
        assertThrows(UnsupportedOperationException.class, () -> saved.put("actorKind", "ROOT_STAGE"));
        assertThrows(UnsupportedOperationException.class, () -> ((List<?>) saved.get("readScopeLayers")).clear());
    }

    @Test
    void canonicalOrderDoesNotChangeScopeDigest() {
        Map<String, Object> left = contract(), right = contract();
        left.put("scope", List.of("src/**", "docs/**", "src/**")); right.put("scope", List.of("docs/**", "src/**"));
        TaskQueryPolicy a = TaskQueryPolicy.resolve(left, obj("version", 1, "queryPermissions", TaskQueryPolicy.snapshot(left, 1)));
        TaskQueryPolicy b = TaskQueryPolicy.resolve(right, obj("version", 1, "queryPermissions", TaskQueryPolicy.snapshot(right, 1)));
        assertEquals(a.scopeDigest(), b.scopeDigest());
        assertTrue(a.permits("docs/guide.md"));
    }

    @Test
    void missingMalformedOrUnconfirmedPolicyNeverDefaultsToUnrestricted() {
        Map<String, Object> contract = contract(), execution = obj("version", 1, "queryPermissions", TaskQueryPolicy.snapshot(contract, 1));
        assert409(() -> TaskQueryPolicy.resolve(contract, obj("version", 1)));
        contract.put("confirmed", false); assert409(() -> TaskQueryPolicy.resolve(contract, execution));
        contract.put("confirmed", true); contract.remove("scope"); assert409(() -> TaskQueryPolicy.snapshot(contract, 1));
        contract.put("scope", List.of("../outside")); assert409(() -> TaskQueryPolicy.snapshot(contract, 1));
        contract.put("scope", List.of("src/\ud800")); assert409(() -> TaskQueryPolicy.snapshot(contract, 1));
    }

    @Test
    void staleExecutionContractOrTamperedFieldsAreRejected() {
        Map<String, Object> contract = contract();
        Map<String, Object> execution = obj("version", 1, "queryPermissions", TaskQueryPolicy.snapshot(contract, 1));
        contract.put("scope", List.of("docs/**")); assert409(() -> TaskQueryPolicy.resolve(contract, execution));
        contract.put("scope", List.of("src/**")); contract.put("version", 2); assert409(() -> TaskQueryPolicy.resolve(contract, execution));
        contract.put("version", 1); execution.put("version", 2); assert409(() -> TaskQueryPolicy.resolve(contract, execution));
        execution.put("version", 1); Map<String, Object> tampered = new java.util.LinkedHashMap<>(TaskQueryPolicy.snapshot(contract, 1));
        tampered.put("unexpected", "ROOT_STAGE"); execution.put("queryPermissions", tampered); assert409(() -> TaskQueryPolicy.resolve(contract, execution));
    }

    @Test
    void readAndSearchAreBothRequiredAndNumericVersionsCannotNarrow() {
        Map<String, Object> contract = contract(); contract.put("permissions", List.of("read", "write"));
        assert409(() -> TaskQueryPolicy.resolve(contract, obj("version", 1, "queryPermissions", TaskQueryPolicy.snapshot(contract, 1))));
        contract.put("permissions", List.of("read", "search")); contract.put("version", 4_294_967_297L);
        assert409(() -> TaskQueryPolicy.snapshot(contract, 1));
        contract.put("version", "1"); assert409(() -> TaskQueryPolicy.snapshot(contract, 1));
    }

    static Map<String, Object> contract() {
        return obj("id", "contract-a", "version", 1, "confirmed", true, "scope", new ArrayList<>(List.of("src/**")), "permissions", List.of("read", "search", "write", "verify"));
    }

    private static void assert409(org.junit.jupiter.api.function.Executable action) { assertEquals(409, assertThrows(ApiException.class, action).status()); }
}
