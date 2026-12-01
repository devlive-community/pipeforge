/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.capability;

import org.devlive.pipeforge.api.annotation.Evolving;

/**
 * Source capability: the rows the source will read in all, for the progress and the time left of a
 * run (parallel batch design, section 6). The engine asks once, on the job master, when the run
 * starts; the answer may take a query, so a source keeps it cheap unless the user asked for an
 * exact count.
 */
@Evolving
public interface SupportsRowCount {

    /** How a source knows its rows. */
    enum RowCountSource {
        /** Counted before reading, e.g. {@code SELECT COUNT(*)}: exact when it was taken. */
        PRECOUNT,
        /** The system's statistics: cheap, and off by as much as they are out of date. */
        STATISTICS
    }

    /** The rows the source will read in all, or -1 when it does not know. */
    long estimatedRowCount();

    /** Where {@link #estimatedRowCount()} comes from. */
    default RowCountSource rowCountSource() {
        return RowCountSource.STATISTICS;
    }
}
