package dev.agentworkbench;

import dev.agentworkbench.RepositoryIntegrationConflicts.LoadedJson;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import static dev.agentworkbench.Json.obj;

/**
 * 比较本次采纳前后的 JSON 契约。预警只公开资源名和文件摘要，不复制配置值。
 */
final class IntegrationContracts {
    private static final Set<String> METHODS = Set.of("get", "put", "post", "delete", "options", "head", "patch", "trace");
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
            Map<String, Object> original = resources(path, before);
            Map<String, Object> selected = resources(path, after);
            for (var entry : original.entrySet()) {
                String key = entry.getKey();
                Object next = selected.get(key);
                String kind;
                String reason;
                if (key.startsWith("operation:")) {
                    if (next instanceof Set<?> required && ((Set<?>) entry.getValue()).containsAll(required)) continue;
                    kind = next == null ? "OPENAPI_OPERATION_REMOVED" : "OPENAPI_REQUIRED_INPUT_ADDED";
                    reason = next == null ? "所选组合删除了原接口，请核对调用方与路由" : "原接口新增必填参数或请求体，请核对现有调用方";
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
                warnings.add(obj("kind", kind, "path", path, "resource", path + " · " + key,
                    "beforeSha256", before.sha256(), "afterSha256", after.sha256(), "reason", reason));
            }
            return true;
        } catch (IllegalArgumentException exception) {
            issues.add(obj("path", path, "status", "UNSUPPORTED_FORMAT", "reason", exception.getMessage()));
            return false;
        }
    }

    private static Map<String, Object> resources(String path, LoadedJson file) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (file.status().equals("ABSENT")) return result;
        String name = fileName(path);
        Map<String, Object> root = file.data();
        if (CONFIGS.contains(name)) {
            config(root, "", result, 0);
        } else if (name.equals("openapi.json")) {
            if (!(root.get("openapi") instanceof String version) || !version.matches("3[.][01][.][0-9]+"))
                throw new IllegalArgumentException("仅支持 OpenAPI 3.0 和 3.1 的 JSON 描述");
            for (var route : object(root.get("paths")).entrySet()) {
                String url = route.getKey().toString();
                if (url.startsWith("x-")) continue;
                if (!url.startsWith("/")) throw new IllegalArgumentException("接口路径格式无效");
                Map<?, ?> routeFields = object(route.getValue());
                Map<String, Boolean> defaults = parameters(routeFields);
                for (var operation : routeFields.entrySet()) {
                    String method = operation.getKey().toString();
                    if (method.equals("$ref")) throw new IllegalArgumentException("未展开引用的路径描述");
                    if (!METHODS.contains(method)) continue;
                    put(result, "operation:" + method + " " + url, requiredInputs(defaults, object(operation.getValue())));
                }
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

    private static Map<?, ?> object(Object value) {
        if (value instanceof Map<?, ?> fields) return fields;
        throw new IllegalArgumentException("接口或模型声明必须为对象");
    }

    /**
     * OpenAPI 中同名、同位置的操作参数覆盖路径级声明。HTTP 头名称忽略大小写。
     */
    private static Set<String> requiredInputs(Map<String, Boolean> defaults, Map<?, ?> operation) {
        Map<String, Boolean> effective = new LinkedHashMap<>(defaults);
        effective.putAll(parameters(operation));
        Set<String> required = new HashSet<>();
        effective.forEach((name, value) -> { if (value) required.add(name); });
        if (operation.containsKey("requestBody") && isRequired(object(operation.get("requestBody")))) required.add("body");
        return required;
    }

    private static Map<String, Boolean> parameters(Map<?, ?> fields) {
        if (!fields.containsKey("parameters")) return Map.of();
        if (!(fields.get("parameters") instanceof List<?> parameters)) throw new IllegalArgumentException("接口参数必须为数组");
        Map<String, Boolean> result = new LinkedHashMap<>();
        for (Object value : parameters) {
            Map<?, ?> parameter = object(value);
            boolean required = isRequired(parameter);
            if (!(parameter.get("in") instanceof String location) || !Set.of("query", "path", "header", "cookie").contains(location)
                || !(parameter.get("name") instanceof String name) || name.isBlank() || location.equals("path") && !required)
                throw new IllegalArgumentException("接口参数的位置、名称或必填标记无效");
            String key = location + ":" + (location.equals("header") ? name.toLowerCase(Locale.ROOT) : name);
            if (result.putIfAbsent(key, required) != null) throw new IllegalArgumentException("接口参数重复声明");
        }
        return result;
    }

    private static boolean isRequired(Map<?, ?> fields) {
        if (fields.containsKey("$ref")) throw new IllegalArgumentException("未展开接口参数或请求体引用");
        if (!fields.containsKey("required")) return false;
        if (fields.get("required") instanceof Boolean value) return value;
        throw new IllegalArgumentException("接口必填标记必须为布尔值");
    }

    private static String pointer(String parent, Object name) {
        return parent + "/" + name.toString().replace("~", "~0").replace("/", "~1");
    }

    private static void put(Map<String, Object> result, String key, Object value) {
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
