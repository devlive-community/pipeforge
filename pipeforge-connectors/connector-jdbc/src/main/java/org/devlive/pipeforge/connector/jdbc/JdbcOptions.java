/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.time.Duration;
import java.util.List;
import org.devlive.pipeforge.api.option.Option;
import org.devlive.pipeforge.api.option.OptionRule;
import org.devlive.pipeforge.api.option.Options;

/**
 * The options JDBC sources and sinks share. A plugin builds its rule from them with {@link
 * #sourceRule} and {@link #sinkRule}, and adds its own.
 */
public final class JdbcOptions {

    /** The namespace of driver properties, passed to the driver as they are. */
    public static final String PROPERTIES = "jdbc.properties";

    public static final Option<String> URL =
            Options.key("url").stringType().noDefault().withDescription("The JDBC URL of the database");

    public static final Option<String> USERNAME = Options.key("username")
            .stringType()
            .noDefault()
            .withDescription("The user the connection logs in as")
            .withDeprecatedKeys("user");

    public static final Option<String> PASSWORD = Options.key("password")
            .stringType()
            .noDefault()
            .withDescription("The password of the user")
            .withSensitive(true);

    public static final Option<String> DRIVER = Options.key("driver")
            .stringType()
            .noDefault()
            .withDescription("The class of the JDBC driver; found from the URL when not set");

    public static final Option<String> TABLE = Options.key("table")
            .stringType()
            .noDefault()
            .withDescription("The table, e.g. shop.orders; the database or schema part follows the dialect");

    public static final Option<String> QUERY = Options.key("query")
            .stringType()
            .noDefault()
            .withDescription("A query whose result is read instead of a table, in one split");

    public static final Option<List<String>> TABLES_INCLUDE = Options.key("tables.include")
            .listType()
            .noDefault()
            .withDescription(
                    "Regular expressions of qualified table names, e.g. shop\\..*; every matching table is read");

    public static final Option<List<String>> TABLES_EXCLUDE = Options.key("tables.exclude")
            .listType()
            .defaultValue(List.of())
            .withDescription("Regular expressions of qualified table names that tables.include does not read");

    public static final Option<java.util.Map<String, String>> TABLE_OPTIONS = Options.key("table-options")
            .mapType()
            .noDefault()
            .withDescription("Options of single tables of a source of many tables, by database.table:"
                    + " split.column, split.mode, split.count and fetch-size, e.g. {\"shop.order_item\":"
                    + " {split.column: id}}");

    public static final Option<Boolean> PRE_COUNT = Options.key("pre-count")
            .booleanType()
            .defaultValue(false)
            .withDescription("Count the rows of the tables (SELECT COUNT(*)) when the run starts, for an exact"
                    + " progress; by default the database's statistics give an estimate, which costs nothing");

    public static final Option<JdbcTableOrder> TABLE_ORDER = Options.key("table-order")
            .enumType(JdbcTableOrder.class)
            .defaultValue(JdbcTableOrder.SIZE_DESC)
            .withDescription("The order in which a source of many tables reads them: size-desc (the largest first,"
                    + " by the database's statistics) or name");

    public static final Option<JdbcTableFailurePolicy> TABLE_FAILURE_POLICY = Options.key("table.failure-policy")
            .enumType(JdbcTableFailurePolicy.class)
            .defaultValue(JdbcTableFailurePolicy.FAIL)
            .withDescription("What a source of many tables does with a table it cannot read: fail the job, or"
                    + " skip it and read the others");

    public static final Option<String> SPLIT_COLUMN = Options.key("split.column")
            .stringType()
            .noDefault()
            .withDescription("An integer column to split the table by; the primary key when it is one integer column");

    public static final Option<JdbcSplitMode> SPLIT_MODE = Options.key("split.mode")
            .enumType(JdbcSplitMode.class)
            .defaultValue(JdbcSplitMode.RANGE)
            .withDescription(
                    "range: equal ranges of an integer split column between its MIN and MAX; sampling: ranges of"
                            + " about the same rows, cut at the quantiles of an integer or string column the source samples;"
                            + " primary-key-chunk: chunks of chunk-size rows along the primary key, probed while"
                            + " reading; partition: one split per native partition, large ones cut into ranges;"
                            + " custom: one split per condition of split.conditions; auto: partition, range,"
                            + " primary-key-chunk or none, the first that fits the table; none: one split");

    public static final Option<List<String>> SPLIT_CONDITIONS = Options.key("split.conditions")
            .listType()
            .noDefault()
            .withDescription("With split.mode: custom, the WHERE conditions of the splits, one split each, e.g."
                    + " [\"region = 'EU'\", \"region <> 'EU' OR region IS NULL\"]; together they must match every"
                    + " row exactly once");

    public static final Option<Long> PARTITION_MAX_ROWS = Options.key("partition.max-rows")
            .longType()
            .defaultValue(1_000_000L)
            .withRange(1L, null)
            .withDescription("With split.mode: partition, a partition with more rows by the database's statistics is"
                    + " cut into ranges of the split column of about this many rows each");

    public static final Option<String> CHARSET = Options.key("charset")
            .stringType()
            .noDefault()
            .withDescription("The character set of the connection, as Java names it (UTF-8, GBK, ...), for a database"
                    + " whose driver takes one; by default the dialect's (UTF-8 for MySQL)");

    public static final Option<String> CHARSET_REINTERPRET = Options.key("charset.reinterpret")
            .stringType()
            .noDefault()
            .withDescription("Read text columns as their stored bytes and decode them with this charset, for text"
                    + " kept in the wrong charset, such as GBK or UTF-8 bytes in a MySQL latin1 column");

    public static final Option<JdbcCharsetPolicy> CHARSET_ON_ERROR = Options.key("charset.on-error")
            .enumType(JdbcCharsetPolicy.class)
            .defaultValue(JdbcCharsetPolicy.REPLACE)
            .withDescription(
                    "What to do with bytes that charset.reinterpret cannot decode, or characters a target column"
                            + " cannot hold: fail the row (PF-DATA-0008), replace them (U+FFFD when reading, ? when writing)"
                            + " or skip them; replaced and skipped characters count in charsetReplacements");

    public static final Option<Long> BATCH_BYTES = Options.key("batch-bytes")
            .longType()
            .defaultValue(8L * 1024 * 1024)
            .withRange(1L, null)
            .withDescription("The bytes of the values of a batch, at most: a batch is written when it has batch-size"
                    + " rows or this many bytes, so that batches of large values stay small");

    public static final Option<Integer> CHUNK_SIZE = Options.key("chunk-size")
            .intType()
            .defaultValue(10_000)
            .withDescription("Rows per chunk with split.mode: primary-key-chunk")
            .withRange(1, 10_000_000);

    public static final Option<Integer> SPLIT_COUNT = Options.key("split.count")
            .intType()
            .defaultValue(0)
            .withRange(0, 100_000)
            .withDescription("How many ranges to make; 0 for four per reader");

    public static final Option<Integer> FETCH_SIZE = Options.key("fetch-size")
            .intType()
            .defaultValue(1000)
            .withRange(1, null)
            .withDescription("Rows the driver fetches per round trip while it streams a split");

    public static final Option<Integer> RESUME_MAX_GROUP_ROWS = Options.key("resume.max-group-rows")
            .intType()
            .defaultValue(100_000)
            .withRange(1, null)
            .withDescription(
                    "Rows with the same split column value a reader keeps together so that a split resumes"
                            + " exactly; a larger group lets a checkpoint fall inside it, and the split then resumes before it");

    public static final Option<JdbcProgressMode> PROGRESS_TABLE = Options.key("resume.progress-table")
            .enumType(JdbcProgressMode.class)
            .defaultValue(JdbcProgressMode.AUTO)
            .withDescription(
                    "Record in the target, with the rows, how far each split of the source was written, so that"
                            + " a restart does not write rows again: auto, on or off");

    public static final Option<String> PROGRESS_TABLE_NAME = Options.key("resume.progress-table-name")
            .stringType()
            .defaultValue(JdbcTables.PROGRESS_TABLE)
            .withDescription("The progress table, in the schema of the target table");

    public static final Option<java.util.Map<String, String>> CREATE_TABLE_OPTIONS = Options.key("create-table-options")
            .mapType()
            .noDefault()
            .withDescription("Table options of a table the sink creates, as the dialect names them, e.g. {engine:"
                    + " InnoDB, row_format: DYNAMIC} for MySQL");

    public static final Option<String> DDL_TEMPLATE = Options.key("ddl-template")
            .stringType()
            .noDefault()
            .withDescription("The CREATE TABLE statement of a table the sink creates, instead of the dialect's:"
                    + " ${table}, ${columns}, ${primaryKey} and ${comment} are replaced by the quoted name, the"
                    + " column definitions, the primary key clause (or nothing) and the table comment as a"
                    + " string literal");

    /** The options of a sink that prepares its table: the save modes, table options and the template. */
    public static final java.util.List<Option<?>> SAVE_MODES = java.util.List.of(
            org.devlive.pipeforge.api.capability.SaveModeOptions.SAVE_MODE,
            org.devlive.pipeforge.api.capability.SaveModeOptions.DATA_SAVE_MODE,
            CREATE_TABLE_OPTIONS,
            DDL_TEMPLATE);

    public static final Option<Integer> BATCH_SIZE = Options.key("batch-size")
            .intType()
            .defaultValue(1000)
            .withRange(1, null)
            .withDescription("Rows written in one batch and one transaction");

    public static final Option<Integer> MAX_RETRIES = Options.key("max-retries")
            .intType()
            .defaultValue(3)
            .withRange(0, 100)
            .withDescription("How often a batch that failed for a transient reason is tried again");

    public static final Option<Duration> RETRY_BACKOFF = Options.key("retry-backoff")
            .durationType()
            .defaultValue(Duration.ofSeconds(1))
            .withDescription("The wait before the first retry; it doubles with every retry");

    private JdbcOptions() {}

    /** The rule of a JDBC source: connection, table or query, splits; plus {@code extra}. */
    public static OptionRule.Builder sourceRule(Option<?>... extra) {
        return OptionRule.builder()
                .required(URL)
                .exclusive(TABLE, QUERY, TABLES_INCLUDE)
                .optional(USERNAME, PASSWORD, DRIVER, TABLES_EXCLUDE, SPLIT_COLUMN, SPLIT_MODE, SPLIT_COUNT, FETCH_SIZE)
                .optional(
                        RESUME_MAX_GROUP_ROWS, TABLE_OPTIONS, TABLE_ORDER, TABLE_FAILURE_POLICY, PRE_COUNT, CHUNK_SIZE)
                .optional(SPLIT_CONDITIONS, PARTITION_MAX_ROWS)
                .optional(CHARSET, CHARSET_REINTERPRET, CHARSET_ON_ERROR)
                .optional(org.devlive.pipeforge.api.type.TypeOptions.SOURCE.toArray(Option<?>[]::new))
                .optional(extra)
                .nativeNamespaces(PROPERTIES);
    }

    /** The rule of a JDBC sink: connection, table, batches; plus {@code extra}. */
    public static OptionRule.Builder sinkRule(Option<?>... extra) {
        return OptionRule.builder()
                .required(URL, TABLE)
                .optional(USERNAME, PASSWORD, DRIVER, BATCH_SIZE, MAX_RETRIES, RETRY_BACKOFF)
                .optional(PROGRESS_TABLE, PROGRESS_TABLE_NAME)
                .optional(CHARSET, CHARSET_ON_ERROR, BATCH_BYTES)
                .optional(org.devlive.pipeforge.api.type.TypeOptions.SINK.toArray(Option<?>[]::new))
                .optional(extra)
                .nativeNamespaces(PROPERTIES);
    }
}
