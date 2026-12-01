/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.devlive.pipeforge.api.type.DataTypes.INT64;
import static org.devlive.pipeforge.api.type.DataTypes.STRING;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.devlive.pipeforge.api.capability.SupportsRowCount.RowCountSource;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.GenericRow;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestRun;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.TestkitExtension;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The rows a JDBC source says it will read: the sum of the tables' statistics, unknown when a table
 * has none, or counted with {@code pre-count}.
 */
@ExtendWith(TestkitExtension.class)
class JdbcRowCountTest {

    static final TableId A = TableId.parse("counted.a");
    static final TableId B = TableId.parse("counted.b");

    /** The ANSI dialect with the statistics the test gives it. */
    static final class Statistics extends AbstractJdbcDialect {
        private static final long serialVersionUID = 1L;
        private final HashMap<String, Long> rows;

        Statistics(Map<String, Long> rows) {
            this.rows = new HashMap<>(rows);
        }

        @Override
        public String name() {
            return "jdbc";
        }

        @Override
        public OptionalLong estimatedRows(Connection connection, TableId table) {
            Long value = rows.get(table.table().toLowerCase(java.util.Locale.ROOT));
            return value == null ? OptionalLong.empty() : OptionalLong.of(value);
        }
    }

    private final H2 h2 = new H2("row-count");

    @BeforeEach
    void tables() throws Exception {
        CatalogTable table = CatalogTable.of(
                        A, List.of(Column.of("id", INT64().notNull()), Column.of("name", STRING())))
                .withPrimaryKey("id");
        for (TableId id : List.of(A, B)) {
            h2.drop(id);
            List<Row> rows = new ArrayList<>();
            for (long i = 0; i < (id == A ? 120 : 7); i++) {
                rows.add(GenericRow.of(id, i, "n" + i));
            }
            h2.create(table.withId(id), rows);
        }
    }

    /** The source over the test tables; with many tables or a query, {@code table} is left out. */
    JdbcSource source(JdbcDialect dialect, Map<String, Object> extra) {
        Map<String, Object> options = new HashMap<>(h2.options(A));
        if (extra.containsKey("tables.include") || extra.containsKey("query")) {
            options.remove("table");
        }
        options.putAll(extra);
        return new JdbcSource(JdbcSourceConfig.of(ReadonlyConfig.of(options), dialect, "src"), dialect);
    }

    static final Map<String, Object> MANY = Map.of("tables.include", List.of("counted\\..*"));

    @Test
    void sumsTheStatisticsOfTheTablesOrDoesNotKnow() {
        JdbcSource both = source(new Statistics(Map.of("a", 100L, "b", 5L)), MANY);
        assertThat(both.estimatedRowCount()).isEqualTo(105);
        assertThat(both.rowCountSource()).isEqualTo(RowCountSource.STATISTICS);
        assertThat(source(new Statistics(Map.of("a", 100L)), MANY).estimatedRowCount())
                .as("b has no statistics: a sum without it would mislead")
                .isEqualTo(-1);
        assertThat(source(new Statistics(Map.of("a", 100L)), Map.of()).estimatedRowCount())
                .as("one table")
                .isEqualTo(100);
    }

    @Test
    void countsTablesAndQueriesWithPreCount() {
        JdbcSource tables =
                source(new Statistics(Map.of()), Map.of("tables.include", List.of("counted\\..*"), "pre-count", true));
        assertThat(tables.estimatedRowCount()).isEqualTo(127);
        assertThat(tables.rowCountSource()).isEqualTo(RowCountSource.PRECOUNT);
        JdbcSource query = source(
                new Statistics(Map.of()),
                Map.of("query", "SELECT * FROM \"counted\".\"a\" WHERE \"id\" < 30", "pre-count", true));
        assertThat(query.estimatedRowCount()).isEqualTo(30);
        assertThat(source(new Statistics(Map.of("a", 1L)), Map.of("query", "SELECT 1"))
                        .estimatedRowCount())
                .as("statistics know nothing of a query")
                .isEqualTo(-1);
    }

    @Test
    void aRunThatSucceededKnowsItsRowsExactly(TestkitEngine engine) {
        String out = Datasets.output();
        try {
            Map<String, Object> options = new HashMap<>(h2.options(A));
            options.put("pre-count", true);
            TestRun run = engine.run(TestJob.named("counted")
                            .source(new TestFactories.Source(), options)
                            .sink(TestkitConnectors.collect(), Map.of("dataset", out)))
                    .requireSuccess();
            assertThat(run.metrics().rowsExpected()).isEqualTo(120);
            assertThat(run.metrics().rowsExpectedSource()).isEqualTo("COMPLETED");
        } finally {
            Datasets.release(out);
        }
    }
}
