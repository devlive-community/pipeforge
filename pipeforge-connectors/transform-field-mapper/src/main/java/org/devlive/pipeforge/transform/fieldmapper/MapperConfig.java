/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.transform.fieldmapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.devlive.pipeforge.api.expression.OnError;
import org.devlive.pipeforge.api.option.Option;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorScope;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.transform.fieldmapper.FieldMapperOptions.NameCase;
import org.devlive.pipeforge.transform.fieldmapper.FieldMapperOptions.Order;
import org.devlive.pipeforge.transform.fieldmapper.FieldMapperOptions.Others;
import org.devlive.pipeforge.transform.fieldmapper.FieldMapperOptions.Unmapped;
import org.jspecify.annotations.Nullable;

/**
 * The options of a field mapper node, read and checked.
 *
 * @param node the node id, for errors
 * @param scope the mapping entries, drop and others of every table without its own in {@code
 *     per-table}
 * @param rules the rules, in order
 * @param addColumns the columns every table gets, by name, with their values
 * @param perTable the entries, drop and others of single tables, by qualified name
 */
record MapperConfig(
        String node,
        Scope scope,
        List<MappingRule> rules,
        Map<String, String> addColumns,
        Map<String, Scope> perTable,
        Unmapped unmapped,
        NameCase nameCase,
        Order order,
        OnError onError,
        ReadonlyConfig raw) {

    /**
     * The explicit settings of a table: its mapping entries, the columns it drops and what happens
     * to the others.
     *
     * @param origin where they are written, for explain: {@code mapping} or {@code per-table t}
     */
    record Scope(String origin, List<MappingEntry> entries, List<String> drop, Others others) {

        /** How explain names an entry: {@code mapping entry 2} or {@code per-table shop.user entry 1}. */
        String label(MappingEntry entry) {
            return origin + " entry " + entry.index();
        }
    }

    /** The keys of a table in {@code per-table}. */
    static final List<String> TABLE_KEYS = List.of("mapping", "drop", "others");

    static MapperConfig read(ReadonlyConfig config, String node) {
        List<Map<String, String>> mapping =
                config.contains(FieldMapperOptions.MAPPING) ? config.get(FieldMapperOptions.MAPPING) : List.of();
        List<String> drop = config.contains(FieldMapperOptions.DROP) ? config.get(FieldMapperOptions.DROP) : List.of();
        Scope scope = scope(
                "mapping",
                mapping,
                drop,
                config.get(FieldMapperOptions.OTHERS),
                reason -> invalid(node, FieldMapperOptions.MAPPING, config, reason),
                reason -> invalid(node, FieldMapperOptions.DROP, config, reason));

        List<Map<String, String>> written =
                config.contains(FieldMapperOptions.RULES) ? config.get(FieldMapperOptions.RULES) : List.of();
        List<MappingRule> rules = new ArrayList<>();
        for (int i = 0; i < written.size(); i++) {
            rules.add(MappingRule.read(
                    i + 1, written.get(i), reason -> invalid(node, FieldMapperOptions.RULES, config, reason)));
        }

        Map<String, String> addColumns = new LinkedHashMap<>();
        if (config.contains(FieldMapperOptions.ADD_COLUMNS)) {
            for (Map.Entry<String, String> column :
                    config.get(FieldMapperOptions.ADD_COLUMNS).entrySet()) {
                if (column.getKey().isBlank()) {
                    throw invalid(node, FieldMapperOptions.ADD_COLUMNS, config, "a column needs a name");
                }
                addColumns.put(column.getKey().trim(), column.getValue());
            }
        }

        Map<String, Scope> perTable = new LinkedHashMap<>();
        Object tables = config.raw(FieldMapperOptions.PER_TABLE.key());
        if (tables instanceof Map<?, ?> byTable) {
            for (Map.Entry<?, ?> table : byTable.entrySet()) {
                String name = String.valueOf(table.getKey());
                perTable.put(name, perTable(node, config, name, table.getValue(), scope));
            }
        } else if (tables != null) {
            throw invalid(node, FieldMapperOptions.PER_TABLE, config, "expected a mapping of tables");
        }
        return new MapperConfig(
                node,
                scope,
                List.copyOf(rules),
                java.util.Collections.unmodifiableMap(addColumns),
                java.util.Collections.unmodifiableMap(perTable),
                config.get(FieldMapperOptions.UNMAPPED),
                config.get(FieldMapperOptions.NAME_CASE),
                config.get(FieldMapperOptions.ORDER),
                config.get(FieldMapperOptions.ON_ERROR),
                config);
    }

    /** The settings of one table of {@code per-table}; a key it leaves out is the node's. */
    private static Scope perTable(String node, ReadonlyConfig config, String table, Object raw, Scope node0) {
        MappingEntry.Problems invalid =
                reason -> invalid(node, FieldMapperOptions.PER_TABLE, config, table + ": " + reason);
        if (!(raw instanceof Map<?, ?> fields)) {
            throw invalid.of("expected mapping, drop or others");
        }
        for (Object key : fields.keySet()) {
            if (!TABLE_KEYS.contains(String.valueOf(key))) {
                throw invalid.of("unknown key '" + key + "'" + Names.suggestion(String.valueOf(key), TABLE_KEYS)
                        + " (keys: " + String.join(", ", TABLE_KEYS) + ")");
            }
        }
        List<Map<String, String>> mapping = null;
        if (fields.containsKey("mapping")) {
            if (!(fields.get("mapping") instanceof List<?> items)) {
                throw invalid.of("mapping must be a list of entries");
            }
            mapping = new ArrayList<>();
            for (Object item : items) {
                if (!(item instanceof Map<?, ?> entry)) {
                    throw invalid.of("every entry of mapping must be a mapping");
                }
                Map<String, String> values = new LinkedHashMap<>();
                entry.forEach((k, v) -> values.put(String.valueOf(k), v == null ? null : String.valueOf(v)));
                mapping.add(values);
            }
        }
        List<String> drop = null;
        if (fields.containsKey("drop")) {
            if (!(fields.get("drop") instanceof List<?> items)) {
                throw invalid.of("drop must be a list of columns");
            }
            drop = items.stream().map(String::valueOf).toList();
        }
        Others others = node0.others();
        if (fields.containsKey("others")) {
            String text = String.valueOf(fields.get("others")).trim().toUpperCase(Locale.ROOT);
            try {
                others = Others.valueOf(text);
            } catch (IllegalArgumentException e) {
                throw invalid.of("others must be keep or drop");
            }
        }
        if (mapping == null) {
            return new Scope(
                    "per-table " + table, node0.entries(), drop == null ? node0.drop() : List.copyOf(drop), others);
        }
        return scope("per-table " + table, mapping, drop == null ? node0.drop() : drop, others, invalid, invalid);
    }

    private static Scope scope(
            String origin,
            List<Map<String, String>> mapping,
            List<String> drop,
            Others others,
            MappingEntry.Problems invalidEntry,
            MappingEntry.Problems invalidDrop) {
        List<MappingEntry> entries = new ArrayList<>();
        for (int i = 0; i < mapping.size(); i++) {
            entries.add(MappingEntry.read(i + 1, mapping.get(i), invalidEntry));
        }
        Set<String> dropped = new HashSet<>();
        for (String name : drop) {
            if (!dropped.add(name)) {
                throw invalidDrop.of("column " + name + " is listed twice");
            }
        }
        for (MappingEntry entry : entries) {
            if (entry.from() != null && drop.stream().anyMatch(d -> d.equalsIgnoreCase(entry.from()))) {
                throw invalidDrop.of("column " + entry.from() + " is both dropped and mapped by " + entry.label());
            }
        }
        return new Scope(origin, List.copyOf(entries), List.copyOf(drop), others);
    }

    /** The explicit settings of {@code table}: its own in {@code per-table}, else the node's. */
    Scope scope(TableId table) {
        Scope own = perTable.get(table.toQualifiedName());
        return own != null ? own : scope;
    }

    /** The first rule that matches {@code column} of {@code table}, or null. */
    MappingRule.@Nullable Hit rule(TableId table, org.devlive.pipeforge.api.table.Column column) {
        for (MappingRule rule : rules) {
            MappingRule.Hit hit = rule.match(table, column);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    /** {@code PF-CONF-0002} for {@code option} of this node. */
    PipeForgeException invalid(Option<?> option, String reason) {
        return invalid(node, option, raw, reason);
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
