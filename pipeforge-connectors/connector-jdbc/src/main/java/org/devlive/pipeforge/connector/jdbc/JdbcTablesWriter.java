/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.sink.MultiTableSinkWriter;
import org.devlive.pipeforge.api.sink.SinkWriter;
import org.devlive.pipeforge.api.sink.TableWriter;
import org.devlive.pipeforge.api.sink.WriterContext;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.common.error.ErrorCategory;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The writer of a JDBC sink of many tables: a {@link JdbcBatchWriter} per table, each with its own
 * insert statement and batches, in a {@link MultiTableSinkWriter} pool. All of them use one
 * connection ({@link JdbcSession}), so that the pool bounds statements, not connections. The JDBC
 * sink has no committables and no state, so checkpoints only flush the tables.
 *
 * <p>Under {@code table.failure-policy: skip} an error about a table, such as a missing table or
 * column or a statement the database refuses, leaves the table out; a lost connection, a transient
 * error that outlasts the retries, and mistakes in the options fail the job. Bad rows go to the
 * dirty data policy as they do for one table.
 */
final class JdbcTablesWriter implements SinkWriter<Void, Void> {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcTablesWriter.class);

    private final JdbcSession session;
    private final MultiTableSinkWriter<Void, Void> tables;

    JdbcTablesWriter(JdbcSink sink, WriterContext context, List<CatalogTable> inputs) {
        JdbcSinkConfig config = sink.config();
        this.session = new JdbcSession(config, sink.dialect(), context.classLoader());
        Map<TableId, CatalogTable> byId = new HashMap<>();
        inputs.forEach(input -> byId.put(input.id(), input));
        this.tables = new MultiTableSinkWriter<>(
                (table, states) -> {
                    CatalogTable input = byId.get(table);
                    if (input == null) {
                        throw new IllegalStateException(config.node() + " received a row of " + table.toQualifiedName()
                                + ", which is not one of its input tables");
                    }
                    return new Table(new JdbcBatchWriter(sink, context, input, session, false));
                },
                config.tables(),
                List.of(),
                JdbcTablesWriter::aboutTheTable,
                (table, error) -> {
                    LOG.warn(
                            "{} leaves out table {} (table.failure-policy: skip): {}",
                            config.node(),
                            table.toQualifiedName(),
                            error.getMessage());
                    context.reportTableSkipped(table, error);
                },
                System::currentTimeMillis);
    }

    /**
     * Whether an error of a table's writer is about the table: not a lost connection, a transient
     * error, a mistake in the options or an error of the engine.
     */
    static boolean aboutTheTable(Exception error) {
        if (!(error instanceof PipeForgeException failure)) {
            return false;
        }
        if (failure.kind() == org.devlive.pipeforge.common.error.ErrorKind.TRANSIENT) {
            return false;
        }
        ErrorCategory category = failure.code().category();
        return category != ErrorCategory.CONN
                && category != ErrorCategory.AUTH
                && category != ErrorCategory.CONF
                && category != ErrorCategory.SYS;
    }

    /** One table: a batch writer on the shared connection. */
    private record Table(JdbcBatchWriter writer) implements TableWriter<Void, Void> {
        @Override
        public void write(Row row) {
            writer.write(row);
        }

        @Override
        public void flush() {
            writer.flush();
        }

        @Override
        public boolean failedWritesLeaveNoRows() {
            return true;
        }

        @Override
        public void close() throws SQLException {
            writer.close();
        }
    }

    @Override
    public void write(Row row) throws Exception {
        tables.write(row);
    }

    @Override
    public void flush() throws Exception {
        tables.flush();
    }

    /** Flushes every open table: the rows are committed, so there is nothing to commit later. */
    @Override
    public Optional<Void> prepareCommit(long checkpointId) throws Exception {
        tables.prepareCommit(checkpointId);
        return Optional.empty();
    }

    /** A failed batch is rolled back: it leaves no rows behind and can be split to find bad rows. */
    @Override
    public boolean failedWritesLeaveNoRows() {
        return true;
    }

    /** The tables open now, the one used longest ago first. */
    List<TableId> openTables() {
        return tables.openTables();
    }

    @Override
    public void close() throws Exception {
        try {
            tables.close();
        } finally {
            session.close();
        }
    }
}
