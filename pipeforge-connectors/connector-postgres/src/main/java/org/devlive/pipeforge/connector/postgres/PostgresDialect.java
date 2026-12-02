/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.postgres;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import org.devlive.pipeforge.connector.jdbc.AbstractJdbcDialect;
import org.devlive.pipeforge.connector.jdbc.JdbcErrorKind;
import org.devlive.pipeforge.connector.jdbc.JdbcTypeConverter;
import org.devlive.pipeforge.connector.jdbc.JdbcTypeSettings;
import org.jspecify.annotations.Nullable;

/**
 * PostgreSQL 12 to 17 with the PostgreSQL JDBC driver 42.x.
 *
 * <ul>
 *   <li>names are quoted with double quotes; in {@code s.t}, {@code s} is a schema of the database
 *       the URL names, and {@code pg_catalog}, {@code pg_toast} and {@code information_schema}
 *       belong to the system;
 *   <li>types are mapped by {@link PostgresTypes} and its mapping table {@code
 *       META-INF/pipeforge/type-mapping.yaml};
 *   <li>results stream with the fetch size inside a transaction, which the driver needs to stream;
 *   <li>batches are rewritten into multi-row inserts, and text parameters are sent without a type
 *       so that the server casts them to the column's type ({@code jsonb}, {@code uuid}, enums);
 *       driver options that load classes or write files by name are not allowed;
 *   <li>errors are classified by SQLState, with PostgreSQL's own codes for missing databases,
 *       shutdowns, too many connections and lock timeouts.
 * </ul>
 */
public final class PostgresDialect extends AbstractJdbcDialect {

    private static final long serialVersionUID = 1L;

    @Override
    public String name() {
        return "postgres";
    }

    @Override
    public Set<String> systemSchemas() {
        return Set.of("INFORMATION_SCHEMA", "PG_CATALOG", "PG_TOAST");
    }

    @Override
    public Map<String, String> defaultProperties() {
        return Map.of(
                "reWriteBatchedInserts", "true",
                // text parameters take the column's type: jsonb, uuid, enums and the like
                "stringtype", "unspecified");
    }

    @Override
    public Map<String, String> controlledProperties() {
        String loads = "it makes the driver load a class by name on the worker";
        return Map.of(
                "socketFactory", loads,
                "socketFactoryArg", loads,
                "sslfactory", loads,
                "sslfactoryarg", loads,
                "sslhostnameverifier", loads,
                "sslpasswordcallback", loads,
                "authenticationPluginClassName", loads,
                "loggerFile", "it makes the driver write a file of the worker");
    }

    /** PostgreSQL's types: see {@link PostgresTypes}. */
    @Override
    public JdbcTypeConverter types(JdbcTypeSettings settings) {
        return new PostgresTypes(name(), settings);
    }

    /** The size of the table's main data in bytes, {@code pg_relation_size}. */
    @Override
    public java.util.OptionalLong tableSize(Connection connection, org.devlive.pipeforge.api.row.TableId table) {
        try (java.sql.PreparedStatement query = connection.prepareStatement("SELECT pg_relation_size(?::regclass)")) {
            query.setString(1, quote(table));
            try (java.sql.ResultSet rs = query.executeQuery()) {
                if (rs.next()) {
                    return java.util.OptionalLong.of(rs.getLong(1));
                }
            }
        } catch (SQLException e) {
            // no statistics: the table goes after those with a size
        }
        return java.util.OptionalLong.empty();
    }

    /**
     * {@code pg_class.reltuples}, which {@code ANALYZE} and autovacuum keep up to date; empty for a
     * table never analyzed (-1 since PostgreSQL 14).
     */
    /**
     * The leaf partitions of {@code pg_partition_tree} (PostgreSQL 12 and later), sub-partitions
     * included, with {@code reltuples}: named by their table, qualified as {@code "schema"."table"}
     * when it lives in another schema than the partitioned table. Empty for a table that is not
     * partitioned, and before PostgreSQL 12.
     */
    @Override
    public java.util.List<org.devlive.pipeforge.connector.jdbc.JdbcPartition> partitions(
            Connection connection, org.devlive.pipeforge.api.row.TableId table) throws SQLException {
        if (connection.getMetaData().getDatabaseMajorVersion() < 12) {
            return java.util.List.of();
        }
        java.util.List<org.devlive.pipeforge.connector.jdbc.JdbcPartition> partitions = new java.util.ArrayList<>();
        try (java.sql.PreparedStatement query = connection.prepareStatement(
                "SELECT n.nspname, c.relname, c.reltuples::bigint, c.relnamespace = p.relnamespace"
                        + " FROM pg_partition_tree(?::regclass) t JOIN pg_class c ON c.oid = t.relid"
                        + " JOIN pg_namespace n ON n.oid = c.relnamespace JOIN pg_class p ON p.oid = ?::regclass"
                        + " WHERE t.isleaf AND t.level > 0 ORDER BY n.nspname, c.relname")) {
            query.setString(1, quote(table));
            query.setString(2, quote(table));
            try (java.sql.ResultSet rs = query.executeQuery()) {
                while (rs.next()) {
                    String name =
                            rs.getBoolean(4) ? rs.getString(2) : quote(rs.getString(1)) + "." + quote(rs.getString(2));
                    long rows = rs.getLong(3);
                    partitions.add(new org.devlive.pipeforge.connector.jdbc.JdbcPartition(
                            name, rs.wasNull() || rows < 0 ? -1 : rows));
                }
            }
        }
        return partitions;
    }

    /**
     * A partition is a table of its own: in the schema of the partitioned table, or qualified when
     * {@link #partitions} named it so.
     */
    @Override
    public String from(org.devlive.pipeforge.api.row.TableId table, @Nullable String partition) {
        if (partition == null) {
            return quote(table);
        }
        if (partition.startsWith("\"")) {
            return partition;
        }
        return quote(new org.devlive.pipeforge.api.row.TableId(
                table.catalog(), table.database(), table.schema(), partition));
    }

    /** DDL is transactional: renaming both tables in one transaction swaps them; all three strategies. */
    @Override
    public java.util.Set<org.devlive.pipeforge.api.capability.SupportsRollback.Mode> rollbackModes() {
        return java.util.EnumSet.of(
                org.devlive.pipeforge.api.capability.SupportsRollback.Mode.STAGING_SWAP,
                org.devlive.pipeforge.api.capability.SupportsRollback.Mode.STAGING_APPEND,
                org.devlive.pipeforge.api.capability.SupportsRollback.Mode.DELETE_BY_RUN);
    }

    /** {@code LIKE ... INCLUDING ALL}: the columns, defaults, keys and indexes of the target. */
    @Override
    public String createStaging(
            org.devlive.pipeforge.api.row.TableId staging, org.devlive.pipeforge.api.row.TableId target) {
        return "CREATE TABLE " + quote(staging) + " (LIKE " + quote(target) + " INCLUDING ALL)";
    }

    @Override
    public java.util.List<String> swap(
            org.devlive.pipeforge.api.row.TableId target,
            org.devlive.pipeforge.api.row.TableId staging,
            org.devlive.pipeforge.api.row.TableId old) {
        return java.util.List.of(
                "ALTER TABLE " + quote(target) + " RENAME TO " + quote(old.table()),
                "ALTER TABLE " + quote(staging) + " RENAME TO " + quote(target.table()));
    }

    @Override
    public String deleteRun(org.devlive.pipeforge.api.row.TableId table, int limit) {
        return "DELETE FROM " + quote(table) + " WHERE ctid IN (SELECT ctid FROM " + quote(table) + " WHERE "
                + quote(RUN_COLUMN) + " = ? LIMIT " + limit + ")";
    }

    /** text, bytea, json, jsonb and xml: values of up to 1GB. */
    @Override
    public boolean largeObject(org.devlive.pipeforge.connector.jdbc.JdbcColumn column) {
        return switch (column.typeName().toLowerCase(java.util.Locale.ROOT)) {
            case "text", "bytea", "json", "jsonb", "xml" -> true;
            default -> super.largeObject(column);
        };
    }

    @Override
    public java.util.OptionalLong estimatedRows(Connection connection, org.devlive.pipeforge.api.row.TableId table) {
        try (java.sql.PreparedStatement query =
                connection.prepareStatement("SELECT reltuples::bigint FROM pg_class WHERE oid = ?::regclass")) {
            query.setString(1, quote(table));
            try (java.sql.ResultSet rs = query.executeQuery()) {
                if (rs.next()) {
                    long rows = rs.getLong(1);
                    return rs.wasNull() || rows < 0 ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(rows);
                }
            }
        } catch (SQLException e) {
            // no statistics: the progress goes by splits
        }
        return java.util.OptionalLong.empty();
    }

    /**
     * {@code TABLESAMPLE BERNOULLI}: rows at random from every page, so that the quantiles are not
     * those of a few pages of neighbouring keys, as {@code SYSTEM} gives; it scans the table once but
     * returns only the sample. {@code REPEATABLE} keeps the cut points the same on every planning of
     * the same data.
     */
    @Override
    public String sampleQuery(org.devlive.pipeforge.api.row.TableId table, String column, double percent) {
        String quoted = quote(column);
        return "SELECT " + quoted + " FROM " + quote(table) + " TABLESAMPLE BERNOULLI ("
                + java.math.BigDecimal.valueOf(percent).toPlainString() + ") REPEATABLE (17) WHERE " + quoted
                + " IS NOT NULL ORDER BY " + quoted;
    }

    private static final java.util.regex.Pattern PARAMETER = java.util.regex.Pattern.compile("[a-z][a-z0-9_.]*");
    private static final java.util.regex.Pattern PLAIN_VALUE = java.util.regex.Pattern.compile("[A-Za-z0-9_.]+");

    /**
     * {@code CREATE TABLE} with the columns and the primary key, {@code WITH (...)} for the storage
     * parameters of {@code create-table-options} and {@code TABLESPACE} for its {@code tablespace},
     * then one {@code COMMENT ON} for the table and for every column with a comment. Names keep
     * their case: they are quoted as the input has them.
     */
    @Override
    public java.util.List<String> createTable(org.devlive.pipeforge.connector.jdbc.JdbcTableDefinition table) {
        java.util.List<String> lines = new java.util.ArrayList<>();
        table.columns().forEach(c -> lines.add("  " + columnDefinition(c)));
        if (!table.primaryKey().isEmpty()) {
            lines.add("  " + primaryKey(table.primaryKey()));
        }
        String name = quote(table.table());
        StringBuilder create = new StringBuilder("CREATE TABLE ")
                .append(name)
                .append(" (\n")
                .append(String.join(",\n", lines))
                .append("\n)");
        Map<String, String> options = new java.util.TreeMap<>();
        table.options().forEach((key, value) -> options.put(key.strip().toLowerCase(java.util.Locale.ROOT), value));
        String tablespace = options.remove("tablespace");
        if (!options.isEmpty()) {
            java.util.List<String> parameters = new java.util.ArrayList<>();
            options.forEach((key, value) ->
                    parameters.add(key + " = " + (PLAIN_VALUE.matcher(value).matches() ? value : literal(value))));
            create.append(" WITH (").append(String.join(", ", parameters)).append(')');
        }
        if (tablespace != null) {
            create.append(" TABLESPACE ").append(quote(tablespace));
        }
        java.util.List<String> statements = new java.util.ArrayList<>();
        statements.add(create.toString());
        if (table.comment() != null && !table.comment().isEmpty()) {
            statements.add("COMMENT ON TABLE " + name + " IS " + literal(table.comment()));
        }
        for (var column : table.columns()) {
            if (column.comment() != null && !column.comment().isEmpty()) {
                statements.add(
                        "COMMENT ON COLUMN " + name + "." + quote(column.name()) + " IS " + literal(column.comment()));
            }
        }
        return java.util.List.copyOf(statements);
    }

    /** {@code tablespace} and storage parameters such as {@code fillfactor}, in lower case. */
    @Override
    public @Nullable String checkTableOptions(Map<String, String> options) {
        for (Map.Entry<String, String> option : options.entrySet()) {
            String key = option.getKey().strip().toLowerCase(java.util.Locale.ROOT);
            if (!PARAMETER.matcher(key).matches()) {
                return "'" + option.getKey() + "' is neither tablespace nor a storage parameter";
            }
            if (option.getValue() == null || option.getValue().isBlank()) {
                return "table option '" + option.getKey() + "' has no value";
            }
        }
        return null;
    }

    /** The driver streams a result only inside a transaction, with a fetch size. */
    @Override
    public void prepareStreaming(Connection connection, Statement statement, int fetchSize) throws SQLException {
        if (connection.getAutoCommit()) {
            connection.setAutoCommit(false);
        }
        statement.setFetchSize(fetchSize);
    }

    @Override
    public JdbcErrorKind classify(SQLException error) {
        for (SQLException current = error; current != null; current = current.getNextException()) {
            JdbcErrorKind kind = byState(current.getSQLState());
            if (kind != null) {
                return kind;
            }
        }
        return super.classify(error);
    }

    /** PostgreSQL's codes the SQLState classes do not say enough about. */
    private static @Nullable JdbcErrorKind byState(@Nullable String state) {
        if (state == null) {
            return null;
        }
        return switch (state) {
                // no such database, no such schema
            case "3D000", "3F000" -> JdbcErrorKind.NOT_FOUND;
                // shutting down, crashed, starting up, too many connections
            case "57P01", "57P02", "57P03", "53300" -> JdbcErrorKind.CONNECTION;
                // lock not available, statement or lock timeout
            case "55P03", "57014" -> JdbcErrorKind.TRANSIENT;
            default -> null;
        };
    }
}
