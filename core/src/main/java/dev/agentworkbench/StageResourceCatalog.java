package dev.agentworkbench;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.now;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;

/**
 * 明确登记本核心的逻辑容量；声明不提供数据库、操作系统或外部服务访问授权。
 */
final class StageResourceCatalog {
    static final String SCOPE = "LOCAL_CORE_LOGICAL_RESERVATIONS";
    private static final Set<String> CREATE_FIELDS = Set.of("id", "name", "description", "capacity", "projectIds");
    private static final Set<String> DEFINITION_FIELDS = Set.of("id", "version", "name", "description", "capacity", "projectIds",
        "enabled", "scope", "createdAt", "updatedAt");
    private static final Set<String> BINDING_FIELDS = Set.of("id", "version", "name", "description", "capacity", "projectIds", "scope");
    private static final Set<String> ACTIVE_STATES = Set.of("WAITING", "HELD", "UNKNOWN");
    private final ExecutionStore store;

    StageResourceCatalog(ExecutionStore store) { this.store = store; }

    Map<String, Object> list(String projectId) {
        synchronized (store) {
            requireProject(projectId);
            List<Map<String, Object>> definitions = new ArrayList<>();
            for (Map<String, Object> definition : store.list("stageResourceDefinition")) {
                validDefinition(definition);
                historicalBinding(str(definition, "id"), num(definition, "version", -1), "");
                if (projectId.isBlank() || projects(definition.get("projectIds")).contains(projectId)) definitions.add(definition);
            }
            definitions.sort((left, right) -> str(left, "id").compareTo(str(right, "id")));
            return obj("protocolVersion", 1, "scope", SCOPE, "definitions", definitions);
        }
    }

    Map<String, Object> create(Map<String, Object> input) {
        fields(input, CREATE_FIELDS, "资源登记");
        String resourceId = uuid(input.get("id"));
        String name = text(input, "name", 120, false), description = text(input, "description", 2000, true);
        int capacity = integer(input.get("capacity"), 1, 64, "capacity");
        List<String> projectIds = projects(input.get("projectIds"));
        synchronized (store) {
            if (store.find("stageResourceDefinition", resourceId) != null || store.find("stageResourceVersion", resourceId + ":v1") != null) {
                throw new ApiException(409, "资源编号已经登记，请读取原编号核对，不能重复创建");
            }
            List<Map<String, Object>> definitions = store.list("stageResourceDefinition");
            if (definitions.size() >= 64) throw new ApiException(409, "本核心最多登记 64 个阶段资源");
            for (Map<String, Object> definition : definitions) {
                validDefinition(definition);
                if (name.equals(str(definition, "name"))) throw new ApiException(409, "资源名称已经使用，请明确区分资源用途");
            }
            for (String projectId : projectIds) store.get("project", projectId);
            String timestamp = now();
            Map<String, Object> definition = obj("id", resourceId, "version", 1, "name", name, "description", description,
                "capacity", capacity, "projectIds", projectIds, "enabled", true, "scope", SCOPE, "createdAt", timestamp, "updatedAt", timestamp);
            save(definition);
            return definition;
        }
    }

    Map<String, Object> setEnabled(String id, Map<String, Object> input) {
        fields(input, Set.of("expectedVersion", "enabled"), "资源启停");
        String resourceId = uuid(id);
        int expected = integer(input.get("expectedVersion"), 1, Integer.MAX_VALUE, "expectedVersion");
        if (!(input.get("enabled") instanceof Boolean enabled)) throw new ApiException(400, "enabled 必须为布尔值");
        synchronized (store) {
            Map<String, Object> current = store.get("stageResourceDefinition", resourceId);
            validDefinition(current);
            historicalBinding(resourceId, num(current, "version", -1), "");
            if (expected != num(current, "version", -1)) throw new ApiException(409, "资源版本已变化，请刷新后核对");
            if (enabled == bool(current, "enabled", false)) return current;
            if (!enabled) requireUnreferenced(resourceId);
            if (expected == Integer.MAX_VALUE) throw new ApiException(409, "资源版本已达上限，不能继续修改");
            Map<String, Object> next = new LinkedHashMap<>(current);
            next.putAll(obj("version", expected + 1, "enabled", enabled, "updatedAt", now()));
            save(next);
            return next;
        }
    }

    /**
     * 保存全局模板时只核对已登记身份；实际项目绑定仍须核验项目范围。
     */
    List<Map<String, Object>> bindings(List<String> ids, String projectId) {
        List<String> normalized = resourceIds(ids);
        synchronized (store) {
            requireProject(projectId);
            List<Map<String, Object>> result = new ArrayList<>();
            for (String resourceId : normalized) {
                Map<String, Object> current = store.find("stageResourceDefinition", resourceId);
                if (current == null) throw new ApiException(400, "阶段资源尚未登记：" + resourceId);
                validDefinition(current);
                if (!bool(current, "enabled", false)) throw new ApiException(409, "阶段资源已停用：" + str(current, "name"));
                result.add(historicalBinding(resourceId, num(current, "version", -1), projectId));
            }
            return result;
        }
    }

    /**
     * 仅在新预约前核对当前版本；已经持有的原预约不自动改绑。
     */
    void requireCurrent(List<Map<String, Object>> bindings, String projectId) {
        synchronized (store) {
            requireProject(projectId);
            if (bindings != null && !bindings.isEmpty() && projectId.isBlank()) throw new ApiException(400, "新节点预约必须指定实际项目范围");
            for (Map<String, Object> binding : checkedBindings(bindings, projectId)) {
                Map<String, Object> current = store.get("stageResourceDefinition", str(binding, "id"));
                if (!bool(current, "enabled", false) || num(current, "version", -1) != num(binding, "version", -2)
                        || !binding.equals(project(current))) throw new ApiException(409, "阶段资源的启用状态或版本已变化，请核对原固定绑定：" + str(binding, "name"));
            }
        }
    }

    /**
     * 历史绑定核对不可变内容与原版本，当前停用不改写已保存的任务快照。
     */
    Map<String, Object> historicalBinding(String id, int version, String projectId) {
        String resourceId = uuid(id);
        if (version < 1) throw new ApiException(409, "阶段资源的固定版本无效");
        if (projectId == null) throw new ApiException(400, "projectId 必须为项目身份文字");
        synchronized (store) {
            Map<String, Object> current = store.get("stageResourceDefinition", resourceId);
            Map<String, Object> original = historicalDefinition(resourceId, 1), historical = historicalDefinition(resourceId, version);
            validDefinition(current);
            if (!current.equals(historicalDefinition(resourceId, num(current, "version", -1)))) throw new ApiException(409, "阶段资源当前记录与原版本不符");
            if (!immutable(original).equals(immutable(current)) || !immutable(original).equals(immutable(historical))
                    || num(current, "version", -1) < version || !str(current, "createdAt").equals(str(original, "createdAt"))
                    || !str(historical, "createdAt").equals(str(original, "createdAt"))) throw new ApiException(409, "阶段资源的不可变历史或归属不完整");
            if (!projectId.isBlank() && !projects(historical.get("projectIds")).contains(projectId)) throw new ApiException(403, "阶段资源不属于当前项目：" + str(historical, "name"));
            return project(historical);
        }
    }

    /**
     * 固定清单只接受完整历史投影，不能把当前可变定义当作任务绑定。
     */
    List<Map<String, Object>> checkedBindings(Object raw, String projectId) {
        if (!(raw instanceof List<?> values) || values.size() > 16) throw new ApiException(409, "阶段资源固定清单不完整");
        List<Map<String, Object>> result = new ArrayList<>();
        String previous = "";
        for (Object value : values) {
            if (!(value instanceof Map<?, ?> record) || !record.keySet().equals(BINDING_FIELDS)) throw new ApiException(409, "阶段资源固定绑定字段不完整");
            Map<String, Object> binding = map(record);
            String resourceId;
            int version;
            try {
                resourceId = uuid(binding.get("id"));
                version = integer(binding.get("version"), 1, Integer.MAX_VALUE, "version");
            } catch (ApiException exception) { throw new ApiException(409, "阶段资源固定身份或版本无效"); }
            if (!resourceId.equals(binding.get("id")) || previous.compareTo(resourceId) >= 0) throw new ApiException(409, "阶段资源固定清单重复或顺序无效");
            Map<String, Object> historical = historicalBinding(resourceId, version, projectId);
            if (!bool(historicalDefinition(resourceId, version), "enabled", false) || !historical.equals(binding)) throw new ApiException(409, "阶段资源固定内容与原启用历史版本不符");
            result.add(historical);
            previous = resourceId;
        }
        return result;
    }

    static String resourceKey(String id) { return "declared:" + uuid(id); }

    static List<String> resourceIds(Object raw) {
        if (!(raw instanceof List<?> values) || values.size() > 16) throw new ApiException(400, "resources 必须为最多 16 项的资源编号清单");
        Set<String> unique = new HashSet<>();
        List<String> result = new ArrayList<>();
        for (Object value : values) {
            String resourceId = uuid(value);
            if (!unique.add(resourceId)) throw new ApiException(400, "resources 不能包含重复资源编号");
            result.add(resourceId);
        }
        return result.stream().sorted().toList();
    }

    private void requireUnreferenced(String resourceId) {
        for (Map<String, Object> lease : store.list("workflowResourceLease")) {
            if (!ACTIVE_STATES.contains(str(lease, "state"))) continue;
            List<Map<String, Object>> bindings = checkedBindings(lease.get("bindings"), "");
            if (bindings.isEmpty()) throw new ApiException(409, "存在未完整核对的阶段资源预约，不能停用资源");
            for (Map<String, Object> binding : bindings) {
                if (resourceId.equals(binding.get("id"))) throw new ApiException(409, "资源仍有等待、持有或结果未知的原节点预约，不能停用");
            }
        }
    }

    private void save(Map<String, Object> definition) {
        String resourceId = str(definition, "id");
        String versionId = resourceId + ":v" + num(definition, "version", -1);
        if (store.find("stageResourceVersion", versionId) != null) throw new ApiException(409, "阶段资源的历史版本已经存在，不能覆盖");
        Map<String, Object> version = obj("id", versionId, "definitionId", resourceId, "version", definition.get("version"), "record", definition);
        store.commitRecords(Map.of("stageResourceDefinition", List.of(definition), "stageResourceVersion", List.of(version)), "", List.of());
    }

    private Map<String, Object> historicalDefinition(String resourceId, int version) {
        Map<String, Object> saved = store.find("stageResourceVersion", resourceId + ":v" + version);
        if (saved == null || !saved.keySet().equals(Set.of("id", "definitionId", "version", "record"))
                || !str(saved, "id").equals(resourceId + ":v" + version) || !resourceId.equals(saved.get("definitionId"))
                || num(saved, "version", -1) != version || !(saved.get("record") instanceof Map<?, ?> record)) throw new ApiException(409, "阶段资源原历史版本不存在或归属不完整");
        Map<String, Object> definition = map(record);
        validDefinition(definition);
        if (!(saved.get("version") instanceof Number number) || !Double.isFinite(number.doubleValue()) || number.doubleValue() != version
                || !resourceId.equals(definition.get("id")) || num(definition, "version", -1) != version) throw new ApiException(409, "阶段资源历史内容与版本身份不符");
        return definition;
    }

    private void requireProject(String projectId) {
        if (projectId == null) throw new ApiException(400, "projectId 必须为项目身份文字");
        if (!projectId.isBlank()) store.get("project", projectId);
    }

    private static Map<String, Object> project(Map<String, Object> definition) {
        return obj("id", definition.get("id"), "version", definition.get("version"), "name", definition.get("name"), "description", definition.get("description"),
            "capacity", definition.get("capacity"), "projectIds", new ArrayList<>(projects(definition.get("projectIds"))), "scope", SCOPE);
    }

    private static Map<String, Object> immutable(Map<String, Object> definition) {
        Map<String, Object> immutable = project(definition);
        immutable.remove("version");
        return immutable;
    }

    private static void validDefinition(Map<String, Object> definition) {
        try {
            fields(definition, DEFINITION_FIELDS, "资源记录");
            if (!uuid(definition.get("id")).equals(definition.get("id")) || !(definition.get("enabled") instanceof Boolean)
                    || !SCOPE.equals(definition.get("scope"))) throw new ApiException(400, "资源记录身份或范围无效");
            integer(definition.get("version"), 1, Integer.MAX_VALUE, "version");
            integer(definition.get("capacity"), 1, 64, "capacity");
            text(definition, "name", 120, false); text(definition, "description", 2000, true);
            if (!projects(definition.get("projectIds")).equals(definition.get("projectIds"))) throw new ApiException(400, "资源项目范围不是规范清单");
            Instant created = Instant.parse(text(definition, "createdAt", 100, false));
            Instant updated = Instant.parse(text(definition, "updatedAt", 100, false));
            if (updated.isBefore(created)) throw new ApiException(400, "资源更新时间早于登记时间");
        } catch (ApiException | DateTimeParseException exception) { throw new ApiException(409, "阶段资源记录不完整，请保留原记录并核对"); }
    }

    private static List<String> projects(Object raw) {
        if (!(raw instanceof List<?> values) || values.isEmpty() || values.size() > 64) throw new ApiException(400, "projectIds 必须为 1 至 64 项项目编号清单");
        Set<String> unique = new HashSet<>();
        List<String> result = new ArrayList<>();
        for (Object value : values) {
            if (!(value instanceof String projectId) || !projectId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}") || !unique.add(projectId)) throw new ApiException(400, "projectIds 含有无效或重复项目编号");
            result.add(projectId);
        }
        return result.stream().sorted().toList();
    }

    private static String uuid(Object value) {
        if (!(value instanceof String resourceId) || !resourceId.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) throw new ApiException(400, "资源编号必须为完整 UUID");
        return UUID.fromString(resourceId).toString();
    }

    private static String text(Map<String, Object> input, String key, int maximum, boolean empty) {
        if (!(input.get(key) instanceof String value) || value.length() > maximum || value.indexOf('\0') >= 0 || !empty && value.isBlank()) throw new ApiException(400, key + " 文字无效或超过长度限制");
        return empty ? value : value.trim();
    }

    private static int integer(Object value, int minimum, int maximum, String key) {
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue()) || number.doubleValue() != number.longValue()
                || number.longValue() < minimum || number.longValue() > maximum) throw new ApiException(400, key + " 必须为 " + minimum + " 至 " + maximum + " 的整数");
        return number.intValue();
    }

    private static void fields(Map<String, Object> input, Set<String> expected, String name) {
        if (input == null || !input.keySet().equals(expected)) throw new ApiException(400, name + "字段不完整或含有未支持的内容");
    }
}
