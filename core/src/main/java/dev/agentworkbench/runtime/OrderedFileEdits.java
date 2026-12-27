package dev.agentworkbench.runtime;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static dev.agentworkbench.Json.*;

/**
 * 每次实施或修复独立计步。只有当前步骤的工具回执确认后，下一次请求才能看到后续工具。
 */
final class OrderedFileEdits {
    private final List<Map<String, Object>> steps;
    private final Map<String, String> readVersions = new HashMap<>();
    private final ObjectReader arguments;
    private final List<Map<String, Object>> receipts = new ArrayList<>();

    OrderedFileEdits(List<Map<String, Object>> steps, ObjectMapper mapper) {
        this.steps = List.copyOf(steps);
        arguments = mapper.readerFor(new TypeReference<Map<String, Object>>() { })
            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    boolean finished() { return receipts.size() == steps.size(); }

    List<Map<String, Object>> receipts() { return List.copyOf(receipts); }

    String expected() {
        if (finished()) return "文件步骤已完成，只能交接改动和待验证项";
        var step = steps.get(receipts.size());
        return "文件步骤 " + (receipts.size() + 1) + "/" + steps.size() + " 需要单独调用 " + str(step, "tool") + "，路径为 " + str(step, "path");
    }

    /**
     * 从已获准的内置工具中选取一项。路径与版本都是本次请求的固定参数。
     */
    List<Map<String, Object>> definitions(List<Map<String, Object>> available) {
        if (finished()) return List.of();
        var step = steps.get(receipts.size());
        String path = str(step, "path"), tool = str(step, "tool");
        var function = available.stream().map(item -> map(item, "function"))
            .filter(item -> tool.equals(item.get("name"))).findFirst().orElse(null);
        if (function == null) return List.of();
        var properties = map(map(function, "parameters"), "properties");
        Map<String, Object> pathSpec = map(properties, "path");
        if (pathSpec.containsKey("enum") && !strings(pathSpec.get("enum")).contains(path)) return List.of();
        var fields = obj("path", obj("type", "string", "description", "本步唯一的项目相对路径", "enum", List.of(path)));
        if ("write_file".equals(tool)) {
            String version = readVersions.get(path);
            if (version == null) return List.of();
            fields.put("content", properties.get("content"));
            fields.put("expectedVersion", obj("type", "string", "enum", List.of(version)));
        }
        String description = "文件步骤 " + (receipts.size() + 1) + "/" + steps.size()
            + ("write_file".equals(tool) ? "。提交有实际改动的完整内容，照抄该文件本轮读取版本。" : "。读取完整文本和版本。");
        var parameters = obj("type", "object", "properties", fields, "required", List.copyOf(fields.keySet()), "additionalProperties", false);
        return List.of(obj("type", "function", "function", obj("name", tool, "description", description, "parameters", parameters)));
    }

    /**
     * 在团队、MCP 及本机工具分流前检查整批，避免同批后一个调用越过前一步的回执。
     */
    boolean permits(List<Map<String, Object>> calls) {
        if (finished()) return calls.isEmpty();
        if (calls.size() != 1) return false;
        var function = map(calls.getFirst(), "function");
        var step = steps.get(receipts.size());
        if (!step.get("tool").equals(function.get("name"))) return false;
        try {
            Map<String, Object> args = arguments.readValue(str(function, "arguments"));
            String path = str(step, "path");
            if (args == null || !path.equals(args.get("path"))) return false;
            if ("read_file".equals(step.get("tool"))) return args.size() == 1;
            return "write_file".equals(step.get("tool")) && args.keySet().equals(Set.of("path", "content", "expectedVersion"))
                && args.get("content") instanceof String && args.get("expectedVersion") instanceof String version
                && version.equals(readVersions.get(path));
        } catch (IOException invalidArguments) {
            return false;
        }
    }

    boolean confirm(Map<String, Object> entry) {
        if (finished() || entry == null || !"CONFIRMED".equals(entry.get("state"))) return false;
        var step = steps.get(receipts.size());
        var receipt = map(entry, "fileReceipt");
        String path = str(step, "path");
        if (!step.get("tool").equals(entry.get("tool")) || !path.equals(entry.get("path")) || !path.equals(receipt.get("path"))
                || str(entry, "id").isBlank() || !entry.get("id").equals(receipt.get("sourceOperationId"))) return false;
        if ("read_file".equals(step.get("tool"))) {
            if (str(receipt, "readVersion").isBlank() || !Boolean.TRUE.equals(receipt.getOrDefault("contentRead", true))) return false;
            readVersions.put(path, str(receipt, "readVersion"));
        } else if (!path.equals(receipt.get("written")) || !Boolean.FALSE.equals(receipt.get("created"))
                || !str(receipt, "expectedReadVersion").equals(readVersions.get(path))) return false;
        receipts.add(obj("tool", step.get("tool"), "path", path, "fileOperationId", entry.get("id")));
        return true;
    }
}
