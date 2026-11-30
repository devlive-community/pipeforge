/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.io.Serializable;
import java.time.Duration;
import java.util.Map;
import org.devlive.pipeforge.api.capability.SaveModeOptions;
import org.devlive.pipeforge.api.capability.SupportsSaveMode;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.TableId;
import org.jspecify.annotations.Nullable;

/**
 * The settings of a JDBC sink node.
 *
 * @param connection how to connect
 * @param table the table to write into
 * @param batchSize rows per batch and transaction
 * @param maxRetries how often a batch that failed for a transient reason is tried again
 * @param retryBackoff the wait before the first retry; it doubles with every retry
 * @param progressTable whether to keep a progress table
 * @param progressTableName its name, in the schema of the target table
 * @param node the node name, for errors
 * @param types the job's time zone and the type options of the node
 * @param saveMode what to do with the target table, for a sink with save modes
 * @param dataSaveMode what to do with its rows
 * @param tableOptions the options of a table the sink creates
 * @param ddlTemplate the statement that creates it instead of the dialect's, or {@code null}
 */
public record JdbcSinkConfig(
        JdbcConnectionConfig connection,
        TableId table,
        int batchSize,
        int maxRetries,
        Duration retryBackoff,
        JdbcProgressMode progressTable,
        String progressTableName,
        String node,
        JdbcTypeSettings types,
        SupportsSaveMode.SchemaSaveMode saveMode,
        SupportsSaveMode.DataSaveMode dataSaveMode,
        Map<String, String> tableOptions,
        @Nullable String ddlTemplate)
        implements Serializable {

    public JdbcSinkConfig {
        tableOptions = Map.copyOf(tableOptions);
    }

    /** The settings of a node of a job in UTC. */
    public static JdbcSinkConfig of(ReadonlyConfig config, JdbcDialect dialect, String node) {
        return of(config, dialect, node, java.time.ZoneId.of("UTC"));
    }

    /** The settings of a node of a job in time zone {@code zone}. */
    public static JdbcSinkConfig of(ReadonlyConfig config, JdbcDialect dialect, String node, java.time.ZoneId zone) {
        return new JdbcSinkConfig(
                JdbcConnectionConfig.of(config, dialect, node),
                TableId.parse(config.get(JdbcOptions.TABLE)),
                config.get(JdbcOptions.BATCH_SIZE),
                config.get(JdbcOptions.MAX_RETRIES),
                config.get(JdbcOptions.RETRY_BACKOFF),
                config.get(JdbcOptions.PROGRESS_TABLE),
                config.get(JdbcOptions.PROGRESS_TABLE_NAME),
                node,
                JdbcTypeSettings.of(config, zone),
                config.get(SaveModeOptions.SAVE_MODE),
                config.get(SaveModeOptions.DATA_SAVE_MODE),
                config.getOptional(JdbcOptions.CREATE_TABLE_OPTIONS).orElse(Map.of()),
                config.getOptional(JdbcOptions.DDL_TEMPLATE).orElse(null));
    }
}
