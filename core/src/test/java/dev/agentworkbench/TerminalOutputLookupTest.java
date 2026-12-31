package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.ProgressHandler;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Map;

import static dev.agentworkbench.Json.obj;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TerminalOutputLookupTest {
    /**
     * 单次游标查询的 SQLite 指令预算，限制历史片段增长后的持锁工作量。
     */
    private static final int QUERY_INSTRUCTION_LIMIT = 512;
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path directory;

    @Test
    void historicalHeadMiddleTailAndMissingCursorsUseBoundedDatabaseWork() throws Exception {
        createHistoricalDatabase(true);
        appendHistoricalSegments("original-terminal", "original-epoch", 0, 4096, 512);
        appendHistoricalSegments("other-terminal", "original-epoch", 0, 2, 512);
        appendHistoricalSegments("original-terminal", "other-epoch", 0, 2, 512);
        long publishedEnd = 4096L * 512;
        try (var store = new ExecutionStore(mapper, directory.toString())) {
            assertSegment(store, "original-terminal", "original-epoch", 0, 0, 512);
            assertSegment(store, "original-terminal", "original-epoch", 1, 0, 512);
            assertSegment(store, "original-terminal", "original-epoch", publishedEnd / 2 + 17, publishedEnd / 2, publishedEnd / 2 + 512);
            assertSegment(store, "original-terminal", "original-epoch", publishedEnd - 1, publishedEnd - 512, publishedEnd);
            assertTrue(boundedLookup(store, "original-terminal", "original-epoch", publishedEnd).isEmpty());
            assertTrue(boundedLookup(store, "original-terminal", "original-epoch", Long.MAX_VALUE).isEmpty());
            assertTrue(boundedLookup(store, "original-terminal", "missing-epoch", 1).isEmpty());
            assertTrue(boundedLookup(store, "missing-terminal", "original-epoch", 1).isEmpty());
        }
    }

    @Test
    void gapsAndSegmentBoundariesKeepTheirOriginalCursorWithoutSkippingBytes() throws Exception {
        createHistoricalDatabase(true);
        appendHistoricalSegments("original-terminal", "original-epoch", 0, 1, 4);
        appendHistoricalSegments("original-terminal", "original-epoch", 12, 2, 4);
        appendHistoricalSegments("other-terminal", "original-epoch", 4, 2, 4);
        appendHistoricalSegments("original-terminal", "other-epoch", 4, 2, 4);
        try (var store = new ExecutionStore(mapper, directory.toString())) {
            assertSegment(store, "original-terminal", "original-epoch", 3, 0, 4);
            assertTrue(boundedLookup(store, "original-terminal", "original-epoch", -1).isEmpty());
            assertTrue(boundedLookup(store, "original-terminal", "original-epoch", 4).isEmpty());
            assertTrue(boundedLookup(store, "original-terminal", "original-epoch", 8).isEmpty());
            assertTrue(boundedLookup(store, "original-terminal", "original-epoch", 11).isEmpty());
            assertSegment(store, "original-terminal", "original-epoch", 12, 12, 16);
            assertSegment(store, "original-terminal", "original-epoch", 15, 12, 16);
            assertSegment(store, "original-terminal", "original-epoch", 16, 16, 20);
            assertTrue(boundedLookup(store, "original-terminal", "original-epoch", 20).isEmpty());
        }
    }

    @Test
    void historicalLongIntegerCursorsKeepExactValuesAcrossReopen() throws Exception {
        createHistoricalDatabase(true);
        long[] offsets = {Integer.MAX_VALUE + 100L, (1L << 53) + 100, Long.MAX_VALUE - 1024};
        for (int index = 0; index < offsets.length; index++) {
            appendHistoricalSegments("large-terminal-" + index, "original-epoch", offsets[index], 2, 16);
        }
        for (int opening = 0; opening < 2; opening++) {
            try (var store = new ExecutionStore(mapper, directory.toString())) {
                for (int index = 0; index < offsets.length; index++) {
                    String terminalId = "large-terminal-" + index;
                    long offset = offsets[index];
                    assertTrue(boundedLookup(store, terminalId, "original-epoch", offset - 1).isEmpty());
                    assertSegment(store, terminalId, "original-epoch", offset, offset, offset + 16);
                    assertSegment(store, terminalId, "original-epoch", offset + 15, offset, offset + 16);
                    assertSegment(store, terminalId, "original-epoch", offset + 16, offset + 16, offset + 32);
                    assertSegment(store, terminalId, "original-epoch", offset + 31, offset + 16, offset + 32);
                    assertTrue(boundedLookup(store, terminalId, "original-epoch", offset + 32).isEmpty());
                    assertTrue(boundedLookup(store, terminalId, "original-epoch", Long.MAX_VALUE).isEmpty());
                }
            }
        }
    }

    @Test
    void reopeningHistoricalDatabaseCreatesTheExistingOffsetIndexAndPreservesRecords() throws Exception {
        createHistoricalDatabase(false);
        appendHistoricalSegments("original-terminal", "original-epoch", 0, 4096, 512);
        Map<String, Object> original;
        try (var store = new ExecutionStore(mapper, directory.toString())) {
            Connection connection = databaseConnection(store);
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT index_entry.sql FROM sqlite_master AS index_entry WHERE index_entry.type='index' AND index_entry.name='entities_terminal_output_offset'")) {
                assertTrue(rows.next());
                String definition = rows.getString(1);
                assertTrue(definition.contains("json_extract(body,'$.terminalId')"));
                assertTrue(definition.contains("json_extract(body,'$.epoch')"));
                assertTrue(definition.contains("json_extract(body,'$.offset')"));
                assertFalse(rows.next());
            }
            try (var statement = connection.createStatement(); var rows = statement.executeQuery("PRAGMA user_version")) {
                assertTrue(rows.next());
                assertEquals(ExecutionStore.SCHEMA_VERSION, rows.getInt(1));
            }
            original = boundedLookup(store, "original-terminal", "original-epoch", 4096L * 512 - 1);
            assertEquals(4095L * 512, ((Number) original.get("offset")).longValue());
        }
        try (var store = new ExecutionStore(mapper, directory.toString())) {
            assertEquals(original, boundedLookup(store, "original-terminal", "original-epoch", 4096L * 512 - 1));
        }
    }

    private void createHistoricalDatabase(boolean includeOffsetIndex) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("workbench.sqlite"));
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE entities(kind TEXT NOT NULL,id TEXT NOT NULL,body TEXT NOT NULL,PRIMARY KEY(kind,id))");
            statement.execute("CREATE INDEX entities_terminal_output_next ON entities(json_extract(body,'$.terminalId'),json_extract(body,'$.epoch'),json_extract(body,'$.next')) WHERE kind='terminalOutputSegment'");
            if (includeOffsetIndex) {
                statement.execute("CREATE UNIQUE INDEX entities_terminal_output_offset ON entities(json_extract(body,'$.terminalId'),json_extract(body,'$.epoch'),json_extract(body,'$.offset')) WHERE kind='terminalOutputSegment'");
            }
            statement.execute("PRAGMA user_version=19");
        }
    }

    private void appendHistoricalSegments(String terminalId, String epoch, long firstOffset, int count, int length) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("workbench.sqlite"))) {
            connection.setAutoCommit(false);
            try (var insert = connection.prepareStatement("INSERT INTO entities(kind,id,body) VALUES('terminalOutputSegment',?,?)")) {
                for (int index = 0; index < count; index++) {
                    long offset = firstOffset + (long) index * length;
                    String recordId = terminalId + ":" + epoch + ":" + offset;
                    Map<String, Object> record = obj("id", recordId, "protocolVersion", 1, "terminalId", terminalId, "epoch", epoch,
                        "offset", offset, "length", length, "next", offset + length, "sha256", "a".repeat(64));
                    insert.setString(1, recordId);
                    insert.setString(2, mapper.writeValueAsString(record));
                    insert.addBatch();
                }
                insert.executeBatch();
            }
            connection.commit();
        }
    }

    private void assertSegment(ExecutionStore store, String terminalId, String epoch, long after, long offset, long next) throws Exception {
        Map<String, Object> segment = boundedLookup(store, terminalId, epoch, after);
        assertEquals(terminalId, segment.get("terminalId"));
        assertEquals(epoch, segment.get("epoch"));
        assertEquals(offset, ((Number) segment.get("offset")).longValue());
        assertEquals(next, ((Number) segment.get("next")).longValue());
    }

    /**
     * 原连接只在实际游标查询期间计数，结束或失败均移除 SQLite 回调。
     */
    private Map<String, Object> boundedLookup(ExecutionStore store, String terminalId, String epoch, long after) throws Exception {
        Connection connection = databaseConnection(store);
        int[] instructions = {0};
        ProgressHandler.setHandler(connection, 1, new ProgressHandler() {
            @Override
            protected int progress() {
                instructions[0]++;
                return instructions[0] > QUERY_INSTRUCTION_LIMIT ? 1 : 0;
            }
        });
        try {
            Map<String, Object> result = store.terminalOutputAt(terminalId, epoch, after);
            assertTrue(instructions[0] > 0);
            assertTrue(instructions[0] <= QUERY_INSTRUCTION_LIMIT);
            return result;
        } finally {
            ProgressHandler.clearHandler(connection);
        }
    }

    private Connection databaseConnection(ExecutionStore store) throws Exception {
        Field field = ExecutionStore.class.getDeclaredField("connection");
        field.setAccessible(true);
        return (Connection) field.get(store);
    }
}
