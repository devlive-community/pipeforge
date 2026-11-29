/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.type;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;

/**
 * The native types a sink's job chooses over the mapping of its connector (unified schema design,
 * section 10): first the hint of the column, then the first rule whose logical type matches, then
 * the default of the connector.
 *
 * @param columns hints of single columns, in the order written
 * @param rules hints of logical types, in the order written
 */
@Evolving
public record TypeHints(List<ColumnHint> columns, List<Rule> rules) {

    /** No hints: every column takes the default mapping. */
    public static final TypeHints NONE = new TypeHints(List.of(), List.of());

    /**
     * The native type of the columns a pattern matches: {@code database.table.column}, with as
     * many table parts as the table's qualified name, or only {@code column} for that column in
     * every table; {@code *} in a part matches any text.
     */
    public record ColumnHint(String pattern, String nativeType) {
        public ColumnHint {
            Objects.requireNonNull(pattern, "pattern");
            Objects.requireNonNull(nativeType, "nativeType");
        }

        public boolean matches(TableId table, String column) {
            String[] parts = pattern.split("\\.", -1);
            if (!part(parts[parts.length - 1], column)) {
                return false;
            }
            if (parts.length == 1) {
                return true;
            }
            String[] names = table.toQualifiedName().split("\\.", -1);
            if (names.length != parts.length - 1) {
                return false;
            }
            for (int i = 0; i < names.length; i++) {
                if (!part(parts[i], names[i])) {
                    return false;
                }
            }
            return true;
        }

        /** How many parts are wildcards: a more exact hint wins. */
        int wildcards() {
            int count = 0;
            for (String part : pattern.split("\\.", -1)) {
                if (part.contains("*")) {
                    count++;
                }
            }
            return count;
        }

        private static boolean part(String pattern, String name) {
            if (!pattern.contains("*")) {
                return pattern.equals(name);
            }
            List<String> pieces = new ArrayList<>();
            for (String piece : pattern.split("\\*", -1)) {
                pieces.add(Pattern.quote(piece));
            }
            return name.matches(String.join(".*", pieces));
        }
    }

    /** The native type of the logical types a pattern matches. */
    public record Rule(TypePattern logical, String nativeType) {
        public Rule {
            Objects.requireNonNull(logical, "logical");
            Objects.requireNonNull(nativeType, "nativeType");
        }
    }

    /**
     * A native type the hints choose for a column.
     *
     * @param source which hint chose it: {@code columns: <pattern>} or {@code rules[<i>]: <pattern>}
     */
    public record Hit(String nativeType, String source) {}

    public TypeHints {
        columns = List.copyOf(columns);
        rules = List.copyOf(rules);
    }

    /**
     * The hints of a node's options, {@link TypeOptions#HINT_COLUMNS} and {@link
     * TypeOptions#HINT_RULES}.
     *
     * @throws PipeForgeException {@code PF-TYPE-0003} for a rule without a valid logical or native type
     */
    public static TypeHints of(ReadonlyConfig config) {
        List<ColumnHint> columns = new ArrayList<>();
        config.getOptional(TypeOptions.HINT_COLUMNS)
                .ifPresent(map -> map.forEach(
                        (pattern, type) -> columns.add(new ColumnHint(pattern, nativeType(type, pattern)))));
        List<Rule> rules = new ArrayList<>();
        for (Map<String, String> rule :
                config.getOptional(TypeOptions.HINT_RULES).orElse(List.of())) {
            String logical = rule.get("logical");
            if (logical == null || logical.isBlank()) {
                throw invalid(String.valueOf(rule), "a rule needs logical, the logical types it applies to");
            }
            for (String key : rule.keySet()) {
                if (!key.equals("logical") && !key.equals("native")) {
                    throw invalid(String.valueOf(rule), "unknown key '" + key + "': a rule has logical and native");
                }
            }
            rules.add(new Rule(TypePattern.parse(logical), nativeType(rule.get("native"), logical)));
        }
        return new TypeHints(columns, rules);
    }

    private static String nativeType(String type, String hint) {
        if (type == null || type.isBlank()) {
            throw invalid(hint, "the hint names no native type");
        }
        return type.strip();
    }

    private static PipeForgeException invalid(String hint, String reason) {
        return PipeForgeException.of(ErrorCode.TYPE_HINT_INVALID)
                .param("hint", hint)
                .param("reason", reason)
                .build();
    }

    /** The native type the hints choose for {@code column} of {@code table}, if any. */
    public Optional<Hit> resolve(TableId table, Column column) {
        Optional<ColumnHint> exact = columns.stream()
                .filter(h -> h.matches(table, column.name()))
                .min(Comparator.comparingInt(ColumnHint::wildcards));
        if (exact.isPresent()) {
            return Optional.of(
                    new Hit(exact.get().nativeType(), "columns: " + exact.get().pattern()));
        }
        for (int i = 0; i < rules.size(); i++) {
            Rule rule = rules.get(i);
            if (rule.logical().matches(column.type())) {
                return Optional.of(new Hit(rule.nativeType(), "rules[" + i + "]: " + rule.logical()));
            }
        }
        return Optional.empty();
    }

    public boolean isEmpty() {
        return columns.isEmpty() && rules.isEmpty();
    }
}
