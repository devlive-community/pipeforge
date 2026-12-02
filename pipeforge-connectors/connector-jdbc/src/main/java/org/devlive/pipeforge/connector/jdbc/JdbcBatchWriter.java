/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.sink.SinkWriter;
import org.devlive.pipeforge.api.sink.WriterContext;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Collects rows into batches and writes each batch in a transaction of its own.
 *
 * <ul>
 *   <li>A batch that fails for a transient reason (a broken connection, a deadlock, a timeout) is
 *       rolled back and tried again up to {@code max-retries} times, after a backoff that doubles;
 *       a broken connection is opened again.
 *   <li>A batch that fails because of its data is rolled back and split in halves, each written on
 *       its own, until the bad rows are single: each is reported to the dirty data policy with
 *       {@link WriterContext#reportBadRow}, and the good rows are written.
 *   <li>Anything else fails the task.
 * </ul>
 *
 * <p>Since a failed batch leaves no rows behind, the writer is at least once: rows are written
 * again only when a commit was lost.
 *
 * <p>With a progress table ({@code resume.progress-table}) the positions of the source's splits
 * are written in the transaction of the rows before them, and a batch is committed only at a
 * position: the rows of a value of the split column always commit together with its position. A
 * batch that reaches ten times {@code batch-size} without a position is committed anyway; its rows
 * after the last position may be written again after a restart.
 */
public final class JdbcBatchWriter
        implements SinkWriter<Void, Void>, org.devlive.pipeforge.api.capability.SupportsProgress {

    /** How many batches a writer that keeps progress waits for a position before it commits anyway. */
    static final int BATCHES_WITHOUT_POSITION = 10;

    private static final Logger LOG = LoggerFactory.getLogger(JdbcBatchWriter.class);

    private final JdbcSink sink;
    private final JdbcSinkConfig config;
    private final JdbcDialect dialect;
    private final WriterContext context;
    private final CatalogTable input;
    /** The table it writes into. */
    private final TableId target;
    /** The connection; shared with the writers of the other tables of a sink of many tables. */
    private final JdbcSession session;
    /** Whether it closes the connection when it closes: it is the only writer that uses it. */
    private final boolean ownsSession;
    /** The writer of every input column into its target column, made with the insert statement. */
    private List<JdbcValueWriter> writers = List.of();

    private final List<Row> batch = new ArrayList<>();
    private @Nullable PreparedStatement insert;
    /** The {@link JdbcSession#generation()} {@link #insert} was prepared in. */
    private long insertGeneration = -1;

    private long retries;
    private long splits;

    private @Nullable JdbcProgressTable progress;
    /** The positions of the rows in {@link #batch}, committed with them. */
    private final java.util.Map<String, String> positions = new java.util.LinkedHashMap<>();
    /** The splits this writer recorded positions of. */
    private final java.util.Set<String> recorded = new java.util.LinkedHashSet<>();

    private boolean warnedWithoutPosition;

    /** The bytes of the values in {@link #batch}, about. */
    private long batchBytes;

    /** The ID of the run its rows carry with {@code delete-by-run}, or {@code null}. */
    private @Nullable String runId;

    private final JdbcCharsets charsets;
    /**
     * The encoder of each input column whose target column cannot hold every character; {@code null}
     * for the others, or the whole list until the target was described.
     */
    private java.util.@Nullable List<java.nio.charset.@Nullable CharsetEncoder> narrow;

    /** The writer of a sink of one table: it has a connection of its own. */
    JdbcBatchWriter(JdbcSink sink, WriterContext context, CatalogTable input) {
        this(sink, context, input, new JdbcSession(sink.config(), sink.dialect(), context.classLoader()), true);
    }

    /** The writer of {@code input}, into its target, on the connection of {@code session}. */
    JdbcBatchWriter(
            JdbcSink sink, WriterContext context, CatalogTable input, JdbcSession session, boolean ownsSession) {
        this.sink = sink;
        this.config = sink.config();
        this.dialect = sink.dialect();
        this.context = context;
        this.input = input;
        this.target = sink.targetOf(input.id());
        this.session = session;
        this.ownsSession = ownsSession;
        this.charsets = new JdbcCharsets(
                config.charsetPolicy(), context.metricGroup().counter(JdbcCharsets.REPLACEMENTS), config.node());
    }

    /**
     * {@code row} as the target columns can hold it: text with characters their charset cannot hold
     * fitted as {@code charset.on-error} says; the row itself when nothing changes.
     */
    private Row fitted(Row row) {
        java.util.List<java.nio.charset.@Nullable CharsetEncoder> encoders = narrow;
        if (encoders == null) {
            try {
                JdbcSink.Target described = sink.target(connection(), input);
                java.util.List<java.nio.charset.@Nullable CharsetEncoder> made = new ArrayList<>();
                for (String charset : described.charsets()) {
                    made.add(JdbcCharsets.narrow(charset));
                }
                encoders = made;
            } catch (SQLException e) {
                throw JdbcErrors.of(e, dialect, config.connection(), false, target, config.node(), false);
            }
            narrow = encoders;
        }
        Object[] values = null;
        for (int i = 0; i < encoders.size() && i < row.arity(); i++) {
            java.nio.charset.CharsetEncoder encoder = encoders.get(i);
            if (encoder != null && row.get(i) instanceof String text) {
                String fit = charsets.fit(text, encoder, input.columns().get(i).name());
                if (!fit.equals(text)) {
                    if (values == null) {
                        values = new Object[row.arity()];
                        for (int k = 0; k < values.length; k++) {
                            values[k] = row.get(k);
                        }
                    }
                    values[i] = fit;
                }
            }
        }
        return values == null ? row : org.devlive.pipeforge.api.row.GenericRow.ofKind(row.table(), row.kind(), values);
    }

    /** The bytes of a row's values, about: text by its characters, large values by their length. */
    static long bytes(Row row) {
        long total = 0;
        for (int i = 0; i < row.arity(); i++) {
            total += switch (row.get(i)) {
                case null -> 1;
                case String text -> text.length();
                case byte[] value -> value.length;
                case org.devlive.pipeforge.api.row.LobRef lob -> lob.length();
                default -> 8;
            };
        }
        return total;
    }

    /** The table it writes into. */
    TableId target() {
        return target;
    }

    @Override
    public void write(Row given) {
        Row row = fitted(given);
        batch.add(row);
        batchBytes += bytes(row);
        if (batchBytes >= config.batchBytes()) {
            // large values make batches smaller: by bytes, whether or not a position came
            flush();
            return;
        }
        if (progress == null) {
            if (batch.size() >= config.batchSize()) {
                flush();
            }
        } else if (batch.size() >= config.batchSize() * BATCHES_WITHOUT_POSITION) {
            if (!warnedWithoutPosition) {
                warnedWithoutPosition = true;
                LOG.warn(
                        "{}: {} rows came without a position of the source; they are committed without one and may"
                                + " be written again after a restart",
                        config.node(),
                        batch.size());
            }
            flush();
        }
    }

    @Override
    public void flush() {
        if (batch.isEmpty() && positions.isEmpty()) {
            return;
        }
        List<Row> rows = List.copyOf(batch);
        java.util.Map<String, String> reached = java.util.Map.copyOf(positions);
        batch.clear();
        batchBytes = 0;
        positions.clear();
        write(rows, reached);
        // written: the large values on the worker's disk are not needed any more
        for (Row row : rows) {
            for (int i = 0; i < row.arity(); i++) {
                if (row.get(i) instanceof org.devlive.pipeforge.api.row.LobRef lob) {
                    lob.release();
                }
            }
        }
    }

    // ------------------------------------------------------------------ progress

    @Override
    public boolean startProgress(String runId, String nodeId) {
        if (config.progressTable() == JdbcProgressMode.OFF) {
            return false;
        }
        try {
            Connection open = connection();
            TableId physical = JdbcSchemas.describe(
                            open, dialect, target, config.connection().target())
                    .physical();
            progress = JdbcProgressTable.open(open, dialect, physical, config.progressTableName(), runId, nodeId);
            return true;
        } catch (SQLException | RuntimeException e) {
            rollback();
            if (config.progressTable() == JdbcProgressMode.ON) {
                throw e instanceof SQLException failure
                        ? JdbcErrors.of(failure, dialect, config.connection(), false, target, config.node(), false)
                        : (RuntimeException) e;
            }
            LOG.warn(
                    "{}: no progress table {} ({}); after a failure the rows since the last checkpoint are written"
                            + " again",
                    config.node(),
                    config.progressTableName(),
                    e instanceof SQLException failure ? JdbcErrors.reason(failure) : e.getMessage());
            return false;
        }
    }

    @Override
    public void progress(String splitId, String position) {
        positions.put(splitId, position);
        recorded.add(splitId);
        if (batch.size() >= config.batchSize()) {
            flush();
        }
    }

    @Override
    public java.util.Map<String, String> recordedProgress(java.util.Collection<String> splitIds) throws SQLException {
        JdbcProgressTable table = progress;
        if (table == null) {
            return java.util.Map.of();
        }
        Connection open = connection();
        java.util.Map<String, String> found = table.recorded(open, splitIds);
        open.commit();
        // this writer goes on with them: it forgets them once it is done, also those it reads no more of
        recorded.addAll(found.keySet());
        return found;
    }

    @Override
    public void forgetProgress() throws SQLException {
        JdbcProgressTable table = progress;
        if (table == null || recorded.isEmpty()) {
            return;
        }
        Connection open = connection();
        table.forget(open, recorded);
        open.commit();
        recorded.clear();
    }

    // ------------------------------------------------------------------ writing

    /** Writes {@code rows} and the positions they reach, retrying and splitting as the class describes. */
    private void write(List<Row> rows, java.util.Map<String, String> reached) {
        for (int attempt = 0; ; attempt++) {
            try {
                execute(rows, reached);
                return;
            } catch (SQLException e) {
                rollback();
                JdbcErrorKind kind = dialect.classify(e);
                if (kind == JdbcErrorKind.DATA && !rows.isEmpty()) {
                    bisect(rows, e);
                    // the good rows are written; the positions follow in a transaction of their own
                    write(List.of(), reached);
                    return;
                }
                boolean retry = (kind == JdbcErrorKind.TRANSIENT || kind == JdbcErrorKind.CONNECTION)
                        && attempt < config.maxRetries();
                if (!retry) {
                    throw JdbcErrors.of(e, dialect, config.connection(), false, target, config.node(), false);
                }
                if (kind == JdbcErrorKind.CONNECTION) {
                    session.reset();
                }
                retries++;
                long wait = config.retryBackoff().toMillis() << Math.min(attempt, 20);
                LOG.warn(
                        "{}: a batch of {} rows failed, retry {} of {} in {} ms: {}",
                        config.node(),
                        rows.size(),
                        attempt + 1,
                        config.maxRetries(),
                        wait,
                        JdbcErrors.reason(e));
                sleep(wait);
            }
        }
    }

    /** A batch with bad rows: halves until the bad rows are single, each reported. */
    private void bisect(List<Row> rows, SQLException error) {
        if (rows.size() == 1) {
            context.reportBadRow(rows.get(0), JdbcErrors.reason(error));
            return;
        }
        splits++;
        int half = rows.size() / 2;
        write(rows.subList(0, half), java.util.Map.of());
        write(rows.subList(half, rows.size()), java.util.Map.of());
    }

    private void execute(List<Row> rows, java.util.Map<String, String> reached) throws SQLException {
        Connection open = connection();
        if (!rows.isEmpty()) {
            PreparedStatement statement = insert;
            if (statement == null || insertGeneration != session.generation()) {
                closeStatement();
                JdbcSink.Target target = sink.target(open, input, context.rollbackMode(), context.runId());
                runId = target.runId();
                JdbcTypeConverter types = dialect.types(config.types());
                List<JdbcValueWriter> made = new ArrayList<>();
                for (int i = 0; i < input.columns().size(); i++) {
                    made.add(types.valueWriter(
                            input.columns().get(i), target.natives().get(i)));
                }
                writers = made;
                statement = open.prepareStatement(target.insert());
                insert = statement;
                insertGeneration = session.generation();
            }
            try (JdbcStreams streams = JdbcStreams.open()) {
                for (Row row : rows) {
                    for (int i = 0; i < writers.size(); i++) {
                        writers.get(i).write(statement, i + 1, row.get(i));
                    }
                    if (runId != null) {
                        // delete-by-run: the rows of the run carry its ID
                        statement.setString(writers.size() + 1, runId);
                    }
                    statement.addBatch();
                }
                statement.executeBatch();
            }
        }
        JdbcProgressTable table = progress;
        if (table != null) {
            table.record(open, reached);
        }
        open.commit();
    }

    private Connection connection() throws SQLException {
        return session.connection();
    }

    private void rollback() {
        Connection open = session.current();
        PreparedStatement statement = insert;
        try {
            if (statement != null) {
                statement.clearBatch();
            }
            if (open != null) {
                open.rollback();
            }
        } catch (SQLException e) {
            // a broken connection: it is opened again for the retry
            session.reset();
        }
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting to retry a batch", e);
        }
    }

    /** Batches tried again after a transient failure. */
    long retries() {
        return retries;
    }

    /** Failed batches split in halves to find bad rows. */
    long splits() {
        return splits;
    }

    /** A failed batch is rolled back: it leaves no rows behind and can be split to find bad rows. */
    @Override
    public boolean failedWritesLeaveNoRows() {
        return true;
    }

    private void closeStatement() {
        PreparedStatement statement = insert;
        insert = null;
        if (statement != null) {
            try {
                statement.close();
            } catch (SQLException e) {
                LOG.debug("{}: closing a statement on a broken connection failed", config.node(), e);
            }
        }
    }

    /** Closes its statement, and the connection when it is the only writer that uses it. */
    @Override
    public void close() throws SQLException {
        closeStatement();
        if (ownsSession) {
            session.close();
        }
    }
}
