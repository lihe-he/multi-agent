package dev.agentworkbench;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import static dev.agentworkbench.IntegrationContracts.object;
import static dev.agentworkbench.IntegrationContracts.pointer;

/**
 * 单份 OpenAPI 文档按实际调用位置展开。请求须继续接受原值，响应须符合原客户端预期。
 */
final class OpenApiContract {
    private static final Set<String> METHODS = Set.of("get", "put", "post", "delete", "options", "head", "patch", "trace");
    private static final Set<String> ALL_TYPES = Set.of("array", "object", "number", "integer", "string", "boolean", "null");
    private final Map<?, ?> components;
    private final boolean version31;
    private int resources;
    private int listEntries;
    private int parameters;
    private String gap;

    OpenApiContract(Map<String, Object> root) {
        if (!(root.get("openapi") instanceof String version) || !version.matches("3[.][01][.][0-9]+")) {
            throw new IllegalArgumentException("仅支持 OpenAPI 3.0 和 3.1 的 JSON 描述");
        }
        version31 = version.startsWith("3.1.");
        components = root.containsKey("components") ? object(root.get("components")) : Map.of();
    }

    record Change(String kind, String resource, String reason) {}

    record Operation(Set<String> required, Map<String, Field> requests, Map<String, Field> responses) {
        List<Change> changes(Operation next) {
            List<Change> changes = new ArrayList<>();
            if (!required.containsAll(next.required)) {
                changes.add(new Change("OPENAPI_REQUIRED_INPUT_ADDED", "", "原接口新增必填参数或请求体，请核对现有调用方"));
            }
            if (requests != null && next.requests != null) {
                compareFields(requests, next.requests, false, changes);
            }
            if (responses != null && next.responses != null) {
                compareFields(responses, next.responses, true, changes);
            }
            return changes;
        }
    }

    private enum Kind { PARAMETER, STATUS, MEDIA, PROPERTY, ITEMS }

    private record Field(Kind kind, String parent, Set<String> types, Set<String> required, Set<String> values,
                         String format, OpenApiLimits limits) {
        boolean constrained() {
            return !types.equals(ALL_TYPES) || !required.isEmpty() || !values.isEmpty() || !format.isEmpty()
                || !limits.equals(OpenApiLimits.UNRESTRICTED);
        }

        boolean accepts(Field other) {
            return types.containsAll(other.types) && (format.isEmpty() || format.equals(other.format))
                && (values.isEmpty() || !other.values.isEmpty() && values.containsAll(other.values));
        }
    }

    private static void compareFields(Map<String, Field> original, Map<String, Field> selected, boolean response,
                                      List<Change> changes) {
        for (var entry : original.entrySet()) {
            String key = entry.getKey();
            Field before = entry.getValue();
            Field after = selected.get(key);
            if (after == null) {
                // 父节点消失时只报告一次，避免一个已删除的响应重复列出所有子字段。
                if (!before.parent.isEmpty() && !selected.containsKey(before.parent)) continue;
                if (before.kind == Kind.STATUS) {
                    changes.add(new Change("OPENAPI_RESPONSE_REMOVED", key, "原响应状态已移除，请核对客户端的状态处理"));
                } else if (before.kind == Kind.MEDIA) {
                    changes.add(new Change("OPENAPI_MEDIA_REMOVED", key, "原媒体类型已移除，请核对请求和响应的编码"));
                } else if (response && before.kind == Kind.PROPERTY) {
                    changes.add(new Change("OPENAPI_RESPONSE_FIELD_REMOVED", key, "原响应字段已移除，请核对调用方的取值逻辑"));
                } else if (response && before.kind == Kind.ITEMS && before.constrained()) {
                    changes.add(new Change("OPENAPI_RESPONSE_SCHEMA_CHANGED", key, "响应数组不再声明原元素约束"));
                }
                continue;
            }
            Field receiver = response ? before : after;
            Field sender = response ? after : before;
            if (receiver.types.containsAll(sender.types)) {
                String limits = receiver.limits.restrictionsOn(sender.limits, sender.types, sender.values, sender.required.size());
                if (!limits.isEmpty()) {
                    changes.add(response
                        ? new Change("OPENAPI_RESPONSE_LIMIT_RELAXED", key, "响应可能超出原客户端接受的限制（" + limits + "）")
                        : new Change("OPENAPI_REQUEST_LIMIT_TIGHTENED", key, "原请求可能违反新的限制（" + limits + "）"));
                }
            }
            if (response) {
                if (!before.accepts(after)) {
                    changes.add(new Change("OPENAPI_RESPONSE_SCHEMA_CHANGED", key, "响应可能返回原客户端未声明的类型、格式或枚举值"));
                }
                for (String name : before.required) {
                    String child = pointer(key + "/properties", name);
                    if (!after.required.contains(name) && (!original.containsKey(child) || selected.containsKey(child))) {
                        changes.add(new Change("OPENAPI_RESPONSE_FIELD_OPTIONAL", child, "响应不再保证返回此字段"));
                    }
                }
            } else {
                if (!after.accepts(before)) {
                    changes.add(new Change("OPENAPI_REQUEST_SCHEMA_CHANGED", key, "原请求的类型、格式或枚举值可能被新接口拒绝"));
                }
                for (String name : after.required) {
                    if (!before.required.contains(name)) {
                        changes.add(new Change("OPENAPI_REQUEST_FIELD_REQUIRED", pointer(key + "/properties", name), "原请求新增必填字段，请核对现有调用方"));
                    }
                }
            }
        }
        if (!response) {
            for (var entry : selected.entrySet()) {
                Field added = entry.getValue();
                if (added.kind == Kind.ITEMS && added.constrained() && !original.containsKey(entry.getKey())
                        && original.containsKey(added.parent) && original.get(added.parent).types.contains("array")) {
                    changes.add(new Change("OPENAPI_REQUEST_SCHEMA_CHANGED", entry.getKey(), "原请求的数组元素新增取值约束"));
                }
            }
        }
    }

    String collect(Object paths, Map<String, Object> result) {
        for (var route : object(paths).entrySet()) {
            String url = route.getKey().toString();
            if (url.startsWith("x-")) continue;
            if (!url.startsWith("/")) throw new IllegalArgumentException("接口路径格式无效");
            Map<?, ?> fields = object(route.getValue());
            if (fields.containsKey("$ref")) throw new IllegalArgumentException("未展开引用的路径描述");
            var defaults = parameters(fields);
            for (var entry : fields.entrySet()) {
                String method = entry.getKey().toString();
                if (!METHODS.contains(method)) continue;
                String key = "operation:" + method + " " + url;
                IntegrationContracts.put(result, key, operation(defaults, object(entry.getValue())));
            }
        }
        return gap;
    }

    /**
     * 同一位置的操作参数覆盖路径参数，HTTP 头名称忽略大小写。
     */
    private Map<String, Map<?, ?>> parameters(Map<?, ?> fields) {
        if (!fields.containsKey("parameters")) return Map.of();
        if (!(fields.get("parameters") instanceof List<?> items)) throw new IllegalArgumentException("接口参数必须为数组");
        Map<String, Map<?, ?>> result = new LinkedHashMap<>();
        for (Object item : items) {
            if (++parameters > 8192) throw new IllegalArgumentException("接口参数数量超过核对上限");
            Map<?, ?> parameter = resolve(item, "parameters");
            boolean required = flag(parameter, "required");
            if (!(parameter.get("in") instanceof String location) || !Set.of("query", "path", "header", "cookie").contains(location)
                    || !(parameter.get("name") instanceof String name) || name.isBlank()
                    || location.equals("path") && !required) {
                throw new IllegalArgumentException("接口参数的位置、名称或必填标记无效");
            }
            String key = location + ":" + (location.equals("header") ? name.toLowerCase(Locale.ROOT) : name);
            if (result.putIfAbsent(key, parameter) != null) throw new IllegalArgumentException("接口参数重复声明");
        }
        return result;
    }

    private Operation operation(Map<String, Map<?, ?>> defaults, Map<?, ?> operation) {
        parameters += defaults.size();
        if (parameters > 8192) throw new IllegalArgumentException("接口参数展开数量超过核对上限");
        var effective = new LinkedHashMap<>(defaults);
        effective.putAll(parameters(operation));
        Set<String> required = new HashSet<>();
        effective.forEach((name, value) -> { if (flag(value, "required")) required.add(name); });
        Map<?, ?> body = operation.containsKey("requestBody") ? resolve(operation.get("requestBody"), "requestBodies") : Map.of();
        if (flag(body, "required")) required.add("body");
        // 一个方向含无法展开的模型时，保留另一方向及必填参数的已知变化。
        Map<String, Field> requests = new LinkedHashMap<>();
        try {
            for (var param : effective.entrySet()) {
                String key = pointer("parameter", param.getKey());
                Map<?, ?> parameter = param.getValue();
                if (parameter.containsKey("content") && parameter.containsKey("schema")) {
                    throw new IllegalArgumentException("接口参数不能同时声明模型与媒体类型");
                }
                if (parameter.containsKey("content")) media(parameter, key, "", requests, false);
                else schema(requests, key, "", Kind.PARAMETER, schemaOf(parameter), false, 0);
            }
            media(body, "request", "", requests, false);
        } catch (IllegalArgumentException exception) {
            if (gap == null) gap = exception.getMessage();
            requests = null;
        }
        Map<String, Field> responses = new LinkedHashMap<>();
        try {
            if (operation.containsKey("responses")) {
                for (var status : object(operation.get("responses")).entrySet()) {
                    String code = status.getKey().toString();
                    if (code.startsWith("x-")) continue;
                    if (!code.matches("default|[1-5]([0-9]{2}|XX)")) throw new IllegalArgumentException("接口响应状态格式无效");
                    String key = "response/" + code;
                    schema(responses, key, "", Kind.STATUS, Map.of(), true, 0);
                    media(resolve(status.getValue(), "responses"), key, key, responses, true);
                }
            }
        } catch (IllegalArgumentException exception) {
            if (gap == null) gap = exception.getMessage();
            responses = null;
        }
        return new Operation(required, requests, responses);
    }

    private void media(Map<?, ?> container, String key, String parent, Map<String, Field> fields, boolean response) {
        if (!container.containsKey("content")) return;
        for (var entry : object(container.get("content")).entrySet()) {
            String media = entry.getKey().toString().trim().toLowerCase(Locale.ROOT);
            if (media.isBlank()) throw new IllegalArgumentException("接口媒体类型为空");
            String path = pointer(key + "/content", media);
            schema(fields, path, parent, Kind.MEDIA, schemaOf(object(entry.getValue())), response, 0);
        }
    }

    private Map<?, ?> schemaOf(Map<?, ?> fields) {
        return fields.containsKey("schema") ? resolve(fields.get("schema"), "schemas") : Map.of();
    }

    private void schema(Map<String, Field> fields, String key, String parent, Kind kind, Map<?, ?> node, boolean response, int depth) {
        if (++resources > 4096 || depth > 32 || key.length() > 1024) throw new IllegalArgumentException("接口字段数量、层级或路径超过核对上限");
        for (String keyword : List.of("oneOf", "anyOf", "allOf", "not", "if", "then", "else", "prefixItems")) {
            if (node.containsKey(keyword)) throw new IllegalArgumentException("未展开组合或条件模型");
        }
        Set<String> required = strings(node, "required");
        Set<String> values = strings(node, "enum");
        if (node.containsKey("enum") && values.isEmpty()) throw new IllegalArgumentException("接口枚举值不能为空");
        String format = "";
        if (node.containsKey("format")) {
            if (!(node.get("format") instanceof String name) || name.isBlank()) throw new IllegalArgumentException("接口格式声明无效");
            format = name;
        }
        if (node.containsKey("properties")) {
            Map<?, ?> properties = object(node.get("properties"));
            listEntries += properties.size();
            if (listEntries > 16384) throw new IllegalArgumentException("接口字段、类型或枚举列表超过核对上限");
            for (var field : properties.entrySet()) {
                String name = field.getKey().toString();
                Map<?, ?> child = resolve(field.getValue(), "schemas");
                if (flag(child, response ? "writeOnly" : "readOnly")) {
                    required.remove(name);
                    continue;
                }
                schema(fields, pointer(key + "/properties", name), key, Kind.PROPERTY, child, response, depth + 1);
            }
        }
        if (node.containsKey("items")) {
            schema(fields, key + "/items", key, Kind.ITEMS, resolve(node.get("items"), "schemas"), response, depth + 1);
        }
        Set<String> types = types(node);
        Field value = new Field(kind, parent, types, required, values, format, OpenApiLimits.read(node, version31, types));
        if (fields.putIfAbsent(key, value) != null) throw new IllegalArgumentException("接口媒体或字段重复声明");
    }

    private Set<String> types(Map<?, ?> node) {
        if (!node.containsKey("type")) return ALL_TYPES;
        Set<String> types = new HashSet<>();
        if (node.get("type") instanceof String name) types.add(name);
        else if (version31) types.addAll(strings(node, "type"));
        if (types.isEmpty() || !ALL_TYPES.containsAll(types) || !version31 && types.contains("null")) {
            throw new IllegalArgumentException("接口模型类型无效");
        }
        if (types.contains("number")) types.add("integer");
        if (!version31 && flag(node, "nullable")) types.add("null");
        return types;
    }

    private Set<String> strings(Map<?, ?> node, String key) {
        Set<String> values = new LinkedHashSet<>();
        if (!node.containsKey(key)) return values;
        if (!(node.get(key) instanceof List<?> items)) throw new IllegalArgumentException("接口模型的类型、枚举或必填字段列表无效");
        listEntries += items.size();
        if (listEntries > 16384) throw new IllegalArgumentException("接口字段、类型或枚举列表超过核对上限");
        for (Object item : items) {
            if (!(item instanceof String name) || key.equals("required") && name.length() > 1024 || !values.add(name)) throw new IllegalArgumentException("仅支持无重复项的字符串列表");
        }
        return values;
    }

    static boolean flag(Map<?, ?> node, String name) {
        if (!node.containsKey(name)) return false;
        if (node.get(name) instanceof Boolean value) return value;
        throw new IllegalArgumentException("接口标记必须为布尔值");
    }

    /**
     * 引用只可指向同一文件的对应组件，绝不按文档中的路径或网址读取其他资源。
     */
    private Map<?, ?> resolve(Object raw, String section) {
        Map<?, ?> node = object(raw);
        String prefix = "#/components/" + section + "/";
        int count = 0;
        while (node.containsKey("$ref")) {
            if (++count > 16 || node.size() != 1 || !(node.get("$ref") instanceof String ref) || !ref.startsWith(prefix)) {
                throw new IllegalArgumentException("接口引用未展开，仅支持文件内的独立组件引用");
            }
            String token = ref.substring(prefix.length());
            if (token.isEmpty() || token.length() > 1024 || !token.matches("(?:[^~/%\\p{Cntrl}]|~[01])++")) {
                throw new IllegalArgumentException("接口组件引用格式无效");
            }
            String name = token.replace("~1", "/").replace("~0", "~");
            node = object(object(components.get(section)).get(name));
        }
        return node;
    }
}
