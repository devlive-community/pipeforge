/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.transform.filter;

import java.util.LinkedHashMap;
import java.util.Map;
import org.devlive.pipeforge.api.expression.OnError;
import org.devlive.pipeforge.api.option.Option;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorScope;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/**
 * The conditions of a filter node.
 *
 * @param node the node, for messages
 * @param condition the condition of every table that {@code perTable} does not name
 * @param perTable conditions by qualified table name
 * @param others what happens to the other tables without a condition
 */
record FilterConfig(
        String node,
        @Nullable String condition,
        Map<String, String> perTable,
        FilterOptions.Others others,
        OnError onError,
        ReadonlyConfig options) {

    FilterConfig {
        perTable = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(perTable));
    }

    static FilterConfig read(ReadonlyConfig config, String node) {
        String condition = config.contains(FilterOptions.CONDITION) ? config.get(FilterOptions.CONDITION) : null;
        if (condition != null && condition.isBlank()) {
            throw invalid(node, FilterOptions.CONDITION, config, "the condition is empty");
        }
        Map<String, String> perTable = new LinkedHashMap<>();
        if (config.contains(FilterOptions.PER_TABLE)) {
            for (Map.Entry<String, String> entry :
                    config.get(FilterOptions.PER_TABLE).entrySet()) {
                if (entry.getValue() == null || entry.getValue().isBlank()) {
                    throw invalid(
                            node, FilterOptions.PER_TABLE, config, "the condition of " + entry.getKey() + " is empty");
                }
                perTable.put(entry.getKey().trim(), entry.getValue());
            }
        }
        if (condition == null && perTable.isEmpty()) {
            throw PipeForgeException.of(ErrorCode.OPTION_INVALID)
                    .param("option", FilterOptions.CONDITION.key())
                    .param("node", node)
                    .param("value", "null")
                    .param("reason", "give a condition, or conditions in per-table")
                    .scope(ErrorScope.node(node))
                    .build();
        }
        return new FilterConfig(
                node,
                condition,
                perTable,
                config.get(FilterOptions.OTHERS),
                config.get(FilterOptions.ON_ERROR),
                config);
    }

    /** The condition of {@code table}; {@code null} when its rows pass or are dropped as {@link #others}. */
    @Nullable
    String conditionOf(TableId table) {
        String own = perTable.get(table.toQualifiedName());
        return own != null ? own : condition;
    }

    /** Which option a condition of {@code table} comes from, for messages. */
    Option<?> optionOf(TableId table) {
        return perTable.containsKey(table.toQualifiedName()) ? FilterOptions.PER_TABLE : FilterOptions.CONDITION;
    }

    PipeForgeException invalid(Option<?> option, String reason) {
        return invalid(node, option, options, reason);
    }

    static PipeForgeException invalid(String node, Option<?> option, ReadonlyConfig config, String reason) {
        Object value = config.keyOf(option).map(config::raw).orElse(null);
        return PipeForgeException.of(ErrorCode.OPTION_INVALID)
                .param("option", option.key())
                .param("node", node)
                .param("value", String.valueOf(value))
                .param("reason", reason)
                .scope(ErrorScope.node(node))
                .build();
    }
}
