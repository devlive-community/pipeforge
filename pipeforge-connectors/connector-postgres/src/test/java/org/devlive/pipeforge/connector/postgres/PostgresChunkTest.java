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
import java.util.Set;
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
 * {@code split.mode: primary-key-chunk} on PostgreSQL: chunks of a key of an integer and a string
 * column, probed while the readers read; every row is read once.
 */
@ExtendWith(TestkitExtension.class)
class PostgresChunkTest {

    static final TableId ORDERS = TableId.of("chunked", "orders");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    @ParameterizedTest(name = "PostgreSQL {0}")
    @ValueSource(strings = {"14", "16", "17"})
    void readsEveryRowOfACompositeKeyOnceInChunks(String version, TestkitEngine engine) throws Exception {
        Postgres db = new Postgres(version);
        db.drop(ORDERS);
        db.execute(
                "CREATE TABLE chunked.orders (tenant int, code text, amount int, PRIMARY KEY (tenant, code))",
                "INSERT INTO chunked.orders SELECT i % 7, 'c' || i, i FROM generate_series(1, 3000) i");
        Map<String, Object> options = new HashMap<>(db.options(ORDERS));
        options.put("split.mode", "primary-key-chunk");
        options.put("chunk-size", 400);
        String out = Datasets.output();
        try {
            TestRun run = engine.run(TestJob.named("chunks")
                            .source(new PostgresSourceFactory(), options)
                            .sink(TestkitConnectors.collect(), Map.of("dataset", out))
                            .parallelism(3))
                    .requireSuccess();
            assertThat(run.metrics().splitsAssigned())
                    .as("7 full chunks and one of 200 rows")
                    .isEqualTo(8);
            List<Row> rows = Datasets.written(out);
            assertThat(rows).hasSize(3000);
            Set<String> keys = new HashSet<>();
            rows.forEach(r -> keys.add(r.get(0) + "/" + r.get(1)));
            assertThat(keys).hasSize(3000);
        } finally {
            Datasets.release(out);
        }
    }
}
