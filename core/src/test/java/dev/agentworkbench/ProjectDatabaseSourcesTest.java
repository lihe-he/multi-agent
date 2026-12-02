package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.publicsearch.QueryCondition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.Function;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.agentworkbench.Json.*;
import static dev.agentworkbench.publicsearch.QueryCondition.SourceKind.*;
import static org.junit.jupiter.api.Assertions.*;

class ProjectDatabaseSourcesTest {
    @TempDir Path directory;
    private ExecutionStore store;
    private Connection reader;

    @BeforeEach
    void open() throws Exception {
        store = new ExecutionStore(new ObjectMapper(), directory.toString());
        store.put("project", obj("id", "project"));
        store.put("project", obj("id", "foreign"));
        reader = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("workbench.sqlite"));
        // 直接修改消息夹具时让原表的 FTS 触发器也能执行。
        Function.create(reader, "session_search_fold", new Function() {
            @Override protected void xFunc() throws SQLException { result(value_text(0)); }
        }, 1, Function.FLAG_DETERMINISTIC);
    }

    @AfterEach
    void close() throws Exception {
        if (reader != null) reader.close();
        if (store != null) store.close();
    }

    @Test
    void capturesOnlyEligibleRecordsInStableOrderWithOriginalUnicodeOffsets() throws Exception {
        String session = str(store.createSession("project", "研发会话"), "id");
        String foreign = str(store.createSession("foreign", "foreign-title"), "id");
        Map<String, Object> note = store.appendSessionNote("project", session, "n", "ΟΣ.* note");
        store.createTask(obj("id", "task", "projectId", "project", "sessionId", session, "title", "task", "goal", "ος.* goal"));
        store.appendSessionNote("foreign", foreign, "x", "foreign-text ΟΣ.*");
        for (var mismatch : List.of(
                obj("id", "wrong-owner", "sessionId", foreign, "projectId", "project", "kind", "NOTE"),
                obj("id", "wrong-message-project", "sessionId", session, "projectId", "foreign", "kind", "NOTE"),
                obj("id", "wrong-body-session", "sessionId", "wrong", "projectId", "project", "kind", "NOTE"),
                obj("id", "internal", "sessionId", session, "projectId", "project", "kind", "INTERNAL"))) {
            mismatch.put("content", "unrelated ΟΣ.*");
            insertMessage(mismatch, str(mismatch, "id").equals("wrong-body-session") ? session : str(mismatch, "sessionId"));
        }
        memory("z", "ΟΣ.* last");
        memory("a", "序\n😀 ος.* repeated ΟΣ.*\nΟΣ.* next");
        store.put("memory", obj("id", "foreign-memory", "projectId", "foreign", "status", "ACTIVE", "version", 1, "content", "ΟΣ.*"));
        for (String status : List.of("DISABLED", "NEEDS_REVIEW")) {
            store.put("memory", obj("id", status, "projectId", "project", "status", status, "version", 1, "content", "ΟΣ.*"));
        }
        QueryCondition condition = QueryCondition.keyword("ΟΣ.*", Set.of(PROJECT_MEMORY, SESSION_MESSAGES), 2);
        var first = capture(condition);
        var memory = first.getFirst();
        var messages = first.getLast();
        assertEquals(List.of("PROJECT_MEMORY", "SESSION_MESSAGES"), first.stream().map(b -> str(b.snapshot(), "sourceKind")).toList());
        assertEquals(2, num(map(memory.snapshot(), "coverage"), "capturedCount", -1));
        assertEquals(3, num(memory.queryCoverage(), "candidateCount", -1));
        assertEquals(true, memory.queryCoverage().get("resultLimitTruncated"));
        var location = map(memory.candidates().getFirst(), "location");
        assertEquals("a", location.get("memoryId"));
        assertEquals(2, location.get("line"));
        assertEquals(3, location.get("startCharacter"));
        assertEquals(3 + "ος.*".length(), location.get("endCharacter"));
        assertEquals((long) "序\n😀 ".getBytes(StandardCharsets.UTF_8).length, location.get("startByte"));
        assertEquals((long) "序\n😀 ος.*".getBytes(StandardCharsets.UTF_8).length, location.get("endByte"));
        assertEquals("ος.*", location.get("matchedText"));
        assertEquals("source-a", location.get("source"));
        assertEquals(2, num(map(messages.snapshot(), "coverage"), "candidateCount", -1));
        assertEquals(List.of("NOTE", "TASK_GOAL"), messages.candidates().stream().map(c -> map(c, "location").get("kind")).toList());
        assertEquals(note.get("id"), map(messages.candidates().getFirst(), "location").get("messageId"));
        assertEquals("task", map(messages.candidates().getLast(), "location").get("taskId"));
        assertEquals("研发会话", map(messages.candidates().getLast(), "location").get("sessionTitle"));
        assertNotEquals(memory.candidates().getFirst().get("id"), messages.candidates().getFirst().get("id"));
        var repeated = capture(condition);
        for (int i = 0; i < first.size(); i++) {
            var batch = first.get(i);
            String manifest = str(batch.snapshot(), "manifestJson");
            assertFalse(manifest.contains("foreign"));
            assertFalse(manifest.contains("ΟΣ.*"));
            assertFalse(manifest.contains("source-a"));
            assertFalse(manifest.contains("研发会话"));
            assertEquals("TRANSACTIONAL_DB_CAPTURE", batch.snapshot().get("consistency"));
            assertEquals("PREPARED", batch.snapshot().get("state"));
            assertTrue(batch.omissions().isEmpty());
            assertEquals(RetrievalLedger.digest(manifest), batch.snapshot().get("manifestDigest"));
            assertEquals(batch.snapshot().get("manifestDigest"), repeated.get(i).snapshot().get("manifestDigest"));
            assertEquals(batch.candidates(), repeated.get(i).candidates());
        }
    }

    @Test
    void redactsHistoricalMemoryTextAndProvenanceWhenCurrentFactsNoLongerMatch() throws Exception {
        var original = memory("m", "private-excerpt");
        var candidate = capture(QueryCondition.keyword("private", Set.of(PROJECT_MEMORY), 1)).getFirst().candidates().getFirst();
        assertEquals("CURRENT", current(candidate).get("freshness"));
        for (var change : List.of(obj("version", 2), obj("status", "DISABLED"), obj("status", "NEEDS_REVIEW"), obj("projectId", "foreign"),
                obj("content", "changed with original version"), obj("source", "changed source"), obj("kind", "RULE"))) {
            Map<String, Object> updated = new LinkedHashMap<>(original);
            updated.putAll(change);
            store.put("memory", updated);
            assertStale(current(candidate), Set.of("memoryId", "memoryVersion"), "private", "source-m");
        }
        store.put("memory", original);
        assertEquals("CURRENT", current(candidate).get("freshness"));
        Map<String, Object> modified = new LinkedHashMap<>(candidate);
        modified.put("excerpt", "modified transcript");
        modified.put("excerptDigest", RetrievalLedger.digest("modified transcript"));
        assertStale(current(modified), Set.of("memoryId", "memoryVersion"), "modified transcript", "private", "source-m");
        store.delete("memory", "m");
        assertStale(current(candidate), Set.of("memoryId", "memoryVersion"), "private", "source-m");
    }

    @Test
    void boundsMemorySourcePerHitAndBindsRevisionsBeyondThePreview() throws Exception {
        String preview = "界".repeat(255) + "😀";
        String privateTail = "hidden-source-suffix".repeat(1000);
        var original = memory("m", "needle-private\nneedle-private");
        original.put("source", preview + privateTail);
        store.put("memory", original);
        var condition = QueryCondition.keyword("needle", Set.of(PROJECT_MEMORY), 10);
        var matches = capture(condition).getFirst().candidates();
        assertEquals(2, matches.size());
        for (var hit : matches) {
            var location = map(hit, "location");
            assertEquals(preview, location.get("source"));
            assertEquals(true, location.get("sourceTruncated"));
            assertFalse(RetrievalLedger.json(hit).contains("hidden-source-suffix"));
            var fresh = current(hit);
            assertEquals("CURRENT", fresh.get("freshness"));
            assertEquals(location, fresh.get("location"));
        }
        original.put("source", preview + "different hidden suffix");
        store.put("memory", original);
        assertStale(current(matches.getFirst()), Set.of("memoryId", "memoryVersion"), preview, "hidden", "needle");
        var changed = capture(condition).getFirst().candidates().getFirst();
        assertEquals(preview, map(changed, "location").get("source"));
        assertNotEquals(matches.getFirst().get("contentVersion"), changed.get("contentVersion"));
        original.put("status", "DISABLED");
        store.put("memory", original);
        assertStale(current(changed), Set.of("memoryId", "memoryVersion"), preview, "hidden", "needle");
        assertTrue(capture(condition).getFirst().candidates().isEmpty());
    }

    @Test
    void checksSessionOwnershipMessagePositionAndMetadataWhileUnrelatedAppendsStayCurrent() throws Exception {
        var session = store.createSession("project", "private-title");
        String sessionId = str(session, "id");
        var note = store.appendSessionNote("project", sessionId, "n", "private-excerpt");
        var candidate = capture(QueryCondition.keyword("private", Set.of(SESSION_MESSAGES), 1)).getFirst().candidates().getFirst();
        store.appendSessionNote("project", sessionId, "n2", "later");
        assertEquals("CURRENT", current(candidate).get("freshness"));
        Set<String> keys = Set.of("sessionId", "messageId", "sequence");
        for (var change : List.of(obj("title", "renamed"), obj("version", 2), obj("projectId", "foreign"))) {
            Map<String, Object> updated = new LinkedHashMap<>(session);
            updated.putAll(change);
            store.put("session", updated);
            assertStale(current(candidate), keys, "private");
        }
        store.put("session", session);
        assertEquals("CURRENT", current(candidate).get("freshness"));
        for (var change : List.of(obj("content", "new body"), obj("kind", "INTERNAL"), obj("sessionId", "wrong"), obj("projectId", "foreign"))) {
            Map<String, Object> updated = new LinkedHashMap<>(note);
            updated.putAll(change);
            try (var replace = reader.prepareStatement("UPDATE session_messages SET body=? WHERE id=?")) {
                replace.setString(1, new ObjectMapper().writeValueAsString(updated));
                replace.setString(2, str(note, "id"));
                replace.executeUpdate();
            }
            assertStale(current(candidate), keys, "private");
        }
        try (var remove = reader.prepareStatement("DELETE FROM session_messages WHERE id=?")) {
            remove.setString(1, str(note, "id"));
            remove.executeUpdate();
        }
        assertStale(current(candidate), keys, "private");
        insertMessage(note, sessionId);
        assertStale(current(candidate), keys, "private");
    }

    @Test
    void bothSourcesObserveOneCallerTransactionAcrossConcurrentCommits() throws Exception {
        var session = store.createSession("project", "session");
        var original = memory("m", "needle old version");
        store.appendSessionNote("project", str(session, "id"), "n", "needle existing note");
        var condition = QueryCondition.keyword("needle", Set.of(PROJECT_MEMORY, SESSION_MESSAGES), 10);
        assertThrows(IllegalStateException.class, () -> ProjectDatabaseSources.capture(reader, "project", condition));
        reader.setAutoCommit(false);
        try (var listing = reader.createStatement(); var result = listing.executeQuery("SELECT id FROM entities LIMIT 1")) {
            assertTrue(result.next());
        }
        original.put("content", "rewritten");
        original.put("version", 2);
        store.put("memory", original);
        store.appendSessionNote("project", str(session, "id"), "n2", "needle later note");
        var old = ProjectDatabaseSources.capture(reader, "project", condition);
        assertEquals("needle old version", old.getFirst().candidates().getFirst().get("excerpt"));
        assertEquals(1, old.getLast().candidates().size());
        reader.commit();
        reader.setAutoCommit(true);
        var fresh = capture(condition);
        assertTrue(fresh.getFirst().candidates().isEmpty());
        assertEquals(2, fresh.getLast().candidates().size());
    }

    @Test
    void rowAndByteBudgetsDescribeOnlyObservedInProjectRows() throws Exception {
        for (int i = 0; i <= ProjectDatabaseSources.MAX_ROWS; i++) {
            String id = "m-" + i;
            insertMemory(id, "needle");
        }
        var condition = QueryCondition.keyword("needle", Set.of(PROJECT_MEMORY), 1);
        var rows = capture(condition).getFirst();
        assertEquals("PARTIAL", rows.snapshot().get("state"));
        assertEquals(false, rows.queryCoverage().get("scanComplete"));
        assertEquals(false, rows.queryCoverage().get("sourceSetComplete"));
        assertEquals(ProjectDatabaseSources.MAX_ROWS, num(rows.queryCoverage(), "candidateCount", -1));
        assertEquals(Map.of("DB_ROW_LIMIT", 1), rows.queryCoverage().get("reasonCounts"));
        assertEquals(1, rows.omissions().size());

        try (var clear = reader.createStatement()) { clear.executeUpdate("DELETE FROM entities WHERE kind='memory'"); }
        insertMemory("a", "界".repeat(ProjectDatabaseSources.MAX_ROW_BYTES / 2));
        String large = "a".repeat(248_000);
        for (int i = 0; i < 18; i++) insertMemory("b-" + i, large);
        insertMemory("z", "needle");
        var bytes = capture(condition).getFirst();
        Map<String, Object> counts = map(bytes.snapshot(), "coverage");
        assertEquals("PARTIAL", bytes.snapshot().get("state"));
        assertEquals(true, counts.get("enumerationComplete"));
        assertEquals(false, counts.get("sourceSetComplete"));
        assertEquals(20, counts.get("candidateCount"));
        assertTrue(((Number) counts.get("readBytes")).longValue() <= ProjectDatabaseSources.MAX_SOURCE_BYTES);
        assertEquals(1, map(counts, "reasonCounts").get("DB_ROW_BYTE_LIMIT"));
        assertTrue(num(map(counts, "reasonCounts"), "DB_SOURCE_BYTE_LIMIT", 0) > 0);
        assertEquals("needle", bytes.candidates().getFirst().get("excerpt"));
    }

    private Map<String, Object> memory(String id, String text) {
        return store.put("memory", obj("id", id, "projectId", "project", "status", "ACTIVE", "kind", "FACT", "source", "source-" + id,
            "content", text, "version", 1));
    }

    private List<RetrievalSourceBatch> capture(QueryCondition condition) throws Exception {
        reader.setAutoCommit(false);
        try { return ProjectDatabaseSources.capture(reader, "project", condition); }
        finally { reader.rollback(); reader.setAutoCommit(true); }
    }

    private Map<String, Object> current(Map<String, Object> candidate) throws Exception {
        return ProjectDatabaseSources.currentCandidate(reader, "project", candidate);
    }

    private static void assertStale(Map<String, Object> projected, Set<String> keys, String... forbidden) {
        assertEquals("STALE", projected.get("freshness"));
        assertEquals("", projected.get("excerpt"));
        assertEquals(keys, map(projected, "location").keySet());
        for (String text : forbidden) assertFalse(RetrievalLedger.json(projected).contains(text));
    }

    private void insertMessage(Map<String, Object> message, String sessionId) throws Exception {
        try (var insert = reader.prepareStatement("INSERT INTO session_messages(id,session_id,request_id,body) VALUES(?,?,?,?)")) {
            insert.setString(1, str(message, "id"));
            insert.setString(2, sessionId);
            insert.setString(3, str(message, "id"));
            insert.setString(4, new ObjectMapper().writeValueAsString(message));
            insert.executeUpdate();
        }
    }

    private void insertMemory(String id, String content) throws Exception {
        try (var insert = reader.prepareStatement("INSERT INTO entities(kind,id,body) VALUES('memory',?,?)")) {
            insert.setString(1, id);
            insert.setString(2, RetrievalLedger.json(obj("id", id, "status", "ACTIVE", "projectId", "project", "content", content, "version", 1)));
            insert.executeUpdate();
        }
    }
}
