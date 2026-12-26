package dev.agentworkbench;

import dev.agentworkbench.runtime.WorkspaceRuntime;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.alter.Alter;
import net.sf.jsqlparser.statement.alter.AlterExpression;
import net.sf.jsqlparser.statement.alter.AlterOperation;
import net.sf.jsqlparser.statement.alter.RenameTableStatement;
import net.sf.jsqlparser.statement.comment.Comment;
import net.sf.jsqlparser.statement.create.index.CreateIndex;
import net.sf.jsqlparser.statement.create.table.ColumnDefinition;
import net.sf.jsqlparser.statement.create.table.ColumnOption;
import net.sf.jsqlparser.statement.create.table.CreateTable;
import net.sf.jsqlparser.statement.create.table.Index;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.drop.Drop;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.truncate.Truncate;
import net.sf.jsqlparser.statement.update.Update;
import static dev.agentworkbench.Json.bool;
import static dev.agentworkbench.Json.obj;
import static dev.agentworkbench.Json.str;
import static dev.agentworkbench.RepositoryIntegrationFiles.sha256;

/**
 * 从迁移语法树提取表和列的变更。表达式只在内存中比较，预警仅保留对象名和两侧文件摘要。
 */
final class SqlMigrationContract {
    private static final int MAX_STATEMENTS = 512;
    private static final int PARSE_TIMEOUT_MS = 1500;

    private enum Risk {
        TABLE_DROPPED("表或建表声明已移除，请核对数据保留与现有查询"),
        TABLE_TRUNCATED("清空表会移除存量数据，请核对执行范围"),
        TABLE_RENAMED("表名变化可能影响现有查询和映射"),
        COLUMN_DROPPED("列或列声明已移除，请核对存量数据和读写方"),
        COLUMN_RENAMED("列名变化可能影响现有查询和映射"),
        COLUMN_TYPE_CHANGED("列类型调整可能影响数据转换和读写方"),
        COLUMN_REQUIRED("列要求非空，请核对存量数据、默认值和写入方"),
        CONSTRAINT_ADDED("新增或修改约束，请核对存量数据和写入方"),
        CONSTRAINT_DROPPED("移除约束可能影响数据完整性");

        final String reason;
        Risk(String reason) { this.reason = reason; }
    }

    private record Finding(Risk risk, String resource, String detail) {}
    private record Column(String type, boolean notNull, boolean primaryKey, List<Finding> constraints) {
        boolean required() { return notNull || primaryKey; }
    }
    private record Declaration(Map<String, Column> columns, List<Finding> constraints) {}

    private final Map<String, Declaration> tables = new LinkedHashMap<>();
    private final Map<String, Column> addedColumns = new LinkedHashMap<>();
    private final List<Finding> actions = new ArrayList<>();
    private final Set<Finding> explicitRemovals = new HashSet<>();
    private boolean incomplete;

    private SqlMigrationContract() {}

    static boolean inspect(WorkspaceRuntime runtime, Map<String, Object> change, byte[] projected,
            List<Map<String, Object>> warnings, List<Map<String, Object>> issues) {
        String path = str(change, "path");
        int previousIssues = issues.size();
        SqlMigrationContract after = read(runtime, change, "after", projected, issues);
        if (after == null) return false;
        SqlMigrationContract before = read(runtime, change, "before", null, issues);
        List<Finding> findings = new ArrayList<>();
        after.compareActions(before == null ? List.of() : before.actions, after.actions, findings);
        if (before != null) after.compareDeclarations(before, findings);
        for (Finding item : findings) {
            if (RepositoryIntegrationConflicts.warningLimit(path, warnings, issues)) return false;
            warnings.add(obj("kind", "SQL_" + item.risk(), "path", path, "resource", path + " · " + item.resource(),
                "beforeSha256", str(change, "beforeSha256"), "afterSha256", str(change, "afterSha256"), "reason", item.risk().reason));
        }
        return issues.size() == previousIssues;
    }

    /**
     * 先按完整定义逐次抵消，再按资源匹配替换项。同名约束改写只报告一次，删除推断需要完整的新脚本。
     */
    private void compareActions(List<Finding> previous, List<Finding> current, List<Finding> findings) {
        Map<Finding, Integer> remaining = new LinkedHashMap<>();
        for (Finding item : previous) remaining.merge(item, 1, Integer::sum);
        Map<String, Integer> replacements = new HashMap<>();
        for (Finding item : current) {
            int count = remaining.getOrDefault(item, 0);
            if (count > 0) {
                remaining.put(item, count - 1);
                continue;
            }
            findings.add(item);
            if (item.risk() == Risk.CONSTRAINT_ADDED) replacements.merge(item.resource(), 1, Integer::sum);
        }
        if (incomplete) return;
        for (var entry : remaining.entrySet()) {
            Finding item = entry.getKey();
            if (item.risk() != Risk.CONSTRAINT_ADDED || entry.getValue() == 0) continue;
            int matched = Math.min(entry.getValue(), replacements.getOrDefault(item.resource(), 0));
            replacements.computeIfPresent(item.resource(), (key, count) -> count - matched);
            for (int i = matched; i < entry.getValue(); i++) inferRemoval(Risk.CONSTRAINT_DROPPED, item.resource(), findings);
        }
    }

    private static SqlMigrationContract read(WorkspaceRuntime runtime, Map<String, Object> change, String side,
            byte[] projected, List<Map<String, Object>> issues) {
        SqlMigrationContract result = new SqlMigrationContract();
        if (!bool(change, side + "Exists", false)) return result;
        String path = str(change, "path");
        String label = side.equals("after") ? "所选脚本" : "原脚本";
        byte[] bytes;
        try {
            bytes = projected == null ? runtime.checkpointBlobBytes(str(change, side + "Blob")) : projected;
        } catch (RuntimeException exception) {
            issues.add(obj("path", path, "status", "BLOB_UNAVAILABLE", "reason", label + "归档不可读"));
            return null;
        }
        if (bytes == null || !sha256(bytes).equals(str(change, side + "Sha256"))) {
            issues.add(obj("path", path, "status", "DIGEST_MISMATCH", "reason", label + "摘要与记录不一致"));
            return null;
        }
        if (bytes.length > RepositoryIntegrationFiles.MAX_TEXT_BYTES) {
            issues.add(obj("path", path, "status", "TOO_LARGE", "reason", label + "超过 64 KiB，未核对表结构"));
            return null;
        }
        try {
            String sql = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (sql.startsWith("\uFEFF")) sql = sql.substring(1);
            if (sql.indexOf(0) >= 0) throw new CharacterCodingException();
            // 5.4 只在首句之后保留未知语句。用固定查询占据首句，保留未知语句之后可识别的操作。
            var statements = CCJSqlParserUtil.parseStatements("SELECT 1;\n" + sql, parser -> parser.withAllowComplexParsing(false)
                .withUnsupportedStatements(true).withTimeOut(PARSE_TIMEOUT_MS));
            if (statements.size() - 1 > MAX_STATEMENTS) {
                issues.add(obj("path", path, "status", "LIMIT", "reason", label + "超过 512 条语句，未核对表结构"));
                return null;
            }
            for (int i = 1; i < statements.size(); i++) {
                try {
                    result.collect(statements.get(i));
                } catch (RuntimeException | StackOverflowError exception) {
                    result.incomplete = true;
                }
            }
        } catch (CharacterCodingException exception) {
            issues.add(obj("path", path, "status", "INVALID_UTF8", "reason", label + "不是有效 UTF-8 文本"));
            return null;
        } catch (JSQLParserException | RuntimeException exception) {
            if (exception.getCause() instanceof TimeoutException) {
                issues.add(obj("path", path, "status", "LIMIT", "reason", label + "解析超时，未核对表结构"));
                return null;
            }
            result.incomplete = true;
        }
        if (result.incomplete) issues.add(obj("path", path, "status", "UNSUPPORTED_FORMAT", "reason", label + "含未能解析或超出核对范围的 SQL，请人工核对表结构"));
        return result;
    }

    private void collect(Statement statement) {
        if (statement instanceof CreateTable create) {
            String table = name(create.getTable());
            if (create.getColumnDefinitions() == null || create.getColumnDefinitions().isEmpty()
                    || create.isOrReplace() || create.getSelect() != null
                    || create.getLikeTable() != null || create.getTrailingLikeTable() != null || create.getPartitionOf() != null
                    || create.getOfType() != null || tables.containsKey(table) || create.getTableElements().stream()
                        .anyMatch(element -> !(element instanceof ColumnDefinition || element instanceof Index))) {
                incomplete = true;
                return;
            }
            Map<String, Column> columns = new LinkedHashMap<>();
            for (var column : create.getColumnDefinitions()) {
                String key = name(column.getColumnName());
                if (columns.putIfAbsent(key, definition(table + "." + key, column)) != null) incomplete = true;
            }
            List<Finding> constraints = new ArrayList<>();
            if (create.getIndexes() != null) {
                for (Index index : create.getIndexes()) constraint(table, index, null, constraints);
            }
            tables.put(table, new Declaration(columns, constraints));
        } else if (statement instanceof Drop drop && "TABLE".equalsIgnoreCase(drop.getType())) {
            for (Table table : drop.getNames()) remove(Risk.TABLE_DROPPED, name(table));
        } else if (statement instanceof Truncate truncate) {
            for (Table table : truncate.getTables()) actions.add(new Finding(Risk.TABLE_TRUNCATED, name(table), ""));
        } else if (statement instanceof RenameTableStatement rename) {
            for (var entry : rename.getTableNames()) renameTable(name(entry.getKey()), name(entry.getValue()));
        } else if (statement instanceof Alter alter) {
            String table = name(alter.getTable());
            for (var action : alter.getAlterExpressions()) alter(table, action);
        } else if (statement instanceof CreateIndex create) {
            Index index = create.getIndex();
            if (index.getKind() == Index.Kind.UNIQUE) {
                actions.add(added(name(create.getTable()), index.getName(), index.getKind(), create.toString()));
            }
        } else if (!(statement instanceof Insert || statement instanceof Update || statement instanceof Delete
                || statement instanceof Select || statement instanceof Comment)) {
            incomplete = true;
        }
    }

    private void alter(String table, AlterExpression action) {
        switch (action.getOperation()) {
            case DROP -> {
                if (action.getColumnName() != null) remove(Risk.COLUMN_DROPPED, table + "." + name(action.getColumnName()));
                else if (action.getConstraintName() != null) remove(Risk.CONSTRAINT_DROPPED, table + " · " + name(action.getConstraintName()));
                else incomplete = true;
            }
            case DROP_PRIMARY_KEY, DROP_FOREIGN_KEY, DROP_UNIQUE -> actions.add(new Finding(Risk.CONSTRAINT_DROPPED, table, action.toString()));
            case RENAME_TABLE -> renameTable(table, name(action.getNewTableName()));
            case RENAME -> renameColumn(table, name(action.getColumnOldName()), name(action.getColumnName()));
            case ADD, ALTER, MODIFY, CHANGE -> {
                if (action.getColumnSetNotNullList() != null) {
                    for (var column : action.getColumnSetNotNullList()) {
                        actions.add(new Finding(Risk.COLUMN_REQUIRED, table + "." + name(column.getColumnName()), ""));
                    }
                } else if (action.getColumnDropNotNullList() != null) {
                    for (var column : action.getColumnDropNotNullList()) {
                        remove(Risk.CONSTRAINT_DROPPED, table + "." + name(column.getColumnName()) + " · NOT NULL");
                    }
                } else if (action.getColDataTypeList() != null) {
                    for (var column : action.getColDataTypeList()) {
                        String key = name(column.getColumnName());
                        String resource = table + "." + key;
                        Column value = definition(resource, column);
                        if (action.getOperation() == AlterOperation.CHANGE) renameColumn(table, name(action.getColumnOldName()), key);
                        if (action.getOperation() == AlterOperation.ADD) {
                            if (addedColumns.putIfAbsent(resource, value) != null) incomplete = true;
                        } else {
                            actions.add(new Finding(Risk.COLUMN_TYPE_CHANGED, resource, value.type()));
                        }
                        if (value.required()) actions.add(new Finding(Risk.COLUMN_REQUIRED, resource, ""));
                        actions.addAll(value.constraints());
                    }
                } else if (action.getIndex() != null) constraint(table, action.getIndex(), null, actions);
                else if (action.getColumnSetDefaultList() == null && action.getColumnDropDefaultList() == null) incomplete = true;
            }
            default -> incomplete = true;
        }
    }

    private void constraint(String resource, Index index, String label, List<Finding> findings) {
        switch (index.getKind()) {
            case PRIMARY_KEY, UNIQUE, FOREIGN_KEY, CHECK, EXCLUDE -> {
                if (label == null) label = index.getName();
                findings.add(added(resource, label, index.getKind(), index.toString()));
            }
            case INDEX, FULLTEXT, SPATIAL -> { }
            default -> incomplete = true;
        }
    }

    private static Finding added(String resource, String label, Index.Kind kind, String detail) {
        String identifier = label == null ? kind.name() : name(label);
        return new Finding(Risk.CONSTRAINT_ADDED, resource + " · " + identifier, detail);
    }

    private void remove(Risk risk, String resource) {
        Finding drop = new Finding(risk, resource, "");
        explicitRemovals.add(drop);
        actions.add(drop);
    }

    private void inferRemoval(Risk risk, String resource, List<Finding> findings) {
        Finding drop = new Finding(risk, resource, "");
        if (!incomplete && !explicitRemovals.contains(drop)) findings.add(drop);
    }

    private void renameTable(String table, String next) {
        explicitRemovals.add(new Finding(Risk.TABLE_DROPPED, table, ""));
        actions.add(new Finding(Risk.TABLE_RENAMED, table + " → " + next, ""));
    }

    private void renameColumn(String table, String column, String next) {
        if (column.equals(next)) return;
        explicitRemovals.add(new Finding(Risk.COLUMN_DROPPED, table + "." + column, ""));
        actions.add(new Finding(Risk.COLUMN_RENAMED, table + "." + column + " → " + next, ""));
    }

    private Column definition(String resource, ColumnDefinition column) {
        if (column.getColDataType() == null) throw new IllegalArgumentException();
        List<Finding> constraints = new ArrayList<>();
        List<String> specs = new ArrayList<>();
        // JSqlParser 混用结构化选项和原始词元。默认值、生成表达式不参与约束关键字判断。
        if (column.getColumnOptions() == null) {
            if (column.getColumnSpecs() != null) specs.addAll(column.getColumnSpecs());
        } else {
            for (ColumnOption option : column.getColumnOptions()) {
                switch (option.getKind()) {
                    case OTHER -> specs.addAll(option.getTokens());
                    case CONSTRAINT -> constraint(resource, option.getConstraint(), takeLabel(specs), constraints);
                    case REFERENCE -> constraints.add(added(resource, takeLabel(specs), Index.Kind.FOREIGN_KEY, option.toString()));
                    case DEFAULT, SERIAL_DEFAULT_VALUE, IDENTITY -> { }
                }
            }
        }
        boolean notNull = false;
        boolean primaryKey = false;
        for (int i = 0; i < specs.size(); i++) {
            String token = specs.get(i);
            String next = i + 1 < specs.size() ? specs.get(i + 1) : "";
            String label = i >= 2 && "CONSTRAINT".equalsIgnoreCase(specs.get(i - 2)) ? specs.get(i - 1) : null;
            if ("NOT".equalsIgnoreCase(token) && "NULL".equalsIgnoreCase(next)) {
                notNull = true;
            } else if ("PRIMARY".equalsIgnoreCase(token) && "KEY".equalsIgnoreCase(next)) {
                primaryKey = true;
                constraints.add(added(resource, label, Index.Kind.PRIMARY_KEY, "PRIMARY KEY"));
            } else if ("CHECK".equalsIgnoreCase(token)) {
                if (!next.startsWith("(")) incomplete = true;
                else constraints.add(added(resource, label, Index.Kind.CHECK, next));
            } else if ("UNIQUE".equalsIgnoreCase(token)) {
                constraints.add(added(resource, label, Index.Kind.UNIQUE, "UNIQUE"));
            }
        }
        String type = column.getColDataType().toString();
        // ENUM 的字符串值和带引号的类型名保留大小写。
        if (!type.contains("'") && !type.contains("\"") && !type.contains("`")) type = type.toUpperCase(Locale.ROOT);
        return new Column(type, notNull, primaryKey, constraints);
    }

    private static String takeLabel(List<String> tokens) {
        if (tokens.size() < 2 || !"CONSTRAINT".equalsIgnoreCase(tokens.get(tokens.size() - 2))) return null;
        String label = tokens.removeLast();
        tokens.removeLast();
        return label;
    }

    private void compareDeclarations(SqlMigrationContract before, List<Finding> findings) {
        for (var addition : before.addedColumns.entrySet()) {
            String resource = addition.getKey();
            Column next = addedColumns.get(resource);
            if (next == null) inferRemoval(Risk.COLUMN_DROPPED, resource, findings);
            else compareColumn(resource, addition.getValue(), next, findings);
        }
        for (var entry : before.tables.entrySet()) {
            String table = entry.getKey();
            Declaration previous = entry.getValue();
            Declaration current = tables.get(table);
            if (current == null) {
                inferRemoval(Risk.TABLE_DROPPED, table, findings);
                continue;
            }
            for (String column : previous.columns().keySet()) {
                if (!current.columns().containsKey(column)) inferRemoval(Risk.COLUMN_DROPPED, table + "." + column, findings);
            }
            for (var column : current.columns().entrySet()) {
                String resource = table + "." + column.getKey();
                Column original = previous.columns().get(column.getKey());
                Column next = column.getValue();
                if (original != null) compareColumn(resource, original, next, findings);
                if (next.required() && (original == null || !original.required())) findings.add(new Finding(Risk.COLUMN_REQUIRED, resource, ""));
                compareActions(original == null ? List.of() : original.constraints(), next.constraints(), findings);
            }
            compareActions(previous.constraints(), current.constraints(), findings);
        }
    }

    private void compareColumn(String resource, Column original, Column next, List<Finding> findings) {
        if (!original.type().equals(next.type())) findings.add(new Finding(Risk.COLUMN_TYPE_CHANGED, resource, next.type()));
        if (original.notNull() && !next.required()) inferRemoval(Risk.CONSTRAINT_DROPPED, resource + " · NOT NULL", findings);
    }

    private static String name(Table table) {
        for (String part : table.getNameParts()) name(part);
        return name(table.getFullyQualifiedName());
    }

    private static String name(String value) {
        if (value == null || value.isBlank() || value.length() > 256 || value.indexOf(39) >= 0
                || value.codePoints().anyMatch(Character::isISOControl)) throw new IllegalArgumentException();
        return value;
    }
}
