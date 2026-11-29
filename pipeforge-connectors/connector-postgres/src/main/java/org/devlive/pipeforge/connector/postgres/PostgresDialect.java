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
