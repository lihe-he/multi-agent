package dev.agentworkbench;

import dev.agentworkbench.RepositoryIntegrationConflicts.LoadedJson;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static dev.agentworkbench.Json.obj;

/**
 * 比较本次采纳前后的 JSON 契约。预警只公开资源名和文件摘要，不复制配置值。
 */
final class IntegrationContracts {
    private static final Set<String> CONFIGS = Set.of("config.json", "appsettings.json", "application.json");

    private IntegrationContracts() {}

    static boolean supports(String path) {
        String name = fileName(path);
        return CONFIGS.contains(name) || name.equals("openapi.json") || name.endsWith(".schema.json");
    }

    private static String fileName(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    static boolean compare(String path, LoadedJson before, LoadedJson after, List<Map<String, Object>> warnings,
            List<Map<String, Object>> issues) {
        try {
            int previousIssues = issues.size();
            Map<String, Object> original = resources(path, before, issues);
            Map<String, Object> selected = resources(path, after, issues);
            for (var entry : original.entrySet()) {
                String key = entry.getKey();
                Object next = selected.get(key);
                String kind;
                String reason;
                if (entry.getValue() instanceof OpenApiContract.Operation operation) {
                    if (next instanceof OpenApiContract.Operation current) {
                        for (var change : operation.changes(current)) {
                            if (RepositoryIntegrationConflicts.warningLimit(path, warnings, issues)) return false;
                            String resource = change.resource().isEmpty() ? key : key + " · " + change.resource();
                            warnings.add(warning(path, resource, change.kind(), change.reason(), before, after));
                        }
                        continue;
                    }
                    kind = "OPENAPI_OPERATION_REMOVED";
                    reason = "所选组合删除了原接口，请核对调用方与路由";
                } else if (key.startsWith("enum:")) {
                    if (next instanceof Set<?> values && values.containsAll((Set<?>) entry.getValue())) continue;
                    kind = next == null ? "ENUM_DECLARATION_REMOVED" : "ENUM_VALUES_REMOVED";
                    reason = next == null ? "原枚举声明已移除，请核对字段及取值约束" : "原枚举值已减少或被替换，请核对存量数据与调用方";
                } else {
                    if (entry.getValue().equals(next)) continue;
                    kind = next == null ? "CONFIG_KEY_REMOVED" : "CONFIG_TYPE_CHANGED";
                    reason = next == null ? "配置项已移除，请核对读取方" : "配置项类型已改变，请核对读取方";
                }
                if (RepositoryIntegrationConflicts.warningLimit(path, warnings, issues)) return false;
                warnings.add(warning(path, key, kind, reason, before, after));
            }
            return issues.size() == previousIssues;
        } catch (IllegalArgumentException exception) {
            issues.add(obj("path", path, "status", "UNSUPPORTED_FORMAT", "reason", exception.getMessage()));
            return false;
        }
    }

    private static Map<String, Object> warning(String path, String key, String kind, String reason, LoadedJson before, LoadedJson after) {
        return obj("kind", kind, "path", path, "resource", path + " · " + key,
            "beforeSha256", before.sha256(), "afterSha256", after.sha256(), "reason", reason);
    }

    private static Map<String, Object> resources(String path, LoadedJson file, List<Map<String, Object>> issues) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (file.status().equals("ABSENT")) return result;
        String name = fileName(path);
        Map<String, Object> root = file.data();
        if (CONFIGS.contains(name)) {
            config(root, "", result, 0);
        } else if (name.equals("openapi.json")) {
            String gap = new OpenApiContract(root).collect(root.get("paths"), result);
            if (gap != null && issues.stream().noneMatch(issue -> path.equals(issue.get("path")))) {
                issues.add(obj("path", path, "status", "UNSUPPORTED_FORMAT", "reason", gap));
            }
            if (root.containsKey("components")) {
                Map<?, ?> components = object(root.get("components"));
                if (components.containsKey("schemas")) schemas(components.get("schemas"), "/components/schemas", result, 0);
            }
        } else {
            schema(root, "", result, 0);
        }
        return result;
    }

    static Map<?, ?> object(Object value) {
        if (value instanceof Map<?, ?> fields) return fields;
        throw new IllegalArgumentException("接口或模型声明必须为对象");
    }

    static String pointer(String parent, Object name) {
        return parent + "/" + name.toString().replace("~", "~0").replace("/", "~1");
    }

    static void put(Map<String, Object> result, String key, Object value) {
        if (result.size() >= 4096 || key.length() > 1024) throw new IllegalArgumentException("资源数量或路径长度超过核对上限");
        result.put(key, value);
    }

    private static void config(Map<?, ?> fields, String parent, Map<String, Object> result, int depth) {
        if (depth > 32) throw new IllegalArgumentException("配置层级超过核对上限");
        for (var field : fields.entrySet()) {
            String key = pointer(parent, field.getKey());
            Object value = field.getValue();
            String type = value == null ? "null" : value.getClass().getSimpleName();
            if (value instanceof Number) type = "number";
            put(result, "config:" + key, type);
            if (value instanceof Map<?, ?> nested) config(nested, key, result, depth + 1);
        }
    }

    private static void schemas(Object entries, String parent, Map<String, Object> result, int depth) {
        for (var child : object(entries).entrySet()) {
            schema(object(child.getValue()), pointer(parent, child.getKey()), result, depth + 1);
        }
    }

    private static void schema(Map<?, ?> fields, String key, Map<String, Object> result, int depth) {
        if (depth > 32 || key.length() > 1024) throw new IllegalArgumentException("模型层级或路径超过核对上限");
        if (fields.containsKey("enum")) {
            if (!(fields.get("enum") instanceof List<?> values) || values.isEmpty()
                    || !values.stream().allMatch(String.class::isInstance) || new HashSet<>(values).size() != values.size())
                throw new IllegalArgumentException("仅支持非空且值唯一的字符串枚举");
            put(result, "enum:#" + key, new HashSet<>(values));
        }
        for (String section : List.of("properties", "$defs", "definitions")) {
            if (fields.containsKey(section)) schemas(fields.get(section), key + "/" + section, result, depth);
        }
        if (fields.containsKey("items")) schema(object(fields.get("items")), key + "/items", result, depth + 1);
    }
}
