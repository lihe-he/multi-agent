package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.strings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 校验 Markdown 职责模板导出脱敏、结构校验、密钥拦截与版本隔离。
 */
class AgentDefinitionMarkdownTest {
    @TempDir Path tempDir;
    private ExecutionStore store;
    private WorkbenchCatalog catalog;

    @BeforeEach
    void setUp() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        store = new ExecutionStore(mapper, tempDir.resolve("data").toString());
        WorkspaceRuntime runtime = new ProcessWorkspaceRuntime(mapper, tempDir.resolve("data").toString());
        catalog = new WorkbenchCatalog(store, runtime, new PlanValidator());
        catalog.defaults();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    void exportsWithoutHostBindingsAndRoundtripsThroughPreviewAndImport() {
        Map<String, Object> route = catalog.saveRoute(obj(
            "name", "Local API",
            "engine", "API",
            "model", "gpt-test",
            "provider", "local",
            "baseUrl", "http://127.0.0.1:19999/v1",
            "enabled", true
        ));
        Map<String, Object> created = catalog.saveAgentDefinition(obj(
            "id", "portable-auditor",
            "name", "架构审计员",
            "role", "reviewer",
            "instructions", "逐项核对模块边界与证据链。\n保留未知项与反证条件。",
            "capabilities", List.of("read", "search"),
            "scope", List.of("core/src/**", "docs/**"),
            "routeId", route.get("id"),
            "maxCalls", 12,
            "enabled", true
        ));
        assertEquals(1, num(created, "version", 0));

        Map<String, Object> exported = catalog.exportAgentDefinitionMarkdown("portable-auditor");
        String markdown = str(exported, "markdown");
        assertTrue(markdown.startsWith("---\n"));
        assertFalse(markdown.contains(str(route, "id")), "导出模板不得携带本机 routeId");
        assertEquals("portable-auditor.md", str(exported, "fileName"));

        Map<String, Object> preview = catalog.previewAgentDefinitionMarkdown(obj("markdown", markdown));
        assertTrue(bool(preview, "valid", false));
        assertEquals(1, num(map(preview, "existing"), "version", 0));
        assertEquals(List.of("read", "search"), strings(map(preview, "parsed").get("capabilities")));

        assertThrows(ApiException.class,
            () -> catalog.importAgentDefinitionMarkdown(obj("markdown", markdown, "expectedVersion", 99)));

        Map<String, Object> updated = catalog.importAgentDefinitionMarkdown(obj(
            "markdown", markdown.replace("maxCalls: 12", "maxCalls: 16"),
            "expectedVersion", 1
        ));
        assertEquals(2, num(updated, "version", 0));
        assertEquals(16, num(updated, "maxCalls", 0));
        assertEquals("", str(updated, "routeId"));
    }

    @Test
    void rejectsEmbeddedSecretsHostFieldsAndPathTraversal() {
        String withSecret = """
            ---
            schemaVersion: 1
            name: "带密钥的模板"
            role: developer
            capabilities: [read, search]
            ---
            请使用 sk-1234567890abcdefghijklmnop 调用外部接口。
            """;
        assertThrows(ApiException.class, () -> AgentDefinitionMarkdown.parse(withSecret));

        String withHostField = """
            ---
            schemaVersion: 1
            name: "带私有路由字段"
            role: developer
            routeId: "host-route-1"
            capabilities: [read]
            ---
            只读调查。
            """;
        assertThrows(ApiException.class, () -> AgentDefinitionMarkdown.parse(withHostField));

        String withTraversalScope = """
            ---
            schemaVersion: 1
            name: "越界路径模板"
            role: developer
            capabilities:
              - read
            scope:
              - "../outside/**"
            ---
            不允许越界路径。
            """;
        assertThrows(ApiException.class, () -> AgentDefinitionMarkdown.parse(withTraversalScope));
    }

    @Test
    void preservesUnicodeQuotedFieldsAndMarkdownBodyAcrossExport() {
        String name = "架构 \"审计\" 😀\t第二行\n需求";
        String instructions = "# 核对职责\n\n读取 `docs/**`。\n\n---\n\n保留未知项。";
        catalog.saveAgentDefinition(obj("id", "unicode-auditor", "name", name, "role", "2026-12-04",
            "instructions", instructions, "capabilities", List.of("read", "search"),
            "scope", List.of("docs/{a,b}/**", "src/含 空格/**"), "maxCalls", 5, "enabled", false));

        String markdown = str(catalog.exportAgentDefinitionMarkdown("unicode-auditor"), "markdown");
        Map<String, Object> parsed = AgentDefinitionMarkdown.parse("\uFEFF" + markdown.replace("\n", "\r\n"));
        assertEquals(name, parsed.get("name"));
        assertEquals("2026-12-04", parsed.get("role"));
        assertEquals(instructions, parsed.get("instructions"));
        assertEquals(List.of("docs/{a,b}/**", "src/含 空格/**"), parsed.get("scope"));
        assertEquals(false, parsed.get("enabled"));
    }

    @Test
    void rejectsYamlTypeConfusionDuplicateFieldsAliasesAndObjectTags() {
        for (String field : List.of(
                "name: null", "name: true", "name: 42", "name: 2026-12-04", "name: [one]",
                "role: false", "role: 2026-12-04", "id: null", "id: [one]", "schemaVersion: \"1\"",
                "schemaVersion: 1.0", "schemaVersion: 2", "maxCalls: 1.5", "maxCalls: \"8\"", "maxCalls: null", "maxCalls: !!int nope",
                "enabled: \"false\"", "enabled: null", "capabilities: read", "capabilities: null",
                "capabilities: [read, false]", "capabilities: {read: true}", "scope: null", "scope: [false]",
                "scope: [[src]]", "routeId: hidden", "projectId: hidden", "unknown: value")) {
            String key = field.substring(0, field.indexOf(':'));
            String markdown = template("", "核对原始资料。");
            if (List.of("name", "role", "capabilities").contains(key)) {
                markdown = markdown.replaceFirst("(?m)^" + key + ":.*$", field);
            } else {
                markdown = template(field + "\n", "核对原始资料。");
            }
            String invalid = markdown;
            assertEquals(400, assertThrows(ApiException.class, () -> AgentDefinitionMarkdown.parse(invalid), field).status());
        }
        for (String yaml : List.of(
                "name: first\nname: second\nrole: reviewer\ncapabilities: [read]\n",
                "name: !unsafe payload\nrole: reviewer\ncapabilities: [read]\n",
                "name: !!java.lang.ProcessBuilder {}\nrole: reviewer\ncapabilities: [read]\n",
                "name: audit\nrole: reviewer\ncapabilities: &cap [read]\nscope: *cap\n",
                "name: audit\nrole: reviewer\ncapabilities: [read]\nscope: &loop [*loop]\n",
                "name: audit\nrole: reviewer\ncapabilities: [read]\nscope: [[[[src]]]]\n",
                "? [name, role]\n: audit\ncapabilities: [read]\n")) {
            assertEquals(400, assertThrows(ApiException.class,
                () -> AgentDefinitionMarkdown.parse("---\n" + yaml + "---\n核对资料。"), yaml).status());
        }
    }

    @Test
    void enforcesUtf8ByteLimitAndRejectsMalformedUnicodeAndFences() {
        String base = template("#\n", "核对资料。");
        int padding = 65536 - base.getBytes(StandardCharsets.UTF_8).length;
        String atLimit = template("#" + "a".repeat(padding) + "\n", "核对资料。");
        assertEquals(65536, atLimit.getBytes(StandardCharsets.UTF_8).length);
        assertEquals("核对资料。", AgentDefinitionMarkdown.parse(atLimit).get("instructions"));
        assertEquals(400, assertThrows(ApiException.class, () -> AgentDefinitionMarkdown.parse(atLimit + "a")).status());
        String multibyte = template("#" + "中".repeat(22000) + "\n", "核对资料。");
        assertTrue(multibyte.length() < 65536);
        assertEquals(400, assertThrows(ApiException.class, () -> AgentDefinitionMarkdown.parse(multibyte)).status());
        String encodedSurrogate = template("", "检查").replace("name: 模板", "name: \"bad\\uD800\"");
        for (String invalid : List.of(
                template("", "x" + (char) 0xD800), encodedSurrogate,
                template("", "检查").replace("\n---\n检查", "\n  ---\n检查"),
                "---\n---\n检查", template("", " "), template("", "x".repeat(24001)))) {
            assertEquals(400, assertThrows(ApiException.class, () -> AgentDefinitionMarkdown.parse(invalid)).status());
        }
        String encodedNull = template("", "检查").replace("name: 模板", "name: \"bad\\0text\"");
        assertEquals(400, assertThrows(ApiException.class, () -> AgentDefinitionMarkdown.parse(encodedNull)).status());
    }

    @Test
    void checksDecodedMetadataSecretsAndRedactsKnownSessionCredentialsOnExport() {
        String secret = "sk-1234567890abcdefghijklmnop";
        String encoded = template("", "核对资料。").replace("name: 模板", "name: \"\\u0073k-1234567890abcdefghijklmnop\"");
        assertEquals(400, assertThrows(ApiException.class, () -> AgentDefinitionMarkdown.parse(encoded)).status());
        for (String field : List.of("role: " + secret, "scope: [\"docs/" + secret + "/**\"]", "id: " + secret)) {
            String markdown = field.startsWith("role:")
                ? template("", "检查").replace("role: reviewer", field)
                : template(field + "\n", "检查");
            assertEquals(400, assertThrows(ApiException.class, () -> AgentDefinitionMarkdown.parse(markdown)).status());
        }
        String credential = "session-fixture-token-without-vendor-pattern";
        catalog.saveRoute(obj("name", "Secret route", "engine", "API", "model", "fixture", "provider", "fixture",
            "baseUrl", "http://127.0.0.1:19999/v1", "apiKey", credential));
        catalog.saveAgentDefinition(obj("id", "known-secret-auditor", "name", "核对 " + credential,
            "role", "reviewer", "instructions", "核对 " + credential + " 对应配置。", "capabilities", List.of("read")));
        String markdown = str(catalog.exportAgentDefinitionMarkdown("known-secret-auditor"), "markdown");
        assertFalse(markdown.contains(credential));
        assertTrue(markdown.contains("[REDACTED]"));
        assertEquals("核对 [REDACTED] 对应配置。", AgentDefinitionMarkdown.parse(markdown).get("instructions"));
        catalog.saveAgentDefinition(obj("id", "unknown-secret-auditor", "name", "审计员", "role", secret,
            "instructions", "检查资料。", "capabilities", List.of("read")));
        assertEquals(400, assertThrows(ApiException.class,
            () -> catalog.exportAgentDefinitionMarkdown("unknown-secret-auditor")).status());
    }

    @Test
    void importsNewRevisionWithoutChangingFrozenResponsibilitiesOrParentPermissions() {
        Map<String, Object> route = catalog.saveRoute(obj("name", "Snapshot route", "engine", "API", "model", "fixture",
            "baseUrl", "http://127.0.0.1:19999/v1", "enabled", true));
        Map<String, Object> previous = catalog.saveAgentDefinition(obj("id", "pinned-auditor", "name", "审计员", "role", "reviewer",
            "instructions", "核对资料。", "capabilities", List.of("read", "search"), "scope", List.of("src/**")));
        Map<String, Object> snapshot = CollaborationPolicy.snapshot(store, "project-one", route, obj(),
            obj("enabled", true, "definitionIds", List.of("pinned-auditor"), "definitionVersions", obj("pinned-auditor", 1)));
        String markdown = str(catalog.exportAgentDefinitionMarkdown("pinned-auditor"), "markdown")
            .replace("[\"read\",\"search\"]", "[read, search, write]");
        Map<String, Object> updated = catalog.importAgentDefinitionMarkdown(obj("markdown", markdown, "expectedVersion", 1));
        assertEquals(2, num(updated, "version", 0));
        Map<String, Object> frozen = obj();
        frozen.putAll(objects(snapshot.get("definitions")).getFirst());
        frozen.remove("routeSnapshot");
        assertEquals(previous, frozen);
        assertEquals(previous, map(store.list("agentDefinitionRevision").getFirst(), "record"));
        Map<String, Object> narrowed = AgentPermissions.narrow(obj("capabilities", List.of("read", "search")), updated, obj());
        assertFalse(AgentPermissions.has(narrowed, "write"));
        assertEquals(409, assertThrows(ApiException.class,
            () -> catalog.importAgentDefinitionMarkdown(obj("markdown", markdown, "expectedVersion", 1))).status());
    }

    private static String template(String metadata, String body) {
        return "---\nname: 模板\nrole: reviewer\ncapabilities: [read, search]\n" + metadata + "---\n" + body;
    }
}
