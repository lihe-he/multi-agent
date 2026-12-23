package dev.agentworkbench;

import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.num;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.Json.strings;
import static dev.agentworkbench.RepositoryIntegrationFiles.sha256;

/**
 * 只接受归档差异中的连续修改块。客户端只提交编号，行区间和写入内容均由原始字节重建。
 */
final class RepositoryIntegrationBlocks {
    static final String PROTOCOL = "TEXT_BLOCKS_V1";
    private static final int MAX_BLOCKS = 128;

    private RepositoryIntegrationBlocks() {}

    record Projection(List<Map<String, Object>> changes, List<Map<String, Object>> blocks, Map<String, byte[]> content) {
        void archive(WorkspaceRuntime runtime) {
            for (Map<String, Object> change : changes) {
                byte[] bytes = content.get(str(change, "path"));
                if (bytes != null && !runtime.archiveIntegrationText(bytes).equals(change.get("afterBlob")))
                    throw new ApiException(409, "组合文件的归档标识与预览不一致");
            }
        }

        List<Map<String, Object>> partialFiles() {
            return changes.stream().filter(item -> content.containsKey(str(item, "path"))).toList();
        }

        List<Map<String, Object>> remaining(List<Map<String, Object>> pending) {
            Map<String, Map<String, Object>> selected = new LinkedHashMap<>();
            for (Map<String, Object> change : changes) selected.put(str(change, "path"), change);
            List<Map<String, Object>> result = new ArrayList<>();
            for (Map<String, Object> change : pending) {
                String path = str(change, "path");
                if (!selected.containsKey(path)) result.add(change);
                else if (content.containsKey(path)) {
                    Map<String, Object> next = new LinkedHashMap<>(change);
                    next.put("beforeBlob", selected.get(path).get("afterBlob"));
                    next.put("beforeSha256", selected.get(path).get("afterSha256"));
                    result.add(next);
                }
            }
            return result;
        }
    }

    static Map<String, Object> preview(WorkspaceRuntime runtime, String candidateId, Map<String, Object> change) {
        Map<String, Object> file = RepositoryIntegrationFiles.preview(runtime, candidateId, change);
        Map<String, Object> before = map(file, "before"), after = map(file, "after");
        file.putAll(obj("blocks", List.of(), "blockStatus", "WHOLE_FILE_ONLY"));
        if (!"UTF8_TEXT".equals(before.get("format")) || !"UTF8_TEXT".equals(after.get("format"))
                || !Objects.equals(change.get("beforeExecutable"), change.get("afterExecutable"))
                || Objects.equals(before.get("sha256"), after.get("sha256"))) return file;
        Map<String, Object> diff = runtime.compareIntegrationText(str(before, "text").getBytes(StandardCharsets.UTF_8),
            str(after, "text").getBytes(StandardCharsets.UTF_8));
        if (!"TEXT".equals(diff.get("type")) || !Boolean.TRUE.equals(diff.get("complete"))) {
            file.put("blockStatus", "LIMIT".equals(diff.get("type")) ? "LIMIT" : "UNSUPPORTED");
            return file;
        }
        String source = String.join("\0", PROTOCOL, candidateId, str(change, "path"), str(before, "sha256"), str(after, "sha256"));
        List<Map<String, Object>> blocks = new ArrayList<>();
        for (Map<String, Object> hunk : objects(diff.get("hunks"))) {
            split(blocks, source, hunk);
            if (blocks.size() > MAX_BLOCKS) {
                file.put("blockStatus", "LIMIT");
                return file;
            }
        }
        if (blocks.size() > 1) file.putAll(obj("blocks", blocks, "blockStatus", "AVAILABLE"));
        else file.put("blockStatus", "SINGLE_BLOCK");
        return file;
    }

    /**
     * 按未修改行拆分相邻的改动。坐标从 1 开始，空区间指向插入位置。
     */
    private static void split(List<Map<String, Object>> blocks, String source, Map<String, Object> hunk) {
        int oldLine = num(hunk, "oldStart", 0) + (num(hunk, "oldCount", 0) == 0 ? 1 : 0);
        int newLine = num(hunk, "newStart", 0) + (num(hunk, "newCount", 0) == 0 ? 1 : 0);
        int oldStart = oldLine, newStart = newLine;
        for (Map<String, Object> line : objects(hunk.get("lines"))) {
            switch (str(line, "kind")) {
                case "REMOVE" -> oldLine++;
                case "ADD" -> newLine++;
                case "CONTEXT" -> {
                    addBlock(blocks, source, oldStart, oldLine, newStart, newLine);
                    oldStart = ++oldLine;
                    newStart = ++newLine;
                }
                default -> throw new ApiException(409, "无法确认代码块的行类型");
            }
        }
        addBlock(blocks, source, oldStart, oldLine, newStart, newLine);
    }

    private static void addBlock(List<Map<String, Object>> blocks, String source, int oldStart, int oldEnd, int newStart, int newEnd) {
        if (oldStart == oldEnd && newStart == newEnd) return;
        String identity = source + "\0" + oldStart + "," + oldEnd + "," + newStart + "," + newEnd;
        blocks.add(obj("id", sha256(identity.getBytes(StandardCharsets.UTF_8)), "oldStart", oldStart, "oldCount", oldEnd - oldStart,
            "newStart", newStart, "newCount", newEnd - newStart));
    }

    static List<Map<String, Object>> requested(Map<String, Object> input, List<String> paths) {
        if (!input.containsKey("blocks")) return List.of();
        if (!(input.get("blocks") instanceof List<?> choices) || choices.isEmpty() || choices.size() > paths.size())
            throw new ApiException(400, "blocks 必须为已选路径的非空代码块列表");
        Set<String> seen = new HashSet<>();
        List<Map<String, Object>> result = new ArrayList<>();
        int count = 0;
        for (Object item : choices) {
            Map<String, Object> choice = map(item);
            if (!Set.of("path", "ids").equals(choice.keySet()) || !(choice.get("path") instanceof String path)
                    || !paths.contains(path) || !seen.add(path) || !(choice.get("ids") instanceof List<?> ids)
                    || ids.isEmpty() || ids.size() >= MAX_BLOCKS || ids.stream().distinct().count() != ids.size()
                    || ids.stream().anyMatch(id -> !(id instanceof String value) || !value.matches("[0-9a-f]{64}")))
                throw new ApiException(400, "代码块路径或编号无效、重复或不属于已选文件");
            count += ids.size();
            if (count > 256) throw new ApiException(400, "一次最多选择 256 个局部代码块");
            result.add(obj("path", path, "ids", strings(ids).stream().sorted().toList()));
        }
        result.sort(Comparator.comparing(item -> str(item, "path")));
        return result;
    }

    static Projection project(WorkspaceRuntime runtime, Map<String, Object> candidate, List<String> paths, List<Map<String, Object>> blocks) {
        List<Map<String, Object>> changes = new ArrayList<>();
        Map<String, byte[]> content = new LinkedHashMap<>();
        for (Map<String, Object> change : objects(candidate.get("changedPaths"))) {
            String path = str(change, "path");
            if (!paths.contains(path)) continue;
            Map<String, Object> choice = blocks.stream().filter(item -> path.equals(item.get("path"))).findFirst().orElse(null);
            if (choice == null) {
                changes.add(change);
                continue;
            }
            Map<String, Object> file = preview(runtime, str(candidate, "id"), change);
            List<String> ids = strings(choice.get("ids"));
            byte[] bytes = combine(file, ids);
            String digest = sha256(bytes);
            if (digest.equals(change.get("beforeSha256")) || digest.equals(change.get("afterSha256")))
                throw new ApiException(409, "所选代码块未形成独立的局部结果，请重新选择");
            Map<String, Object> partial = new LinkedHashMap<>(change);
            partial.putAll(obj("selectedBlockIds", ids, "completeAfterSha256", change.get("afterSha256"),
                "afterBlob", digest, "afterSha256", digest));
            content.put(path, bytes);
            changes.add(partial);
        }
        if (content.size() != blocks.size() || changes.size() != paths.size()) throw new ApiException(409, "选中的文件或代码块已变化");
        return new Projection(changes, blocks, content);
    }

    private static byte[] combine(Map<String, Object> file, List<String> ids) {
        List<Map<String, Object>> blocks = objects(file.get("blocks"));
        List<String> available = blocks.stream().map(item -> str(item, "id")).toList();
        if (!"AVAILABLE".equals(file.get("blockStatus")) || ids.isEmpty() || !available.containsAll(ids))
            throw new ApiException(409, "代码块与当前归档差异不匹配，请重新查看文件");
        if (ids.size() >= available.size()) throw new ApiException(400, "选择全部代码块时请按整个文件提交");
        List<String> before = lines(str(map(file, "before"), "text"));
        List<String> after = lines(str(map(file, "after"), "text"));
        StringBuilder combined = new StringBuilder();
        int cursor = 0;
        for (Map<String, Object> block : blocks) {
            if (!ids.contains(str(block, "id"))) continue;
            int start = num(block, "oldStart", 0) - 1;
            int replacement = num(block, "newStart", 0) - 1;
            before.subList(cursor, start).forEach(combined::append);
            after.subList(replacement, replacement + num(block, "newCount", 0)).forEach(combined::append);
            cursor = start + num(block, "oldCount", 0);
        }
        before.subList(cursor, before.size()).forEach(combined::append);
        byte[] bytes = combined.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > RepositoryIntegrationFiles.MAX_TEXT_BYTES) throw new ApiException(409, "所选代码块的组合结果超过 64 KiB，请调整选择");
        return bytes;
    }

    private static List<String> lines(String text) {
        if (text.isEmpty()) return List.of();
        List<String> result = new ArrayList<>(List.of(text.split("(?<=\\n)")));
        if (result.getLast().isEmpty()) result.removeLast();
        return result;
    }
}
