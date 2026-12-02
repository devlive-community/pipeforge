/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.row.TableId;
import org.jspecify.annotations.Nullable;

/**
 * What differs between databases: identifiers, SQL, types, driver properties and errors. A plugin
 * extends {@link AbstractJdbcDialect}, which implements the ANSI behavior, and overrides what its
 * database does differently. Dialects are stateless and may be shared.
 */
public interface JdbcDialect extends java.io.Serializable {

    /** The name, e.g. {@code mysql}; it names the target in errors. */
    String name();

    /** {@code identifier} quoted, e.g. {@code "order"} or {@code `order`}. */
    String quote(String identifier);

    /** A text constant in SQL: in single quotes, a quote doubled. */
    default String stringLiteral(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    /**
     * A function of the expression language in SQL, for filters pushed down to the source, or {@code
     * null} when the database has none that computes the same: by default {@code COALESCE}, {@code
     * ABS} and {@code CHAR_LENGTH}, which every supported database has.
     *
     * @param function the upper-case name in the expression language
     * @param args the arguments in SQL
     */
    default @org.jspecify.annotations.Nullable String filterFunction(String function, java.util.List<String> args) {
        return switch (function) {
            case "COALESCE" -> "COALESCE(" + String.join(", ", args) + ")";
            case "ABS" -> args.size() == 1 ? "ABS(" + args.get(0) + ")" : null;
            case "CHAR_LENGTH" -> args.size() == 1 ? "CHAR_LENGTH(" + args.get(0) + ")" : null;
            default -> null;
        };
    }

    /** The qualified, quoted name of a table. */
    String quote(TableId table);

    /**
     * The catalog and the schema JDBC metadata looks a table up in; either may be {@code null}.
     * ANSI: {@code db.t} is schema {@code db}; MySQL: catalog {@code db}.
     */
    String[] catalogAndSchema(TableId table);

    /** The name of a table JDBC metadata lists under a catalog and a schema; ANSI: {@code schema.table}. */
    default TableId tableId(@Nullable String catalog, @Nullable String schema, String table) {
        return schema != null
                ? TableId.of(schema, table)
                : catalog != null ? TableId.of(catalog, table) : TableId.of(table);
    }

    /** Schemas or databases of the system, which {@code tables.include} never matches; in upper case. */
    default java.util.Set<String> systemSchemas() {
        return java.util.Set.of("INFORMATION_SCHEMA");
    }

    /** Driver properties the dialect sets unless the user sets them, e.g. to enable batch rewriting. */
    default Map<String, String> defaultProperties() {
        return Map.of();
    }

    /** Driver properties users may not set, with the reason, e.g. one that breaks transactions. */
    default Map<String, String> controlledProperties() {
        return Map.of();
    }

    /**
     * The type converter of a node with these settings (unified schema design, section 2): native
     * columns to logical ones and back, and the readers and writers of every column.
     */
    JdbcTypeConverter types(JdbcTypeSettings settings);

    /** {@code SELECT MIN(column), MAX(column) FROM table}. */
    String minMaxQuery(TableId table, String column);

    /**
     * Selects {@code columns} of {@code table}, with {@code predicate} as the WHERE clause when it is
     * not {@code null}.
     */
    String selectQuery(TableId table, List<String> columns, @Nullable String predicate);

    /** {@code INSERT INTO table (columns) VALUES (?, ...)}. */
    String insertStatement(TableId table, List<String> columns);

    /**
     * Prepares a statement to stream a large result instead of loading it into memory; the ANSI way
     * is a fetch size. Some drivers also need the connection to be in a transaction.
     */
    default void prepareStreaming(Connection connection, Statement statement, int fetchSize) throws SQLException {
        statement.setFetchSize(fetchSize);
    }

    /** {@code text} as an SQL string literal; ANSI doubles single quotes. */
    default String literal(String text) {
        return "'" + text.replace("'", "''") + "'";
    }

    /**
     * A column as {@code CREATE TABLE} writes it; ANSI: the quoted name, the type and {@code NOT
     * NULL} for a column that does not allow NULL.
     */
    default String columnDefinition(JdbcTableDefinition.ColumnDefinition column) {
        return quote(column.name()) + " " + column.type() + (column.nullable() ? "" : " NOT NULL");
    }

    /**
     * The statements that create a table (save modes): ANSI one {@code CREATE TABLE} with the
     * columns and the primary key, without comments, which ANSI SQL has no syntax for.
     */
    default List<String> createTable(JdbcTableDefinition table) {
        List<String> lines = new java.util.ArrayList<>();
        table.columns().forEach(c -> lines.add("  " + columnDefinition(c)));
        if (!table.primaryKey().isEmpty()) {
            lines.add("  " + primaryKey(table.primaryKey()));
        }
        return List.of("CREATE TABLE " + quote(table.table()) + " (\n" + String.join(",\n", lines) + "\n)");
    }

    /** {@code PRIMARY KEY (columns)} with the quoted columns. */
    default String primaryKey(List<String> columns) {
        return "PRIMARY KEY ("
                + String.join(", ", columns.stream().map(this::quote).toList()) + ")";
    }

    /**
     * Checks {@code create-table-options} for this dialect; ANSI has none.
     *
     * @return why they cannot be used, or {@code null} when they can
     */
    default @Nullable String checkTableOptions(Map<String, String> options) {
        return options.isEmpty() ? null : "the " + name() + " dialect takes no table options";
    }

    /** {@code DROP TABLE table}. */
    default String dropTable(TableId table) {
        return "DROP TABLE " + quote(table);
    }

    /** {@code TRUNCATE TABLE table}. */
    default String truncateTable(TableId table) {
        return "TRUNCATE TABLE " + quote(table);
    }

    /** A query whose result has a row when {@code table} has one; read with a maximum of one row. */
    default String anyRowQuery(TableId table) {
        return "SELECT 1 FROM " + quote(table);
    }

    /**
     * How large {@code table} is by the database's statistics, to read the largest tables first;
     * empty when it does not say. ANSI: the rows of the table statistic of JDBC metadata. Dialects
     * may answer in bytes instead, as long as all their tables are measured alike.
     */
    default java.util.OptionalLong tableSize(Connection connection, TableId table) {
        String[] place = catalogAndSchema(table);
        try (java.sql.ResultSet rs =
                connection.getMetaData().getIndexInfo(place[0], place[1], table.table(), false, true)) {
            while (rs.next()) {
                if (rs.getShort("TYPE") == java.sql.DatabaseMetaData.tableIndexStatistic) {
                    long rows = rs.getLong("CARDINALITY");
                    return rs.wasNull() ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(rows);
                }
            }
        } catch (SQLException e) {
            // no statistics: the table goes after those with a size
        }
        return java.util.OptionalLong.empty();
    }

    /**
     * The rows the database's statistics give {@code table}, for the progress of a run; empty when
     * it has none. ANSI asks the statistics of JDBC metadata, as {@link #tableSize} does; dialects
     * read their catalog.
     */
    default java.util.OptionalLong estimatedRows(Connection connection, TableId table) {
        String[] place = catalogAndSchema(table);
        try (java.sql.ResultSet rs =
                connection.getMetaData().getIndexInfo(place[0], place[1], table.table(), false, true)) {
            while (rs.next()) {
                if (rs.getShort("TYPE") == java.sql.DatabaseMetaData.tableIndexStatistic) {
                    long rows = rs.getLong("CARDINALITY");
                    return rs.wasNull() || rows < 0 ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(rows);
                }
            }
        } catch (SQLException e) {
            // no statistics: the progress goes by splits
        }
        return java.util.OptionalLong.empty();
    }

    /**
     * The value of {@code column} {@code skip} rows on, in the column's order, among the non-NULL
     * values of {@code table} after a bound when {@code after}: {@code ?} binds the bound. The
     * source orders and compares in its collation. ANSI uses {@code OFFSET ... FETCH}.
     */
    default String nextCutQuery(TableId table, String column, boolean after, long skip) {
        String quoted = quote(column);
        return "SELECT " + quoted + " FROM " + quote(table) + " WHERE " + quoted + " IS NOT NULL"
                + (after ? " AND " + quoted + " > ?" : "") + " ORDER BY " + quoted + " OFFSET " + skip
                + " ROWS FETCH NEXT 1 ROWS ONLY";
    }

    /**
     * The primary key {@code skip} rows on, in the key's order, from a key when {@code from}: its
     * {@code ?} bind the values of that key, the rows at or after it counted. The source orders and
     * compares the key, of one or more columns, in its collation. ANSI uses row values and {@code
     * OFFSET ... FETCH}.
     */
    default String chunkBoundaryQuery(TableId table, List<String> keys, boolean from, long skip) {
        return chunkBoundarySelect(table, keys, from) + " OFFSET " + skip + " ROWS FETCH NEXT 1 ROWS ONLY";
    }

    /** {@code SELECT k1, k2 FROM table [WHERE (k1, k2) >= (?, ?)] ORDER BY k1, k2}, for {@link #chunkBoundaryQuery}. */
    default String chunkBoundarySelect(TableId table, List<String> keys, boolean from) {
        String columns = String.join(", ", keys.stream().map(this::quote).toList());
        String where = "";
        if (from) {
            where = keys.size() == 1
                    ? " WHERE " + quote(keys.get(0)) + " >= ?"
                    : " WHERE (" + columns + ") >= ("
                            + String.join(", ", java.util.Collections.nCopies(keys.size(), "?")) + ")";
        }
        return "SELECT " + columns + " FROM " + quote(table) + where + " ORDER BY " + columns;
    }

    /**
     * A sample of about {@code percent} of the non-NULL values of {@code column}, sorted by the
     * source, or {@code null} when the database cannot sample ({@code TABLESAMPLE}); then the cut
     * points are read by skipping along the column.
     */
    default @Nullable String sampleQuery(TableId table, String column, double percent) {
        return null;
    }

    /** The statement that counts the rows of {@code table} exactly, for {@code pre-count}. */
    default String countQuery(TableId table) {
        return "SELECT COUNT(*) FROM " + quote(table);
    }

    /**
     * The native partitions of {@code table}, the leaves of sub-partitions, in the database's order;
     * empty when it is not partitioned or the dialect knows no partitions (ANSI).
     */
    default List<JdbcPartition> partitions(Connection connection, TableId table) throws SQLException {
        return List.of();
    }

    /**
     * What a query reads {@code partition} of {@code table} from, as {@link #partitions} names it;
     * the table itself when {@code partition} is {@code null}.
     */
    default String from(TableId table, @Nullable String partition) {
        if (partition != null) {
            throw new UnsupportedOperationException(name() + " has no partitions");
        }
        return quote(table);
    }

    /** {@link #minMaxQuery} within {@code partition}. */
    default String minMaxQuery(TableId table, String column, @Nullable String partition) {
        String quoted = quote(column);
        return "SELECT MIN(" + quoted + "), MAX(" + quoted + ") FROM " + from(table, partition);
    }

    /** {@link #selectQuery} within {@code partition}. */
    default String selectQuery(
            TableId table, List<String> columns, @Nullable String predicate, @Nullable String partition) {
        String select = "SELECT "
                + String.join(", ", columns.stream().map(this::quote).toList()) + " FROM " + from(table, partition);
        return predicate == null ? select : select + " WHERE " + predicate;
    }

    /**
     * The driver property that sets the connection's character set from {@code charset}, or {@code
     * null} when the driver takes none (ANSI).
     */
    default @Nullable String charsetProperty() {
        return null;
    }

    /**
     * An expression of the bytes a text column stores, for {@code charset.reinterpret}; {@code null}
     * when the dialect cannot read them (ANSI).
     */
    default @Nullable String rawText(String quotedColumn) {
        return null;
    }

    /**
     * Whether a column may hold values of any size, read as streams through the engine's large
     * objects: ANSI CLOB, BLOB and the LONG types.
     */
    default boolean largeObject(JdbcColumn column) {
        return switch (column.sqlType()) {
            case java.sql.Types.CLOB,
                    java.sql.Types.NCLOB,
                    java.sql.Types.BLOB,
                    java.sql.Types.LONGVARCHAR,
                    java.sql.Types.LONGNVARCHAR,
                    java.sql.Types.LONGVARBINARY -> true;
            default -> false;
        };
    }

    /**
     * The character sets of the columns of {@code table} that the database keeps per column, by
     * column name; empty when it has none (ANSI).
     */
    default Map<String, String> columnCharsets(Connection connection, TableId table) throws SQLException {
        return Map.of();
    }

    /** {@code SELECT expressions FROM table [WHERE predicate]}, within {@code partition}; the expressions as they are. */
    default String selectExpressions(
            TableId table, List<String> expressions, @Nullable String predicate, @Nullable String partition) {
        String select = "SELECT " + String.join(", ", expressions) + " FROM " + from(table, partition);
        return predicate == null ? select : select + " WHERE " + predicate;
    }

    /** The column {@code delete-by-run} marks the rows of a run with. */
    String RUN_COLUMN = "_pf_run_id";

    /**
     * How the sink takes back what a failed run wrote ({@code rollback.strategy}): ANSI copies a
     * staging table into the target in one transaction or deletes the rows of the run; dialects that
     * rename tables atomically add {@code staging-swap}.
     */
    default java.util.Set<org.devlive.pipeforge.api.capability.SupportsRollback.Mode> rollbackModes() {
        return java.util.EnumSet.of(
                org.devlive.pipeforge.api.capability.SupportsRollback.Mode.STAGING_APPEND,
                org.devlive.pipeforge.api.capability.SupportsRollback.Mode.DELETE_BY_RUN);
    }

    /** Creates {@code staging}, empty, with the columns of {@code target}. ANSI: {@code CREATE TABLE AS} no rows. */
    default String createStaging(TableId staging, TableId target) {
        return "CREATE TABLE " + quote(staging) + " AS SELECT * FROM " + quote(target) + " WHERE 1 = 0";
    }

    /**
     * Puts {@code staging} in the place of {@code target}, which becomes {@code old}, in statements run
     * in one transaction; then {@code old} is dropped. ANSI cannot.
     */
    default List<String> swap(TableId target, TableId staging, TableId old) {
        throw new UnsupportedOperationException(name() + " does not swap tables");
    }

    /** Copies {@code columns} of every row of {@code staging} into {@code target}. */
    default String copyRows(TableId target, TableId staging, List<String> columns) {
        String names = String.join(", ", columns.stream().map(this::quote).toList());
        return "INSERT INTO " + quote(target) + " (" + names + ") SELECT " + names + " FROM " + quote(staging);
    }

    /** Adds the column of {@code delete-by-run} to {@code table}. */
    default String addRunColumn(TableId table) {
        return "ALTER TABLE " + quote(table) + " ADD " + quote(RUN_COLUMN) + " VARCHAR(64)";
    }

    /**
     * Deletes at most {@code limit} rows of a run, the run ID bound to {@code ?}; run again until it
     * deletes nothing. ANSI deletes them all at once.
     */
    default String deleteRun(TableId table, int limit) {
        return "DELETE FROM " + quote(table) + " WHERE " + quote(RUN_COLUMN) + " = ?";
    }

    /** Drops {@code table} when it exists. */
    default String dropTableIfExists(TableId table) {
        return "DROP TABLE IF EXISTS " + quote(table);
    }

    /** What an error means; ANSI looks at the SQLState. */
    JdbcErrorKind classify(SQLException error);
}
