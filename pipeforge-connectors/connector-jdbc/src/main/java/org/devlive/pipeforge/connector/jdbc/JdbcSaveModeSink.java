/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.devlive.pipeforge.api.capability.SupportsSaveMode;
import org.devlive.pipeforge.api.sink.SinkContext;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorScope;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/**
 * A JDBC sink that prepares its target table with save modes (parallel batch design, section 7):
 * it creates a missing table from the input schema, with the column types of the dialect's
 * {@link JdbcTypeConverter} after the type hints, the primary key, NOT NULL and the comments the
 * dialect can write; drops and creates it for {@code RECREATE}; and empties it for {@code
 * TRUNCATE}. Plugins whose dialect can create tables create this sink and add {@link
 * JdbcOptions#SAVE_MODES} to their option rule.
 */
public class JdbcSaveModeSink extends JdbcSink implements SupportsSaveMode {

    private static final long serialVersionUID = 1L;

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{(table|columns|primaryKey|comment)}");

    public JdbcSaveModeSink(JdbcSinkConfig config, JdbcDialect dialect, List<CatalogTable> inputs) {
        super(config, dialect, inputs);
    }

    /**
     * Checks the input against the target as the plain sink does, unless the save mode replaces the
     * table: a missing table that will be created, or one that will be created anew, is not checked.
     */
    @Override
    public void validate(List<CatalogTable> tables, SinkContext context) {
        String reason = dialect().checkTableOptions(config().tableOptions());
        if (reason != null) {
            throw invalid(
                    JdbcOptions.CREATE_TABLE_OPTIONS.key(),
                    config().tableOptions().toString(),
                    reason);
        }
        String template = config().ddlTemplate();
        if (template != null && !template.contains("${columns}")) {
            throw invalid(JdbcOptions.DDL_TEMPLATE.key(), template, "it has no ${columns}");
        }
        if (config().saveMode() == SchemaSaveMode.RECREATE) {
            return;
        }
        try {
            super.validate(tables, context);
        } catch (PipeForgeException e) {
            if (!e.code().equals(ErrorCode.TABLE_NOT_FOUND) || config().saveMode() == SchemaSaveMode.IGNORE) {
                throw e;
            }
        }
    }

    @Override
    public List<Plan> planSaveMode(
            SchemaSaveMode schemaSaveMode, DataSaveMode dataSaveMode, List<CatalogTable> inputs, SinkContext context) {
        CatalogTable input = inputs.get(0);
        JdbcSinkConfig config = config();
        try (Connection connection =
                JdbcConnections.open(config.connection(), dialect(), context.classLoader(), config.node())) {
            boolean exists = exists(connection);
            List<String> warnings = new ArrayList<>();
            List<Statement> statements = new ArrayList<>();
            switch (schemaSaveMode) {
                case CREATE_IF_NOT_EXISTS -> {
                    if (!exists) {
                        create(input, warnings).forEach(s -> statements.add(new Statement(Action.CREATE, s)));
                    }
                }
                case RECREATE -> {
                    if (exists) {
                        statements.add(new Statement(Action.DROP, dialect().dropTable(config.table())));
                    }
                    create(input, warnings).forEach(s -> statements.add(new Statement(Action.CREATE, s)));
                }
                case ERROR_IF_EXISTS -> {
                    if (exists) {
                        throw refused(ErrorCode.TABLE_EXISTS);
                    }
                    create(input, warnings).forEach(s -> statements.add(new Statement(Action.CREATE, s)));
                }
                case IGNORE -> {
                    if (!exists) {
                        throw refused(ErrorCode.TABLE_NOT_FOUND);
                    }
                }
            }
            boolean kept = exists && schemaSaveMode != SchemaSaveMode.RECREATE;
            if (kept && dataSaveMode == DataSaveMode.TRUNCATE) {
                statements.add(new Statement(Action.TRUNCATE, dialect().truncateTable(config.table())));
            }
            if (kept && dataSaveMode == DataSaveMode.ERROR_IF_NOT_EMPTY && hasRows(connection)) {
                throw refused(ErrorCode.TABLE_NOT_EMPTY);
            }
            boolean creates = statements.stream().anyMatch(st -> st.action() == Action.CREATE);
            List<ColumnMapping> columns = creates ? created(input) : exists ? existing(connection, input) : List.of();
            return List.of(new Plan(config.table(), exists, statements, warnings, columns));
        } catch (SQLException e) {
            throw JdbcErrors.of(e, dialect(), config.connection(), false, config.table(), config.node(), false);
        }
    }

    /**
     * Runs the statements of the plans in order; a table to create that exists by now is left as it
     * is, so that a run whose master planned before another created the table goes on.
     */
    @Override
    public void applySaveMode(List<Plan> plans, SinkContext context) {
        JdbcSinkConfig config = config();
        try (Connection connection =
                JdbcConnections.open(config.connection(), dialect(), context.classLoader(), config.node())) {
            for (Plan plan : plans) {
                boolean created = false;
                for (Statement statement : plan.statements()) {
                    if (statement.action() == Action.CREATE && !created && exists(connection)) {
                        // created by someone else since planning; a later CREATE of the same plan is
                        // part of the same table, such as a comment
                        break;
                    }
                    created |= statement.action() == Action.CREATE;
                    run(connection, statement.text());
                }
            }
        } catch (SQLException e) {
            throw JdbcErrors.of(e, dialect(), config.connection(), true, config.table(), config.node(), false);
        }
    }

    private void run(Connection connection, String statement) {
        try (java.sql.Statement sql = connection.createStatement()) {
            sql.execute(statement);
            if (!connection.getAutoCommit()) {
                connection.commit();
            }
        } catch (SQLException e) {
            throw PipeForgeException.of(ErrorCode.DDL_FAILED)
                    .param("table", config().table().toQualifiedName())
                    .param("statement", statement)
                    .param("reason", JdbcErrors.reason(e))
                    .scope(ErrorScope.node(config().node()))
                    .cause(e)
                    .build();
        }
    }

    /** The statements that create the target from {@code input}: the template's, or the dialect's. */
    protected List<String> create(CatalogTable input, List<String> warnings) {
        JdbcTableDefinition definition = definition(input, warnings);
        String template = config().ddlTemplate();
        if (template == null) {
            return dialect().createTable(definition);
        }
        Matcher matcher = VARIABLE.matcher(template);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String value =
                    switch (matcher.group(1)) {
                        case "table" -> dialect().quote(definition.table());
                        case "columns" -> String.join(
                                ",\n  ",
                                definition.columns().stream()
                                        .map(dialect()::columnDefinition)
                                        .toList());
                        case "primaryKey" -> definition.primaryKey().isEmpty()
                                ? ""
                                : dialect().primaryKey(definition.primaryKey());
                        default -> dialect().literal(definition.comment() == null ? "" : definition.comment());
                    };
            matcher.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(out);
        return List.of(out.toString());
    }

    /**
     * The table to create: the input's columns with their native types, its key and comments.
     * Dialect plugins may override it to warn about columns their database cannot create as they are.
     */
    protected JdbcTableDefinition definition(CatalogTable input, List<String> warnings) {
        JdbcTypeConverter types = dialect().types(config().types());
        List<JdbcTableDefinition.ColumnDefinition> columns = new ArrayList<>();
        for (Column column : input.columns()) {
            boolean key = input.primaryKey().contains(column.name());
            JdbcColumn type =
                    types.toNative(config().table(), column, config().types().hints(), warnings);
            columns.add(new JdbcTableDefinition.ColumnDefinition(
                    column.name(), types.ddl(type), column.type().isNullable() && !key, column.comment()));
        }
        return new JdbcTableDefinition(
                config().table(), columns, input.primaryKey(), input.comment(), config().tableOptions());
    }

    /** How the columns of {@code input} go into a table the sink creates. */
    private List<ColumnMapping> created(CatalogTable input) {
        JdbcTypeConverter types = dialect().types(config().types());
        List<ColumnMapping> columns = new ArrayList<>();
        for (Column column : input.columns()) {
            JdbcTypeConverter.Mapped mapped =
                    types.map(config().table(), column, config().types().hints(), new ArrayList<>());
            columns.add(new ColumnMapping(column.name(), column.name(), types.ddl(mapped.column()), mapped.rule()));
        }
        return columns;
    }

    /** How the columns of {@code input} go into the table that exists: the columns they match. */
    private List<ColumnMapping> existing(Connection connection, CatalogTable input) throws SQLException {
        JdbcSchemas.Described target = JdbcSchemas.describe(
                connection, dialect(), config().table(), config().connection().target());
        JdbcTypeConverter types = dialect().types(config().types());
        List<ColumnMapping> columns = new ArrayList<>();
        for (Column column : input.columns()) {
            target.natives().stream()
                    .filter(c -> c.name().equals(column.name()))
                    .findFirst()
                    .or(() -> target.natives().stream()
                            .filter(c -> c.name().equalsIgnoreCase(column.name()))
                            .findFirst())
                    .ifPresent(match -> columns.add(
                            new ColumnMapping(column.name(), match.name(), types.ddl(match), "existing table")));
        }
        return columns;
    }

    private boolean exists(Connection connection) throws SQLException {
        try {
            JdbcSchemas.describe(
                    connection,
                    dialect(),
                    config().table(),
                    config().connection().target());
            return true;
        } catch (PipeForgeException e) {
            if (e.code().equals(ErrorCode.TABLE_NOT_FOUND)) {
                return false;
            }
            throw e;
        }
    }

    private boolean hasRows(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(dialect().anyRowQuery(config().table()))) {
            statement.setMaxRows(1);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private PipeForgeException refused(ErrorCode code) {
        return PipeForgeException.of(code)
                .param("table", config().table().toQualifiedName())
                .param("target", config().connection().target())
                .scope(ErrorScope.node(config().node()))
                .build();
    }

    private PipeForgeException invalid(String option, @Nullable String value, String reason) {
        return PipeForgeException.of(ErrorCode.OPTION_INVALID)
                .param("option", option)
                .param("node", config().node())
                .param("value", String.valueOf(value))
                .param("reason", reason)
                .scope(ErrorScope.node(config().node()))
                .build();
    }
}
