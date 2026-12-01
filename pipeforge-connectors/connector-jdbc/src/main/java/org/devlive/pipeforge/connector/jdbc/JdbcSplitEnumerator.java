/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.source.EnumeratorContext;
import org.devlive.pipeforge.api.source.SplitEnumerator;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.type.DataType;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Makes the splits of a JDBC source when it starts, on the job master, and hands them out one at a
 * time to the readers that ask, so that fast readers read more.
 *
 * <p>Each table is split on its own; with {@code tables.include} the tables are found when the
 * enumerator starts, and the splits of all of them share one queue. With {@code split.mode: range}
 * the split column is the configured one, else the primary key when it is a single integer column.
 * Its MIN and MAX are probed and cut into ranges; without such a column a table is read in one
 * split, as is a query.
 *
 * <p>With {@code split.mode: partition} each native partition is a split, and a large one is cut
 * into ranges within it; with {@code custom} each condition the user wrote is a split; {@code auto}
 * picks partition, range, primary-key-chunk or none for each table.
 *
 * <p>With {@code split.mode: primary-key-chunk} a table starts as one open chunk; when a reader
 * asks, the enumerator probes the primary key {@code chunk-size} rows on, hands out the chunk up to
 * it and keeps the rest at the front of the queue. Probing and reading go on side by side, and the
 * rest is part of the state, so a restored enumerator probes on from where it was.
 */
public final class JdbcSplitEnumerator implements SplitEnumerator<JdbcSplit, List<JdbcSplit>> {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcSplitEnumerator.class);

    private final JdbcSourceConfig config;
    private final JdbcDialect dialect;
    private final EnumeratorContext<JdbcSplit> context;
    private final ClassLoader loader;
    private final Deque<JdbcSplit> remaining = new ArrayDeque<>();
    private boolean started;
    /** The splits made at the start, or -1 when restored or when chunks are still to be probed. */
    private int total = -1;

    /** The physical name and the key columns of a chunked table, with whether each is a string. */
    private record Keys(TableId physical, List<String> names, List<Boolean> text) {}

    /** The keys of the chunked tables, found when they are first probed. */
    private final java.util.Map<TableId, Keys> keys = new java.util.HashMap<>();

    JdbcSplitEnumerator(
            JdbcSourceConfig config,
            JdbcDialect dialect,
            EnumeratorContext<JdbcSplit> context,
            ClassLoader loader,
            @Nullable List<JdbcSplit> restored) {
        this.config = config;
        this.dialect = dialect;
        this.context = context;
        this.loader = loader;
        if (restored != null) {
            remaining.addAll(restored);
            started = true;
        }
    }

    @Override
    public void start() {
        if (started) {
            return;
        }
        started = true;
        remaining.addAll(splits());
        boolean probing = remaining.stream().anyMatch(s -> s.kind() == JdbcSplit.Kind.CHUNK);
        total = probing ? -1 : remaining.size();
        LOG.info("{} reads {} in {} split(s)", config.node(), config.produced(), remaining.size());
    }

    @Override
    public java.util.OptionalInt totalSplits() {
        return total < 0 ? java.util.OptionalInt.empty() : java.util.OptionalInt.of(total);
    }

    List<JdbcSplit> splits() {
        if (config.query() != null) {
            return List.of(JdbcSplit.all(null));
        }
        try (Connection connection = JdbcConnections.open(config.connection(), dialect, loader, config.node())) {
            List<TableId> tables = config.manyTables()
                    ? JdbcTables.discover(connection, dialect, config.include(), config.exclude())
                    : List.of(java.util.Objects.requireNonNull(config.table()));
            List<JdbcSplit> splits = new ArrayList<>();
            for (TableId table : ordered(connection, tables)) {
                try {
                    splits.addAll(splits(connection, table));
                } catch (SQLException | PipeForgeException e) {
                    if (!skips(e)) {
                        throw e;
                    }
                    String reason = e instanceof SQLException sql ? JdbcErrors.reason(sql) : e.getMessage();
                    LOG.warn(
                            "{} skips table {} (table.failure-policy: skip): {}",
                            config.node(),
                            table.toQualifiedName(),
                            reason);
                    context.reportTableSkipped(table, e);
                }
            }
            return splits;
        } catch (SQLException e) {
            throw JdbcErrors.of(e, dialect, config.connection(), false, config.table(), config.node(), true);
        }
    }

    /**
     * The tables in the order of {@code table-order}: the largest first by the dialect's statistics,
     * those without statistics after them, ties and those by name; or all by name.
     */
    List<TableId> ordered(Connection connection, List<TableId> tables) {
        java.util.Comparator<TableId> byName = java.util.Comparator.comparing(TableId::toQualifiedName);
        if (tables.size() < 2) {
            return tables;
        }
        if (config.tableOrder() == JdbcTableOrder.NAME) {
            return tables.stream().sorted(byName).toList();
        }
        java.util.Map<TableId, Long> sizes = new java.util.HashMap<>();
        for (TableId table : tables) {
            sizes.put(table, dialect.tableSize(connection, table).orElse(-1));
        }
        List<TableId> ordered = tables.stream()
                .sorted(java.util.Comparator.<TableId>comparingLong(sizes::get)
                        .reversed()
                        .thenComparing(byName))
                .toList();
        LOG.info("{} reads its tables largest first: {}", config.node(), ordered);
        return ordered;
    }

    /**
     * Whether {@code error} leaves the table out: under {@code table.failure-policy: skip}, unless it
     * is about the connection or passes, which the job's restarts handle, about a row, or about the
     * options.
     */
    boolean skips(Exception error) {
        if (!config.skipsFailedTables()) {
            return false;
        }
        if (error instanceof SQLException sql) {
            JdbcErrorKind kind = dialect.classify(sql);
            return kind != JdbcErrorKind.CONNECTION && kind != JdbcErrorKind.TRANSIENT && kind != JdbcErrorKind.DATA;
        }
        org.devlive.pipeforge.common.error.ErrorCategory category =
                ((PipeForgeException) error).code().category();
        // a mistake in the options is the user's to fix, not a table to leave out
        return category != org.devlive.pipeforge.common.error.ErrorCategory.CONN
                && category != org.devlive.pipeforge.common.error.ErrorCategory.CONF;
    }

    /** The splits of one table. */
    private List<JdbcSplit> splits(Connection connection, TableId table) throws SQLException {
        JdbcSplitMode mode = config.splitMode(table);
        if (mode == JdbcSplitMode.NONE) {
            return List.of(JdbcSplit.all(table));
        }
        if (mode == JdbcSplitMode.CUSTOM) {
            return custom(table);
        }
        JdbcSchemas.Described described = JdbcSchemas.describe(
                connection, dialect, table, config.connection().target());
        List<JdbcPartition> partitions = List.of();
        if (mode == JdbcSplitMode.PARTITION || mode == JdbcSplitMode.AUTO) {
            partitions = dialect.partitions(connection, described.physical());
        }
        if (mode == JdbcSplitMode.AUTO) {
            mode = chosen(table, described, partitions);
        }
        if (mode == JdbcSplitMode.PARTITION) {
            if (!partitions.isEmpty()) {
                return partitioned(connection, table, described, partitions);
            }
            LOG.info("{}: table {} has no partitions; it is split by range", config.node(), table);
            mode = JdbcSplitMode.RANGE;
        }
        if (mode == JdbcSplitMode.NONE) {
            return List.of(JdbcSplit.all(table));
        }
        if (mode == JdbcSplitMode.PRIMARY_KEY_CHUNK) {
            Keys found = keysOf(described);
            if (found == null) {
                LOG.warn("{}: table {} has no primary key to chunk; it is read in one split", config.node(), table);
                return List.of(JdbcSplit.all(table));
            }
            keys.put(table, found);
            return List.of(JdbcSplit.chunk(table, 0, found.names(), null, null));
        }
        boolean sampling = mode == JdbcSplitMode.SAMPLING;
        Column column = splitColumn(described.table(), config.splitColumn(table), sampling);
        if (column != null) {
            refuseLargeObject(described, column.name());
        }
        if (column == null) {
            return List.of(JdbcSplit.all(table));
        }
        int parts = config.splitCount(table) > 0 ? config.splitCount(table) : 4 * context.parallelism();
        if (sampling) {
            boolean text = column.type().root() == org.devlive.pipeforge.api.type.TypeRoot.STRING;
            List<Object> cuts = JdbcSampler.cuts(connection, dialect, described.physical(), column.name(), parts, text);
            return JdbcSplitter.quantiles(
                    table, column.name(), cuts, text, column.type().isNullable());
        }
        return ranges(connection, table, described.physical(), column, parts, null);
    }

    /** Ranges of {@code column} between its MIN and MAX, within {@code partition} when it is not {@code null}. */
    private List<JdbcSplit> ranges(
            Connection connection,
            TableId table,
            TableId physical,
            Column column,
            int parts,
            @Nullable String partition)
            throws SQLException {
        Long min = null;
        Long max = null;
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(dialect.minMaxQuery(physical, column.name(), partition))) {
            if (rs.next()) {
                long low = rs.getLong(1);
                min = rs.wasNull() ? null : low;
                long high = rs.getLong(2);
                max = rs.wasNull() ? null : high;
            }
        }
        return JdbcSplitter.ranges(
                table, column.name(), min, max, parts, column.type().isNullable());
    }

    /**
     * What {@code split.mode: auto} does with a table: partition it when it has partitions, else cut
     * ranges of an integer split column, else chunk a primary key of integers and strings, else read
     * it in one split.
     */
    private JdbcSplitMode chosen(TableId table, JdbcSchemas.Described described, List<JdbcPartition> partitions) {
        JdbcSplitMode mode;
        CatalogTable catalog = described.table();
        if (!partitions.isEmpty()) {
            mode = JdbcSplitMode.PARTITION;
        } else if (splitColumn(catalog, config.splitColumn(table), false) != null) {
            mode = JdbcSplitMode.RANGE;
        } else if (!catalog.primaryKey().isEmpty()
                && catalog.primaryKey().stream().allMatch(k -> catalog.column(k)
                        .map(c -> splittable(c.type(), true))
                        .orElse(false))) {
            mode = JdbcSplitMode.PRIMARY_KEY_CHUNK;
        } else {
            mode = JdbcSplitMode.NONE;
        }
        LOG.info("{}: split.mode auto splits table {} by {}", config.node(), table, mode);
        return mode;
    }

    /**
     * A split per partition; one with more than {@code partition.max-rows} rows by the statistics
     * is cut into ranges of the split column, when the table has one.
     */
    private List<JdbcSplit> partitioned(
            Connection connection, TableId table, JdbcSchemas.Described described, List<JdbcPartition> partitions)
            throws SQLException {
        Column column = splitColumn(described.table(), config.splitColumn(table), false);
        List<JdbcSplit> splits = new ArrayList<>();
        for (JdbcPartition partition : partitions) {
            if (column != null && partition.rows() > config.partitionMaxRows()) {
                long parts = (partition.rows() + config.partitionMaxRows() - 1) / config.partitionMaxRows();
                for (JdbcSplit split : ranges(
                        connection,
                        table,
                        described.physical(),
                        column,
                        (int) Math.min(parts, 100_000),
                        partition.name())) {
                    splits.add(split.inPartition(partition.name()));
                }
            } else {
                splits.add(JdbcSplit.all(table).inPartition(partition.name()));
            }
        }
        LOG.info(
                "{}: table {} has {} partition(s), read in {} split(s)",
                config.node(),
                table,
                partitions.size(),
                splits.size());
        return splits;
    }

    /** A split per condition of {@code split.conditions}. */
    private List<JdbcSplit> custom(TableId table) {
        if (config.conditions().isEmpty()) {
            throw PipeForgeException.of(ErrorCode.OPTION_INVALID)
                    .param("option", JdbcOptions.SPLIT_CONDITIONS.key())
                    .param("node", config.node())
                    .param("value", "[]")
                    .param("reason", "split.mode: custom reads one split per condition; give at least one")
                    .build();
        }
        List<JdbcSplit> splits = new ArrayList<>();
        for (int i = 0; i < config.conditions().size(); i++) {
            splits.add(JdbcSplit.custom(table, i, config.conditions().get(i)));
        }
        return splits;
    }

    /**
     * The split column: the configured one, else a primary key of one integer column; with {@code
     * sampling} a string column, or key, too.
     */
    private @Nullable Column splitColumn(CatalogTable table, @Nullable String name, boolean sampling) {
        if (name != null) {
            Column column = table.columns().stream()
                    .filter(c -> c.name().equalsIgnoreCase(name))
                    .findFirst()
                    .orElseThrow(() -> PipeForgeException.of(ErrorCode.COLUMN_NOT_FOUND)
                            .param("table", table.id().toQualifiedName())
                            .param("column", name)
                            .build());
            if (!splittable(column.type(), sampling)) {
                throw PipeForgeException.of(ErrorCode.OPTION_INVALID)
                        .param("option", JdbcOptions.SPLIT_COLUMN.key())
                        .param("node", config.node())
                        .param("value", name)
                        .param(
                                "reason",
                                "the column is " + column.type()
                                        + (sampling ? ", not an integer or a string" : ", not an integer"))
                        .build();
            }
            return column;
        }
        if (table.primaryKey().size() != 1) {
            return null;
        }
        Column key = table.column(table.primaryKey().get(0)).orElse(null);
        return key != null && splittable(key.type(), sampling) ? key : null;
    }

    /**
     * A large object column (TEXT, BLOB, CLOB and the LONG types) is no split column: its values may
     * be kept on disk as references, which cannot be compared.
     */
    private void refuseLargeObject(JdbcSchemas.Described described, String column) {
        JdbcColumn type = described.nativeOf(column);
        if (dialect.largeObject(type) && type.sqlType() != java.sql.Types.VARCHAR) {
            throw PipeForgeException.of(ErrorCode.OPTION_INVALID)
                    .param("option", JdbcOptions.SPLIT_COLUMN.key())
                    .param("node", config.node())
                    .param("value", column)
                    .param(
                            "reason",
                            "the column is " + type.typeName() + ", a large object, which cannot split a table")
                    .build();
        }
    }

    /** Whether a column of {@code type} can be split: integers always, strings by sampling. */
    static boolean splittable(DataType type, boolean sampling) {
        return integral(type) || (sampling && type.root() == org.devlive.pipeforge.api.type.TypeRoot.STRING);
    }

    static boolean integral(DataType type) {
        return switch (type.root()) {
            case INT8, INT16, INT32, INT64 -> true;
            case DECIMAL -> type.scale() == 0 && type.precision() <= 18;
            default -> false;
        };
    }

    @Override
    public void handleSplitRequest(int readerId) {
        JdbcSplit next = remaining.poll();
        if (next == null) {
            context.signalNoMoreSplits(readerId);
            return;
        }
        if (next.kind() == JdbcSplit.Kind.CHUNK && next.upper() == null) {
            next = probe(next);
        }
        context.assignSplit(next, readerId);
    }

    /** The primary key of a table, when all its columns are integers or strings; {@code null} without one. */
    private @Nullable Keys keysOf(JdbcSchemas.Described described) {
        CatalogTable table = described.table();
        if (table.primaryKey().isEmpty()) {
            return null;
        }
        List<String> names = new ArrayList<>();
        List<Boolean> text = new ArrayList<>();
        for (String key : table.primaryKey()) {
            Column column = table.column(key).orElseThrow();
            if (!splittable(column.type(), true)) {
                throw PipeForgeException.of(ErrorCode.OPTION_INVALID)
                        .param("option", JdbcOptions.SPLIT_MODE.key())
                        .param("node", config.node())
                        .param("value", "primary-key-chunk")
                        .param(
                                "reason",
                                "key column " + key + " of " + table.id().toQualifiedName() + " is " + column.type()
                                        + ", not an integer or a string")
                        .build();
            }
            names.add(column.name());
            text.add(column.type().root() == org.devlive.pipeforge.api.type.TypeRoot.STRING);
        }
        return new Keys(described.physical(), names, text);
    }

    /**
     * The chunk at the start of the open chunk {@code open}: up to the key {@code chunk-size} rows
     * on, the rest staying at the front of the queue; or {@code open} itself when fewer rows are left.
     */
    private JdbcSplit probe(JdbcSplit open) {
        TableId table = java.util.Objects.requireNonNull(open.table());
        try (Connection connection = JdbcConnections.open(config.connection(), dialect, loader, config.node())) {
            Keys found = keys.get(table);
            if (found == null) {
                // restored: the keys are found again
                found = java.util.Objects.requireNonNull(keysOf(JdbcSchemas.describe(
                        connection, dialect, table, config.connection().target())));
                keys.put(table, found);
            }
            List<Object> lower = open.lower() == null ? null : castList(open.lower());
            String sql = dialect.chunkBoundaryQuery(found.physical(), found.names(), lower != null, config.chunkSize());
            try (java.sql.PreparedStatement statement = connection.prepareStatement(sql)) {
                if (lower != null) {
                    for (int i = 0; i < lower.size(); i++) {
                        if (lower.get(i) instanceof Long number) {
                            statement.setLong(i + 1, number);
                        } else {
                            statement.setString(i + 1, (String) lower.get(i));
                        }
                    }
                }
                try (ResultSet rs = statement.executeQuery()) {
                    if (!rs.next()) {
                        return open;
                    }
                    List<Object> boundary = new ArrayList<>();
                    for (int i = 0; i < found.names().size(); i++) {
                        boundary.add(found.text().get(i) ? rs.getString(i + 1) : (Object) rs.getLong(i + 1));
                    }
                    remaining.addFirst(JdbcSplit.chunk(table, open.chunkIndex() + 1, found.names(), boundary, null));
                    return JdbcSplit.chunk(table, open.chunkIndex(), found.names(), lower, boundary);
                }
            }
        } catch (SQLException e) {
            throw JdbcErrors.of(e, dialect, config.connection(), false, table, config.node(), true);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Object> castList(Object value) {
        return (List<Object>) value;
    }

    @Override
    public void addSplitsBack(List<JdbcSplit> splits, int readerId) {
        splits.forEach(remaining::addFirst);
    }

    @Override
    public void addReader(int readerId) {
        // readers ask for splits themselves
    }

    @Override
    public List<JdbcSplit> snapshotState(long checkpointId) {
        return List.copyOf(remaining);
    }
}
