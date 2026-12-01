/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.postgres;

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
 * {@code split.mode: sampling} on PostgreSQL with TABLESAMPLE: a skewed integer key and a text key
 * in the database's collation, whose order is not Java's; every row is read exactly once.
 */
@ExtendWith(TestkitExtension.class)
class PostgresSamplingTest {

    static final TableId SKEWED = TableId.of("sampled", "skewed");
    static final TableId NAMES = TableId.of("sampled", "names");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    static List<Row> read(TestkitEngine engine, Postgres postgres, TableId table, String column) {
        Map<String, Object> options = new HashMap<>(postgres.options(table));
        options.put("split.mode", "sampling");
        options.put("split.column", column);
        options.put("split.count", 5);
        String out = Datasets.output();
        try {
            TestRun run = engine.run(TestJob.named("sampled")
                            .source(new PostgresSourceFactory(), options)
                            .sink(TestkitConnectors.collect(), Map.of("dataset", out))
                            .parallelism(2))
                    .requireSuccess();
            assertThat(run.metrics().splitsAssigned()).isEqualTo(5);
            return Datasets.written(out);
        } finally {
            Datasets.release(out);
        }
    }

    @ParameterizedTest(name = "PostgreSQL {0}")
    @ValueSource(strings = {"14", "16", "17"})
    void readsEveryRowOnceWithCutsTheDatabaseOrders(String version, TestkitEngine engine) throws Exception {
        Postgres postgres = new Postgres(version);
        postgres.drop(SKEWED);
        postgres.drop(NAMES);
        postgres.execute(
                "CREATE TABLE sampled.skewed (id bigint PRIMARY KEY, name text)",
                "INSERT INTO sampled.skewed SELECT i, 'n' || i FROM generate_series(1, 20000) i",
                "INSERT INTO sampled.skewed VALUES (1000000000001, 'far'), (1000000000002, 'far')",
                "CREATE TABLE sampled.names (name text PRIMARY KEY, n int)",
                "INSERT INTO sampled.names SELECT (ARRAY['a', 'B', 'é', 'Z'])[1 + i % 4] || 'w' || i, i"
                        + " FROM generate_series(0, 1999) i",
                "ANALYZE sampled.skewed",
                "ANALYZE sampled.names");
        // the sample spreads over the whole table, not over a few pages of neighbouring keys
        try (java.sql.Connection connection = postgres.connect();
                java.sql.Statement statement = connection.createStatement();
                java.sql.ResultSet sample = statement.executeQuery("SELECT MIN(id), MAX(id), COUNT(*) FROM ("
                        + PostgresSourceFactory.DIALECT.sampleQuery(SKEWED, "id", 2.5) + ") s")) {
            sample.next();
            assertThat(sample.getLong(1)).isLessThan(2_000);
            assertThat(sample.getLong(2)).isGreaterThan(18_000);
            assertThat(sample.getLong(3)).isBetween(250L, 800L);
        }
        List<Row> skewed = read(engine, postgres, SKEWED, "id");
        assertThat(skewed).hasSize(20002);
        assertThat(new HashSet<>(skewed.stream().map(r -> r.get(0)).toList())).hasSize(20002);
        List<Row> names = read(engine, postgres, NAMES, "name");
        assertThat(names).hasSize(2000);
        assertThat(new HashSet<>(names.stream().map(r -> r.get(0)).toList())).hasSize(2000);
    }
}
