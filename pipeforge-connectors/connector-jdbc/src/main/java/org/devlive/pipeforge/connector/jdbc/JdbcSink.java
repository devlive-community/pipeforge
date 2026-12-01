/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.io.Serializable;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.serialization.VersionedSerializer;
import org.devlive.pipeforge.api.sink.MultiTableOptions;
import org.devlive.pipeforge.api.sink.Sink;
import org.devlive.pipeforge.api.sink.SinkContext;
import org.devlive.pipeforge.api.sink.SinkWriter;
import org.devlive.pipeforge.api.sink.WriterContext;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorScope;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/**
 * Writes the rows of one or many tables into tables of the database, at least once, in batches.
 * Plugins create it with their dialect from the options of {@link JdbcOptions#sinkRule} and the
 * input tables of the node.
 *
 * <p>A plugin's sink writes many tables when it implements {@link
 * org.devlive.pipeforge.api.capability.SupportsMultiTable}, else one. With many tables, {@code
 * table} names each target after its input with {@code ${db}}, {@code
 * ${schema}} and {@code ${table}}, such as {@code ods.${table}}. Every table has its own insert
 * statement and batches, in a pool of table writers ({@link MultiTableOptions}) that share the
 * task's one connection; a sink of many tables keeps no progress table.
 */
public class JdbcSink implements Sink<Void, Void>, org.devlive.pipeforge.api.capability.DeclaresProgress {

    private static final long serialVersionUID = 1L;

    private final JdbcSinkConfig config;
    private final JdbcDialect dialect;
    /** The input tables in a form that serializes, as an engine may ship the sink. */
    private final ArrayList<Input> inputs;

    /** A table as names and type strings. */
    private record Input(String table, ArrayList<String> names, ArrayList<String> types) implements Serializable {
        private static final long serialVersionUID = 1L;

        static Input of(CatalogTable table) {
            ArrayList<String> names = new ArrayList<>();
            ArrayList<String> types = new ArrayList<>();
            for (Column column : table.columns()) {
                names.add(column.name());
                types.add(column.type().toString());
            }
            return new Input(table.id().toQualifiedName(), names, types);
        }

        CatalogTable catalogTable() {
            List<Column> columns = new ArrayList<>();
            for (int i = 0; i < names.size(); i++) {
                columns.add(Column.of(names.get(i), DataTypes.parse(types.get(i))));
            }
            return CatalogTable.of(TableId.parse(table), columns);
        }
    }

    public JdbcSink(JdbcSinkConfig config, JdbcDialect dialect, List<CatalogTable> inputs) {
        this.config = config;
        this.dialect = dialect;
        this.inputs = new ArrayList<>(inputs.stream().map(Input::of).toList());
    }

    /**
     * Checks the tables that come in, their targets, and that each target has each of the input's
     * columns; connects while planning.
     */
    @Override
    public void validate(List<CatalogTable> tables, SinkContext context) {
        checkTables(tables);
        TableId current = config.table();
        try (Connection connection =
                JdbcConnections.open(config.connection(), dialect, context.classLoader(), config.node())) {
            for (CatalogTable input : tables) {
                current = targetOf(input.id());
                checkTarget(connection, input);
            }
        } catch (SQLException e) {
            throw JdbcErrors.of(e, dialect, config.connection(), false, current, config.node(), false);
        }
    }

    /** Checks the target of {@code input}; the sink with save modes leaves out one it will create. */
    protected void checkTarget(Connection connection, CatalogTable input) throws SQLException {
        target(connection, input);
    }

    /**
     * Many tables need a sink that writes many, a {@code table} that names each target after its
     * input, each its own target, and no progress table.
     */
    void checkTables(List<CatalogTable> tables) {
        if (tables.size() <= 1) {
            return;
        }
        if (!(this instanceof org.devlive.pipeforge.api.capability.SupportsMultiTable)) {
            throw PipeForgeException.of(ErrorCode.TOPOLOGY_UNSUPPORTED)
                    .param("node", config.node())
                    .param(
                            "reason",
                            "the sink writes one table, but " + tables.size()
                                    + " come in; give each table a sink of its own")
                    .scope(ErrorScope.node(config.node()))
                    .build();
        }
        if (!config.namesTablesAfterInputs()) {
            throw PipeForgeException.of(ErrorCode.TOPOLOGY_UNSUPPORTED)
                    .param("node", config.node())
                    .param(
                            "reason",
                            tables.size() + " tables come in, but table '"
                                    + config.table().toQualifiedName()
                                    + "' names one target; name each after its input with ${table}, such as"
                                    + " ods.${table}")
                    .scope(ErrorScope.node(config.node()))
                    .build();
        }
        java.util.Map<TableId, TableId> seen = new java.util.HashMap<>();
        for (CatalogTable input : tables) {
            TableId target = targetOf(input.id());
            TableId other = seen.putIfAbsent(target, input.id());
            if (other != null) {
                throw PipeForgeException.of(ErrorCode.TOPOLOGY_UNSUPPORTED)
                        .param("node", config.node())
                        .param(
                                "reason",
                                "tables " + other.toQualifiedName() + " and "
                                        + input.id().toQualifiedName() + " would both be written into "
                                        + target.toQualifiedName())
                        .scope(ErrorScope.node(config.node()))
                        .build();
            }
        }
        if (config.progressTable() == JdbcProgressMode.ON) {
            throw PipeForgeException.of(ErrorCode.OPTION_INVALID)
                    .param("option", JdbcOptions.PROGRESS_TABLE.key())
                    .param("node", config.node())
                    .param("value", "on")
                    .param("reason", "a sink of many tables keeps no progress table")
                    .scope(ErrorScope.node(config.node()))
                    .build();
        }
    }

    /**
     * The table the rows of {@code input} go into.
     *
     * @throws PipeForgeException {@code PF-CONF-0003} when {@code table} names a part the input's
     *     name does not have
     */
    public TableId targetOf(TableId input) {
        try {
            return config.target(input);
        } catch (IllegalArgumentException e) {
            throw PipeForgeException.of(ErrorCode.OPTION_INVALID)
                    .param("option", JdbcOptions.TABLE.key())
                    .param("node", config.node())
                    .param("value", config.table().toQualifiedName())
                    .param("reason", e.getMessage())
                    .scope(ErrorScope.node(config.node()))
                    .build();
        }
    }

    /**
     * The insert into the target: the target's names of the input columns, in input order.
     *
     * @throws PipeForgeException {@code PF-META-0001} without the table, {@code PF-META-0002} for an
     *     input column the target lacks
     */
    Target target(Connection connection, CatalogTable input) throws SQLException {
        TableId table = targetOf(input.id());
        JdbcSchemas.Described target = JdbcSchemas.describe(
                connection, dialect, table, config.connection().target());
        List<String> columns = new ArrayList<>();
        List<JdbcColumn> natives = new ArrayList<>();
        List<@Nullable String> charsets = new ArrayList<>();
        java.util.Map<String, String> declared = dialect.columnCharsets(connection, target.physical());
        for (Column column : input.columns()) {
            Column match = target.table().columns().stream()
                    .filter(c -> c.name().equals(column.name()))
                    .findFirst()
                    .or(() -> target.table().columns().stream()
                            .filter(c -> c.name().equalsIgnoreCase(column.name()))
                            .findFirst())
                    .orElseThrow(() -> PipeForgeException.of(ErrorCode.COLUMN_NOT_FOUND)
                            .param("table", table.toQualifiedName())
                            .param("column", column.name())
                            .scope(ErrorScope.node(config.node()))
                            .build());
            columns.add(match.name());
            natives.add(target.nativeOf(match.name()));
            charsets.add(declared.get(match.name()));
        }
        return new Target(dialect.insertStatement(target.physical(), columns), input, natives, charsets);
    }

    /**
     * The insert statement, the table whose rows it binds and the target's native column of each
     * of its columns.
     */
    /**
     * @param charsets the character set of each target column as the database names it, or {@code
     *     null} where the database keeps none per column
     */
    record Target(String insert, CatalogTable input, List<JdbcColumn> natives, List<@Nullable String> charsets) {}

    @Override
    public SinkWriter<Void, Void> createWriter(WriterContext context, List<Void> restored) {
        List<CatalogTable> tables = inputs.stream().map(Input::catalogTable).toList();
        return tables.size() == 1
                ? new JdbcBatchWriter(this, context, tables.get(0))
                : new JdbcTablesWriter(this, context, tables);
    }

    /** The writers keep a progress table as {@code resume.progress-table} says; never for many tables. */
    @Override
    public Mode progressMode() {
        if (inputs.size() > 1) {
            return Mode.NEVER;
        }
        return switch (config.progressTable()) {
            case ON -> Mode.ALWAYS;
            case AUTO -> Mode.IF_POSSIBLE;
            case OFF -> Mode.NEVER;
        };
    }

    JdbcSinkConfig config() {
        return config;
    }

    JdbcDialect dialect() {
        return dialect;
    }

    @Override
    public VersionedSerializer<Void> committableSerializer() {
        return Nothing.INSTANCE;
    }

    @Override
    public VersionedSerializer<Void> writerStateSerializer() {
        return Nothing.INSTANCE;
    }

    /** The JDBC sink has no committables and no writer state. */
    static final class Nothing implements VersionedSerializer<Void> {
        static final Nothing INSTANCE = new Nothing();

        @Override
        public int version() {
            return 1;
        }

        @Override
        public byte[] serialize(@Nullable Void value) {
            return new byte[0];
        }

        @Override
        public @Nullable Void deserialize(int version, byte[] bytes) {
            return null;
        }
    }
}
