/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.ZoneId;
import java.util.List;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.core.expression.EngineExpressions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Every kind of part of a condition, as the JDBC sources translate it, or leave it to the filter. */
class JdbcFilterSqlTest {

    static final List<Column> COLUMNS = List.of(
            Column.of("id", DataTypes.INT64().notNull()),
            Column.of("name", DataTypes.STRING(20)),
            Column.of("amount", DataTypes.DECIMAL(10, 2)),
            Column.of("paid", DataTypes.BOOLEAN()),
            Column.of("born", DataTypes.DATE()),
            Column.of("ordered", DataTypes.TIMESTAMP(3)),
            Column.of("seen", DataTypes.TIMESTAMP_LTZ(3)));

    static final EngineExpressions EXPRESSIONS = EngineExpressions.planning(ZoneId.of("UTC"));

    /** The SQL of the single part of {@code condition}, or {@code -} when it stays in the filter. */
    static String sql(String condition) {
        var parts = EXPRESSIONS.conjuncts(condition, COLUMNS);
        assertThat(parts).as(condition).hasSize(1);
        String translated = new JdbcFilterSql(H2.DIALECT).translate(parts.get(0));
        return translated == null ? "-" : translated;
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
            delimiterString = " => ",
            quoteCharacter = '"',
            value = {
                // numbers, dates and booleans compare as in the expression language
                "id > 5 => (\"id\" > 5)",
                "amount >= 10.5 => (\"amount\" >= 10.50)",
                "id <> 3 => (\"id\" <> 3)",
                "id IN (1, 2, 3) => (\"id\" IN (1, 2, 3))",
                "born < DATE '2026-01-01' => (\"born\" < DATE '2026-01-01')",
                "ordered >= TIMESTAMP '2026-01-01 08:30:00.5' => (\"ordered\" >= TIMESTAMP '2026-01-01 08:30:00.500000000')",
                "paid AND id > 0 OR paid IS NULL => ((\"paid\" AND (\"id\" > 0)) OR (\"paid\" IS NULL))",
                "NOT paid => (NOT \"paid\")",
                "amount IS NULL => (\"amount\" IS NULL)",
                "NOT (id = 1 OR amount IS NOT NULL) => (NOT ((\"id\" = 1) OR (\"amount\" IS NOT NULL)))",
                "COALESCE(amount, 0) > 1 => (COALESCE(\"amount\", 0.00) > 1.00)",
                "ABS(id) < 9 => (ABS(\"id\") < 9)",
                "CHAR_LENGTH(name) > 2 => (CHAR_LENGTH(\"name\") > 2)",
                // text only where more rows do no harm
                "name = 'O''Neil' => (\"name\" = 'O''Neil')",
                "name IN ('a', 'b') => (\"name\" IN ('a', 'b'))",
                "name LIKE 'a!%%' ESCAPE '!' => (\"name\" LIKE 'a!%%' ESCAPE '!')",
                "id = 1 OR name = 'a' => ((\"id\" = 1) OR (\"name\" = 'a'))",
                "name <> 'a' => -",
                "name > 'a' => -",
                "NOT name = 'a' => -",
                "NOT name LIKE 'a%' => -",
                "NOT name IN ('a') => -",
                // what a database may compute otherwise stays in the filter
                "id + 1 > 5 => -",
                "amount * 2 > 5 => -",
                "UPPER(name) = 'A' => -",
                "CAST(name AS INT) = 1 => -",
                "seen > TIMESTAMP_LTZ '2026-01-01 00:00:00+08:00' => -",
                "CASE WHEN paid THEN 1 ELSE 0 END = 1 => -",
            })
    void translatesWhatTheDatabaseComputesTheSame(String condition, String expected) {
        assertThat(sql(condition)).isEqualTo(expected);
    }
}
