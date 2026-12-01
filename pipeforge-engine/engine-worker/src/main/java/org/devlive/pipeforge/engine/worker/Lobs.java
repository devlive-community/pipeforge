/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.worker;

import org.devlive.pipeforge.api.row.GenericRow;
import org.devlive.pipeforge.api.row.LobRef;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorScope;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.common.plugin.LobSupport;
import org.devlive.pipeforge.core.plan.PlannedNode;

/**
 * Hands rows to plugins that need every value in memory ({@code lob: inline-only}): their large
 * values are read whole first, and their files deleted. A row that would then be larger than
 * {@code task.max-row-bytes} is a bad row ({@code PF-DATA-0007}) before anything is read.
 */
final class Lobs {

    private Lobs() {}

    /** Whether {@code node}'s plugin takes large values as references. */
    static boolean streams(PlannedNode node) {
        return node.component().lob() == LobSupport.STREAMING;
    }

    /** {@code row} with its large values in memory; {@code row} itself when it has none. */
    static Row inline(Row row, long maxRowBytes, String node) {
        long large = 0;
        boolean any = false;
        for (int i = 0; i < row.arity(); i++) {
            if (row.get(i) instanceof LobRef lob) {
                any = true;
                // a string takes about two bytes a character on the heap
                large += lob.text() ? 2 * lob.length() : lob.length();
            }
        }
        if (!any) {
            return row;
        }
        long size = RowSize.estimate(row) + large;
        if (size > maxRowBytes) {
            throw PipeForgeException.of(ErrorCode.ROW_TOO_LARGE)
                    .param("table", String.valueOf(row.table()))
                    .param("bytes", size)
                    .param("setting", "task.max-row-bytes")
                    .param("limit", maxRowBytes)
                    .scope(ErrorScope.node(node))
                    .build();
        }
        Object[] values = new Object[row.arity()];
        for (int i = 0; i < values.length; i++) {
            Object value = row.get(i);
            if (value instanceof LobRef lob) {
                values[i] = lob.materialize();
                lob.release();
            } else {
                values[i] = value;
            }
        }
        return GenericRow.ofKind(row.table(), row.kind(), values);
    }
}
