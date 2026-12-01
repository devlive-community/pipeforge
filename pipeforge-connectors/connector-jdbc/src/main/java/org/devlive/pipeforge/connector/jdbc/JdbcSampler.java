/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.devlive.pipeforge.api.row.TableId;
import org.jspecify.annotations.Nullable;

/**
 * The cut points of {@code split.mode: sampling}: the values of the split column at its quantiles,
 * so that every range holds about the same rows however the values spread (parallel batch design;
 * unified schema design, section 12.4). The values come from the source, sorted in its collation,
 * and the ranges compare against them there too; the engine never orders them, so a
 * case-insensitive or accent-insensitive collation cuts no value in two.
 *
 * <ul>
 *   <li>With {@code TABLESAMPLE} the source returns a sample of about {@code 100 × count} values,
 *       sorted, and every {@code size / count}-th becomes a cut point.
 *   <li>Without it, or when the sample is too small, the cut points are read along the column's
 *       index: the value {@code rows / count} rows after the last cut, once per cut.
 * </ul>
 */
final class JdbcSampler {

    /** The values a sample aims at per range. */
    static final int SAMPLE_PER_RANGE = 100;

    private JdbcSampler() {}

    /**
     * The cut points of {@code column} for {@code count} ranges, ascending in the source's order:
     * {@code Long}s, or {@code String}s when {@code text}; empty when there is nothing to cut.
     */
    static List<Object> cuts(
            Connection connection, JdbcDialect dialect, TableId table, String column, int count, boolean text)
            throws SQLException {
        if (count <= 1) {
            return List.of();
        }
        long rows = dialect.estimatedRows(connection, table).orElse(-1);
        if (rows < 0) {
            rows = count(connection, dialect.countQuery(table));
        }
        if (rows <= count) {
            return rows <= 1 ? List.of() : skipping(connection, dialect, table, column, (int) rows, 1, text);
        }
        long size = Math.min(rows, (long) count * SAMPLE_PER_RANGE);
        double percent = Math.min(100.0, Math.max(0.0001, 100.0 * size / rows));
        String sample = dialect.sampleQuery(table, column, percent);
        if (sample != null) {
            List<Object> values = read(connection, sample, text);
            if (values.size() >= count) {
                return quantiles(values, count);
            }
        }
        return skipping(connection, dialect, table, column, count, (rows + count - 1) / count, text);
    }

    /** Every {@code size / count}-th of the sorted {@code values}, without repeats. */
    static List<Object> quantiles(List<Object> values, int count) {
        List<Object> cuts = new ArrayList<>();
        for (int i = 1; i < count; i++) {
            Object value = values.get((int) ((long) i * values.size() / count));
            if (cuts.isEmpty() || !Objects.equals(cuts.get(cuts.size() - 1), value)) {
                cuts.add(value);
            }
        }
        return cuts;
    }

    /** The cut points read along the column: the value {@code step} rows after the last, up to {@code count - 1}. */
    private static List<Object> skipping(
            Connection connection,
            JdbcDialect dialect,
            TableId table,
            String column,
            int count,
            long step,
            boolean text)
            throws SQLException {
        List<Object> cuts = new ArrayList<>();
        Object previous = null;
        for (int i = 1; i < count; i++) {
            // the first range holds the step rows from the start; each next one the step rows from its cut
            String sql = dialect.nextCutQuery(table, column, previous != null, previous == null ? step : step - 1);
            Object next;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                if (previous instanceof Long number) {
                    statement.setLong(1, number);
                } else if (previous != null) {
                    statement.setString(1, (String) previous);
                }
                try (ResultSet rs = statement.executeQuery()) {
                    next = rs.next() ? value(rs, text) : null;
                }
            }
            if (next == null) {
                break;
            }
            cuts.add(next);
            previous = next;
        }
        return cuts;
    }

    private static List<Object> read(Connection connection, String sql, boolean text) throws SQLException {
        List<Object> values = new ArrayList<>();
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                Object value = value(rs, text);
                if (value != null) {
                    values.add(value);
                }
            }
        }
        return values;
    }

    private static @Nullable Object value(ResultSet rs, boolean text) throws SQLException {
        if (text) {
            return rs.getString(1);
        }
        long number = rs.getLong(1);
        return rs.wasNull() ? null : number;
    }

    private static long count(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }
}
