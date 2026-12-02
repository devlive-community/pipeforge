/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.core.explain.PlanExplainer;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestRun;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.TestkitExtension;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.devlive.pipeforge.transform.filter.FilterFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * A filter right after a JDBC source on H2: the source reads only the rows the translated parts
 * select, the filter the rest, and the result is the same as without push-down.
 */
@ExtendWith(TestkitExtension.class)
class JdbcFilterPushDownTest {

    static final TableId ORDERS = TableId.parse("pd.orders");

    private final H2 h2 = new H2("push-down");

    @BeforeEach
    void table() throws Exception {
        h2.execute(
                "CREATE SCHEMA IF NOT EXISTS \"pd\"",
                "DROP TABLE IF EXISTS \"pd\".\"orders\"",
                "CREATE TABLE \"pd\".\"orders\" (\"id\" BIGINT PRIMARY KEY, \"status\" VARCHAR(10),"
                        + " \"amount\" DECIMAL(10, 2))",
                "INSERT INTO \"pd\".\"orders\" SELECT X, CASE MOD(X, 3) WHEN 0 THEN 'PAID' WHEN 1 THEN 'paid'"
                        + " ELSE NULL END, X * 1.5 FROM SYSTEM_RANGE(1, 300)");
    }

    TestJob job(String condition, String out, boolean filtered) {
        Map<String, Object> source = new HashMap<>(h2.options(ORDERS));
        source.put("split.count", 3);
        TestJob job = TestJob.named("push-down")
                .source(new TestFactories.Source(), source)
                .parallelism(2);
        if (filtered) {
            job = job.transform(new FilterFactory(), Map.of("condition", condition));
        }
        return job.sink(TestkitConnectors.collect(), Map.of("dataset", out));
    }

    Set<Long> ids(List<Row> rows) {
        Set<Long> ids = new HashSet<>();
        rows.forEach(r -> ids.add(((Number) r.get(0)).longValue()));
        return ids;
    }

    @Test
    void theSourceReadsOnlyWhatThePushedPartsSelectAndTheResultIsTheSame(TestkitEngine engine) {
        String condition = "amount > 150 AND status = 'PAID' AND UPPER(status) = 'PAID'";
        String out = Datasets.output();
        try {
            TestJob job = job(condition, out, true);
            assertThat(PlanExplainer.text(job.plan()))
                    .contains("Pushed to sources")
                    .contains("(`amount` > 150.00)")
                    .contains("(`status` = 'PAID')")
                    .doesNotContain("UPPER(`status`)");
            TestRun run = engine.run(job).requireSuccess().requireReconciled();
            List<Row> rows = Datasets.written(out);
            Set<Long> expected = new HashSet<>();
            for (long id = 1; id <= 300; id++) {
                if (id * 1.5 > 150 && id % 3 == 0) {
                    expected.add(id);
                }
            }
            assertThat(ids(rows)).isEqualTo(expected);
            assertThat(run.metrics().rowsRead())
                    .as("only the rows of the pushed parts are read")
                    .isEqualTo(expected.size());
        } finally {
            Datasets.release(out);
        }
    }

    @Test
    void partsThatStayInTheFilterGiveTheSameRowsAsWithoutPushDown(TestkitEngine engine) {
        for (String condition : List.of(
                "status <> 'PAID' OR status IS NULL",
                "NOT (amount < 30 OR id IN (40, 41))",
                "amount BETWEEN 10 AND 20 OR status LIKE 'p%'",
                "COALESCE(status, 'none') = 'none' AND id * 2 > 100")) {
            String pushed = Datasets.output();
            String plain = Datasets.output();
            try {
                engine.run(job(condition, pushed, true)).requireSuccess();
                engine.run(job("TRUE", plain, false)).requireSuccess();
                List<Row> all = Datasets.written(plain);
                var model = org.devlive.pipeforge.core.expression.EngineExpressions.planning(java.time.ZoneId.of("UTC"))
                        .compile(
                                List.of(condition),
                                job(condition, pushed, true)
                                        .plan()
                                        .node("src")
                                        .orElseThrow()
                                        .outputTables()
                                        .get(0)
                                        .columns(),
                                org.devlive.pipeforge.api.expression.OnError.FAIL);
                Set<Long> expected = new HashSet<>();
                all.stream().filter(model::test).forEach(r -> expected.add(((Number) r.get(0)).longValue()));
                assertThat(ids(Datasets.written(pushed))).as(condition).isEqualTo(expected);
            } finally {
                Datasets.release(pushed);
                Datasets.release(plain);
            }
        }
    }
}
