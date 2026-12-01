/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

/** How a JDBC source splits a table. */
public enum JdbcSplitMode {
    /** Ranges of an integer column between its minimum and maximum, plus one for its NULLs. */
    RANGE,
    /**
     * Cut points at the quantiles of the split column, sampled from the source: ranges of about
     * the same rows however the values spread; integer or string columns, compared by the source.
     */
    SAMPLING,
    /** The whole table, or the query, in one split. */
    NONE
}
