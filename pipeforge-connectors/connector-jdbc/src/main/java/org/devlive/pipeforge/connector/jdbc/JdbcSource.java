/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import org.devlive.pipeforge.api.capability.SupportsMultiTable;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.serialization.VersionedSerializer;
import org.devlive.pipeforge.api.source.Boundedness;
import org.devlive.pipeforge.api.source.EnumeratorContext;
import org.devlive.pipeforge.api.source.ReaderContext;
import org.devlive.pipeforge.api.source.Source;
import org.devlive.pipeforge.api.source.SourceContext;
import org.devlive.pipeforge.api.source.SourceReader;
import org.devlive.pipeforge.api.source.SplitEnumerator;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;

/**
 * A bounded JDBC source of one table, of the tables {@code tables.include} selects, or of a query. Plugins create it with their dialect from the
 * options of {@link JdbcOptions#sourceRule}.
 */
public class JdbcSource
        implements Source<JdbcSplit, List<JdbcSplit>>,
                SupportsMultiTable,
                org.devlive.pipeforge.api.capability.SupportsResume<JdbcSplit>,
                org.devlive.pipeforge.api.capability.SupportsRowCount,
                org.devlive.pipeforge.api.capability.SupportsFilterPushDown {

    private static final long serialVersionUID = 1L;

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(JdbcSource.class);

    private final JdbcSourceConfig config;
    private final JdbcDialect dialect;

    /** The conditions the source applies, by qualified table name, in SQL; filled by {@link #applyFilters}. */
    private final java.util.Map<String, List<String>> filters = new java.util.LinkedHashMap<>();

    public JdbcSource(JdbcSourceConfig config, JdbcDialect dialect) {
        this.config = config;
        this.dialect = dialect;
    }

    /**
     * Adds the parts of a filter condition the dialect can translate to the WHERE clause of every
     * query of {@code table}; the source of a query applies none.
     */
    @Override
    public List<org.devlive.pipeforge.api.expression.FilterExpression> applyFilters(
            TableId table, List<org.devlive.pipeforge.api.expression.FilterExpression> conditions) {
        if (config.query() != null) {
            return conditions;
        }
        JdbcFilterSql sql = new JdbcFilterSql(dialect);
        List<org.devlive.pipeforge.api.expression.FilterExpression> remaining = new java.util.ArrayList<>();
        List<String> applied = new java.util.ArrayList<>();
        for (var condition : conditions) {
            String translated = sql.translate(condition);
            if (translated == null) {
                remaining.add(condition);
            } else {
                applied.add(translated);
            }
        }
        if (!applied.isEmpty()) {
            filters.put(table.toQualifiedName().toLowerCase(java.util.Locale.ROOT), List.copyOf(applied));
        }
        return remaining;
    }

    /** The conditions the source applies to {@code table} in SQL, ANDed; {@code null} for none. */
    static @org.jspecify.annotations.Nullable String filterOf(
            java.util.Map<String, List<String>> filters, @org.jspecify.annotations.Nullable TableId table) {
        List<String> parts =
                table == null ? null : filters.get(table.toQualifiedName().toLowerCase(java.util.Locale.ROOT));
        return parts == null || parts.isEmpty() ? null : String.join(" AND ", parts);
    }

    public JdbcSourceConfig config() {
        return config;
    }

    @Override
    public Boundedness boundedness() {
        return Boundedness.BOUNDED;
    }

    /** The table or the result of the query, from the database's metadata; connects while planning. */
    @Override
    public List<CatalogTable> producedTables(SourceContext context) {
        try (Connection connection =
                JdbcConnections.open(config.connection(), dialect, context.classLoader(), config.node())) {
            if (config.query() != null) {
                return List.of(JdbcSchemas.describeQuery(connection, dialect, config.query(), config.produced()));
            }
            List<TableId> tables = config.manyTables()
                    ? JdbcTables.discover(connection, dialect, config.include(), config.exclude())
                    : List.of(java.util.Objects.requireNonNull(config.table()));
            if (tables.isEmpty()) {
                throw PipeForgeException.of(ErrorCode.OPTION_INVALID)
                        .param("option", JdbcOptions.TABLES_INCLUDE.key())
                        .param("node", config.node())
                        .param("value", String.join(", ", config.include()))
                        .param("reason", "no table of " + config.connection().target() + " matches")
                        .build();
            }
            checkTableOptions(tables);
            List<CatalogTable> produced = new java.util.ArrayList<>();
            for (TableId table : tables) {
                try {
                    produced.add(JdbcSchemas.describe(
                                    connection,
                                    dialect,
                                    table,
                                    config.connection().target())
                            .table());
                } catch (SQLException | PipeForgeException e) {
                    if (!config.skipsFailedTables() || tables.size() == 1 || !aboutTheTable(e)) {
                        throw e;
                    }
                    LOG.warn(
                            "{} leaves out table {} (table.failure-policy: skip): {}",
                            config.node(),
                            table.toQualifiedName(),
                            e instanceof SQLException sql ? JdbcErrors.reason(sql) : e.getMessage());
                }
            }
            return produced;
        } catch (SQLException e) {
            throw JdbcErrors.of(e, dialect, config.connection(), false, config.table(), config.node(), true);
        }
    }

    /** Whether an error describing a table is about that table, not the connection or the options. */
    private boolean aboutTheTable(Exception error) {
        if (error instanceof SQLException sql) {
            JdbcErrorKind kind = dialect.classify(sql);
            return kind != JdbcErrorKind.CONNECTION && kind != JdbcErrorKind.TRANSIENT;
        }
        org.devlive.pipeforge.common.error.ErrorCategory category =
                ((PipeForgeException) error).code().category();
        return category != org.devlive.pipeforge.common.error.ErrorCategory.CONN
                && category != org.devlive.pipeforge.common.error.ErrorCategory.CONF;
    }

    /**
     * Every table {@code table-options} names is one the source reads.
     *
     * @throws PipeForgeException {@code PF-CONF-0002} otherwise
     */
    private void checkTableOptions(List<TableId> tables) {
        for (String name : config.tableOptions().keySet()) {
            boolean read = tables.stream().anyMatch(t -> t.toQualifiedName().equalsIgnoreCase(name));
            if (!read) {
                throw JdbcTableOptions.invalid(
                        config.node(),
                        name,
                        "the source reads no table of this name; it reads "
                                + String.join(
                                        ", ",
                                        tables.stream()
                                                .map(TableId::toQualifiedName)
                                                .toList()));
            }
        }
    }

    /**
     * The rows of the tables the source reads (parallel batch design, section 6): from the
     * database's statistics, or counted with {@code pre-count}. A query has rows only when counted;
     * a table without statistics makes the whole unknown, so that the progress goes by splits
     * rather than by a sum that leaves tables out. Statistics and counts read whole tables.
     */
    @Override
    public long estimatedRowCount() {
        try (Connection connection =
                JdbcConnections.open(config.connection(), dialect, getClass().getClassLoader(), config.node())) {
            if (config.query() != null) {
                return config.preCount()
                        ? count(connection, "SELECT COUNT(*) FROM (" + config.query() + ") pipeforge_count")
                        : -1;
            }
            List<TableId> tables = config.manyTables()
                    ? JdbcTables.discover(connection, dialect, config.include(), config.exclude())
                    : List.of(JdbcSchemas.describe(
                                    connection,
                                    dialect,
                                    java.util.Objects.requireNonNull(config.table()),
                                    config.connection().target())
                            .physical());
            long total = 0;
            for (TableId table : tables) {
                if (config.preCount()) {
                    total += count(connection, dialect.countQuery(table));
                    continue;
                }
                java.util.OptionalLong rows = dialect.estimatedRows(connection, table);
                if (rows.isEmpty()) {
                    LOG.info("{}: table {} has no statistics; the progress goes by splits", config.node(), table);
                    return -1;
                }
                total += rows.getAsLong();
            }
            return total;
        } catch (SQLException e) {
            throw JdbcErrors.of(e, dialect, config.connection(), true, config.table(), config.node(), true);
        }
    }

    private static long count(Connection connection, String statement) throws SQLException {
        try (java.sql.Statement sql = connection.createStatement();
                java.sql.ResultSet rs = sql.executeQuery(statement)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    @Override
    public RowCountSource rowCountSource() {
        return config.preCount() ? RowCountSource.PRECOUNT : RowCountSource.STATISTICS;
    }

    @Override
    public SplitEnumerator<JdbcSplit, List<JdbcSplit>> createEnumerator(EnumeratorContext<JdbcSplit> context) {
        return new JdbcSplitEnumerator(config, dialect, context, getClass().getClassLoader(), null);
    }

    @Override
    public SplitEnumerator<JdbcSplit, List<JdbcSplit>> restoreEnumerator(
            EnumeratorContext<JdbcSplit> context, List<JdbcSplit> state) {
        return new JdbcSplitEnumerator(config, dialect, context, getClass().getClassLoader(), state);
    }

    @Override
    public SourceReader<JdbcSplit> createReader(ReaderContext context) {
        return new JdbcSourceReader(config, dialect, context, java.util.Map.copyOf(filters));
    }

    @Override
    public VersionedSerializer<JdbcSplit> splitSerializer() {
        return JdbcSplit.Serializer.INSTANCE;
    }

    @Override
    public VersionedSerializer<List<JdbcSplit>> enumeratorStateSerializer() {
        return JdbcSplit.ListSerializer.INSTANCE;
    }

    /**
     * A range split continues after the split column's value a sink recorded, when that is further
     * than its own watermark; other splits resume from their start.
     */
    @Override
    public JdbcSplit resume(JdbcSplit split, String position) {
        if (!split.ordered()) {
            return split;
        }
        long value;
        try {
            value = Long.parseLong(position);
        } catch (NumberFormatException e) {
            // not a position of this source: read the split as it is
            return split;
        }
        Long own = split.watermark();
        return own != null && own >= value ? split : split.resumedAfter(value);
    }
}
