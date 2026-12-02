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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.row.GenericRow;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.source.PollStatus;
import org.devlive.pipeforge.api.source.ReaderContext;
import org.devlive.pipeforge.api.source.ReaderOutput;
import org.devlive.pipeforge.api.source.SourceReader;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/**
 * Reads the splits it gets one after another, streaming each result with the fetch size, and asks
 * for the next split when one is done. One connection serves all splits of the reader; each table
 * is described once, when its first split opens.
 *
 * <p>A value the dialect cannot read makes that row a bad row; the reader goes on with the next.
 *
 * <p>A range of a table is read in the order of its split column, and a poll ends only where the
 * column's value changes: the reader reads one row ahead and keeps it for the next poll. A snapshot
 * therefore falls between two values, and the split resumes after the last value it emitted
 * (design 06 section 5). A value with more rows than {@code resume.max-group-rows} lets a poll end
 * inside its rows; a snapshot then resumes before that value, and its rows read so far are read
 * again. Whole tables, queries and NULLs resume from their start.
 */
public final class JdbcSourceReader implements SourceReader<JdbcSplit> {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(JdbcSourceReader.class);

    /** Rows emitted per poll, so that the task can take its mail between them. */
    static final int ROWS_PER_POLL = 256;

    /**
     * A table as the reader reads it: its produced schema, its name in SQL, the reader of each column
     * and what the query selects for it.
     */
    private record Target(
            CatalogTable table, @Nullable TableId physical, List<JdbcValueReader> readers, List<String> selected) {}

    /**
     * How to read a table: text columns of {@code charset.reinterpret} as their stored bytes, decoded;
     * large object columns as streams through the engine's large objects; the others with their
     * getters.
     *
     * @param natives the columns as the database describes them, or {@code null} for a query
     */
    private Target target(CatalogTable table, @Nullable TableId physical, @Nullable List<JdbcColumn> natives) {
        List<JdbcValueReader> readers = new ArrayList<>();
        List<String> selected = new ArrayList<>();
        java.nio.charset.Charset reinterpret =
                config.reinterpret() == null ? null : java.nio.charset.Charset.forName(config.reinterpret());
        for (int i = 0; i < table.columns().size(); i++) {
            org.devlive.pipeforge.api.table.Column column = table.columns().get(i);
            org.devlive.pipeforge.api.type.TypeRoot root = column.type().root();
            boolean text = root == org.devlive.pipeforge.api.type.TypeRoot.STRING
                    || root == org.devlive.pipeforge.api.type.TypeRoot.JSON;
            boolean bytes = root == org.devlive.pipeforge.api.type.TypeRoot.BYTES;
            String quoted = dialect.quote(column.name());
            String name = column.name();
            if (text && reinterpret != null && physical != null) {
                selected.add(java.util.Objects.requireNonNull(dialect.rawText(quoted)) + " AS " + quoted);
                readers.add((rs, index) -> {
                    byte[] stored = rs.getBytes(index);
                    return stored == null ? null : charsets.decode(stored, reinterpret, name);
                });
                continue;
            }
            selected.add(quoted);
            JdbcColumn described = natives == null ? null : natives.get(i);
            if (described != null && (text || bytes) && dialect.largeObject(described)) {
                readers.add(
                        text
                                ? (rs, index) -> large(rs.getCharacterStream(index))
                                : (rs, index) -> large(rs.getBinaryStream(index)));
            } else {
                readers.add(types.valueReader(column));
            }
        }
        return new Target(table, physical, List.copyOf(readers), List.copyOf(selected));
    }

    /** A large value as the engine keeps it: in memory up to lob.inline-threshold, else spilled. */
    private @Nullable Object large(java.io.@Nullable Reader content) throws SQLException {
        if (content == null) {
            return null;
        }
        try (java.io.Reader in = content) {
            return context.largeObject(in);
        } catch (java.io.IOException e) {
            throw new SQLException("reading a large value failed: " + e.getMessage(), e);
        }
    }

    private @Nullable Object large(java.io.@Nullable InputStream content) throws SQLException {
        if (content == null) {
            return null;
        }
        try (java.io.InputStream in = content) {
            return context.largeObject(in);
        } catch (java.io.IOException e) {
            throw new SQLException("reading a large value failed: " + e.getMessage(), e);
        }
    }

    private final JdbcSourceConfig config;
    private final JdbcDialect dialect;
    private final JdbcTypeConverter types;
    private final ReaderContext context;
    private final Deque<JdbcSplit> splits = new ArrayDeque<>();
    private final Map<TableId, Target> tables = new HashMap<>();
    private boolean noMore;
    private boolean requested;
    private @Nullable Connection connection;
    private @Nullable Target query;
    private volatile @Nullable PreparedStatement statement;
    private @Nullable ResultSet rows;
    private @Nullable JdbcSplit current;
    private @Nullable Target target;
    /** The tables this reader skipped under {@code table.failure-policy: skip}. */
    private final java.util.Set<TableId> skipped = new java.util.HashSet<>();
    /** The split being opened, until its query runs: an error then is about it. */
    private @Nullable JdbcSplit opening;

    /** The position of the split column among the columns read; -1 when the split is not ordered. */
    private int keyColumn = -1;
    /** A row read but not emitted yet: the first of the next value. */
    private Object @Nullable [] ahead;
    /** The value of the split column of the last row emitted. */
    private @Nullable Long lastKey;
    /** The last value whose rows were all emitted. */
    private @Nullable Long completeKey;
    /** The rows of {@link #lastKey} emitted so far. */
    private int groupRows;
    /** Whether the last poll ended where the split column's value changes. */
    private boolean atBoundary;

    /** The conditions of filters the source applies, by lower-case qualified table name, in SQL. */
    private final java.util.Map<String, List<String>> filters;

    JdbcSourceReader(JdbcSourceConfig config, JdbcDialect dialect, ReaderContext context) {
        this(config, dialect, context, java.util.Map.of());
    }

    JdbcSourceReader(
            JdbcSourceConfig config,
            JdbcDialect dialect,
            ReaderContext context,
            java.util.Map<String, List<String>> filters) {
        this.filters = filters;
        this.config = config;
        this.dialect = dialect;
        this.types = dialect.types(config.types());
        this.context = context;
        this.charsets = new JdbcCharsets(
                config.charsetPolicy(), context.metricGroup().counter(JdbcCharsets.REPLACEMENTS), config.node());
    }

    private final JdbcCharsets charsets;

    @Override
    public void start() {
        request();
    }

    private void request() {
        if (!requested) {
            requested = true;
            context.sendSplitRequest();
        }
    }

    @Override
    public void addSplits(List<JdbcSplit> added) {
        splits.addAll(added);
        requested = false;
        dropSkipped();
    }

    @Override
    public void notifyNoMoreSplits() {
        noMore = true;
    }

    @Override
    public PollStatus pollNext(ReaderOutput output) {
        try {
            ResultSet result = rows;
            if (result == null) {
                JdbcSplit next = splits.poll();
                if (next == null) {
                    if (noMore) {
                        return PollStatus.END_OF_INPUT;
                    }
                    request();
                    return PollStatus.NOTHING_AVAILABLE;
                }
                result = open(next);
            }
            Target reading = java.util.Objects.requireNonNull(target);
            atBoundary = false;
            int emitted = 0;
            while (true) {
                Object[] values = ahead;
                ahead = null;
                if (values == null) {
                    if (!result.next()) {
                        JdbcSplit done = current;
                        if (done != null && keyColumn >= 0 && lastKey != null) {
                            output.progress(done.splitId(), String.valueOf(lastKey));
                        }
                        closeSplit();
                        if (done != null) {
                            context.splitFinished(done.splitId());
                        }
                        request();
                        return PollStatus.MORE_AVAILABLE;
                    }
                    values = new Object[reading.readers().size()];
                    for (int c = 0; c < values.length; c++) {
                        values[c] = reading.readers().get(c).read(result, c + 1);
                    }
                }
                if (keyColumn >= 0) {
                    long key = ((Number) java.util.Objects.requireNonNull(values[keyColumn])).longValue();
                    boolean same = lastKey != null && lastKey == key;
                    if (emitted >= ROWS_PER_POLL && !same) {
                        ahead = values;
                        atBoundary = true;
                        // every row up to the last value is out: a sink may record it with them
                        output.progress(
                                java.util.Objects.requireNonNull(current).splitId(), String.valueOf(lastKey));
                        return PollStatus.MORE_AVAILABLE;
                    }
                    if (emitted >= ROWS_PER_POLL && groupRows >= config.maxGroupRows()) {
                        // too many rows of one value to keep together: a snapshot may fall among them
                        ahead = values;
                        return PollStatus.MORE_AVAILABLE;
                    }
                    if (same) {
                        groupRows++;
                    } else {
                        completeKey = lastKey;
                        lastKey = key;
                        groupRows = 1;
                    }
                } else if (emitted >= ROWS_PER_POLL) {
                    ahead = values;
                    return PollStatus.MORE_AVAILABLE;
                }
                output.collect(GenericRow.of(reading.table().id(), values));
                emitted++;
            }
        } catch (SQLException | PipeForgeException e) {
            JdbcSplit split = opening != null ? opening : current;
            if (split != null && split.table() != null && skips(e)) {
                skip(split, e);
                return PollStatus.MORE_AVAILABLE;
            }
            if (e instanceof PipeForgeException coded) {
                throw coded;
            }
            TableId table = split != null && split.table() != null ? split.table() : config.table();
            throw JdbcErrors.of((SQLException) e, dialect, config.connection(), false, table, config.node(), true);
        } finally {
            opening = null;
        }
    }

    /**
     * Whether {@code error} leaves its table out: under {@code table.failure-policy: skip}, unless it
     * is about the connection or passes, which the job's restarts handle, about a row, or about the
     * options.
     */
    private boolean skips(Exception error) {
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

    /**
     * Leaves the table of {@code split} out: drops the split, the connection (a failed statement may
     * have spoiled its transaction) and every split of the table this reader holds or is given later.
     * Another reader given one of its splits fails on it once and skips the table too. Rows of the
     * table read before stay read.
     */
    private void skip(JdbcSplit split, Exception error) {
        TableId table = java.util.Objects.requireNonNull(split.table());
        String reason = error instanceof SQLException sql ? JdbcErrors.reason(sql) : String.valueOf(error.getMessage());
        LOG.warn("{} skips table {} (table.failure-policy: skip): {}", config.node(), table.toQualifiedName(), reason);
        try {
            closeSplit();
        } catch (SQLException ignored) {
            // the statement failed already
        }
        Connection open = connection;
        connection = null;
        if (open != null) {
            try {
                open.close();
            } catch (SQLException ignored) {
                // a connection in a failed state
            }
        }
        tables.remove(table);
        if (skipped.add(table)) {
            context.reportTableSkipped(table, error);
        }
        context.splitFinished(split.splitId());
        dropSkipped();
        request();
    }

    /** Finishes the splits of skipped tables this reader holds without reading them. */
    private void dropSkipped() {
        splits.removeIf(s -> {
            boolean drop = s.table() != null && skipped.contains(s.table());
            if (drop) {
                context.splitFinished(s.splitId());
            }
            return drop;
        });
    }

    private ResultSet open(JdbcSplit split) throws SQLException {
        opening = split;
        Connection open = connection();
        Target opened = target(open, split);
        String sql = split.table() == null
                ? "SELECT * FROM (" + config.query() + ") pipeforge_query"
                : dialect.selectExpressions(
                                java.util.Objects.requireNonNull(opened.physical()),
                                opened.selected(),
                                and(split.predicate(dialect), JdbcSource.filterOf(filters, split.table())),
                                split.partition())
                        + split.orderBy(dialect);
        PreparedStatement prepared =
                open.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
        statement = prepared;
        dialect.prepareStreaming(open, prepared, config.fetchSize(split.table()));
        List<Object> parameters = split.parameters();
        for (int i = 0; i < parameters.size(); i++) {
            if (parameters.get(i) instanceof Long number) {
                prepared.setLong(i + 1, number);
            } else {
                prepared.setString(i + 1, (String) parameters.get(i));
            }
        }
        ResultSet result = prepared.executeQuery();
        rows = result;
        current = split;
        target = opened;
        keyColumn = split.ordered() ? indexOf(opened.table().columnNames(), split.column()) : -1;
        return result;
    }

    /** Both predicates, ANDed, either of which may be missing. */
    static @Nullable String and(@Nullable String first, @Nullable String second) {
        if (first == null) {
            return second;
        }
        return second == null ? first : "(" + first + ") AND " + second;
    }

    private static int indexOf(List<String> columns, @Nullable String column) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).equalsIgnoreCase(column)) {
                return i;
            }
        }
        return -1;
    }

    /** The table of a split, described when its first split opens; the query when it has none. */
    private Target target(Connection open, JdbcSplit split) throws SQLException {
        TableId table = split.table();
        if (table == null) {
            Target described = query;
            if (described == null) {
                described = target(
                        JdbcSchemas.describeQuery(
                                open, dialect, java.util.Objects.requireNonNull(config.query()), config.produced()),
                        null,
                        null);
                query = described;
            }
            return described;
        }
        Target described = tables.get(table);
        if (described == null) {
            JdbcSchemas.Described found = JdbcSchemas.describe(
                    open, dialect, table, config.connection().target());
            described = target(found.table(), found.physical(), found.natives());
            tables.put(table, described);
        }
        return described;
    }

    private Connection connection() {
        Connection open = connection;
        if (open == null) {
            open = JdbcConnections.open(config.connection(), dialect, context.classLoader(), config.node());
            connection = open;
        }
        return open;
    }

    private void closeSplit() throws SQLException {
        ResultSet result = rows;
        PreparedStatement prepared = statement;
        rows = null;
        statement = null;
        current = null;
        target = null;
        keyColumn = -1;
        ahead = null;
        lastKey = null;
        completeKey = null;
        groupRows = 0;
        atBoundary = false;
        try {
            if (result != null) {
                result.close();
            }
        } finally {
            if (prepared != null) {
                prepared.close();
            }
        }
    }

    @Override
    public List<JdbcSplit> snapshotState(long checkpointId) {
        List<JdbcSplit> unfinished = new ArrayList<>();
        JdbcSplit reading = current;
        if (reading != null) {
            // between two values every row up to the last one emitted is out; inside a value only those before it
            Long watermark = keyColumn < 0 ? null : atBoundary ? lastKey : completeKey;
            unfinished.add(watermark == null ? reading : reading.resumedAfter(watermark));
        }
        unfinished.addAll(splits);
        return unfinished;
    }

    @Override
    public void cancel() {
        PreparedStatement running = statement;
        if (running != null) {
            try {
                running.cancel();
            } catch (SQLException e) {
                // the task is stopping; the interrupt that follows is the fallback
            }
        }
    }

    @Override
    public void close() throws SQLException {
        try {
            closeSplit();
        } finally {
            Connection open = connection;
            connection = null;
            if (open != null) {
                open.close();
            }
        }
    }
}
