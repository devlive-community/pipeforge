/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.type;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * The machine-readable type mapping of a plugin, {@value #RESOURCE} (unified schema design,
 * section 3): how its native types read as logical types, and how logical types are written. The
 * plugin documentation shows it, and the plugin's tests check that its converter does what it
 * says.
 *
 * <pre>
 * dialect: mysql
 * read:
 *   - { native: "TINYINT UNSIGNED", jdbc: TINYINT, logical: INT16 }
 *   - { native: "DECIMAL(p,s)", jdbc: DECIMAL, logical: "DECIMAL(p,s)" }
 *   - { native: GEOMETRY, jdbc: BINARY, logical: STRING, unsupported: true }
 * write:
 *   - { logical: "STRING(&lt;=16383)", native: "VARCHAR(n)", example: "STRING(255)" }
 *   - { logical: STRING, native: LONGTEXT }
 * </pre>
 *
 * <p>In native and logical types, {@code n} stands for a length, {@code p} for a precision and
 * {@code s} for a scale; a write row whose logical pattern has conditions or whose native type has
 * a placeholder gives an {@code example}, a logical type the pattern matches.
 *
 * @param dialect the system the table is for
 * @param read native types to logical ones
 * @param write logical patterns to native types, the first matching row wins
 */
@Evolving
public record TypeMappingTable(String dialect, List<ReadRow> read, List<WriteRow> write) {

    /** Where a plugin keeps its table. */
    public static final String RESOURCE = "META-INF/pipeforge/type-mapping.yaml";

    /** The values placeholders stand for when a row is checked: a length, a precision, a scale. */
    public static final int SAMPLE_LENGTH = 100;

    public static final int SAMPLE_PRECISION = 6;

    public static final int SAMPLE_SCALE = 2;

    private static final Pattern PLACEHOLDER = Pattern.compile("(?<=[(,\\s])([nps])(?=[),\\s])");

    /**
     * A native type read as a logical one.
     *
     * @param jdbc the {@link java.sql.Types} name of the native type, for JDBC plugins; or {@code null}
     * @param unsupported whether the plugin cannot read the type as such and reads its text or bytes
     */
    public record ReadRow(
            String nativeType, @Nullable String jdbc, String logical, boolean unsupported, @Nullable String note) {
        public ReadRow {
            Objects.requireNonNull(nativeType, "nativeType");
            Objects.requireNonNull(logical, "logical");
        }
    }

    /**
     * Logical types written as a native type.
     *
     * @param example a logical type the pattern matches, to check the row with
     */
    public record WriteRow(String logical, String nativeType, @Nullable String example, @Nullable String note) {
        public WriteRow {
            Objects.requireNonNull(logical, "logical");
            Objects.requireNonNull(nativeType, "nativeType");
        }

        /** The logical type the row is checked with: its example, or its pattern as a type. */
        public DataType sample() {
            return DataTypes.parse(example != null ? example : logical);
        }
    }

    public TypeMappingTable {
        Objects.requireNonNull(dialect, "dialect");
        read = List.copyOf(read);
        write = List.copyOf(write);
    }

    /** {@code text} with its placeholders {@code n}, {@code p} and {@code s} replaced by the sample values. */
    public static String sample(String text) {
        Matcher matcher = PLACEHOLDER.matcher(text);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String value =
                    switch (matcher.group(1)) {
                        case "n" -> String.valueOf(SAMPLE_LENGTH);
                        case "p" -> String.valueOf(SAMPLE_PRECISION);
                        default -> String.valueOf(SAMPLE_SCALE);
                    };
            matcher.appendReplacement(out, value);
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /** {@code text} with the placeholders of a write row replaced by the values of its sample type. */
    public static String sample(String text, DataType type) {
        Matcher matcher = PLACEHOLDER.matcher(text);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            Integer value =
                    switch (matcher.group(1)) {
                        case "n" -> type.length();
                        case "p" -> type.precision();
                        default -> type.scale();
                    };
            matcher.appendReplacement(out, String.valueOf(value));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /**
     * Reads a table and checks it: every row has its fields, every logical type and pattern parses,
     * every example matches its pattern, every {@code jdbc} name is a {@link java.sql.Types} name.
     *
     * @param problems receives what is wrong, one entry each
     * @return the table, or {@code null} when it cannot be read at all
     */
    public static @Nullable TypeMappingTable parse(String yaml, List<String> problems) {
        Object root;
        try {
            root = new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
        } catch (RuntimeException e) {
            problems.add("type-mapping.yaml is not YAML: " + e.getMessage());
            return null;
        }
        if (!(root instanceof Map<?, ?> map)) {
            problems.add("type-mapping.yaml is a mapping with dialect, read and write");
            return null;
        }
        Object dialect = map.get("dialect");
        if (!(dialect instanceof String name) || name.isBlank()) {
            problems.add("type-mapping.yaml names no dialect");
            return null;
        }
        List<ReadRow> read = new ArrayList<>();
        int index = 0;
        for (Map<String, Object> row : rows(map.get("read"), "read", problems)) {
            String where = "read[" + index++ + "]";
            String nativeType = text(row, "native", where, problems);
            String logical = text(row, "logical", where, problems);
            String jdbc = row.get("jdbc") == null ? null : String.valueOf(row.get("jdbc"));
            if (nativeType == null || logical == null) {
                continue;
            }
            check(where, () -> DataTypes.parse(sample(logical)), problems);
            if (jdbc != null && jdbcType(jdbc) == null) {
                problems.add(where + ": '" + jdbc + "' is not a java.sql.Types name");
            }
            read.add(new ReadRow(nativeType, jdbc, logical, Boolean.TRUE.equals(row.get("unsupported")), note(row)));
        }
        List<WriteRow> write = new ArrayList<>();
        index = 0;
        for (Map<String, Object> row : rows(map.get("write"), "write", problems)) {
            String where = "write[" + index++ + "]";
            String logical = text(row, "logical", where, problems);
            String nativeType = text(row, "native", where, problems);
            if (logical == null || nativeType == null) {
                continue;
            }
            String example = row.get("example") == null ? null : String.valueOf(row.get("example"));
            WriteRow parsed = new WriteRow(logical, nativeType, example, note(row));
            boolean conditional = logical.contains("(") || !sample(nativeType).equals(nativeType);
            if (conditional && example == null) {
                problems.add(where + ": '" + logical + "' -> '" + nativeType
                        + "' needs an example, a logical type the pattern matches");
                continue;
            }
            check(
                    where,
                    () -> {
                        TypePattern pattern = TypePattern.parse(logical);
                        DataType sample = parsed.sample();
                        if (!pattern.matches(sample)) {
                            throw new IllegalArgumentException("the example " + sample + " does not match " + logical);
                        }
                        return sample;
                    },
                    problems);
            write.add(parsed);
        }
        return new TypeMappingTable(name, read, write);
    }

    /** The {@link java.sql.Types} code of a name, or {@code null}. */
    public static @Nullable Integer jdbcType(String name) {
        try {
            return java.sql.Types.class.getField(name).getInt(null);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            return null;
        }
    }

    /** The table as the plugin documentation shows it. */
    public Map<String, Object> model() {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("dialect", dialect);
        List<Map<String, Object>> reads = new ArrayList<>();
        for (ReadRow row : read) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("native", row.nativeType());
            entry.put("logical", row.logical());
            entry.put("unsupported", row.unsupported());
            entry.put("note", row.note());
            reads.add(entry);
        }
        model.put("read", reads);
        List<Map<String, Object>> writes = new ArrayList<>();
        for (WriteRow row : write) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("logical", row.logical());
            entry.put("native", row.nativeType());
            entry.put("note", row.note());
            writes.add(entry);
        }
        model.put("write", writes);
        return model;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(@Nullable Object value, String name, List<String> problems) {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            problems.add(name + " is a list of rows");
            return List.of();
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> row) {
                rows.add((Map<String, Object>) row);
            } else {
                problems.add(name + ": '" + item + "' is not a row");
            }
        }
        return rows;
    }

    private static @Nullable String text(Map<String, Object> row, String key, String where, List<String> problems) {
        Object value = row.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            problems.add(where + ": no " + key);
            return null;
        }
        return String.valueOf(value);
    }

    private static @Nullable String note(Map<String, Object> row) {
        return row.get("note") == null ? null : String.valueOf(row.get("note"));
    }

    private interface Check {
        Object run();
    }

    private static void check(String where, Check check, List<String> problems) {
        try {
            check.run();
        } catch (RuntimeException e) {
            problems.add(where + ": " + e.getMessage());
        }
    }
}
