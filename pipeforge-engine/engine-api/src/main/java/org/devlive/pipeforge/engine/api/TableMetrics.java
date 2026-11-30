/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.api;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * The metrics of one table at one source or sink: the rows a source read of it or a sink wrote to
 * it, summed over the tasks of the node.
 *
 * @param node the source or sink
 * @param table the qualified name of the table
 * @param rows the rows read (a source) or written (a sink)
 * @param rowsPerSecond the rate of {@code rows} over the last seconds; 0 once the run ended
 * @param failedBatches batches of the table the sink could not write
 * @param errorCode the code of the last error of the table, or {@code null}
 * @param errorMessage its message
 * @param state where the table stands
 */
public record TableMetrics(
        String node,
        String table,
        long rows,
        double rowsPerSecond,
        long failedBatches,
        @Nullable String errorCode,
        @Nullable String errorMessage,
        State state) {

    /** Where a table stands in a run. */
    public enum State {
        /** No row of it was read or written yet. */
        WAITING,
        /** Rows of it are read or written. */
        RUNNING,
        /** The run succeeded: every row of it was read or written. */
        FINISHED,
        /** The run failed, or the table had an error that failed it. */
        FAILED,
        /** Left out under {@code table.failure-policy: skip}. */
        SKIPPED
    }

    public TableMetrics {
        Objects.requireNonNull(node, "node");
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(state, "state");
    }
}
