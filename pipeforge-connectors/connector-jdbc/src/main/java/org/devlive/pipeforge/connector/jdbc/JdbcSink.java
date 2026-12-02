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
import java.util.Map;
import org.devlive.pipeforge.api.capability.SupportsRollback;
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
public class JdbcSink
        implements Sink<Void, Void>,
                org.devlive.pipeforge.api.capability.DeclaresProgress,
                org.devlive.pipeforge.api.capability.SupportsRollback {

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
        return target(connection, input, null, null);
    }

    /**
     * The insert of a run that rolls back with {@code mode}: into the run's staging table with
     * {@code staging-swap} and {@code staging-append}, with the run's ID in {@link
     * JdbcDialect#RUN_COLUMN} with {@code delete-by-run}; into the target otherwise.
     */
    Target target(
            Connection connection, CatalogTable input, SupportsRollback.@Nullable Mode mode, @Nullable String runId)
            throws SQLException {
        TableId table = targetOf(input.id());
        if (runId != null
                && (mode == SupportsRollback.Mode.STAGING_SWAP || mode == SupportsRollback.Mode.STAGING_APPEND)) {
            table = staging(
                    JdbcSchemas.describe(
                                    connection,
                                    dialect,
                                    table,
                                    config.connection().target())
                            .physical(),
                    runId);
        }
        boolean marked = runId != null && mode == SupportsRollback.Mode.DELETE_BY_RUN;
        TableId written = table;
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
                            .param("table", written.toQualifiedName())
                            .param("column", column.name())
                            .scope(ErrorScope.node(config.node()))
                            .build());
            columns.add(match.name());
            natives.add(target.nativeOf(match.name()));
            charsets.add(declared.get(match.name()));
        }
        if (marked) {
            columns.add(JdbcDialect.RUN_COLUMN);
        }
        return new Target(
                dialect.insertStatement(target.physical(), columns), input, natives, charsets, marked ? runId : null);
    }

    // ------------------------------------------------------------------ rollback

    /** The staging table of run {@code runId} next to {@code target}: {@code <table>__pf_<12 hex of the run>}. */
    static TableId staging(TableId target, String runId) {
        String key = runId.replace("-", "").toLowerCase(java.util.Locale.ROOT);
        key = key.substring(0, Math.min(12, key.length()));
        return new TableId(target.catalog(), target.database(), target.schema(), target.table() + "__pf_" + key);
    }

    /** {@code target} renamed out of the way while staging takes its place. */
    static TableId replaced(TableId target, String runId) {
        TableId staging = staging(target, runId);
        return new TableId(target.catalog(), target.database(), target.schema(), staging.table() + "_old");
    }

    /** The input tables, as the sink was created with them. */
    protected List<CatalogTable> inputTables() {
        return inputs.stream().map(Input::catalogTable).toList();
    }

    /**
     * The table that records the runs on the tables next to {@code target}: a run that prepared and
     * did not finish yet ({@value #PENDING}), and a table a run created ({@value #CREATED}).
     */
    static TableId registry(TableId target) {
        return new TableId(target.catalog(), target.database(), target.schema(), "_pf_runs");
    }

    /** A run that prepared a target and was neither finalized nor rolled back. */
    static final String PENDING = "pending";

    /** A target a run created. */
    static final String CREATED = "created";

    /**
     * Records that run {@code runId} created {@code target}, so that a rollback drops it again when
     * nothing else was written into it.
     */
    protected void markCreated(Connection connection, TableId target, String runId) throws SQLException {
        record(connection, target, runId, CREATED);
    }

    /** Records {@code kind} of run {@code runId} on {@code target}, once. */
    private void record(Connection connection, TableId target, String runId, String kind) throws SQLException {
        TableId registry = registry(target);
        if (!exists(connection, registry)) {
            run(
                    connection,
                    "CREATE TABLE " + dialect.quote(registry) + " (" + dialect.quote("table_name")
                            + " VARCHAR(512) NOT NULL, " + dialect.quote("run_id") + " VARCHAR(64) NOT NULL, "
                            + dialect.quote("kind") + " VARCHAR(16) NOT NULL)");
        } else if (recorded(connection, target, runId, kind, false)) {
            return;
        }
        try (java.sql.PreparedStatement insert = connection.prepareStatement("INSERT INTO " + dialect.quote(registry)
                + " (" + dialect.quote("table_name") + ", " + dialect.quote("run_id") + ", " + dialect.quote("kind")
                + ") VALUES (?, ?, ?)")) {
            insert.setString(1, target.toQualifiedName());
            insert.setString(2, runId);
            insert.setString(3, kind);
            insert.executeUpdate();
        }
        if (!connection.getAutoCommit()) {
            connection.commit();
        }
    }

    /** Whether {@code kind} of run {@code runId} is recorded on {@code target}; forgets it when {@code forget}. */
    private boolean recorded(Connection connection, TableId target, String runId, String kind, boolean forget)
            throws SQLException {
        TableId registry = registry(target);
        if (!exists(connection, registry)) {
            return false;
        }
        String where = " WHERE " + dialect.quote("table_name") + " = ? AND " + dialect.quote("run_id") + " = ? AND "
                + dialect.quote("kind") + " = ?";
        try (java.sql.PreparedStatement statement = connection.prepareStatement(
                forget
                        ? "DELETE FROM " + dialect.quote(registry) + where
                        : "SELECT COUNT(*) FROM " + dialect.quote(registry) + where)) {
            statement.setString(1, target.toQualifiedName());
            statement.setString(2, runId);
            statement.setString(3, kind);
            if (forget) {
                return statement.executeUpdate() > 0;
            }
            try (java.sql.ResultSet rs = statement.executeQuery()) {
                return rs.next() && rs.getLong(1) > 0;
            }
        }
    }

    /** The query of the runs and kinds a registry holds for one table. */
    private String runsQuery(TableId registry) {
        return "SELECT " + dialect.quote("run_id") + ", " + dialect.quote("kind") + " FROM " + dialect.quote(registry)
                + " WHERE " + dialect.quote("table_name") + " = ?";
    }

    /** The runs recorded on {@code target}, with the kinds of each. */
    private Map<String, java.util.Set<String>> recorded(Connection connection, TableId target) throws SQLException {
        Map<String, java.util.Set<String>> runs = new java.util.TreeMap<>();
        TableId registry = registry(target);
        if (!exists(connection, registry)) {
            return runs;
        }
        try (java.sql.PreparedStatement statement = connection.prepareStatement(runsQuery(registry))) {
            statement.setString(1, target.toQualifiedName());
            try (java.sql.ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    runs.computeIfAbsent(rs.getString(1), id -> new java.util.TreeSet<>())
                            .add(rs.getString(2));
                }
            }
        }
        return runs;
    }

    /** Drops {@code target} when run {@code runId} created it and it holds no row now; forgets it either way. */
    private void dropIfCreated(Connection connection, TableId target, String runId) throws SQLException {
        if (!exists(connection, target) || !recorded(connection, target, runId, CREATED, false)) {
            return;
        }
        boolean empty;
        try (java.sql.PreparedStatement any = connection.prepareStatement(dialect.anyRowQuery(target))) {
            any.setMaxRows(1);
            try (java.sql.ResultSet rows = any.executeQuery()) {
                empty = !rows.next();
            }
        }
        if (empty) {
            run(connection, dialect.dropTableIfExists(target));
        } else {
            org.slf4j.LoggerFactory.getLogger(JdbcSink.class)
                    .warn(
                            "{}: run {} created {}, but other rows were written into it; it is kept",
                            config.node(),
                            runId,
                            target.toQualifiedName());
        }
        recorded(connection, target, runId, CREATED, true);
    }

    @Override
    public java.util.Set<SupportsRollback.Mode> supportedRollbackModes() {
        return dialect.rollbackModes();
    }

    @FunctionalInterface
    private interface TargetAction {
        void run(Connection connection, CatalogTable input, TableId physical) throws SQLException;
    }

    /** Runs {@code action} on each target, on a connection that commits every statement. */
    private void eachTarget(String operation, TargetAction action) throws SQLException {
        try (Connection connection =
                JdbcConnections.open(config.connection(), dialect, getClass().getClassLoader(), config.node())) {
            connection.setAutoCommit(true);
            for (Input input : inputs) {
                CatalogTable table = input.catalogTable();
                TableId target = targetOf(table.id());
                TableId physical = exists(connection, target)
                        ? JdbcSchemas.describe(
                                        connection,
                                        dialect,
                                        target,
                                        config.connection().target())
                                .physical()
                        : target;
                action.run(connection, table, physical);
            }
        }
    }

    private boolean exists(Connection connection, TableId table) throws SQLException {
        try {
            JdbcSchemas.describe(connection, dialect, table, config.connection().target());
            return true;
        } catch (PipeForgeException e) {
            if (e.code().equals(ErrorCode.TABLE_NOT_FOUND)) {
                return false;
            }
            throw e;
        }
    }

    private static void run(Connection connection, String sql) throws SQLException {
        try (java.sql.Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /**
     * Gets the targets ready for run {@code runId}: an empty staging table like each target, or the
     * run column; both only once, so that a run going on from a checkpoint keeps what it staged.
     */
    @Override
    public void prepare(SupportsRollback.Mode mode, String runId) throws SQLException {
        eachTarget("prepare", (connection, input, physical) -> {
            if (mode == SupportsRollback.Mode.DELETE_BY_RUN) {
                boolean marked = JdbcSchemas.describe(
                                connection,
                                dialect,
                                physical,
                                config.connection().target())
                        .table()
                        .columns()
                        .stream()
                        .anyMatch(c -> c.name().equalsIgnoreCase(JdbcDialect.RUN_COLUMN));
                if (!marked) {
                    run(connection, dialect.addRunColumn(physical));
                }
            } else {
                TableId staging = staging(physical, runId);
                if (!exists(connection, staging)) {
                    run(connection, dialect.createStaging(staging, physical));
                }
            }
            record(connection, physical, runId, PENDING);
        });
    }

    /**
     * Makes what run {@code runId} wrote the targets': swaps each staging table in, or copies it
     * into the target in one transaction; nothing more for {@code delete-by-run}. A target without
     * its staging table was finalized already. A table the run created is the target's from now on,
     * and the run is forgotten.
     */
    @Override
    public void finalizeSuccess(SupportsRollback.Mode mode, String runId) throws SQLException {
        eachTarget("finalize", (connection, input, physical) -> {
            if (exists(connection, physical)) {
                recorded(connection, physical, runId, CREATED, true);
            }
            TableId staging = staging(physical, runId);
            if (mode == SupportsRollback.Mode.DELETE_BY_RUN || !exists(connection, staging)) {
                recorded(connection, physical, runId, PENDING, true);
                return;
            }
            connection.setAutoCommit(false);
            try {
                if (mode == SupportsRollback.Mode.STAGING_SWAP && exists(connection, physical)) {
                    TableId old = replaced(physical, runId);
                    for (String statement : dialect.swap(physical, staging, old)) {
                        run(connection, statement);
                    }
                    connection.commit();
                    connection.setAutoCommit(true);
                    run(connection, dialect.dropTableIfExists(old));
                } else {
                    run(connection, dialect.copyRows(physical, staging, input.columnNames()));
                    connection.commit();
                    connection.setAutoCommit(true);
                    run(connection, dialect.dropTableIfExists(staging));
                }
                recorded(connection, physical, runId, PENDING, true);
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        });
    }

    /**
     * Takes back what run {@code runId} wrote: drops each staging table, or deletes the run's rows in
     * batches of 10,000; then drops a target the run created that holds no row. Doing it again does
     * nothing.
     */
    @Override
    public void rollback(SupportsRollback.Mode mode, String runId) throws SQLException {
        eachTarget("roll back", (connection, input, physical) -> {
            if (mode != SupportsRollback.Mode.DELETE_BY_RUN) {
                run(connection, dialect.dropTableIfExists(staging(physical, runId)));
            } else if (exists(connection, physical) && marked(connection, physical)) {
                String delete = dialect.deleteRun(physical, 10_000);
                while (true) {
                    int deleted;
                    try (java.sql.PreparedStatement statement = connection.prepareStatement(delete)) {
                        statement.setString(1, runId);
                        deleted = statement.executeUpdate();
                    }
                    if (deleted < 10_000 || !delete.contains("10000")) {
                        break;
                    }
                }
            }
            dropIfCreated(connection, physical, runId);
            recorded(connection, physical, runId, PENDING, true);
        });
    }

    /**
     * The runs recorded on the targets: each one's staging tables, the targets it wrote rows into
     * for {@code delete-by-run}, and the tables it created.
     */
    @Override
    public List<SupportsRollback.Leftover> leftovers(SupportsRollback.Mode mode) throws SQLException {
        Map<String, List<String>> objects = new java.util.TreeMap<>();
        eachTarget("list the leftovers of", (connection, input, physical) -> {
            for (var run : recorded(connection, physical).entrySet()) {
                List<String> left = objects.computeIfAbsent(run.getKey(), id -> new ArrayList<>());
                if (run.getValue().contains(PENDING)) {
                    TableId staging = staging(physical, run.getKey());
                    if (mode == SupportsRollback.Mode.DELETE_BY_RUN) {
                        left.add("rows of the run in " + physical.toQualifiedName());
                    } else if (exists(connection, staging)) {
                        left.add(staging.toQualifiedName());
                    }
                }
                if (run.getValue().contains(CREATED)) {
                    left.add(physical.toQualifiedName() + " (created by the run)");
                }
            }
        });
        return objects.entrySet().stream()
                .map(e -> new SupportsRollback.Leftover(e.getKey(), e.getValue()))
                .toList();
    }

    /** Whether {@code table} has the column of {@code delete-by-run}. */
    private boolean marked(Connection connection, TableId table) throws SQLException {
        return JdbcSchemas.describe(
                        connection, dialect, table, config.connection().target())
                .table()
                .columns()
                .stream()
                .anyMatch(c -> c.name().equalsIgnoreCase(JdbcDialect.RUN_COLUMN));
    }

    /**
     * The insert statement, the table whose rows it binds and the target's native column of each
     * of its columns.
     */
    /**
     * @param charsets the character set of each target column as the database names it, or {@code
     *     null} where the database keeps none per column
     */
    record Target(
            String insert,
            CatalogTable input,
            List<JdbcColumn> natives,
            List<@Nullable String> charsets,
            @Nullable String runId) {}

    @Override
    public SinkWriter<Void, Void> createWriter(WriterContext context, List<Void> restored) {
        List<CatalogTable> tables = inputs.stream().map(Input::catalogTable).toList();
        return tables.size() == 1
                ? new JdbcBatchWriter(this, context, tables.get(0))
                : new JdbcTablesWriter(this, context, tables);
    }

    /** The writers keep a progress table as {@code resume.progress-table} says; never for many tables. */
    @Override
    public org.devlive.pipeforge.api.capability.DeclaresProgress.Mode progressMode() {
        if (inputs.size() > 1) {
            return org.devlive.pipeforge.api.capability.DeclaresProgress.Mode.NEVER;
        }
        return switch (config.progressTable()) {
            case ON -> org.devlive.pipeforge.api.capability.DeclaresProgress.Mode.ALWAYS;
            case AUTO -> org.devlive.pipeforge.api.capability.DeclaresProgress.Mode.IF_POSSIBLE;
            case OFF -> org.devlive.pipeforge.api.capability.DeclaresProgress.Mode.NEVER;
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
