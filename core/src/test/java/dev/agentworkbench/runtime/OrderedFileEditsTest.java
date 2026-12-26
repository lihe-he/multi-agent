package dev.agentworkbench.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static dev.agentworkbench.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class OrderedFileEditsTest {
    private static final String PATH = "src/文件.txt";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<Map<String, Object>> STEPS = List.of(
        obj("tool", "read_file", "path", PATH), obj("tool", "write_file", "path", PATH));

    private static Map<String, Object> call(String tool, String arguments) {
        return obj("function", obj("name", tool, "arguments", arguments));
    }

    private static Map<String, Object> entry(String tool, String id, Map<String, Object> receipt) {
        return obj("state", "CONFIRMED", "id", id, "path", PATH, "tool", tool, "fileReceipt", receipt);
    }

    @Test
    void rejectsPartialBatchesAmbiguousArgumentsAndForeignVersionsBeforeDispatch() throws Exception {
        var session = new OrderedFileEdits(STEPS, JSON);
        var read = call("read_file", JSON.writeValueAsString(obj("path", PATH)));
        var input = obj("path", PATH, "content", "new", "expectedVersion", "current");
        var write = call("write_file", JSON.writeValueAsString(input));
        assertFalse(session.permits(List.of()));
        assertFalse(session.permits(List.of(read, write)));
        assertFalse(session.permits(List.of(write)));
        assertFalse(session.permits(List.of(call("delegate_agent", "{}"))));
        for (String invalid : List.of("null", "[]", "{}", "{", "{\"path\":\"src/other.txt\"}",
                "{\"path\":\"secret\",\"path\":\"src/文件.txt\"}", "{\"path\":\"src/文件.txt\"}{}",
                "{\"path\":\"src/文件.txt\",\"content\":\"unrequested\"}")) {
            assertFalse(session.permits(List.of(call("read_file", invalid))), invalid);
        }
        assertTrue(session.permits(List.of(read)));
        var receipt = obj("sourceOperationId", "read", "path", PATH, "readVersion", "current");
        assertFalse(session.confirm(entry("inspect_file", "read", receipt)));
        assertFalse(session.confirm(entry("read_file", "other", receipt)));
        assertTrue(session.confirm(entry("read_file", "read", receipt)));
        assertFalse(session.permits(List.of(read)));
        assertFalse(session.permits(List.of(write, read)));
        input.put("expectedVersion", "earlier");
        assertFalse(session.permits(List.of(call("write_file", JSON.writeValueAsString(input)))));
        input.put("expectedVersion", "current");
        input.put("content", null);
        assertFalse(session.permits(List.of(call("write_file", JSON.writeValueAsString(input)))));
        assertTrue(session.permits(List.of(write)));
        var result = obj("sourceOperationId", "write", "path", PATH, "written", PATH, "created", false, "expectedReadVersion", "earlier");
        assertFalse(session.confirm(entry("write_file", "write", result)));
        result.put("expectedReadVersion", "current");
        var rejected = entry("write_file", "write", result);
        rejected.put("state", "REJECTED");
        assertFalse(session.confirm(rejected));
        assertFalse(session.finished());
        assertTrue(session.confirm(entry("write_file", "write", result)));
        assertTrue(session.finished());
        assertFalse(session.permits(List.of(write)));
        assertTrue(session.permits(List.of()));
        assertFalse(new OrderedFileEdits(STEPS, JSON).permits(List.of(write)));
    }

    @Test
    void intersectsTheCurrentGrantAndKeepsReadVersionsSeparateAcrossInterleavedFiles() throws Exception {
        String other = "src/b.txt";
        var steps = List.of(STEPS.getFirst(), obj("tool", "read_file", "path", other), STEPS.getLast(), obj("tool", "write_file", "path", other));
        var session = new OrderedFileEdits(steps, JSON);
        var paths = obj("type", "string", "enum", List.of(other));
        var parameters = obj("properties", obj("path", paths, "content", obj("type", "string")));
        var available = List.of(obj("function", obj("name", "read_file", "parameters", parameters)),
            obj("function", obj("name", "write_file", "parameters", parameters)));
        assertTrue(session.definitions(List.of()).isEmpty());
        assertTrue(session.definitions(available).isEmpty());
        paths.put("enum", List.of(PATH, other));
        for (var step : steps) {
            var function = map(session.definitions(available).getFirst(), "function");
            String path = str(step, "path"), tool = str(step, "tool");
            var properties = map(map(function, "parameters"), "properties");
            assertEquals(tool, function.get("name"));
            assertEquals(List.of(path), map(properties, "path").get("enum"));
            String id = id(), version = "version of " + path;
            var receipt = obj("path", path, "sourceOperationId", id);
            var args = obj("path", path);
            if ("read_file".equals(tool)) receipt.put("readVersion", version);
            else {
                assertEquals(List.of(version), map(properties, "expectedVersion").get("enum"));
                args.putAll(obj("content", "", "expectedVersion", version));
                receipt.putAll(obj("created", false, "written", path, "expectedReadVersion", version));
            }
            assertTrue(session.permits(List.of(call(tool, JSON.writeValueAsString(args)))));
            assertTrue(session.confirm(obj("tool", tool, "state", "CONFIRMED", "id", id, "path", path, "fileReceipt", receipt)));
        }
        assertTrue(session.definitions(available).isEmpty());
    }
}
