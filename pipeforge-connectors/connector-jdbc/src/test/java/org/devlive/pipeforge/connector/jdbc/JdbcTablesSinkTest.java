/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.engine.api.TableMetrics;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestRun;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.TestkitExtension;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.devlive.pipeforge.testkit.data.TestData;
import org.devlive.pipeforge.testkit.data.TestTable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * A JDBC sink of many tables on H2: targets named after their inputs, created by the save mode,
 * written through a pool of one open table on one connection, and a table that cannot be written.
 */
@ExtendWith(TestkitExtension.class)
class JdbcTablesSinkTest {

    static final List<TestTable> TABLES = TestData.multiTables();

    private final H2 h2 = new H2("tables-sink");

    @BeforeEach
    void clean() throws Exception {
        for (TestTable table : TABLES) {
            h2.drop(ods(table));
        }
    }

    static TableId ods(TestTable table) {
        return TableId.of("ods", table.table().id().table());
    }

    Map<String, Object> options(Map<String, Object> extra) {
        Map<String, Object> options = new HashMap<>(h2.options(TableId.of("ods", "${table}")));
        options.putAll(extra);
        return options;
    }

    TestRun write(TestkitEngine engine, SinkFactory sink, Map<String, Object> options) {
        List<String> inputs = TABLES.stream().map(Datasets::input).toList();
        try {
            return engine.run(TestJob.named("tables")
                    .source(TestkitConnectors.rows(), Map.of("dataset", String.join(",", inputs), "splits", 4))
                    .sink(sink, options)
                    .parallelism(2));
        } finally {
            inputs.forEach(Datasets::release);
        }
    }

    @Test
    void namesEachTargetAfterItsInput() {
        JdbcSinkConfig config = JdbcSinkConfig.of(
                ReadonlyConfig.of(Map.of("url", "jdbc:h2:mem:x", "table", "${db}_ods.p_${table}")), H2.DIALECT, "out");
        assertThat(config.namesTablesAfterInputs()).isTrue();
        assertThat(config.target(TableId.of("shop", "orders"))).isEqualTo(TableId.of("shop_ods", "p_orders"));
        JdbcSinkConfig bySchema = JdbcSinkConfig.of(
                ReadonlyConfig.of(Map.of("url", "jdbc:h2:mem:x", "table", "ods.${schema}_${table}")),
                H2.DIALECT,
                "out");
        assertThat(bySchema.target(TableId.of("fleet", "big")))
                .as("the first part of a two-part name, such as a PostgreSQL schema")
                .isEqualTo(TableId.of("ods", "fleet_big"));
        assertThat(bySchema.target(new TableId(null, "pg", "fleet", "big"))).isEqualTo(TableId.of("ods", "fleet_big"));
        assertThatThrownBy(() -> config.target(TableId.of("orders")))
                .as("a table without a database")
                .hasMessageContaining("has no db");
        JdbcSinkConfig fixed = JdbcSinkConfig.of(
                ReadonlyConfig.of(Map.of("url", "jdbc:h2:mem:x", "table", "dw.orders")), H2.DIALECT, "out");
        assertThat(fixed.namesTablesAfterInputs()).isFalse();
        assertThat(fixed.target(TableId.of("shop", "orders"))).isEqualTo(TableId.of("dw", "orders"));
    }

    @Test
    void createsAndWritesEveryTableThroughOneOpenTable(TestkitEngine engine) throws Exception {
        TestRun run = write(
                        engine, new TestFactories.TablesSink(), options(Map.of("max-open-tables", 1, "batch-size", 7)))
                .requireSuccess()
                .requireReconciled();
        long total = 0;
        for (TestTable table : TABLES) {
            var written = h2.rows(table.table().withId(ods(table)));
            assertThat(written)
                    .as("rows of %s", ods(table))
                    .hasSize(table.rows().size());
            total += written.size();
            assertThat(run.metrics().table("out", table.table().id().toQualifiedName()))
                    .hasValueSatisfying(t -> {
                        assertThat(t.rows()).isEqualTo(table.rows().size());
                        assertThat(t.state()).isEqualTo(TableMetrics.State.FINISHED);
                    });
        }
        assertThat(run.metrics().rowsWritten()).isEqualTo(total);
        assertThat(run.metrics().node("out").orElseThrow().rowsIn()).isEqualTo(total);

        // a second run finds the tables and empties each before it writes it again
        write(engine, new TestFactories.TablesSink(), options(Map.of("data-save-mode", "truncate")))
                .requireSuccess();
        for (TestTable table : TABLES) {
            assertThat(h2.rows(table.table().withId(ods(table))))
                    .hasSize(table.rows().size());
        }
    }

    @Test
    void refusesTablesItCannotNameOrWrite(TestkitEngine engine) {
        assertThatThrownBy(() -> plan(new TestFactories.Sink(), options(Map.of())))
                .as("a plugin sink that does not write many tables")
                .isInstanceOfSatisfying(
                        PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.TOPOLOGY_UNSUPPORTED));
        Map<String, Object> oneTarget = new HashMap<>(options(Map.of()));
        oneTarget.put("table", "ods.everything");
        assertThatThrownBy(() -> plan(new TestFactories.TablesSink(), oneTarget))
                .as("one target for three tables")
                .isInstanceOfSatisfying(PipeForgeException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.TOPOLOGY_UNSUPPORTED);
                    assertThat(e.getMessage()).contains("${table}");
                });
        assertThatThrownBy(() -> plan(new TestFactories.TablesSink(), options(Map.of("resume.progress-table", "on"))))
                .isInstanceOfSatisfying(
                        PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.OPTION_INVALID));
    }

    private void plan(SinkFactory sink, Map<String, Object> options) {
        List<String> inputs = TABLES.stream().map(Datasets::input).toList();
        try {
            TestJob.named("tables")
                    .source(TestkitConnectors.rows(), Map.of("dataset", String.join(",", inputs)))
                    .sink(sink, options)
                    .plan();
        } finally {
            inputs.forEach(Datasets::release);
        }
    }

    @Test
    void underSkipATableThatCannotBeWrittenIsLeftOut(TestkitEngine engine) throws Exception {
        TestTable refused = TABLES.get(0);
        h2.create(refused.table().withId(ods(refused)), List.of());
        h2.execute("CREATE TRIGGER \"refusing\" BEFORE INSERT ON " + H2.DIALECT.quote(ods(refused))
                + " FOR EACH ROW CALL '" + RefusingTrigger.class.getName() + "'");

        TestRun run = write(engine, new TestFactories.TablesSink(), options(Map.of("table.failure-policy", "skip")))
                .requireSuccess();
        assertThat(h2.rows(refused.table().withId(ods(refused)))).isEmpty();
        for (TestTable table : TABLES.subList(1, TABLES.size())) {
            assertThat(h2.rows(table.table().withId(ods(table))))
                    .hasSize(table.rows().size());
        }
        assertThat(run.metrics().table("out", refused.table().id().toQualifiedName()))
                .hasValueSatisfying(t -> {
                    assertThat(t.state()).isEqualTo(TableMetrics.State.SKIPPED);
                    assertThat(t.errorMessage()).contains("permission denied");
                });

        TestRun failing = write(engine, new TestFactories.TablesSink(), options(Map.of()));
        assertThat(failing.status())
                .as("table.failure-policy: fail by default")
                .isEqualTo(org.devlive.pipeforge.engine.api.JobStatus.FAILED);
        assertThat(failing.result().error().code()).isEqualTo(ErrorCode.SINK_FAILED);
    }
}
