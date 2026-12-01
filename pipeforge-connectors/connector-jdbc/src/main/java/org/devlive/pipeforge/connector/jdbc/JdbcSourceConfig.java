/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.io.Serializable;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.TableId;
import org.jspecify.annotations.Nullable;

/**
 * The settings of a JDBC source node.
 *
 * @param connection how to connect
 * @param table the table to read, or {@code null} for a query or many tables
 * @param query the query to read, or {@code null} for tables
 * @param include with many tables: the patterns of the names to read; empty otherwise
 * @param exclude with many tables: the patterns of the names not to read
 * @param produced the name of the table the source produces: the table, or the node for a query
 * @param splitColumn the configured split column, or {@code null} for the primary key
 * @param splitMode how to split
 * @param splitCount how many ranges; 0 for four per reader
 * @param fetchSize rows per round trip
 * @param maxGroupRows rows with the same split column value after which a split gives up resuming
 *     exactly
 * @param node the node name, for errors
 * @param types the job's time zone and the type options of the node
 * @param tableOptions what {@code table-options} overrides, by the qualified name of the table
 * @param tableOrder in which order the tables are read
 * @param failurePolicy what to do with a table that cannot be read
 * @param chunkSize rows per chunk of {@code split.mode: primary-key-chunk}
 * @param preCount whether the rows are counted when the run starts instead of taken from statistics
 * @param conditions the WHERE conditions of {@code split.mode: custom}; empty without them
 * @param partitionMaxRows rows above which a partition is cut into ranges
 * @param reinterpret the charset text columns are decoded with from their stored bytes, or {@code
 *     null}
 * @param charsetPolicy what to do with bytes it cannot decode
 */
public record JdbcSourceConfig(
        JdbcConnectionConfig connection,
        @Nullable TableId table,
        @Nullable String query,
        java.util.List<String> include,
        java.util.List<String> exclude,
        TableId produced,
        @Nullable String splitColumn,
        JdbcSplitMode splitMode,
        int splitCount,
        int fetchSize,
        int maxGroupRows,
        String node,
        JdbcTypeSettings types,
        java.util.Map<String, JdbcTableOptions> tableOptions,
        JdbcTableOrder tableOrder,
        JdbcTableFailurePolicy failurePolicy,
        boolean preCount,
        int chunkSize,
        java.util.List<String> conditions,
        long partitionMaxRows,
        @Nullable String reinterpret,
        JdbcCharsetPolicy charsetPolicy)
        implements Serializable {

    public JdbcSourceConfig {
        conditions = java.util.List.copyOf(conditions);
        include = java.util.List.copyOf(include);
        exclude = java.util.List.copyOf(exclude);
        // kept in the order written, which errors name
        tableOptions = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(tableOptions));
    }

    /** The overrides of {@code table}; none when {@code table-options} does not name it. */
    public JdbcTableOptions optionsOf(@Nullable TableId table) {
        return table == null ? JdbcTableOptions.NONE : JdbcTableOptions.of(tableOptions, table);
    }

    /** The split column of {@code table}: its override, else the node's. */
    public @Nullable String splitColumn(@Nullable TableId table) {
        String own = optionsOf(table).splitColumn();
        return own != null ? own : splitColumn;
    }

    /** The split mode of {@code table}: its override, else the node's. */
    public JdbcSplitMode splitMode(@Nullable TableId table) {
        JdbcSplitMode own = optionsOf(table).splitMode();
        return own != null ? own : splitMode;
    }

    /** The number of ranges of {@code table}: its override, else the node's. */
    public int splitCount(@Nullable TableId table) {
        Integer own = optionsOf(table).splitCount();
        return own != null ? own : splitCount;
    }

    /** The fetch size of {@code table}: its override, else the node's. */
    public int fetchSize(@Nullable TableId table) {
        Integer own = optionsOf(table).fetchSize();
        return own != null ? own : fetchSize;
    }

    /** Whether a table that cannot be read is skipped. */
    public boolean skipsFailedTables() {
        return failurePolicy == JdbcTableFailurePolicy.SKIP;
    }

    /** Whether the source reads the tables {@code tables.include} selects. */
    public boolean manyTables() {
        return !include.isEmpty();
    }

    /** The settings of a node of a job in UTC. */
    public static JdbcSourceConfig of(ReadonlyConfig config, JdbcDialect dialect, String node) {
        return of(config, dialect, node, java.time.ZoneId.of("UTC"));
    }

    /** The settings of a node of a job in time zone {@code zone}. */
    public static JdbcSourceConfig of(ReadonlyConfig config, JdbcDialect dialect, String node, java.time.ZoneId zone) {
        String table = config.get(JdbcOptions.TABLE);
        TableId id = table == null ? null : TableId.parse(table);
        return new JdbcSourceConfig(
                JdbcConnectionConfig.of(config, dialect, node),
                id,
                config.get(JdbcOptions.QUERY),
                config.getOptional(JdbcOptions.TABLES_INCLUDE).orElse(java.util.List.of()),
                config.get(JdbcOptions.TABLES_EXCLUDE),
                id != null ? id : TableId.of(node),
                config.get(JdbcOptions.SPLIT_COLUMN),
                config.get(JdbcOptions.SPLIT_MODE),
                config.get(JdbcOptions.SPLIT_COUNT),
                config.get(JdbcOptions.FETCH_SIZE),
                config.get(JdbcOptions.RESUME_MAX_GROUP_ROWS),
                node,
                JdbcTypeSettings.of(config, zone),
                JdbcTableOptions.parse(
                        config.getOptional(JdbcOptions.TABLE_OPTIONS).orElse(java.util.Map.of()), node),
                config.get(JdbcOptions.TABLE_ORDER),
                config.get(JdbcOptions.TABLE_FAILURE_POLICY),
                config.get(JdbcOptions.PRE_COUNT),
                config.get(JdbcOptions.CHUNK_SIZE),
                config.getOptional(JdbcOptions.SPLIT_CONDITIONS).orElse(java.util.List.of()),
                config.get(JdbcOptions.PARTITION_MAX_ROWS),
                reinterpret(config, dialect, node),
                config.get(JdbcOptions.CHARSET_ON_ERROR));
    }

    /** The charset of {@code charset.reinterpret}, checked: Java knows it and the dialect can read bytes. */
    private static @Nullable String reinterpret(ReadonlyConfig config, JdbcDialect dialect, String node) {
        String name = config.get(JdbcOptions.CHARSET_REINTERPRET);
        if (name == null) {
            return null;
        }
        JdbcCharsets.charset(name, JdbcOptions.CHARSET_REINTERPRET.key(), node);
        if (dialect.rawText("c") == null) {
            throw org.devlive.pipeforge.common.error.PipeForgeException.of(
                            org.devlive.pipeforge.common.error.ErrorCode.OPTION_INVALID)
                    .param("option", JdbcOptions.CHARSET_REINTERPRET.key())
                    .param("node", node)
                    .param("value", name)
                    .param("reason", dialect.name() + " cannot read the stored bytes of text; the driver decodes it")
                    .build();
        }
        return name;
    }
}
