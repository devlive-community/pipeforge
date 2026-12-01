/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.engine.api.JobStatus;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestRun;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.TestkitExtension;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** A source of many tables: options per table, the order of the tables and tables that fail. */
@ExtendWith(TestkitExtension.class)
class JdbcManyTablesTest {

    static final TableId BIG = TableId.parse("fleet.big");
    static final TableId SMALL = TableId.parse("fleet.small");
    static final TableId BROKEN = TableId.parse("fleet.broken");

    /**
     * The ANSI dialect with sizes for the tables, and a query of {@code fleet.broken} that names a
     * table that does not exist: the table can be described but not read.
     */
    static final class TestDialect extends AbstractJdbcDialect {
        private static final long serialVersionUID = 1L;

        private final HashMap<String, Long> sizes;

        TestDialect(Map<String, Long> sizes) {
            this.sizes = new HashMap<>(sizes);
        }

        @Override
        public String name() {
            return "jdbc";
        }

        @Override
        public OptionalLong tableSize(Connection connection, TableId table) {
            Long size = sizes.get(table.toQualifiedName());
            return size == null ? OptionalLong.empty() : OptionalLong.of(size);
        }

        @Override
        public String selectExpressions(
                TableId table, List<String> expressions, @Nullable String predicate, @Nullable String partition) {
            String select = super.selectExpressions(table, expressions, predicate, partition);
            return table.table().equalsIgnoreCase("broken")
                    ? select.replace(quote(table), "\"fleet\".\"nowhere\"")
                    : select;
        }
    }

    static final TestDialect DIALECT = new TestDialect(Map.of("fleet.big", 9_000L, "fleet.broken", 50L));

    private final H2 h2 = new H2("many-tables");

    @BeforeEach
    void tables() throws Exception {
        h2.execute(
                "CREATE SCHEMA IF NOT EXISTS \"fleet\"",
                "DROP TABLE IF EXISTS \"fleet\".\"big\"",
                "DROP TABLE IF EXISTS \"fleet\".\"small\"",
                "DROP TABLE IF EXISTS \"fleet\".\"broken\"",
                "CREATE TABLE \"fleet\".\"big\" (\"id\" BIGINT PRIMARY KEY, \"name\" VARCHAR(20))",
                "CREATE TABLE \"fleet\".\"small\" (\"id\" BIGINT PRIMARY KEY, \"name\" VARCHAR(20))",
                "CREATE TABLE \"fleet\".\"broken\" (\"id\" BIGINT PRIMARY KEY, \"name\" VARCHAR(20))",
                "INSERT INTO \"fleet\".\"big\" SELECT X, 'b' || X FROM SYSTEM_RANGE(1, 200)",
                "INSERT INTO \"fleet\".\"small\" SELECT X, 's' || X FROM SYSTEM_RANGE(1, 5)",
                "INSERT INTO \"fleet\".\"broken\" SELECT X, 'x' || X FROM SYSTEM_RANGE(1, 10)");
    }

    Map<String, Object> options(Map<String, Object> extra) {
        Map<String, Object> options = new LinkedHashMap<>(h2.options(BIG));
        options.remove("table");
        options.put("tables.include", List.of("fleet\\..*"));
        options.put("split.count", 2);
        options.putAll(extra);
        return options;
    }

    TestJob job(Map<String, Object> source, String out) {
        return TestJob.named("many")
                .source(new TestFactories.Source(DIALECT), source)
                .sink(TestkitConnectors.collect(), Map.of("dataset", out))
                .parallelism(2);
    }

    @Test
    void aTableOverridesTheSplitsOfTheNode(TestkitEngine engine) {
        String out = Datasets.output();
        try {
            TestRun run = engine.run(job(
                            options(Map.of(
                                    "tables.exclude", List.of(".*broken"),
                                    "table-options", Map.of("fleet.big", Map.of("split.count", 5, "fetch-size", 50)))),
                            out))
                    .requireSuccess()
                    .requireReconciled();
            assertThat(Datasets.written(out)).hasSize(205);
            assertThat(run.metrics().splitsAssigned())
                    .as("5 ranges of big, 2 of small")
                    .isEqualTo(7);
        } finally {
            Datasets.release(out);
        }
    }

    @Test
    void readsTheLargestTablesFirstOrByName() throws Exception {
        List<TableId> tables = List.of(SMALL, BROKEN, BIG);
        try (Connection connection = h2.connect()) {
            assertThat(enumerator(Map.of()).ordered(connection, tables))
                    .as("by size, the table without statistics last")
                    .containsExactly(BIG, BROKEN, SMALL);
            assertThat(enumerator(Map.of("table-order", "name")).ordered(connection, tables))
                    .containsExactly(BIG, BROKEN, SMALL);
            assertThat(enumerator(Map.of("table-order", "name")).ordered(connection, List.of(SMALL, BIG)))
                    .containsExactly(BIG, SMALL);
        }
    }

    JdbcSplitEnumerator enumerator(Map<String, Object> extra) {
        JdbcSourceConfig config = JdbcSourceConfig.of(ReadonlyConfig.of(options(extra)), DIALECT, "src");
        return new JdbcSplitEnumerator(config, DIALECT, null, getClass().getClassLoader(), null);
    }

    @Test
    void aTableThatCannotBeReadIsSkippedAndTheOthersAreRead(TestkitEngine engine) {
        String out = Datasets.output();
        try {
            TestRun run = engine.run(job(options(Map.of("table.failure-policy", "skip")), out))
                    .requireSuccess();
            List<Row> rows = Datasets.written(out);
            assertThat(rows).filteredOn(r -> r.table().equals(BIG)).hasSize(200);
            assertThat(rows).filteredOn(r -> r.table().equals(SMALL)).hasSize(5);
            assertThat(rows).filteredOn(r -> r.table().equals(BROKEN)).isEmpty();
            assertThat(run.metrics().table("src", BROKEN.toQualifiedName()))
                    .as("the run's metrics show the skipped table with the reason")
                    .hasValueSatisfying(t -> {
                        assertThat(t.state()).isEqualTo(org.devlive.pipeforge.engine.api.TableMetrics.State.SKIPPED);
                        assertThat(t.errorMessage()).isNotBlank();
                    });
            assertThat(run.metrics().table("src", BIG.toQualifiedName())).hasValueSatisfying(t -> {
                assertThat(t.rows()).isEqualTo(200);
                assertThat(t.state()).isEqualTo(org.devlive.pipeforge.engine.api.TableMetrics.State.FINISHED);
            });
        } finally {
            Datasets.release(out);
        }

        String failing = Datasets.output();
        try {
            TestRun run = engine.run(job(options(Map.of()), failing));
            assertThat(run.status()).as("table.failure-policy: fail by default").isEqualTo(JobStatus.FAILED);
            assertThat(run.result().error().code()).isEqualTo(ErrorCode.TABLE_NOT_FOUND);
        } finally {
            Datasets.release(failing);
        }
    }

    @Test
    void tableOptionsMustNameATableTheSourceReadsAndAKeyATableHas() {
        assertThatThrownBy(
                        () -> job(options(Map.of("table-options", Map.of("fleet.gone", Map.of("split.count", 2)))), "x")
                                .plan())
                .isInstanceOfSatisfying(
                        PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.OPTION_INVALID))
                .hasMessageContaining("fleet.gone")
                .hasMessageContaining("the source reads no table of this name");
        assertThatThrownBy(
                        () -> job(options(Map.of("table-options", Map.of("fleet.big", Map.of("batch-size", 2)))), "x")
                                .plan())
                .hasMessageContaining("a table can override split.column, split.mode, split.count, fetch-size");
        assertThatThrownBy(
                        () -> job(options(Map.of("table-options", Map.of("fleet.big", Map.of("split.count", 0)))), "x")
                                .plan())
                .hasMessageContaining("fleet.big.split.count")
                .hasMessageContaining("at least 1");
        assertThatThrownBy(() -> job(
                                options(Map.of("table-options", Map.of("fleet.big", Map.of("split.mode", "hash")))),
                                "x")
                        .plan())
                .hasMessageContaining("expected one of range, sampling");
        // names are matched without regard to case, as tables are looked up
        job(options(Map.of("table-options", Map.of("FLEET.BIG", Map.of("split.mode", "none")))), "x")
                .plan();
    }

    @Test
    void theOptionsOfATableReplaceTheNodesOnlyWhereTheyAreWritten() {
        JdbcSourceConfig config = JdbcSourceConfig.of(
                ReadonlyConfig.of(options(Map.of(
                        "split.column",
                        "id",
                        "fetch-size",
                        300,
                        "table-options",
                        Map.of("fleet.big", Map.of("split.mode", "none", "fetch-size", 50))))),
                DIALECT,
                "src");
        assertThat(config.splitMode(BIG)).isEqualTo(JdbcSplitMode.NONE);
        assertThat(config.fetchSize(BIG)).isEqualTo(50);
        assertThat(config.splitColumn(BIG)).isEqualTo("id");
        assertThat(config.splitCount(BIG)).isEqualTo(2);
        assertThat(config.splitMode(SMALL)).isEqualTo(JdbcSplitMode.RANGE);
        assertThat(config.fetchSize(SMALL)).isEqualTo(300);
        assertThat(config.fetchSize(null)).isEqualTo(300);
    }
}
