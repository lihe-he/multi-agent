package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.RepositoryIntegrationBlocks.Projection;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.Json.str;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RepositoryIntegrationBlocksTest {
    private static final String PATH = "代码/路径\n带 空格.txt";
    @TempDir Path temporary;
    private WorkspaceRuntime runtime;

    @BeforeEach
    void setUp() {
        runtime = new WorkspaceRuntime(new ObjectMapper(), temporary.toString());
    }

    @Test
    void contiguousChangesSplitAtContextAndPreserveCrLfLiteralTextAndEof() {
        String before = "中文\r\n删除\r\n锚点\r\n原末尾";
        String after = "+++标题\r\n中文\r\n锚点\r\n---新末尾\r\n";
        Map<String, Object> change = change(PATH, before, after);
        List<Map<String, Object>> blocks = blocks(change);
        assertEquals(3, blocks.size());
        assertEquals(0, blocks.getFirst().get("oldCount"));
        assertEquals(1, blocks.getFirst().get("oldStart"));
        assertEquals(0, blocks.get(1).get("newCount"));
        assertEquals(4, blocks.getLast().get("oldStart"));
        String first = str(blocks.getFirst(), "id"), last = str(blocks.getLast(), "id");
        Projection combined = project(change, List.of(last, first));
        assertEquals(combined.blocks(), project(change, List.of(first, last)).blocks());
        String expected = "+++标题\r\n中文\r\n删除\r\n锚点\r\n---新末尾\r\n";
        assertArrayEquals(bytes(expected), combined.content().get(PATH));
        assertArrayEquals(bytes("中文\r\n锚点\r\n原末尾"), project(change, List.of(str(blocks.get(1), "id"))).content().get(PATH));
        String intermediate = str(combined.changes().getFirst(), "afterBlob");
        assertThrows(ApiException.class, () -> runtime.checkpointBlobBytes(intermediate));
        combined.archive(runtime);
        assertArrayEquals(bytes(expected), runtime.checkpointBlobBytes(intermediate));
        Map<String, Object> remaining = combined.remaining(List.of(change)).getFirst();
        assertEquals(intermediate, remaining.get("beforeBlob"));
        assertEquals(change.get("afterBlob"), remaining.get("afterBlob"));
        assertNotEquals(remaining.get("beforeBlob"), change.get("beforeBlob"));
        assertEquals("SINGLE_BLOCK", RepositoryIntegrationBlocks.preview(runtime, "c1", remaining).get("blockStatus"));
        assertEquals(409, assertThrows(ApiException.class, () -> project(remaining, List.of(first))).status());
    }

    @Test
    void nonContiguousHunksApplyOnlyRequestedBytesAcrossThreeBatches() {
        String middle = "1\n2\n3\n4\n5\n6\n7\n8\n";
        String before = "old\n" + middle + "middle\n" + middle + "last\n";
        String after = "new\n" + middle + "replacement\n" + middle + "last\nadded";
        Map<String, Object> change = change(PATH, before, after);
        List<Map<String, Object>> initial = blocks(change);
        assertEquals(3, initial.size());
        Projection first = project(change, List.of(str(initial.getLast(), "id")));
        first.archive(runtime);
        assertArrayEquals(bytes(before + "added"), first.content().get(PATH));
        Map<String, Object> remaining = first.remaining(List.of(change)).getFirst();
        List<Map<String, Object>> next = blocks(remaining);
        assertEquals(2, next.size());
        assertNotEquals(initial.getFirst().get("id"), next.getFirst().get("id"));
        assertEquals(409, assertThrows(ApiException.class, () -> project(remaining, List.of(str(initial.getFirst(), "id")))).status());
        Projection second = project(remaining, List.of(str(next.getFirst(), "id")));
        second.archive(runtime);
        assertArrayEquals(bytes("new\n" + middle + "middle\n" + middle + "last\nadded"), second.content().get(PATH));
        List<Map<String, Object>> pending = second.remaining(List.of(remaining));
        Projection last = RepositoryIntegrationBlocks.project(runtime, obj("changedPaths", pending), List.of(PATH), List.of());
        assertTrue(last.remaining(pending).isEmpty());
        assertArrayEquals(bytes(after), runtime.checkpointBlobBytes(str(last.changes().getFirst(), "afterBlob")));
    }

    @Test
    void identityIncludesCandidatePathAndBothOriginalHashesAndCannotSelectAllAsPartial() {
        String before = "a\nkeep\nb", after = "A\nkeep\nB";
        Map<String, Object> change = change(PATH, before, after);
        List<Map<String, Object>> blocks = blocks(change);
        String id = str(blocks.getFirst(), "id");
        assertEquals(id, blocks(change).getFirst().get("id"));
        assertNotEquals(id, objects(RepositoryIntegrationBlocks.preview(runtime, "c2", change).get("blocks")).getFirst().get("id"));
        assertNotEquals(id, blocks(change("other", before, after)).getFirst().get("id"));
        assertNotEquals(id, blocks(change(PATH, before + "!", after)).getFirst().get("id"));
        assertNotEquals(id, blocks(change(PATH, before, after + "!")).getFirst().get("id"));
        assertEquals(409, assertThrows(ApiException.class, () -> project(change, List.of("e".repeat(64)))).status());
        assertEquals(400, assertThrows(ApiException.class, () -> project(change, List.of(id, str(blocks.getLast(), "id")))).status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "{}", "[null]", "[1]", "[{\"path\":\"a\",\"ids\":[]}]", "[{\"path\":\"a\",\"ids\":[1]}]",
        "[{\"path\":\"a\",\"ids\":[\"old\"]}]", "[{\"path\":\"a\",\"ids\":[\"ID\"],\"text\":\"edited\"}]",
        "[{\"path\":\"c\",\"ids\":[\"ID\"]}]", "[{\"path\":\"a\",\"ids\":[\"ID\",\"ID\"]}]",
        "[{\"path\":\"a\",\"ids\":[\"ID\"]},{\"path\":\"a\",\"ids\":[\"ID\"]}]"})
    void rejectsInvalidAndDuplicateBlockSelections(String raw) throws Exception {
        Object input = new ObjectMapper().readValue(raw.replace("ID", "a".repeat(64)), Object.class);
        assertEquals(400, assertThrows(ApiException.class, () -> RepositoryIntegrationBlocks.requested(obj("blocks", input), List.of("a", "b"))).status());
    }

    @Test
    void mixedManifestIsCheckedFromProjectedBytesBeforePublishingAnyObject() throws Exception {
        String before = "{\n\"name\":\"first\",\n\"version\":\"1\",\n\"dependencies\":{\"pkg\":\"1\"}\n}";
        String after = before.replace("first", "second").replace("\"pkg\":\"1\"", "\"pkg\":\"2\"");
        Map<String, Object> change = change("package.json", before, after);
        List<Map<String, Object>> choices = blocks(change);
        Files.writeString(temporary.resolve("package-lock.json"), "{\"lockfileVersion\":3,\"packages\":{\"\":{\"dependencies\":{\"pkg\":\"1\"}}}}");
        for (int i = 0; i < 2; i++) {
            Projection projected = project(change, List.of(str(choices.get(i), "id")));
            Map<String, Object> result = RepositoryIntegrationConflicts.inspect(runtime, temporary.toString(), projected.changes(), projected.content());
            assertEquals("CHECKED", map(result, "coverage").get("status"));
            assertEquals(i, objects(result.get("warnings")).size());
            assertThrows(ApiException.class, () -> runtime.checkpointBlobBytes(str(projected.changes().getFirst(), "afterBlob")));
        }
    }

    @Test
    void binaryModeChangesLargeFilesAndAddDeleteOnlySupportWholeFile() {
        List<Map<String, Object>> cases = new ArrayList<>();
        cases.add(change(PATH, "old\0\nkeep\nb", "new\nkeep\nB"));
        cases.add(change(PATH, "x".repeat(65_537), "new"));
        Map<String, Object> mode = change(PATH, "a\nkeep\nb", "A\nkeep\nB");
        mode.put("afterExecutable", true);
        cases.add(mode);
        for (String side : List.of("before", "after")) {
            Map<String, Object> single = change(PATH, "a\nkeep\nb", "A\nkeep\nB");
            single.put(side + "Exists", false);
            cases.add(single);
        }
        for (Map<String, Object> single : cases) {
            Map<String, Object> file = RepositoryIntegrationBlocks.preview(runtime, "c1", single);
            assertEquals("WHOLE_FILE_ONLY", file.get("blockStatus"));
            assertEquals(List.of(), file.get("blocks"));
            assertEquals(409, assertThrows(ApiException.class, () -> project(single, List.of("c".repeat(64)))).status());
        }
    }

    @Test
    void oversizedIntermediateContentCannotSilentlyBecomeAWholeFile() {
        String old = "a".repeat(40_000), added = "b".repeat(40_000);
        Map<String, Object> change = change(PATH, old + "\nkeep\nold\n", "new\nkeep\n" + added + "\n");
        String id = str(blocks(change).getLast(), "id");
        assertEquals(409, assertThrows(ApiException.class, () -> project(change, List.of(id))).status());
    }

    @Test
    void overLimitNeverReturnsATruncatedSetOfChanges() {
        StringBuilder before = new StringBuilder(), after = new StringBuilder();
        for (int i = 0; i < 129; i++) {
            before.append("old ").append(i).append("\nkeep ").append(i).append('\n');
            after.append("new ").append(i).append("\nkeep ").append(i).append('\n');
        }
        Map<String, Object> file = RepositoryIntegrationBlocks.preview(runtime, "c1", change(PATH, before.toString(), after.toString()));
        assertEquals("LIMIT", file.get("blockStatus"));
        assertEquals(List.of(), file.get("blocks"));
    }

    private List<Map<String, Object>> blocks(Map<String, Object> change) {
        Map<String, Object> preview = RepositoryIntegrationBlocks.preview(runtime, "c1", change);
        assertEquals("AVAILABLE", preview.get("blockStatus"));
        return objects(preview.get("blocks"));
    }

    private Projection project(Map<String, Object> change, List<String> ids) {
        List<String> paths = List.of(str(change, "path"));
        Map<String, Object> input = obj("blocks", List.of(obj("path", change.get("path"), "ids", ids)));
        return RepositoryIntegrationBlocks.project(runtime, obj("id", "c1", "changedPaths", List.of(change)), paths,
            RepositoryIntegrationBlocks.requested(input, paths));
    }

    private Map<String, Object> change(String path, String before, String after) {
        String original = runtime.archiveIntegrationText(bytes(before)), result = runtime.archiveIntegrationText(bytes(after));
        return obj("path", path, "beforeExists", true, "beforeBlob", original, "beforeSha256", original, "beforeExecutable", false,
            "afterExists", true, "afterBlob", result, "afterSha256", result, "afterExecutable", false);
    }

    private byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
}
