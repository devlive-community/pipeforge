/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.transform.fieldmapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.type.DataType;
import org.devlive.pipeforge.api.type.NativeTypes;
import org.devlive.pipeforge.api.type.TypePattern;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/**
 * A rule of {@code rules} (unified schema design, section 9.3): which columns it matches, by table,
 * column name, native type and logical type, and what it does to them: a new name, a new type, or
 * dropping them. The rules apply in order to the columns no mapping entry and no drop names; the
 * first that matches a column is the one that applies.
 *
 * @param index the position in {@code rules}, from 1
 * @param matchTable the whole qualified name of the table, or null for every table
 * @param matchColumn the whole name of the column, or null for every column
 * @param matchType the native type the source recorded, as the mapping tables write it
 * @param matchLogical the logical type, where {@code *} is any length or precision
 * @param to the new name: groups of {@code match-column} as {@code ${1}}, and {@code ${column}},
 *     {@code ${table}}, {@code ${db}} and {@code ${schema}}
 * @param type the new logical type
 * @param drop whether the matched columns are removed
 */
record MappingRule(
        int index,
        @Nullable Pattern matchTable,
        @Nullable Pattern matchColumn,
        @Nullable String matchType,
        @Nullable TypePattern matchLogical,
        @Nullable String to,
        @Nullable DataType type,
        boolean drop) {

    /** The keys a rule may have. */
    static final List<String> KEYS =
            List.of("match-table", "match-column", "match-type", "match-logical", "to", "type", "drop");

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{(\\d+|column|table|db|schema)}");

    /** Reads a rule; problems are reported by {@code invalid} with the reason. */
    static MappingRule read(int index, Map<String, String> fields, MappingEntry.Problems invalid) {
        String where = "rule " + index;
        for (String key : fields.keySet()) {
            if (!KEYS.contains(key)) {
                throw invalid.of(where + ": unknown key '" + key + "'" + Names.suggestion(key, KEYS) + " (keys: "
                        + String.join(", ", KEYS) + ")");
            }
        }
        Pattern table = pattern(fields.get("match-table"), where, "match-table", invalid);
        Pattern column = pattern(fields.get("match-column"), where, "match-column", invalid);
        String nativeType = text(fields.get("match-type"));
        TypePattern logical = null;
        String logicalText = text(fields.get("match-logical"));
        if (logicalText != null) {
            try {
                logical = TypePattern.parse(logicalText);
            } catch (PipeForgeException e) {
                throw invalid.of(where + ": match-logical '" + logicalText + "' is not a type pattern: "
                        + e.params().getOrDefault("reason", e.getMessage()));
            }
        }
        String to = text(fields.get("to"));
        DataType type = null;
        String typeText = text(fields.get("type"));
        if (typeText != null) {
            try {
                type = org.devlive.pipeforge.api.type.DataTypes.parse(typeText).withNullability(true);
            } catch (IllegalArgumentException e) {
                throw invalid.of(where + ": '" + typeText + "' is not a type: " + e.getMessage());
            }
        }
        String dropText = text(fields.get("drop"));
        boolean drop = false;
        if (dropText != null) {
            drop = switch (dropText.toLowerCase(Locale.ROOT)) {
                case "true" -> true;
                case "false" -> false;
                default -> throw invalid.of(where + ": drop must be true or false");
            };
        }
        if (column == null && nativeType == null && logical == null && table == null) {
            throw invalid.of(where + ": give match-table, match-column, match-type or match-logical");
        }
        if (!drop && to == null && type == null) {
            throw invalid.of(where + ": give to, type or drop: true");
        }
        if (drop && (to != null || type != null)) {
            throw invalid.of(where + ": a rule that drops columns cannot also rename or retype them");
        }
        if (to != null) {
            int groups = column == null ? 0 : column.matcher("").groupCount();
            Matcher variables = VARIABLE.matcher(to);
            while (variables.find()) {
                String name = variables.group(1);
                if (Character.isDigit(name.charAt(0)) && Integer.parseInt(name) > groups) {
                    throw invalid.of(where + ": to uses ${" + name + "}, but match-column has " + groups + " group(s)");
                }
            }
        }
        return new MappingRule(index, table, column, nativeType, logical, to, type, drop);
    }

    private static @Nullable Pattern pattern(
            @Nullable String raw, String where, String key, MappingEntry.Problems invalid) {
        String text = text(raw);
        if (text == null) {
            return null;
        }
        try {
            return Pattern.compile(text);
        } catch (PatternSyntaxException e) {
            throw invalid.of(where + ": " + key + " '" + text + "' is not a regular expression: " + e.getDescription());
        }
    }

    private static @Nullable String text(@Nullable String raw) {
        return raw == null || raw.isBlank() ? null : raw.trim();
    }

    /** A match of a column: the groups of {@code match-column}, when it has one. */
    record Hit(MappingRule rule, List<String> groups) {}

    /** Whether the rule matches {@code column} of {@code table}; the match, or null. */
    @Nullable
    Hit match(TableId table, Column column) {
        if (matchTable != null && !matchTable.matcher(table.toQualifiedName()).matches()) {
            return null;
        }
        List<String> groups = new ArrayList<>();
        if (matchColumn != null) {
            Matcher matcher = matchColumn.matcher(column.name());
            if (!matcher.matches()) {
                return null;
            }
            for (int i = 1; i <= matcher.groupCount(); i++) {
                String group = matcher.group(i);
                groups.add(group == null ? "" : group);
            }
        }
        if (matchType != null) {
            String actual = NativeTypes.nativeType(column).orElse(null);
            if (actual == null || !sameNativeType(matchType, actual)) {
                return null;
            }
        }
        if (matchLogical != null && !matchLogical.matches(column.type())) {
            return null;
        }
        return new Hit(this, groups);
    }

    /**
     * Whether a native type is the one written: compared without case and spaces; written without
     * parameters it matches every length and precision, {@code VARCHAR} matching {@code
     * VARCHAR(40)}.
     */
    static boolean sameNativeType(String written, String actual) {
        String a = normalize(written);
        String b = normalize(actual);
        if (a.equals(b)) {
            return true;
        }
        int paren = b.indexOf('(');
        return !a.contains("(") && paren > 0 && a.equals(b.substring(0, paren) + b.substring(b.indexOf(')') + 1));
    }

    private static String normalize(String type) {
        return type.replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
    }

    /** The new name of the column the rule matched: {@code to} with its variables replaced. */
    String target(Hit hit, TableId table, Column column) {
        String pattern = java.util.Objects.requireNonNull(to);
        Matcher matcher = VARIABLE.matcher(pattern);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            String value =
                    switch (name) {
                        case "column" -> column.name();
                        case "table" -> table.table();
                        case "db" -> part(table.database(), table, name);
                        case "schema" -> part(table.schema() != null ? table.schema() : table.database(), table, name);
                        default -> hit.groups().get(Integer.parseInt(name) - 1);
                    };
            matcher.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    static String part(@Nullable String value, TableId table, String variable) {
        if (value == null) {
            throw new IllegalArgumentException(
                    "table " + table.toQualifiedName() + " has no " + variable + " for ${" + variable + "}");
        }
        return value;
    }

    /** How the rule is shown in explain: {@code rules[2]: match-type TINYINT(1) -> type BOOLEAN}. */
    String label() {
        List<String> matches = new ArrayList<>();
        if (matchTable != null) {
            matches.add("match-table " + matchTable.pattern());
        }
        if (matchColumn != null) {
            matches.add("match-column " + matchColumn.pattern());
        }
        if (matchType != null) {
            matches.add("match-type " + matchType);
        }
        if (matchLogical != null) {
            matches.add("match-logical " + matchLogical);
        }
        List<String> actions = new ArrayList<>();
        if (to != null) {
            actions.add("to " + to);
        }
        if (type != null) {
            actions.add("type " + Names.castType(type));
        }
        if (drop) {
            actions.add("drop");
        }
        return "rules[" + index + "]: " + String.join(", ", matches) + " -> " + String.join(", ", actions);
    }
}
