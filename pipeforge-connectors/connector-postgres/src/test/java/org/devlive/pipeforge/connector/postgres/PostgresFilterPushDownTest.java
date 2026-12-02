/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.devlive.pipeforge.api.expression.OnError;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.core.expression.EngineExpressions;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestRun;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.TestkitExtension;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.devlive.pipeforge.transform.filter.FilterFactory;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.DockerClientFactory;

/**
 * A filter right after the PostgreSQL source: the parts it translates go into the WHERE clause, and the
 * rows are those of the condition in the expression language, whatever the database's collation.
 */
@ExtendWith(TestkitExtension.class)
class PostgresFilterPushDownTest {

    static final TableId ORDERS = TableId.of("pd", "orders");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    static TestJob job(Postgres db, String condition, String out, boolean filtered) {
        Map<String, Object> source = new HashMap<>(db.options(ORDERS));
        source.put("split.count", 2);
        TestJob job = TestJob.named("push-down")
                .source(new PostgresSourceFactory(), source)
                .parallelism(2);
        if (filtered) {
            job = job.transform(new FilterFactory(), Map.of("condition", condition));
        }
        return job.sink(TestkitConnectors.collect(), Map.of("dataset", out));
    }

    static Set<Long> ids(List<Row> rows) {
        Set<Long> ids = new HashSet<>();
        rows.forEach(r -> ids.add(((Number) r.get(0)).longValue()));
        return ids;
    }

    @ParameterizedTest(name = "PostgreSQL {0}")
    @ValueSource(strings = {"14", "16", "17"})
    void theRowsAreThoseOfTheConditionWithAndWithoutPushDown(String version, TestkitEngine engine) throws Exception {
        Postgres db = new Postgres(version);
        db.drop(ORDERS);
        db.execute(
                "CREATE SCHEMA IF NOT EXISTS pd",
                "CREATE TABLE pd.orders (id BIGINT PRIMARY KEY, name VARCHAR(20), amount DECIMAL(10, 2), placed DATE)",
                "INSERT INTO pd.orders VALUES (1, 'ada', 10.00, DATE '2026-01-01'), (2, 'Ada', 20.00, DATE '2026-02-01'),"
                        + " (3, 'ada ', 30.00, NULL), (4, 'a\\\\b', 40.00, DATE '2026-03-01'), (5, NULL, NULL, DATE '2026-04-01'),"
                        + " (6, 'o''neil', 60.00, DATE '2026-05-01')");
        String plain = Datasets.output();
        try {
            engine.run(job(db, "TRUE", plain, false)).requireSuccess();
            List<Row> all = Datasets.written(plain);
            assertThat(all).hasSize(6);
            for (String condition : List.of(
                    "name = 'ada'",
                    "name IN ('ada', 'o''neil') AND amount > 5",
                    "name = 'a\\\\b'",
                    "name LIKE 'A%' OR amount IS NULL",
                    "placed >= DATE '2026-02-01' AND NOT amount < 50",
                    "name <> 'ada' AND id > 1",
                    "COALESCE(amount, 0) < 25 AND CHAR_LENGTH(name) = 3")) {
                String out = Datasets.output();
                try {
                    TestRun run = engine.run(job(db, condition, out, true)).requireSuccess();
                    var model = EngineExpressions.planning(ZoneId.of("UTC"))
                            .compile(
                                    List.of(condition),
                                    job(db, condition, out, true)
                                            .plan()
                                            .node("src")
                                            .orElseThrow()
                                            .outputTables()
                                            .get(0)
                                            .columns(),
                                    OnError.FAIL);
                    Set<Long> expected = new HashSet<>();
                    all.stream().filter(model::test).forEach(r -> expected.add(((Number) r.get(0)).longValue()));
                    assertThat(ids(Datasets.written(out))).as(condition).isEqualTo(expected);
                    assertThat(run.metrics().rowsRead())
                            .as("%s: the source reads no more than the table", condition)
                            .isLessThanOrEqualTo(6);
                } finally {
                    Datasets.release(out);
                }
            }
            String out = Datasets.output();
            try {
                TestRun run = engine.run(job(db, "amount >= 40", out, true)).requireSuccess();
                assertThat(run.metrics().rowsRead())
                        .as("the database applies the condition")
                        .isEqualTo(2);
            } finally {
                Datasets.release(out);
            }
        } finally {
            Datasets.release(plain);
        }
    }
}
