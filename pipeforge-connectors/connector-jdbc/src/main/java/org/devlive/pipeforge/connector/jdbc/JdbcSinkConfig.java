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
import org.devlive.pipeforge.api.sink.MultiTableOptions;
import org.jspecify.annotations.Nullable;

/**
 * The settings of a JDBC sink node.
 *
 * @param connection how to connect
 * @param table the table to write into; with many tables, a pattern of {@code ${db}}, {@code
 *     ${schema}} and {@code ${table}} that names each target after its input table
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
 * @param tables the table writers of a sink of many tables
 * @param charsetPolicy what to do with characters a target column cannot hold
 * @param batchBytes the bytes of the values of a batch, at most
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
        @Nullable String ddlTemplate,
        MultiTableOptions.Settings tables,
        JdbcCharsetPolicy charsetPolicy,
        long batchBytes)
        implements Serializable {

    private static final java.util.regex.Pattern VARIABLE = java.util.regex.Pattern.compile("\\$\\{(db|schema|table)}");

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
                config.getOptional(JdbcOptions.DDL_TEMPLATE).orElse(null),
                MultiTableOptions.Settings.of(config),
                config.get(JdbcOptions.CHARSET_ON_ERROR),
                config.get(JdbcOptions.BATCH_BYTES));
    }

    /** Whether {@code table} names each target after its input with {@code ${table}}. */
    public boolean namesTablesAfterInputs() {
        return table.toQualifiedName().contains("${table}");
    }

    /**
     * The target of {@code input}: {@code table} with {@code ${db}}, {@code ${schema}} and {@code
     * ${table}} replaced by the parts of the input's name. In a two-part name such as PostgreSQL's
     * {@code schema.table} the first part is both {@code ${db}} and {@code ${schema}}.
     *
     * @throws IllegalArgumentException when the input's name has no part a variable names
     */
    public TableId target(TableId input) {
        return new TableId(
                resolve(table.catalog(), input),
                resolve(table.database(), input),
                resolve(table.schema(), input),
                java.util.Objects.requireNonNull(resolve(table.table(), input)));
    }

    private static @Nullable String resolve(@Nullable String part, TableId input) {
        if (part == null) {
            return null;
        }
        java.util.regex.Matcher matcher = VARIABLE.matcher(part);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String value =
                    switch (matcher.group(1)) {
                        case "db" -> input.database();
                            // a two-part name has its schema where a database would be, as the dialects read it
                        case "schema" -> input.schema() != null ? input.schema() : input.database();
                        default -> input.table();
                    };
            if (value == null) {
                throw new IllegalArgumentException("table " + input.toQualifiedName() + " has no " + matcher.group(1)
                        + " for ${" + matcher.group(1) + "}");
            }
            matcher.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(value));
        }
        matcher.appendTail(out);
        return out.toString();
    }
}
