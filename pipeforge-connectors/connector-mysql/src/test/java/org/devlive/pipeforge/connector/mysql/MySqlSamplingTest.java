/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.mysql;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestRun;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.TestkitExtension;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.DockerClientFactory;

/**
 * {@code split.mode: sampling} on MySQL, which has no TABLESAMPLE: cut points read along the index,
 * for a skewed integer key and for a string key in utf8mb4_0900_ai_ci, which ignores case and
 * accents; every row is read exactly once.
 */
@ExtendWith(TestkitExtension.class)
class MySqlSamplingTest {

    static final TableId SKEWED = TableId.of("sampled", "skewed");
    static final TableId NAMES = TableId.of("sampled", "names");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    static List<Row> read(TestkitEngine engine, MySql mysql, TableId table, String column) {
        Map<String, Object> options = new HashMap<>(mysql.options(table));
        options.put("split.mode", "sampling");
        options.put("split.column", column);
        options.put("split.count", 5);
        String out = Datasets.output();
        try {
            TestRun run = engine.run(TestJob.named("sampled")
                            .source(new MySqlSourceFactory(), options)
                            .sink(TestkitConnectors.collect(), Map.of("dataset", out))
                            .parallelism(2))
                    .requireSuccess();
            assertThat(run.metrics().splitsAssigned()).isEqualTo(5);
            return Datasets.written(out);
        } finally {
            Datasets.release(out);
        }
    }

    @ParameterizedTest(name = "MySQL {0}")
    @ValueSource(strings = {"8.0", "8.4"})
    void readsEveryRowOnceWithCutsTheDatabaseOrders(String version, TestkitEngine engine) throws Exception {
        MySql mysql = new MySql(version);
        mysql.drop(SKEWED);
        mysql.drop(NAMES);
        mysql.execute(
                "CREATE TABLE sampled.skewed (id BIGINT PRIMARY KEY, name VARCHAR(20))",
                "SET SESSION cte_max_recursion_depth = 10000",
                "INSERT INTO sampled.skewed WITH RECURSIVE n (i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 3000)"
                        + " SELECT i, CONCAT('n', i) FROM n",
                "INSERT INTO sampled.skewed VALUES (1000000000001, 'far'), (1000000000002, 'far')",
                "CREATE TABLE sampled.names (name VARCHAR(40) COLLATE utf8mb4_0900_ai_ci PRIMARY KEY, n INT)",
                // mixed case and accents: Java orders upper case and accented letters apart
                "INSERT INTO sampled.names WITH RECURSIVE n (i) AS (SELECT 0 UNION ALL SELECT i + 1 FROM n WHERE i < 999)"
                        + " SELECT CONCAT(ELT(1 + i % 4, 'a', 'B', 'é', 'Z'), 'w', i), i FROM n");
        List<Row> skewed = read(engine, mysql, SKEWED, "id");
        assertThat(skewed).hasSize(3002);
        assertThat(new HashSet<>(skewed.stream().map(r -> r.get(0)).toList())).hasSize(3002);
        List<Row> names = read(engine, mysql, NAMES, "name");
        assertThat(names).hasSize(1000);
        assertThat(new HashSet<>(names.stream().map(r -> r.get(0)).toList())).hasSize(1000);
    }
}
