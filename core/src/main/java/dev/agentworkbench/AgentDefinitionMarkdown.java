package dev.agentworkbench;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;

/**
 * 职责模板的可移植 Markdown（YAML Frontmatter + 正文指令）解析、校验与无密导出。
 */
final class AgentDefinitionMarkdown {
    static final int SCHEMA_VERSION = 1;
    private static final int MAX_MARKDOWN_BYTES = 65536;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> ALLOWED_FRONTMATTER_KEYS = Set.of(
        "schemaVersion", "id", "name", "role", "capabilities", "scope", "maxCalls", "enabled"
    );
    private static final List<Pattern> SECRET_PATTERNS = List.of(
        Pattern.compile("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"),
        Pattern.compile("\\bsk-[A-Za-z0-9_-]{16,}\\b"),
        Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{20,}\\b"),
        Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b"),
        Pattern.compile("(?i)\\bBearer\\s+[A-Za-z0-9._-]{20,}\\b")
    );

    private AgentDefinitionMarkdown() { }

    /**
     * 将职责定义导出为不含路由、项目身份与凭据的可移植 Markdown 文本。
     */
    static Map<String, Object> exportMarkdown(Map<String, Object> definition, WorkbenchCatalog catalog) {
        String name = catalog.redact(str(definition, "name")).trim();
        String role = catalog.redact(str(definition, "role")).trim();
        String instructions = catalog.redact(str(definition, "instructions")).replace("\r\n", "\n").replace('\r', '\n').trim();
        List<String> capabilities = AgentPermissions.capabilities(definition.get("capabilities"));
        List<String> scope = AgentPermissions.scope(definition.get("scope")).stream().map(catalog::redact).toList();
        String definitionId = catalog.redact(str(definition, "id"));

        StringBuilder builder = new StringBuilder();
        builder.append("---\n");
        builder.append("schemaVersion: ").append(SCHEMA_VERSION).append('\n');
        if (!definitionId.isBlank()) {
            builder.append("id: ").append(quoteJson(definitionId)).append('\n');
        }
        builder.append("name: ").append(quoteJson(name)).append('\n');
        builder.append("role: ").append(quoteJson(role)).append('\n');
        builder.append("maxCalls: ").append(num(definition, "maxCalls", 8)).append('\n');
        builder.append("enabled: ").append(bool(definition, "enabled", true)).append('\n');
        builder.append("capabilities: ").append(quoteJson(capabilities)).append('\n');
        builder.append("scope: ").append(quoteJson(scope)).append('\n');
        builder.append("---\n\n");
        builder.append(instructions).append('\n');
        String markdown = builder.toString();
        parse(markdown);

        String fileName = (definitionId.isBlank() ? "agent-definition" : definitionId.replaceAll("[^A-Za-z0-9._-]", "-")) + ".md";
        return obj(
            "schemaVersion", SCHEMA_VERSION,
            "id", definitionId,
            "version", num(definition, "version", 1),
            "fileName", fileName,
            "markdown", markdown,
            "omittedHostBindings", List.of("projectId", "routeId", "credentials")
        );
    }

    /**
     * 解析并校验 Markdown 职责模板，拒绝未知字段、宿主绑定、越界路径与疑似密钥内容。
     */
    static Map<String, Object> parse(String rawMarkdown) {
        if (rawMarkdown == null || rawMarkdown.isBlank()) {
            throw new ApiException(400, "Markdown 职责模板不能为空");
        }
        if (rawMarkdown.length() > MAX_MARKDOWN_BYTES || rawMarkdown.indexOf('\0') >= 0
                || !StandardCharsets.UTF_8.newEncoder().canEncode(rawMarkdown)
                || rawMarkdown.getBytes(StandardCharsets.UTF_8).length > MAX_MARKDOWN_BYTES) {
            throw new ApiException(400, "Markdown 职责模板超过 64 KiB UTF-8 字节或包含非法字符");
        }
        String normalized = rawMarkdown.replace("\r\n", "\n").replace('\r', '\n');
        if (normalized.startsWith("\uFEFF")) {
            normalized = normalized.substring(1);
        }
        if (!normalized.startsWith("---\n")) {
            throw new ApiException(400, "职责模板必须以 YAML Frontmatter（---）开头");
        }
        int closingIndex = findClosingFence(normalized);
        if (closingIndex < 0) {
            throw new ApiException(400, "职责模板缺少独占一行的闭合 YAML Frontmatter（---）");
        }
        String frontmatterText = normalized.substring(4, closingIndex);
        int bodyStart = normalized.indexOf('\n', closingIndex);
        String bodyText = bodyStart < 0 ? "" : normalized.substring(bodyStart + 1).trim();
        if (bodyText.isEmpty() || bodyText.length() > 24000) {
            throw new ApiException(400, "职责模板的 Markdown 正文必须为 1 至 24000 字符");
        }
        rejectSecrets(frontmatterText, "Frontmatter");
        rejectSecrets(bodyText, "职责正文");

        Map<String, Object> frontmatter = parseFrontmatter(frontmatterText);
        if (frontmatter.containsKey("schemaVersion")) {
            boundedInteger(frontmatter.get("schemaVersion"), "schemaVersion", 1, SCHEMA_VERSION);
        }
        String definitionId = frontmatter.containsKey("id") ? requireDefinitionId(requiredScalar(frontmatter, "id", 100)) : "";
        String name = requiredScalar(frontmatter, "name", 160);
        String role = requiredScalar(frontmatter, "role", 64);
        List<String> capabilities = AgentPermissions.capabilities(textList(frontmatter, "capabilities", 6));
        if (capabilities.isEmpty()) {
            throw new ApiException(400, "职责模板至少需要声明一项能力");
        }
        List<String> scope = frontmatter.containsKey("scope")
            ? AgentPermissions.scope(textList(frontmatter, "scope", 100))
            : List.of("**");
        int maxCalls = frontmatter.containsKey("maxCalls")
            ? boundedInteger(frontmatter.get("maxCalls"), "maxCalls", 1, 1000)
            : 8;
        if (frontmatter.containsKey("enabled") && !(frontmatter.get("enabled") instanceof Boolean)) {
            throw new ApiException(400, "enabled 必须为布尔值");
        }

        Map<String, Object> parsed = new LinkedHashMap<>();
        if (!definitionId.isEmpty()) {
            parsed.put("id", definitionId);
        }
        parsed.put("name", name);
        parsed.put("role", role);
        parsed.put("instructions", bodyText);
        parsed.put("capabilities", capabilities);
        parsed.put("scope", scope);
        parsed.put("maxCalls", maxCalls);
        parsed.put("enabled", frontmatter.getOrDefault("enabled", true));
        return parsed;
    }

    static String requireDefinitionId(String value) {
        String definitionId = value.trim();
        validateText(definitionId, "id");
        if (!definitionId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}")) {
            throw new ApiException(400, "Agent 定义编号格式无效");
        }
        return definitionId;
    }

    private static int findClosingFence(String normalized) {
        int cursor = 4;
        while (cursor < normalized.length()) {
            int lineEnd = normalized.indexOf('\n', cursor);
            String line = lineEnd < 0 ? normalized.substring(cursor) : normalized.substring(cursor, lineEnd);
            if ("---".equals(line)) {
                return cursor;
            }
            if (lineEnd < 0) {
                break;
            }
            cursor = lineEnd + 1;
        }
        return -1;
    }

    private static Map<String, Object> parseFrontmatter(String text) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setAllowRecursiveKeys(false);
        options.setMaxAliasesForCollections(0);
        options.setNestingDepthLimit(3);
        options.setCodePointLimit(MAX_MARKDOWN_BYTES);
        Object loaded;
        try {
            loaded = new Yaml(new SafeConstructor(options)).load(text);
        } catch (YAMLException | IllegalArgumentException exception) {
            throw new ApiException(400, "Frontmatter 必须为有界、无重复字段的安全 YAML 元数据");
        }
        if (!(loaded instanceof Map<?, ?> values)) {
            throw new ApiException(400, "Frontmatter 必须为字段对象");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !ALLOWED_FRONTMATTER_KEYS.contains(key)) {
                throw new ApiException(400, "职责模板包含不支持或宿主私有字段");
            }
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static String requiredScalar(Map<String, Object> frontmatter, String key, int maxLength) {
        Object raw = frontmatter.get(key);
        if (!(raw instanceof String text) || text.isBlank() || text.length() > maxLength) {
            throw new ApiException(400, key + " 必须为 1 至 " + maxLength + " 字符的有效文字");
        }
        validateText(text, key);
        return text.trim();
    }

    private static List<String> textList(Map<String, Object> frontmatter, String key, int maxItems) {
        if (!(frontmatter.get(key) instanceof List<?> values) || values.size() > maxItems
                || values.stream().anyMatch(item -> !(item instanceof String text) || text.isBlank())) {
            throw new ApiException(400, key + " 必须为最多 " + maxItems + " 项的文字清单");
        }
        List<String> texts = values.stream().map(String.class::cast).toList();
        for (String text : texts) {
            validateText(text, key);
        }
        return texts;
    }

    private static void validateText(String text, String location) {
        if (text.indexOf('\0') >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) {
            throw new ApiException(400, location + " 包含非法字符");
        }
        rejectSecrets(text, location);
    }

    private static int boundedInteger(Object raw, String key, int min, int max) {
        if (!(raw instanceof Integer value) || value < min || value > max) {
            throw new ApiException(400, key + " 必须为 " + min + " 至 " + max + " 的整数");
        }
        return value;
    }

    private static void rejectSecrets(String content, String location) {
        for (Pattern pattern : SECRET_PATTERNS) {
            if (pattern.matcher(content).find()) {
                throw new ApiException(400, location + "疑似包含密钥或访问令牌，禁止随可移植职责模板导入或导出");
            }
        }
    }

    private static String quoteJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("职责模板字段不能序列化", exception);
        }
    }
}
