/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.sink;

import java.util.List;
import java.util.Optional;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.table.SchemaChangeEvent;

/**
 * Writes the rows of one table for a sink that writes many tables (multi-table routing design,
 * section 5). {@link MultiTableSinkWriter} opens one per table it receives rows of, hands each the
 * rows of its table, and closes it again when the pool of open writers is full or it has been idle.
 * The methods mean what they mean on {@link SinkWriter}, for the one table.
 */
@Evolving
public interface TableWriter<CommT, StateT> extends AutoCloseable {

    void write(Row row) throws Exception;

    default void applySchemaChange(SchemaChangeEvent event) throws Exception {
        throw new UnsupportedSchemaChangeException(event);
    }

    /** Writes buffered rows out. */
    void flush() throws Exception;

    /**
     * What the committer commits for this table after checkpoint {@code checkpointId}. A writer
     * closed between two checkpoints is prepared with the next checkpoint's ID; a writer that names
     * its transactions after the checkpoint includes the table in the name, since the table may be
     * opened again before that checkpoint.
     */
    default Optional<CommT> prepareCommit(long checkpointId) throws Exception {
        flush();
        return Optional.empty();
    }

    default List<StateT> snapshotState(long checkpointId) throws Exception {
        return List.of();
    }

    /** Whether a failed batch leaves no rows behind, so that it can be split to find bad rows. */
    default boolean failedWritesLeaveNoRows() {
        return false;
    }

    @Override
    default void close() throws Exception {}
}
