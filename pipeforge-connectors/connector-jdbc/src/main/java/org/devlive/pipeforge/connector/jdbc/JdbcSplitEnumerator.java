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
 */
public final class JdbcSplitEnumerator implements SplitEnumerator<JdbcSplit, List<JdbcSplit>> {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcSplitEnumerator.class);

    private final JdbcSourceConfig config;
    private final JdbcDialect dialect;
    private final EnumeratorContext<JdbcSplit> context;
    private final ClassLoader loader;
    private final Deque<JdbcSplit> remaining = new ArrayDeque<>();
    private boolean started;
    /** The splits made at the start, or -1 when restored: some of them were read before. */
    private int total = -1;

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
        total = remaining.size();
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
        if (config.splitMode(table) == JdbcSplitMode.NONE) {
            return List.of(JdbcSplit.all(table));
        }
        JdbcSchemas.Described described = JdbcSchemas.describe(
                connection, dialect, table, config.connection().target());
        boolean sampling = config.splitMode(table) == JdbcSplitMode.SAMPLING;
        Column column = splitColumn(described.table(), config.splitColumn(table), sampling);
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
        Long min = null;
        Long max = null;
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(dialect.minMaxQuery(described.physical(), column.name()))) {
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
        } else {
            context.assignSplit(next, readerId);
        }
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
