/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.mysql;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.connector.jdbc.AbstractJdbcDialect;
import org.devlive.pipeforge.connector.jdbc.JdbcErrorKind;
import org.devlive.pipeforge.connector.jdbc.JdbcTypeConverter;
import org.devlive.pipeforge.connector.jdbc.JdbcTypeSettings;
import org.jspecify.annotations.Nullable;

/**
 * MySQL 5.7, 8.0 and 8.4 with MySQL Connector/J 8.x.
 *
 * <ul>
 *   <li>names are quoted with backticks; in {@code db.t}, {@code db} is a database, which JDBC
 *       calls a catalog;
 *   <li>types are mapped by {@link MySqlTypes} and its mapping table {@code
 *       META-INF/pipeforge/type-mapping.yaml};
 *   <li>results stream row by row (a fetch size of {@code Integer.MIN_VALUE}), the way Connector/J
 *       streams;
 *   <li>batches are rewritten into multi-row inserts, text is UTF-8, {@code YEAR} a number and the
 *       session is in UTC, so that instants do not depend on the time zones of the server and the
 *       worker, unless the user says otherwise; loading local files and reconnecting on its own are not allowed;
 *   <li>errors are classified by MySQL's error codes where the SQLState says too little.
 * </ul>
 *
 * <p>The dialect of a source ({@link #forReading()}) also reads over the binary protocol, with
 * server-side prepared statements: the text protocol prints a {@code FLOAT} with six significant
 * digits, which loses most of its precision.
 */
public final class MySqlDialect extends AbstractJdbcDialect {

    private static final long serialVersionUID = 1L;

    private final boolean reading;

    /** The dialect of a sink and of the tools: client-side prepared statements, batches rewritten. */
    public MySqlDialect() {
        this(false);
    }

    private MySqlDialect(boolean reading) {
        this.reading = reading;
    }

    /** The dialect of a source, which reads over the binary protocol so that FLOAT keeps its value. */
    public static MySqlDialect forReading() {
        return new MySqlDialect(true);
    }

    @Override
    public String name() {
        return "mysql";
    }

    @Override
    public String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    /** MySQL reads a backslash in a string as an escape unless NO_BACKSLASH_ESCAPES is set: double it too. */
    @Override
    public String stringLiteral(String value) {
        return "'" + value.replace("\\", "\\\\").replace("'", "''") + "'";
    }

    @Override
    public String quote(TableId table) {
        String database = table.database() != null ? table.database() : table.schema();
        return database == null ? quote(table.table()) : quote(database) + "." + quote(table.table());
    }

    @Override
    public String[] catalogAndSchema(TableId table) {
        return new String[] {table.database() != null ? table.database() : table.schema(), null};
    }

    /** Metadata lists MySQL tables under their database, as the catalog. */
    @Override
    public TableId tableId(@Nullable String catalog, @Nullable String schema, String table) {
        return catalog != null ? TableId.of(catalog, table) : TableId.of(table);
    }

    @Override
    public Set<String> systemSchemas() {
        return Set.of("INFORMATION_SCHEMA", "MYSQL", "PERFORMANCE_SCHEMA", "SYS");
    }

    @Override
    public Map<String, String> defaultProperties() {
        if (reading) {
            Map<String, String> properties = new java.util.LinkedHashMap<>(writing());
            // values in binary: the text protocol prints FLOAT with six significant digits
            properties.put("useServerPrepStmts", "true");
            return Map.copyOf(properties);
        }
        return writing();
    }

    private static Map<String, String> writing() {
        return Map.of(
                "rewriteBatchedStatements", "true",
                "characterEncoding", "UTF-8",
                // YEAR as a number, not as a date of January 1st
                "yearIsDateType", "false",
                // TIMESTAMP values are instants whatever the time zones of the server and the worker
                "connectionTimeZone", "UTC",
                "forceConnectionTimeZoneToSession", "true");
    }

    @Override
    public Map<String, String> controlledProperties() {
        return Map.of(
                "allowLoadLocalInfile", "it lets the database server read files of the worker",
                "allowUrlInLocalInfile", "it lets the database server read files of the worker",
                "autoReconnect",
                        "a reconnect in the middle of a batch would lose its transaction; the writer reconnects itself");
    }

    /** The connection's charset: Connector/J's {@code characterEncoding}, a Java name. */
    @Override
    public String charsetProperty() {
        return "characterEncoding";
    }

    /** The stored bytes of a text column, without the conversion into the connection's charset. */
    @Override
    public String rawText(String quotedColumn) {
        return "CAST(" + quotedColumn + " AS BINARY)";
    }

    /** The TEXT and BLOB types and JSON, which hold values of up to 4GB. */
    @Override
    public boolean largeObject(org.devlive.pipeforge.connector.jdbc.JdbcColumn column) {
        return switch (column.typeName().toUpperCase(java.util.Locale.ROOT)) {
            case "TEXT", "MEDIUMTEXT", "LONGTEXT", "BLOB", "MEDIUMBLOB", "LONGBLOB", "JSON" -> true;
            default -> false;
        };
    }

    /** {@code CHARACTER_SET_NAME} of {@code information_schema.COLUMNS}. */
    @Override
    public Map<String, String> columnCharsets(Connection connection, TableId table) throws SQLException {
        String database = table.database() != null ? table.database() : table.schema();
        Map<String, String> charsets = new java.util.LinkedHashMap<>();
        try (java.sql.PreparedStatement query =
                connection.prepareStatement("SELECT COLUMN_NAME, CHARACTER_SET_NAME FROM information_schema.COLUMNS"
                        + " WHERE TABLE_SCHEMA = COALESCE(?, DATABASE()) AND TABLE_NAME = ?"
                        + " AND CHARACTER_SET_NAME IS NOT NULL")) {
            query.setString(1, database);
            query.setString(2, table.table());
            try (java.sql.ResultSet rs = query.executeQuery()) {
                while (rs.next()) {
                    charsets.put(rs.getString(1), rs.getString(2));
                }
            }
        }
        return charsets;
    }

    /** {@code RENAME TABLE} swaps tables atomically: all three strategies. */
    @Override
    public java.util.Set<org.devlive.pipeforge.api.capability.SupportsRollback.Mode> rollbackModes() {
        return java.util.EnumSet.of(
                org.devlive.pipeforge.api.capability.SupportsRollback.Mode.STAGING_SWAP,
                org.devlive.pipeforge.api.capability.SupportsRollback.Mode.STAGING_APPEND,
                org.devlive.pipeforge.api.capability.SupportsRollback.Mode.DELETE_BY_RUN);
    }

    /** {@code CREATE TABLE ... LIKE}: the columns, keys and indexes of the target. */
    @Override
    public String createStaging(TableId staging, TableId target) {
        return "CREATE TABLE " + quote(staging) + " LIKE " + quote(target);
    }

    /** One {@code RENAME TABLE}: no moment without the target. */
    @Override
    public java.util.List<String> swap(TableId target, TableId staging, TableId old) {
        return java.util.List.of(
                "RENAME TABLE " + quote(target) + " TO " + quote(old) + ", " + quote(staging) + " TO " + quote(target));
    }

    @Override
    public String deleteRun(TableId table, int limit) {
        return "DELETE FROM " + quote(table) + " WHERE " + quote(RUN_COLUMN) + " = ? LIMIT " + limit;
    }

    /** MySQL's types: see {@link MySqlTypes}. */
    @Override
    public JdbcTypeConverter types(JdbcTypeSettings settings) {
        return new MySqlTypes(name(), settings);
    }

    /** The size of the table's data in bytes, from {@code information_schema.TABLES}. */
    @Override
    public java.util.OptionalLong tableSize(Connection connection, TableId table) {
        String database = table.database() != null ? table.database() : table.schema();
        try (java.sql.PreparedStatement query = connection.prepareStatement(
                "SELECT DATA_LENGTH FROM information_schema.TABLES WHERE TABLE_SCHEMA = COALESCE(?, DATABASE())"
                        + " AND TABLE_NAME = ?")) {
            query.setString(1, database);
            query.setString(2, table.table());
            try (java.sql.ResultSet rs = query.executeQuery()) {
                if (rs.next()) {
                    long bytes = rs.getLong(1);
                    return rs.wasNull() ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(bytes);
                }
            }
        } catch (SQLException e) {
            // no statistics: the table goes after those with a size
        }
        return java.util.OptionalLong.empty();
    }

    /**
     * {@code TABLE_ROWS} of {@code information_schema.TABLES}: InnoDB's estimate, which {@code ANALYZE
     * TABLE} refreshes; empty for a view.
     */
    @Override
    public java.util.OptionalLong estimatedRows(Connection connection, TableId table) {
        String database = table.database() != null ? table.database() : table.schema();
        try (java.sql.PreparedStatement query = connection.prepareStatement(
                "SELECT TABLE_ROWS FROM information_schema.TABLES WHERE TABLE_SCHEMA = COALESCE(?, DATABASE())"
                        + " AND TABLE_NAME = ?")) {
            query.setString(1, database);
            query.setString(2, table.table());
            try (java.sql.ResultSet rs = query.executeQuery()) {
                if (rs.next()) {
                    long rows = rs.getLong(1);
                    return rs.wasNull() ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(rows);
                }
            }
        } catch (SQLException e) {
            // no statistics: the progress goes by splits
        }
        return java.util.OptionalLong.empty();
    }

    /**
     * The partitions of {@code information_schema.PARTITIONS}, or their sub-partitions when there are
     * any, in their order, with {@code TABLE_ROWS}; a table without partitions has one row with no
     * name there.
     */
    @Override
    public java.util.List<org.devlive.pipeforge.connector.jdbc.JdbcPartition> partitions(
            Connection connection, TableId table) throws SQLException {
        String database = table.database() != null ? table.database() : table.schema();
        java.util.List<org.devlive.pipeforge.connector.jdbc.JdbcPartition> partitions = new java.util.ArrayList<>();
        try (java.sql.PreparedStatement query = connection.prepareStatement(
                "SELECT PARTITION_NAME, SUBPARTITION_NAME, TABLE_ROWS FROM information_schema.PARTITIONS"
                        + " WHERE TABLE_SCHEMA = COALESCE(?, DATABASE()) AND TABLE_NAME = ?"
                        + " AND PARTITION_NAME IS NOT NULL"
                        + " ORDER BY PARTITION_ORDINAL_POSITION, SUBPARTITION_ORDINAL_POSITION")) {
            query.setString(1, database);
            query.setString(2, table.table());
            try (java.sql.ResultSet rs = query.executeQuery()) {
                while (rs.next()) {
                    String sub = rs.getString(2);
                    String name = sub != null ? sub : rs.getString(1);
                    long rows = rs.getLong(3);
                    partitions.add(
                            new org.devlive.pipeforge.connector.jdbc.JdbcPartition(name, rs.wasNull() ? -1 : rows));
                }
            }
        }
        return partitions;
    }

    /** {@code db.t PARTITION (p)}, which names a partition or a sub-partition alike. */
    @Override
    public String from(TableId table, @Nullable String partition) {
        return partition == null ? quote(table) : quote(table) + " PARTITION (" + quote(partition) + ")";
    }

    /** MySQL has no {@code OFFSET ... FETCH}: {@code LIMIT 1 OFFSET n}. */
    @Override
    public String nextCutQuery(TableId table, String column, boolean after, long skip) {
        String quoted = quote(column);
        return "SELECT " + quoted + " FROM " + quote(table) + " WHERE " + quoted + " IS NOT NULL"
                + (after ? " AND " + quoted + " > ?" : "") + " ORDER BY " + quoted + " LIMIT 1 OFFSET " + skip;
    }

    /** MySQL has no {@code OFFSET ... FETCH}: {@code LIMIT 1 OFFSET n}. */
    @Override
    public String chunkBoundaryQuery(TableId table, java.util.List<String> keys, boolean from, long skip) {
        return chunkBoundarySelect(table, keys, from) + " LIMIT 1 OFFSET " + skip;
    }

    /** The table options a created table has unless {@code create-table-options} says otherwise. */
    static final Map<String, String> TABLE_DEFAULTS = Map.of("ENGINE", "InnoDB", "DEFAULT CHARSET", "utf8mb4");

    private static final java.util.regex.Pattern OPTION_NAME = java.util.regex.Pattern.compile("[A-Za-z][A-Za-z_ ]*");
    private static final java.util.regex.Pattern PLAIN_VALUE = java.util.regex.Pattern.compile("[A-Za-z0-9_.]+");

    /** MySQL also escapes with backslashes, unless {@code NO_BACKSLASH_ESCAPES} is set. */
    @Override
    public String literal(String text) {
        return "'" + text.replace("\\", "\\\\").replace("'", "''") + "'";
    }

    /**
     * {@code name TYPE [NOT NULL] [COMMENT '...']}; a nullable {@code TIMESTAMP} is written {@code
     * NULL}, which MySQL 5.7 needs without {@code explicit_defaults_for_timestamp}.
     */
    @Override
    public String columnDefinition(org.devlive.pipeforge.connector.jdbc.JdbcTableDefinition.ColumnDefinition column) {
        StringBuilder definition =
                new StringBuilder(quote(column.name())).append(' ').append(column.type());
        if (!column.nullable()) {
            definition.append(" NOT NULL");
        } else if (column.type().toUpperCase(java.util.Locale.ROOT).startsWith("TIMESTAMP")) {
            definition.append(" NULL");
        }
        if (column.comment() != null && !column.comment().isEmpty()) {
            definition.append(" COMMENT ").append(literal(column.comment()));
        }
        return definition.toString();
    }

    /**
     * One {@code CREATE TABLE} with the columns and their comments, the primary key, {@code
     * ENGINE=InnoDB DEFAULT CHARSET=utf8mb4} unless {@code create-table-options} replaces them, the
     * other table options by name, and the table comment.
     */
    @Override
    public java.util.List<String> createTable(org.devlive.pipeforge.connector.jdbc.JdbcTableDefinition table) {
        java.util.List<String> lines = new java.util.ArrayList<>();
        table.columns().forEach(c -> lines.add("  " + columnDefinition(c)));
        if (!table.primaryKey().isEmpty()) {
            lines.add("  " + primaryKey(table.primaryKey()));
        }
        Map<String, String> options = new java.util.LinkedHashMap<>();
        options.put("ENGINE", TABLE_DEFAULTS.get("ENGINE"));
        options.put("DEFAULT CHARSET", TABLE_DEFAULTS.get("DEFAULT CHARSET"));
        new java.util.TreeMap<>(table.options()).forEach((key, value) -> options.put(optionName(key), value));
        StringBuilder statement = new StringBuilder("CREATE TABLE ")
                .append(quote(table.table()))
                .append(" (\n")
                .append(String.join(",\n", lines))
                .append("\n)");
        options.forEach((key, value) -> statement
                .append(' ')
                .append(key)
                .append('=')
                .append(PLAIN_VALUE.matcher(value).matches() ? value : literal(value)));
        if (table.comment() != null && !table.comment().isEmpty()) {
            statement.append(" COMMENT=").append(literal(table.comment()));
        }
        return java.util.List.of(statement.toString());
    }

    /** A table option as MySQL names it: upper case, words apart; {@code CHARSET} is the default one. */
    static String optionName(String key) {
        String name = key.strip().replace('_', ' ').replaceAll("\\s+", " ").toUpperCase(java.util.Locale.ROOT);
        return switch (name) {
            case "CHARSET", "CHARACTER SET", "DEFAULT CHARACTER SET" -> "DEFAULT CHARSET";
            case "COLLATE" -> "DEFAULT COLLATE";
            case "ROW FORMAT" -> "ROW_FORMAT";
            case "AUTO INCREMENT" -> "AUTO_INCREMENT";
            case "KEY BLOCK SIZE" -> "KEY_BLOCK_SIZE";
            default -> name;
        };
    }

    /** Names of table options, without {@code COMMENT}, which comes from the table's comment. */
    @Override
    public @Nullable String checkTableOptions(Map<String, String> options) {
        for (Map.Entry<String, String> option : options.entrySet()) {
            if (!OPTION_NAME.matcher(option.getKey()).matches()) {
                return "'" + option.getKey() + "' is not the name of a MySQL table option";
            }
            if (optionName(option.getKey()).equals("COMMENT")) {
                return "the comment of a created table is the comment of its input table";
            }
            if (option.getValue() == null || option.getValue().isBlank()) {
                return "table option '" + option.getKey() + "' has no value";
            }
        }
        return null;
    }

    /** Connector/J streams a result row by row only with this fetch size; otherwise it loads it all. */
    @Override
    public void prepareStreaming(Connection connection, Statement statement, int fetchSize) throws SQLException {
        statement.setFetchSize(Integer.MIN_VALUE);
    }

    @Override
    public JdbcErrorKind classify(SQLException error) {
        for (SQLException current = error; current != null; current = current.getNextException()) {
            JdbcErrorKind kind = byCode(current.getErrorCode());
            if (kind != null) {
                return kind;
            }
        }
        return super.classify(error);
    }

    /** MySQL's error codes, for the errors whose SQLState is the generic HY000. */
    private static @Nullable JdbcErrorKind byCode(int code) {
        return switch (code) {
                // lock wait timeout, deadlock, too many connections, gone away, lost connection
            case 1205, 1213 -> JdbcErrorKind.TRANSIENT;
            case 1040, 1053, 2002, 2003, 2006, 2013 -> JdbcErrorKind.CONNECTION;
                // access denied
            case 1044, 1045, 1698 -> JdbcErrorKind.AUTH;
                // unknown database, table, column
            case 1049, 1146, 1054 -> JdbcErrorKind.NOT_FOUND;
                // incorrect value, truncated datetime, out of range, too long, NULL, no default, duplicate, foreign key
            case 1366, 1292, 1264, 1406, 1048, 1364, 1062, 1451, 1452, 3819 -> JdbcErrorKind.DATA;
            default -> null;
        };
    }
}
