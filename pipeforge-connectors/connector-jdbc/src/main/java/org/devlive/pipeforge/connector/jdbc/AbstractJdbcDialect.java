/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.List;
import java.util.stream.Collectors;
import org.devlive.pipeforge.api.row.TableId;
import org.jspecify.annotations.Nullable;

/**
 * The ANSI SQL behavior of a dialect: double-quoted identifiers, {@code db.t} as schema and table,
 * the standard JDBC types ({@link JdbcTypeConverter}) and the SQLState classes of errors. Dialects override what their
 * database does differently.
 */
public abstract class AbstractJdbcDialect implements JdbcDialect {

    @Override
    public String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    @Override
    public String quote(TableId table) {
        StringBuilder name = new StringBuilder();
        for (String part : new String[] {table.catalog(), table.database(), table.schema()}) {
            if (part != null) {
                name.append(quote(part)).append('.');
            }
        }
        return name.append(quote(table.table())).toString();
    }

    @Override
    public String[] catalogAndSchema(TableId table) {
        String schema = table.schema() != null ? table.schema() : table.database();
        String catalog = table.schema() != null ? table.database() : table.catalog();
        return new String[] {catalog, schema};
    }

    /** The ANSI types; dialects with types of their own return a subclass. */
    @Override
    public JdbcTypeConverter types(JdbcTypeSettings settings) {
        return new JdbcTypeConverter(name(), settings);
    }

    @Override
    public String minMaxQuery(TableId table, String column) {
        String quoted = quote(column);
        return "SELECT MIN(" + quoted + "), MAX(" + quoted + ") FROM " + quote(table);
    }

    @Override
    public String selectQuery(TableId table, List<String> columns, @Nullable String predicate) {
        String select = "SELECT " + columns.stream().map(this::quote).collect(Collectors.joining(", ")) + " FROM "
                + quote(table);
        return predicate == null ? select : select + " WHERE " + predicate;
    }

    @Override
    public String insertStatement(TableId table, List<String> columns) {
        return "INSERT INTO " + quote(table) + " ("
                + columns.stream().map(this::quote).collect(Collectors.joining(", ")) + ") VALUES ("
                + columns.stream().map(c -> "?").collect(Collectors.joining(", ")) + ")";
    }

    @Override
    public JdbcErrorKind classify(SQLException error) {
        for (SQLException current = error; current != null; current = current.getNextException()) {
            JdbcErrorKind kind = classifyOne(current);
            if (kind != JdbcErrorKind.OTHER) {
                return kind;
            }
        }
        return JdbcErrorKind.OTHER;
    }

    private JdbcErrorKind classifyOne(SQLException error) {
        if (error instanceof SQLTimeoutException) {
            return JdbcErrorKind.TRANSIENT;
        }
        if (error instanceof SQLTransientConnectionException) {
            return JdbcErrorKind.CONNECTION;
        }
        String state = error.getSQLState();
        if (state == null || state.length() < 2) {
            return JdbcErrorKind.OTHER;
        }
        if (state.equals("40001") || state.equals("40P01") || state.startsWith("HYT")) {
            // serialization failure, deadlock, timeout
            return JdbcErrorKind.TRANSIENT;
        }
        if (state.equals("42S02") || state.equals("42P01") || state.equals("42S22") || state.equals("42703")) {
            return JdbcErrorKind.NOT_FOUND;
        }
        return switch (state.substring(0, 2)) {
            case "08" -> JdbcErrorKind.CONNECTION;
            case "28" -> JdbcErrorKind.AUTH;
            case "22", "23" -> JdbcErrorKind.DATA;
            default -> JdbcErrorKind.OTHER;
        };
    }
}
