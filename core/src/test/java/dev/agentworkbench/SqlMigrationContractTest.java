package dev.agentworkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static dev.agentworkbench.Json.map;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.objects;
import static dev.agentworkbench.RepositoryIntegrationFiles.sha256;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqlMigrationContractTest {
    private static final String PATH = "db/migration/V2__orders.sql";
    @TempDir Path directory;

    @Test
    void detectsEachDestructiveOperationWithItsQualifiedResource() {
        var warnings = checked(null, """
            DROP TABLE IF EXISTS app.old_orders, app.old_payments;
            TRUNCATE TABLE app.cache;
            ALTER TABLE app.orders RENAME COLUMN amount TO total;
            ALTER TABLE app.orders ALTER COLUMN total TYPE BIGINT USING total::bigint;
            ALTER TABLE app.orders DROP COLUMN tag, DROP COLUMN remark;
            ALTER TABLE app.orders ALTER COLUMN buyer SET NOT NULL;
            ALTER TABLE app.orders ADD CONSTRAINT fk_buyer FOREIGN KEY (buyer) REFERENCES users(id);
            ALTER TABLE app.orders DROP CONSTRAINT IF EXISTS ck_total;
            ALTER TABLE app.orders RENAME TO invoices;
            """);
        assertEquals(List.of("SQL_TABLE_DROPPED", "SQL_TABLE_DROPPED", "SQL_TABLE_TRUNCATED", "SQL_COLUMN_RENAMED",
            "SQL_COLUMN_TYPE_CHANGED", "SQL_COLUMN_DROPPED", "SQL_COLUMN_DROPPED", "SQL_COLUMN_REQUIRED",
            "SQL_CONSTRAINT_ADDED", "SQL_CONSTRAINT_DROPPED", "SQL_TABLE_RENAMED"), kinds(warnings));
        assertEquals(List.of("app.old_orders", "app.old_payments", "app.cache", "app.orders.amount → total",
            "app.orders.total", "app.orders.tag", "app.orders.remark", "app.orders.buyer", "app.orders · fk_buyer",
            "app.orders · ck_total", "app.orders → invoices"), resources(warnings));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNIQUE", "UNIQUE NULLS NOT DISTINCT", "REFERENCES users(id) ON DELETE CASCADE",
        "CHECK (buyer > 0)", "CONSTRAINT uq UNIQUE", "CONSTRAINT ck CHECK (buyer IS NOT NULL)",
        "CONSTRAINT fk REFERENCES users(id)"})
    void detectsInlineConstraintsInBothCreateAndAlter(String constraint) {
        String original = "CREATE TABLE orders (buyer int);";
        String changed = "CREATE TABLE orders (buyer int " + constraint + ");";
        String addition = "ALTER TABLE orders ADD COLUMN buyer int " + constraint + ";";
        assertEquals(List.of("SQL_CONSTRAINT_ADDED"), kinds(checked(original, changed)));
        assertEquals(List.of("SQL_CONSTRAINT_DROPPED"), kinds(checked(changed, original)));
        assertEquals(List.of("SQL_CONSTRAINT_ADDED"), kinds(checked(null, addition)));
        assertTrue(checked(null, changed).isEmpty());
        assertTrue(checked(changed, changed + " -- unrelated").isEmpty());
    }

    @Test
    void combinesRawAndStructuredColumnOptionsAndKeepsExpressionsPrivate() {
        String sql = """
            ALTER TABLE orders ADD buyer int NOT NULL UNIQUE REFERENCES users(id);
            ALTER TABLE orders ADD note text CONSTRAINT ck CHECK (note <> 'never disclose') DEFAULT 'private';
            ALTER TABLE orders ADD ref int PRIMARY KEY;
            """;
        var warnings = checked(null, sql);
        assertEquals(List.of("SQL_COLUMN_REQUIRED", "SQL_CONSTRAINT_ADDED", "SQL_CONSTRAINT_ADDED",
            "SQL_CONSTRAINT_ADDED", "SQL_COLUMN_REQUIRED", "SQL_CONSTRAINT_ADDED"), kinds(warnings));
        assertEquals(List.of("orders.buyer", "orders.buyer · UNIQUE", "orders.buyer · FOREIGN_KEY",
            "orders.note · ck", "orders.ref", "orders.ref · PRIMARY_KEY"), resources(warnings));
        assertFalse(warnings.toString().contains("never disclose"));
        assertFalse(warnings.toString().contains("private"));
    }

    @Test
    void declarationDiffIncludesCheckedColumnAndTableConstraintsOncePerChange() {
        String original = """
            CREATE TABLE orders (id INT, amount INT CHECK(amount>0) CHECK(amount<999),
                status TEXT, CONSTRAINT valid_status CHECK(status <> 'hidden'), UNIQUE(id));
            CREATE TABLE legacy (id INT);
            """;
        String changed = original.replace("amount>0", "amount>1").replace("hidden", "private")
            .replace(", UNIQUE(id)", "").replace("CREATE TABLE legacy (id INT);", "");
        var warnings = checked(original, changed);
        assertEquals(2, kinds(warnings).stream().filter("SQL_CONSTRAINT_ADDED"::equals).count());
        assertEquals(1, kinds(warnings).stream().filter("SQL_CONSTRAINT_DROPPED"::equals).count());
        assertEquals(1, kinds(warnings).stream().filter("SQL_TABLE_DROPPED"::equals).count());
        assertEquals(4, warnings.size());
        assertFalse(warnings.toString().contains("private"));
        assertFalse(warnings.toString().contains("hidden"));
        assertTrue(checked(original, original.replace("CHECK(amount>0) CHECK(amount<999)",
            "CHECK (amount < 999) CHECK (amount > 0)")).isEmpty());
    }

    @Test
    void sameConstraintNameOnDifferentColumnsHasIndependentMeaning() {
        var warnings = checked("CREATE TABLE t (a int UNIQUE, b int, c int);",
            "CREATE TABLE t (a int, b int UNIQUE, d bigint NOT NULL);");
        assertTrue(resources(warnings).containsAll(List.of("t.a · UNIQUE", "t.b · UNIQUE", "t.c", "t.d")));
        assertEquals(4, warnings.size());
    }

    @Test
    void repeatedOperationsCancelOneForOneWithoutHidingANewConstraintOrDrop() {
        String original = "DROP TABLE logs; ALTER TABLE t ADD CONSTRAINT ck CHECK (v>0);";
        var warnings = checked(original, original.replace("v>0", "v>1") + " DROP TABLE logs;");
        assertEquals(List.of("SQL_CONSTRAINT_ADDED", "SQL_TABLE_DROPPED"), kinds(warnings));
        assertEquals(List.of("SQL_CONSTRAINT_DROPPED"), kinds(checked(original, "DROP TABLE logs;")));
        assertEquals(List.of("SQL_CONSTRAINT_ADDED"), kinds(checked(null, "CREATE UNIQUE INDEX ux ON t(a);")));
        assertTrue(checked(null, "CREATE INDEX idx ON t(a);").isEmpty());
    }

    @Test
    void explicitDropsAndRenamesDoNotImplyDuplicateDeclarationRemovals() {
        String original = "CREATE TABLE t (a int, b int);";
        assertEquals(List.of("SQL_TABLE_DROPPED"), kinds(checked(original, "DROP TABLE t;")));
        assertEquals(List.of("SQL_TABLE_RENAMED"), kinds(checked(original, "ALTER TABLE t RENAME TO v;")));
        assertEquals(List.of("SQL_COLUMN_RENAMED"), kinds(checked(original,
            "CREATE TABLE t (a int, d int); ALTER TABLE t RENAME COLUMN b TO d;")));
        assertEquals(List.of("SQL_COLUMN_DROPPED"), kinds(checked(original,
            "CREATE TABLE t (a int); ALTER TABLE t DROP COLUMN b;")));
        assertEquals(List.of("SQL_COLUMN_TYPE_CHANGED", "SQL_COLUMN_REQUIRED"),
            kinds(checked(original, "CREATE TABLE t (a bigint, b int NOT NULL);")));
    }

    @Test
    void rewrittenColumnDeclarationsPreserveLiteralCaseAndLoosenedNullability() {
        String addition = "ALTER TABLE orders ADD COLUMN state ENUM('active','inactive') NOT NULL;";
        var changes = checked(addition, addition.replace("active", "ACTIVE").replace(" NOT NULL", ""));
        assertEquals(List.of("SQL_COLUMN_TYPE_CHANGED", "SQL_CONSTRAINT_DROPPED"), kinds(changes));
        assertFalse(changes.toString().contains("ACTIVE"));
        assertEquals(List.of("SQL_COLUMN_DROPPED"), kinds(checked(addition, "SELECT 1;")));
        assertEquals(List.of("SQL_CONSTRAINT_DROPPED"), kinds(checked("CREATE TABLE t (a int NOT NULL);", "CREATE TABLE t (a INT);")));
        assertEquals(List.of("SQL_CONSTRAINT_DROPPED"), kinds(checked(null, "ALTER TABLE t ALTER COLUMN a DROP NOT NULL;")));
        assertEquals(List.of("SQL_CONSTRAINT_ADDED"), kinds(checked("CREATE UNIQUE INDEX ux ON t(a) WHERE v=1;",
            "CREATE UNIQUE INDEX ux ON t(a) WHERE v=2;")));
    }

    @Test
    void unsupportedFirstStatementAndOversizedIdentifierDoNotConcealLaterActions() {
        var result = inspect(null, "VENDOR private_value; DROP TABLE " + "x".repeat(257) + "; DROP TABLE reports;");
        issue(result, "UNSUPPORTED_FORMAT");
        assertEquals(List.of("reports"), resources(objects(result.get("warnings"))));
        assertFalse(result.toString().contains("private_value"));
    }

    @Test
    void constraintsRetainTheChangedDefinitionAndIgnoreDefaultsAndCheckReordering() {
        String before = "CREATE TABLE t (v int UNIQUE CHECK(v>0) DEFAULT 20, x int REFERENCES p(id));";
        assertTrue(checked(before, before.replace("20", "30")).isEmpty());
        assertEquals(List.of("t.v · CHECK", "t.x · FOREIGN_KEY"),
            resources(checked(before, before.replace("v>0", "v>1").replace("p(id)", "other(id)"))));
        assertEquals(List.of("SQL_CONSTRAINT_DROPPED"), kinds(checked("CREATE TABLE t (id int primary key);",
            "CREATE TABLE t (id int);")));
    }

    @Test
    void ddlTextInCommentsDefaultsAndDmlIsNeverExecutedOrReported() {
        assertTrue(checked(null, "\uFEFF-- DROP TABLE secrets;\n" + """
            /* ALTER TABLE orders DROP COLUMN buyer; */
            SELECT 'DROP TABLE orders;';
            INSERT INTO orders(note) VALUES ('CHECK (buyer > 0)');
            UPDATE orders SET note='UNIQUE';
            DELETE FROM orders WHERE note = 'NOT NULL';
            ALTER TABLE orders ADD note text DEFAULT 'REFERENCES users(id)';
            """).isEmpty());
    }

    @Test
    void unsupportedStatementRetainsOtherKnownActionsAndPreventsInferredTableRemoval() {
        var result = inspect("CREATE TABLE t (id int);", "DROP TABLE old_t; VENDOR private_value; TRUNCATE TABLE cache;");
        issue(result, "UNSUPPORTED_FORMAT");
        assertEquals(List.of("SQL_MIGRATION_REWRITTEN", "SQL_TABLE_DROPPED", "SQL_TABLE_TRUNCATED"),
            kinds(objects(result.get("warnings"))));
        assertFalse(result.toString().contains("private_value"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ALTER TABLE t DROP UNIQUE ux;", "CREATE TABLE t AS SELECT * FROM orders;",
        "CREATE TABLE t (id int); CREATE TABLE t (id text);", "CREATE TABLE t (a int, a text);",
        "ALTER TABLE t ADD CHECK (a > 0);", "UNRECOGNIZED private_value;", "CREATE TABLE ( ;",
        "CREATE TABLE t (a int, LIKE other INCLUDING ALL);", "ALTER TABLE t ADD COLUMN c;"})
    void outOfScopeDefinitionsCannotClaimCompleteCoverage(String sql) {
        var result = inspect(null, sql);
        issue(result, "UNSUPPORTED_FORMAT");
        assertFalse(result.toString().contains("private_value"));
    }

    @Test
    void unreadableOriginalStillReportsExplicitDropsAndAnUnverifiedComparison() {
        var change = obj("path", PATH, "beforeExists", true, "beforeBlob", "missing", "beforeSha256", sha256(bytes("SELECT 1;")),
            "afterExists", true, "afterSha256", sha256(bytes("DROP TABLE t;")));
        WorkspaceRuntime runtime = new WorkspaceRuntime(new ObjectMapper(), directory.resolve("data").toString()) {
            @Override public byte[] checkpointBlobBytes(String id) { throw new IllegalStateException("private"); }
            @Override public List<String> integrationSqlFiles(String project, Set<String> directories) { return List.of(); }
        };
        var result = RepositoryIntegrationConflicts.inspect(runtime, directory.toString(), List.of(change), Map.of(PATH, bytes("DROP TABLE t;")));
        issue(result, "BLOB_UNAVAILABLE");
        assertEquals(List.of("SQL_MIGRATION_REWRITTEN", "SQL_TABLE_DROPPED"), kinds(objects(result.get("warnings"))));
        assertFalse(result.toString().contains("private"));
    }

    @Test
    void validatesActualBytesBeforeParsingAndEnforcesLimits() {
        issue(inspectBytes(null, new byte[]{(byte) 0xc3, 0x28}, null), "INVALID_UTF8");
        issue(inspect(null, "SELECT \u0000;"), "INVALID_UTF8");
        issue(inspectBytes(null, bytes("DROP TABLE x;"), sha256(bytes("SELECT 1;"))), "DIGEST_MISMATCH");
        issue(inspect(null, "x".repeat(65537)), "TOO_LARGE");
        issue(inspect(null, "SELECT 1;".repeat(513)), "LIMIT");
        assertTrue(checked(null, "SELECT 1;".repeat(512)).isEmpty());
        assertTrue(checked(null, "--" + "x".repeat(65534)).isEmpty());
        var capped = inspect(null, "DROP TABLE t;".repeat(257));
        issue(capped, "LIMIT");
        assertEquals(256, objects(capped.get("warnings")).size());
    }

    private List<Map<String, Object>> checked(String before, String after) {
        var result = inspect(before, after);
        assertEquals("CHECKED", map(result, "coverage").get("status"), result::toString);
        assertEquals(1, map(result, "coverage").get("checkedPairs"));
        var warnings = new ArrayList<>(objects(result.get("warnings")));
        if (before != null && !after.equals(before)) assertEquals("SQL_MIGRATION_REWRITTEN", warnings.removeFirst().get("kind"));
        for (var warning : warnings) {
            assertEquals(PATH, warning.get("path"));
            assertEquals(sha256(bytes(after)), warning.get("afterSha256"));
            assertEquals(before == null ? "" : sha256(bytes(before)), warning.get("beforeSha256"));
        }
        return warnings;
    }

    private static List<Object> kinds(List<Map<String, Object>> warnings) {
        return warnings.stream().map(warning -> warning.get("kind")).toList();
    }

    private static List<String> resources(List<Map<String, Object>> warnings) {
        return warnings.stream().map(warning -> warning.get("resource").toString().substring(PATH.length() + 3)).toList();
    }

    private static void issue(Map<String, Object> result, String expected) {
        var coverage = map(result, "coverage");
        assertEquals("INSUFFICIENT_COVERAGE", coverage.get("status"), result::toString);
        assertEquals(0, coverage.get("checkedPairs"));
        var issues = objects(coverage.get("issues"));
        assertEquals(1, issues.size());
        assertEquals(expected, issues.getFirst().get("status"));
        assertEquals(PATH, issues.getFirst().get("path"));
    }

    private Map<String, Object> inspect(String before, String after) {
        return inspectBytes(before == null ? null : bytes(before), bytes(after), null);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private Map<String, Object> inspectBytes(byte[] before, byte[] after, String expected) {
        String previous = before == null ? "" : sha256(before);
        WorkspaceRuntime runtime = new WorkspaceRuntime(new ObjectMapper(), directory.resolve("data").toString()) {
            @Override public byte[] checkpointBlobBytes(String id) {
                assertEquals(previous, id);
                return before;
            }

            @Override public List<String> integrationSqlFiles(String project, Set<String> directories) {
                return List.of();
            }
        };
        var change = obj("path", PATH, "beforeExists", before != null, "beforeBlob", previous, "beforeSha256", previous,
            "afterExists", true, "afterBlob", "whole-file", "afterSha256", expected == null ? sha256(after) : expected);
        return RepositoryIntegrationConflicts.inspect(runtime, directory.toString(), List.of(change), Map.of(PATH, after));
    }
}
