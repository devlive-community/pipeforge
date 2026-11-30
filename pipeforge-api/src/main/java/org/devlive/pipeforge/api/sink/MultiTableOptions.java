/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.sink;

import java.time.Duration;
import java.util.List;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.option.Option;
import org.devlive.pipeforge.api.option.Options;
import org.devlive.pipeforge.api.option.ReadonlyConfig;

/**
 * The options of a sink that writes many tables with {@link MultiTableSinkWriter}: how many table
 * writers stay open, how long an idle one stays open, and what a table that fails does to the job.
 * {@code env.sink.max-open-tables} and the like set them for every sink of a job.
 */
@Evolving
public final class MultiTableOptions {

    /** What a sink does when the writer of one table fails. */
    public enum TableFailurePolicy {
        /** The job fails. */
        FAIL,
        /** The table is left out; the other tables are written. */
        SKIP
    }

    public static final Option<Integer> MAX_OPEN_TABLES = Options.key("max-open-tables")
            .intType()
            .defaultValue(64)
            .withDescription("How many table writers a sink task keeps open; opening one more flushes and closes"
                    + " the one used longest ago")
            .withRange(1, 100_000);

    public static final Option<Duration> TABLE_WRITER_IDLE = Options.key("table-writer-idle")
            .durationType()
            .defaultValue(Duration.ofMinutes(10))
            .withDescription(
                    "How long a table writer that receives no rows stays open before it is flushed and" + " closed");

    public static final Option<TableFailurePolicy> TABLE_FAILURE_POLICY = Options.key("table.failure-policy")
            .enumType(TableFailurePolicy.class)
            .defaultValue(TableFailurePolicy.FAIL)
            .withDescription("What a sink of many tables does when the writer of one table fails: fail the job, or"
                    + " skip the table and write the others");

    /** The options of a sink that writes many tables. */
    public static final List<Option<?>> ALL = List.of(MAX_OPEN_TABLES, TABLE_WRITER_IDLE, TABLE_FAILURE_POLICY);

    /**
     * The settings of a node.
     *
     * @param maxOpenTables how many table writers stay open
     * @param idle how long an idle one stays open
     * @param failurePolicy what a table that fails does
     */
    public record Settings(int maxOpenTables, Duration idle, TableFailurePolicy failurePolicy)
            implements java.io.Serializable {

        public static final Settings DEFAULT = new Settings(64, Duration.ofMinutes(10), TableFailurePolicy.FAIL);

        public static Settings of(ReadonlyConfig config) {
            return new Settings(
                    config.get(MAX_OPEN_TABLES), config.get(TABLE_WRITER_IDLE), config.get(TABLE_FAILURE_POLICY));
        }
    }

    private MultiTableOptions() {}
}
