/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.type.DataType;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.api.type.NativeTypes;
import org.devlive.pipeforge.api.type.TypeHints;
import org.devlive.pipeforge.api.type.TypeMappingTable;
import org.devlive.pipeforge.api.type.TypePattern;

/**
 * Checks that a dialect does what its mapping table says, row by row: every read row reads as its
 * logical type, every write row writes its example as its native type and is not shadowed by an
 * earlier row. Each JDBC plugin runs it in its tests.
 */
public final class JdbcTypeMappings {

    private JdbcTypeMappings() {}

    /** The mapping table of the plugin that {@code loader} loads. */
    public static TypeMappingTable load(ClassLoader loader) {
        try (InputStream in = loader.getResourceAsStream(TypeMappingTable.RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("No " + TypeMappingTable.RESOURCE);
            }
            List<String> problems = new ArrayList<>();
            TypeMappingTable table =
                    TypeMappingTable.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8), problems);
            if (table == null || !problems.isEmpty()) {
                throw new IllegalStateException(TypeMappingTable.RESOURCE + " is invalid: " + problems);
            }
            return table;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The rows the dialect does not do as the table says; empty when it does them all. */
    public static List<String> mismatches(JdbcDialect dialect, TypeMappingTable table) {
        JdbcTypeConverter types = dialect.types(JdbcTypeSettings.DEFAULT);
        List<String> mismatches = new ArrayList<>();
        for (TypeMappingTable.ReadRow row : table.read()) {
            if (row.jdbc() == null) {
                mismatches.add("read " + row.nativeType() + ": no jdbc type to check it with");
                continue;
            }
            JdbcColumn column = column(row);
            Column logical = types.toLogical(column);
            DataType expected = DataTypes.parse(TypeMappingTable.sample(row.logical()));
            if (!logical.type().equals(expected) || NativeTypes.isUnsupported(logical) != row.unsupported()) {
                mismatches.add("read " + row.nativeType() + ": the table says " + row.logical()
                        + (row.unsupported() ? " (unsupported)" : "") + ", the dialect reads "
                        + logical.type() + (NativeTypes.isUnsupported(logical) ? " (unsupported)" : ""));
            }
        }
        for (int i = 0; i < table.write().size(); i++) {
            TypeMappingTable.WriteRow row = table.write().get(i);
            DataType sample = row.sample();
            for (int earlier = 0; earlier < i; earlier++) {
                if (TypePattern.parse(table.write().get(earlier).logical()).matches(sample)) {
                    mismatches.add("write " + row.logical() + ": its example " + sample + " matches the earlier row "
                            + table.write().get(earlier).logical());
                }
            }
            String expected = TypeMappingTable.sample(row.nativeType(), sample);
            String actual;
            try {
                actual = types.ddl(types.toNative(Column.of("c", sample), TypeHints.NONE));
            } catch (RuntimeException e) {
                mismatches.add("write " + row.logical() + ": " + e.getMessage());
                continue;
            }
            if (!normal(actual).equals(normal(expected))) {
                mismatches.add("write " + row.logical() + " (" + sample + "): the table says " + expected
                        + ", the dialect writes " + actual);
            }
        }
        return mismatches;
    }

    /** The native column a read row describes, with its placeholders as the sample values. */
    static JdbcColumn column(TypeMappingTable.ReadRow row) {
        String text = TypeMappingTable.sample(row.nativeType());
        String typeName = text.replaceAll("\\(.*?\\)", "").trim().replaceAll("\\s+", " ");
        int first = 0;
        int second = 0;
        java.util.regex.Matcher parameters = java.util.regex.Pattern.compile("\\((\\d+)\\s*(?:,\\s*(\\d+))?\\)")
                .matcher(text);
        if (parameters.find()) {
            first = Integer.parseInt(parameters.group(1));
            second = parameters.group(2) == null ? 0 : Integer.parseInt(parameters.group(2));
        }
        int sqlType = java.util.Objects.requireNonNull(
                TypeMappingTable.jdbcType(java.util.Objects.requireNonNull(row.jdbc())));
        boolean temporal =
                sqlType == Types.TIME || sqlType == Types.TIMESTAMP || sqlType == Types.TIMESTAMP_WITH_TIMEZONE;
        return new JdbcColumn("c", sqlType, typeName, temporal ? 0 : first, temporal ? first : second, true);
    }

    private static String normal(String type) {
        return type.toUpperCase(Locale.ROOT)
                .replaceAll(",\\s+", ",")
                .replaceAll("\\s+", " ")
                .trim();
    }
}
