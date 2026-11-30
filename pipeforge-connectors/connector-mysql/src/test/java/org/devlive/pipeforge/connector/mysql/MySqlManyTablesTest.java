/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.mysql;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.engine.api.JobStatus;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestRun;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.DockerClientFactory;

/**
 * Many tables on MySQL: the largest first by {@code DATA_LENGTH}, options per table, and a table
 * whose tablespace is discarded, which MySQL describes but cannot read.
 */
class MySqlManyTablesTest {

    static final TableId BIG = TableId.of("fleet", "big");
    static final TableId SMALL = TableId.of("fleet", "small");
    static final TableId BROKEN = TableId.of("fleet", "broken");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    static MySql fleet(String version) throws Exception {
        MySql mysql = new MySql(version);
        for (TableId table : List.of(BIG, SMALL, BROKEN)) {
            mysql.drop(table);
        }
        mysql.execute(
                "CREATE TABLE fleet.big (id BIGINT PRIMARY KEY, name VARCHAR(100))",
                "CREATE TABLE fleet.small (id BIGINT PRIMARY KEY, name VARCHAR(100))",
                "CREATE TABLE fleet.broken (id BIGINT PRIMARY KEY, name VARCHAR(100))",
                "SET SESSION cte_max_recursion_depth = 10000",
                "INSERT INTO fleet.big WITH RECURSIVE n (i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 3000)"
                        + " SELECT i, REPEAT('b', 80) FROM n",
                "INSERT INTO fleet.small VALUES (1, 's1'), (2, 's2'), (3, 's3'), (4, 's4'), (5, 's5')",
                "INSERT INTO fleet.broken VALUES (1, 'x')",
                "ANALYZE TABLE fleet.big, fleet.small",
                "ALTER TABLE fleet.broken DISCARD TABLESPACE");
        return mysql;
    }

    static TestRun read(TestkitEngine engine, MySql mysql, Map<String, Object> extra, String out) {
        Map<String, Object> options = new HashMap<>(mysql.options(BIG));
        options.remove("table");
        options.put("tables.include", List.of("fleet\\..*"));
        options.put("split.count", 2);
        options.putAll(extra);
        return engine.run(TestJob.named("fleet")
                .source(new MySqlSourceFactory(), options)
                .sink(TestkitConnectors.collect(), Map.of("dataset", out))
                .parallelism(2));
    }

    @ParameterizedTest(name = "MySQL {0}")
    @ValueSource(strings = {"8.0", "8.4"})
    void readsTheLargestTableFirstAndSkipsOneThatCannotBeRead(String version) throws Exception {
        MySql mysql = fleet(version);
        try (Connection connection = mysql.connect()) {
            MySqlDialect dialect = MySqlSourceFactory.DIALECT;
            assertThat(dialect.tableSize(connection, BIG).orElseThrow())
                    .isGreaterThan(dialect.tableSize(connection, SMALL).orElseThrow());
        }
        try (TestkitEngine engine = new TestkitEngine()) {
            String out = Datasets.output();
            try {
                TestRun run = read(
                                engine,
                                mysql,
                                Map.of(
                                        "table.failure-policy",
                                        "skip",
                                        "table-options",
                                        Map.of("fleet.big", Map.of("split.count", 4))),
                                out)
                        .requireSuccess();
                List<Row> rows = Datasets.written(out);
                assertThat(rows).filteredOn(r -> r.table().equals(BIG)).hasSize(3000);
                assertThat(rows).filteredOn(r -> r.table().equals(SMALL)).hasSize(5);
                assertThat(rows).filteredOn(r -> r.table().equals(BROKEN)).isEmpty();
                assertThat(run.metrics().splitsAssigned())
                        .as("4 of big, 2 of small; broken fails already while it is split")
                        .isEqualTo(6);
            } finally {
                Datasets.release(out);
            }
            String failing = Datasets.output();
            try {
                TestRun run = read(engine, mysql, Map.of(), failing);
                assertThat(run.status()).isEqualTo(JobStatus.FAILED);
                assertThat(run.result().error().code().category()).isNotEqualTo(ErrorCode.CONN_REFUSED.category());
            } finally {
                Datasets.release(failing);
            }
        } finally {
            for (TableId table : List.of(BIG, SMALL, BROKEN)) {
                mysql.drop(table);
            }
        }
    }
}
