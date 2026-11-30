/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.rpc;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * What one task did with one table at one of its nodes, since it started: cumulative, like the
 * other task metrics.
 *
 * @param node the source or sink of the chain
 * @param table the qualified name of the table
 * @param rows the rows the source read, or the sink wrote, of the table
 * @param failedBatches the batches of the table the sink could not write
 * @param errorCode the code of the last error of the table, or {@code null}
 * @param errorMessage its message
 * @param skipped whether the plugin left the table out ({@code table.failure-policy: skip})
 */
public record TableSnapshot(
        String node,
        String table,
        long rows,
        long failedBatches,
        @Nullable String errorCode,
        @Nullable String errorMessage,
        boolean skipped) {

    public TableSnapshot {
        Objects.requireNonNull(node, "node");
        Objects.requireNonNull(table, "table");
    }
}
