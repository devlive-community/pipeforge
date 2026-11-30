/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.sink;

import java.util.List;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.row.TableId;

/** Opens the {@link TableWriter} of a table, for {@link MultiTableSinkWriter}. */
@Evolving
@FunctionalInterface
public interface TableWriterFactory<CommT, StateT> {

    /**
     * Opens the writer of {@code table}.
     *
     * @param restored the states its writer had in the checkpoint the run starts from; empty for a
     *     fresh start, and for a table the writer had not seen
     */
    TableWriter<CommT, StateT> open(TableId table, List<StateT> restored) throws Exception;
}
