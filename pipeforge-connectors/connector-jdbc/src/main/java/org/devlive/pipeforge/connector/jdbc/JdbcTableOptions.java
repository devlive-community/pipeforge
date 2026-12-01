/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorScope;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/**
 * What {@code table-options} overrides for one table of a source of many tables: its split column,
 * split mode, number of ranges and fetch size; {@code null} keeps the node's.
 *
 * <pre>
 * table-options:
 *   "shop.order_item": { split.column: id, split.count: 64 }
 *   "shop.audit_log":  { split.mode: none, fetch-size: 10000 }
 * </pre>
 */
public record JdbcTableOptions(
        @Nullable String splitColumn,
        @Nullable JdbcSplitMode splitMode,
        @Nullable Integer splitCount,
        @Nullable Integer fetchSize)
        implements Serializable {

    /** The keys a table may override, in the order they are listed in errors. */
    public static final List<String> KEYS = List.of(
            JdbcOptions.SPLIT_COLUMN.key(),
            JdbcOptions.SPLIT_MODE.key(),
            JdbcOptions.SPLIT_COUNT.key(),
            JdbcOptions.FETCH_SIZE.key());

    static final JdbcTableOptions NONE = new JdbcTableOptions(null, null, null, null);

    /**
     * Reads {@code table-options} as the option gives it: nested maps flattened into keys such as
     * {@code shop.order_item.split.column}. The table is what comes before the key it overrides.
     *
     * @return the overrides by the qualified name of their table, in the order written
     * @throws PipeForgeException {@code PF-CONF-0002} for a key a table cannot override or a value
     *     that is not valid
     */
    public static Map<String, JdbcTableOptions> parse(Map<String, String> flattened, String node) {
        Map<String, Map<String, String>> byTable = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : flattened.entrySet()) {
            String key = KEYS.stream()
                    .filter(k -> entry.getKey().endsWith("." + k))
                    .findFirst()
                    .orElseThrow(() -> invalid(
                            node,
                            entry.getKey(),
                            "a table can override " + String.join(", ", KEYS) + "; write it as"
                                    + " \"database.table\": { split.column: id }"));
            String table = entry.getKey().substring(0, entry.getKey().length() - key.length() - 1);
            byTable.computeIfAbsent(table, t -> new LinkedHashMap<>()).put(key, entry.getValue());
        }
        Map<String, JdbcTableOptions> options = new LinkedHashMap<>();
        byTable.forEach((table, values) -> options.put(table, of(table, values, node)));
        return options;
    }

    private static JdbcTableOptions of(String table, Map<String, String> values, String node) {
        String mode = values.get(JdbcOptions.SPLIT_MODE.key());
        JdbcSplitMode splitMode = null;
        if (mode != null) {
            try {
                splitMode = JdbcSplitMode.valueOf(
                        mode.strip().toUpperCase(Locale.ROOT).replace('-', '_'));
            } catch (IllegalArgumentException e) {
                throw invalid(
                        node,
                        table + "." + JdbcOptions.SPLIT_MODE.key(),
                        "expected one of range, sampling, primary-key-chunk, partition, custom, auto, none");
            }
        }
        return new JdbcTableOptions(
                values.get(JdbcOptions.SPLIT_COLUMN.key()),
                splitMode,
                positive(values, JdbcOptions.SPLIT_COUNT.key(), table, node),
                positive(values, JdbcOptions.FETCH_SIZE.key(), table, node));
    }

    private static @Nullable Integer positive(Map<String, String> values, String key, String table, String node) {
        String text = values.get(key);
        if (text == null) {
            return null;
        }
        try {
            int value = Integer.parseInt(text.strip());
            if (value >= 1) {
                return value;
            }
        } catch (NumberFormatException e) {
            // reported below
        }
        throw invalid(node, table + "." + key, "expected a whole number of at least 1, not '" + text + "'");
    }

    /** The overrides of {@code table}: those written for its name, else for its name in another case. */
    static JdbcTableOptions of(Map<String, JdbcTableOptions> options, TableId table) {
        String name = table.toQualifiedName();
        JdbcTableOptions exact = options.get(name);
        if (exact != null) {
            return exact;
        }
        return options.entrySet().stream()
                .filter(e -> e.getKey().equalsIgnoreCase(name))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(NONE);
    }

    static PipeForgeException invalid(String node, String value, String reason) {
        return PipeForgeException.of(ErrorCode.OPTION_INVALID)
                .param("option", JdbcOptions.TABLE_OPTIONS.key())
                .param("node", node)
                .param("value", value)
                .param("reason", reason)
                .scope(ErrorScope.node(node))
                .build();
    }
}
