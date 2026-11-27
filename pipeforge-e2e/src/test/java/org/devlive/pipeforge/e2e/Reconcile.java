/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.e2e;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Compares two tables row for row by streaming both, ordered the same, side by side: every row of
 * the source must be in the target with the same values, and the target must have no other row.
 * Values are compared as {@link Support#text} writes them, so that the types of the two databases
 * do not matter.
 */
final class Reconcile {

    /** The differences shown at most. */
    static final int SHOWN = 20;

    /**
     * What a comparison found.
     *
     * @param rows the rows of the source
     * @param missing rows of the source the target does not have
     * @param extra rows of the target the source does not have
     * @param different rows whose values differ
     * @param examples the first differences, for the message
     */
    record Result(long rows, long missing, long extra, long different, List<String> examples) {

        boolean same() {
            return missing == 0 && extra == 0 && different == 0;
        }

        @Override
        public String toString() {
            return rows + " source rows: " + missing + " missing, " + extra + " extra, " + different + " different"
                    + (examples.isEmpty() ? "" : "; first: " + String.join("; ", examples));
        }
    }

    private Reconcile() {}

    /**
     * Compares {@code sourceQuery} on {@code source} with {@code targetQuery} on {@code target}; both
     * must select the key first, a number, and order by it.
     */
    static Result compare(Connection source, String sourceQuery, Connection target, String targetQuery)
            throws Exception {
        try (source;
                target;
                Statement left = streaming(source);
                Statement right = streaming(target);
                ResultSet a = left.executeQuery(sourceQuery);
                ResultSet b = right.executeQuery(targetQuery)) {
            long rows = 0;
            long missing = 0;
            long extra = 0;
            long different = 0;
            List<String> examples = new ArrayList<>();
            boolean hasA = a.next();
            boolean hasB = b.next();
            while (hasA || hasB) {
                long keyA = hasA ? a.getLong(1) : Long.MAX_VALUE;
                long keyB = hasB ? b.getLong(1) : Long.MAX_VALUE;
                if (keyA < keyB) {
                    rows++;
                    missing++;
                    note(examples, "missing " + values(a));
                    hasA = a.next();
                } else if (keyB < keyA) {
                    extra++;
                    note(examples, "extra " + values(b));
                    hasB = b.next();
                } else {
                    rows++;
                    List<String> va = values(a);
                    List<String> vb = values(b);
                    if (!va.equals(vb)) {
                        different++;
                        note(examples, "source " + va + " target " + vb);
                    }
                    hasA = a.next();
                    hasB = b.next();
                }
            }
            return new Result(rows, missing, extra, different, List.copyOf(examples));
        }
    }

    /** A statement that streams its rows instead of reading them all into memory first. */
    private static Statement streaming(Connection connection) throws Exception {
        if (connection
                .getMetaData()
                .getDriverName()
                .toLowerCase(java.util.Locale.ROOT)
                .contains("mysql")) {
            Statement statement = connection.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
            statement.setFetchSize(Integer.MIN_VALUE);
            return statement;
        }
        // PostgreSQL streams with a fetch size only outside autocommit
        connection.setAutoCommit(false);
        Statement statement = connection.createStatement();
        statement.setFetchSize(10_000);
        return statement;
    }

    private static List<String> values(ResultSet rows) throws Exception {
        ResultSetMetaData meta = rows.getMetaData();
        List<String> values = new ArrayList<>(meta.getColumnCount());
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            values.add(Support.text(rows.getObject(i)));
        }
        return values;
    }

    private static void note(List<String> examples, String text) {
        if (examples.size() < SHOWN) {
            examples.add(text);
        }
    }
}
