package dev.agentworkbench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static dev.agentworkbench.Json.*;

/**
 * 只把登记快照投影为固定 wire；模型输入只能贡献封闭的查询字段。
 */
final class SourceAnalysisRequestBuilder {
    private final ObjectMapper mapper;
    private final TypeScriptAnalysisLauncher launcher;

    SourceAnalysisRequestBuilder(ObjectMapper mapper, TypeScriptAnalysisLauncher launcher) {
        this.mapper = mapper.copy(); this.launcher = launcher;
    }

    Map<String, Object> query(Map<String, Object> arguments) {
        if (arguments == null || !arguments.keySet().equals(Set.of("query")) || !(arguments.get("query") instanceof Map<?, ?> raw)) throw invalid();
        Map<String, Object> query = new LinkedHashMap<>();
        for (var entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw invalid();
            query.put(key, entry.getValue());
        }
        String operation = query.containsKey("operation") ? text(query.get("operation"), 20) : "symbols";
        int limit = query.containsKey("limit") ? integer(query.get("limit"), 1, 500) : 100;
        if ("symbols".equals(operation)) {
            if (!Set.of("operation", "limit", "name").containsAll(query.keySet())) throw invalid();
            return obj("operation", operation, "limit", limit, "name", text(query.get("name"), 256));
        }
        if (!Set.of("definition", "references").contains(operation)) throw invalid();
        Set<String> allowed = "references".equals(operation) ? Set.of("operation", "limit", "path", "position", "includeDeclaration") : Set.of("operation", "limit", "path", "position");
        if (!allowed.containsAll(query.keySet()) || !(query.get("position") instanceof Map<?, ?> position) || !position.keySet().equals(Set.of("line", "character"))) throw invalid();
        Map<String, Object> result = obj("operation", operation, "limit", limit, "path", text(query.get("path"), 1024),
            "position", obj("line", integer(position.get("line"), 0, 2 * 1024 * 1024), "character", integer(position.get("character"), 0, 2 * 1024 * 1024)));
        if ("references".equals(operation)) {
            Object include = query.getOrDefault("includeDeclaration", true);
            if (!(include instanceof Boolean)) throw invalid();
            result.put("includeDeclaration", include);
        }
        return result;
    }

    LanguageAnalysisSupervisor.CapturedRequest build(SourceSnapshotRegistry.Snapshot snapshot, SourceSnapshotRegistry.AnalysisView view,
                                                     String requestId, String generationId, Map<String, Object> query, int timeoutMillis) {
        try {
            Map<String, Object> descriptor = mapper.readValue(view.descriptorJson(), new TypeReference<>() { });
            List<Map<String, Object>> files = snapshot.files().stream().map(file -> obj("sourceId", file.sourceId(), "namespace", file.namespace(),
                "path", file.path(), "kind", file.role(), "version", "sha256:" + file.sha256(), "sha256", file.sha256(), "content", file.text())).toList();
            Map<String, Object> wire = obj("schemaVersion", 2, "requestId", requestId, "snapshotId", snapshot.id(), "analysisViewId", view.id(), "generationId", generationId,
                "libraryManifestSha256", snapshot.authority().view().get("libraryManifestDigest"), "files", files, "options", descriptor.get("options"),
                "captureCoverage", mapper.readValue(snapshot.coverageJson(), new TypeReference<Map<String, Object>>() { }), "query", query, "timeoutMs", timeoutMillis);
            if (!view.id().equals(launcher.analysisViewId(wire))) throw new ApiException(409, "SOURCE wire 与原登记分析视图不符");
            var request = new LanguageAnalysisSupervisor.CapturedRequest(requestId, snapshot.id(), generationId, mapper.writeValueAsBytes(wire));
            launcher.validateInput(request);
            return request;
        } catch (ApiException exception) { throw exception; }
        catch (Exception exception) { throw new ApiException(400, "SOURCE 查询或登记文本不符合固定分析协议"); }
    }

    private static String text(Object value, int maximum) {
        if (!(value instanceof String text) || text.isEmpty() || text.length() > maximum) throw invalid();
        return text;
    }

    private static int integer(Object value, int minimum, int maximum) {
        if (!(value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)) throw invalid();
        long number = ((Number) value).longValue(); if (number < minimum || number > maximum) throw invalid();
        return (int) number;
    }

    private static ApiException invalid() { return new ApiException(400, "source_symbols 仅接受封闭 query：symbols、definition 或 references"); }
}
