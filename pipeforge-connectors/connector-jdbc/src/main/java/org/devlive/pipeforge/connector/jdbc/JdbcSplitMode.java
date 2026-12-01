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
    /**
     * Chunks of {@code chunk-size} rows along the primary key, of one or more integer or string
     * columns, probed as readers ask for them; the probing resumes after a restore.
     */
    PRIMARY_KEY_CHUNK,
    /**
     * One split per native partition (MySQL, PostgreSQL); a partition with more than {@code
     * partition.max-rows} rows by the statistics is cut further into ranges. A table without
     * partitions is split as with {@link #RANGE}.
     */
    PARTITION,
    /** One split per condition of {@code split.conditions}, as the user wrote them. */
    CUSTOM,
    /**
     * The first that fits: {@link #PARTITION} for a partitioned table, {@link #RANGE} with an integer
     * split column, {@link #PRIMARY_KEY_CHUNK} with a primary key of integers and strings, else
     * {@link #NONE}.
     */
    AUTO,
    /** The whole table, or the query, in one split. */
    NONE
}
