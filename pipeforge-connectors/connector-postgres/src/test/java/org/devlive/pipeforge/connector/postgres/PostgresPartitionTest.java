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
 * {@code split.mode: partition} and {@code auto} on PostgreSQL: a split per leaf partition, one of
 * them sub-partitioned and one in another schema, partitions larger than {@code partition.max-rows}
 * by {@code reltuples} cut into ranges; every row is read once.
 */
@ExtendWith(TestkitExtension.class)
class PostgresPartitionTest {

    static final TableId ORDERS = TableId.of("parted", "orders");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    static long read(TestkitEngine engine, Postgres db, Map<String, Object> extra) {
        Map<String, Object> options = new HashMap<>(db.options(ORDERS));
        options.putAll(extra);
        String out = Datasets.output();
        try {
            long splits = engine.run(TestJob.named("partitions")
                            .source(new PostgresSourceFactory(), options)
                            .sink(TestkitConnectors.collect(), Map.of("dataset", out))
                            .parallelism(3))
                    .requireSuccess()
                    .metrics()
                    .splitsAssigned();
            List<Row> written = Datasets.written(out);
            assertThat(written).hasSize(3000);
            assertThat(new HashSet<>(written.stream().map(r -> r.get(0)).toList()))
                    .hasSize(3000);
            return splits;
        } finally {
            Datasets.release(out);
        }
    }

    @ParameterizedTest(name = "PostgreSQL {0}")
    @ValueSource(strings = {"14", "16", "17"})
    void readsALeafPartitionPerSplit(String version, TestkitEngine engine) throws Exception {
        Postgres db = new Postgres(version);
        db.drop(ORDERS);
        db.execute(
                "CREATE SCHEMA IF NOT EXISTS parted_archive",
                "CREATE TABLE parted.orders (id int PRIMARY KEY, amount int) PARTITION BY RANGE (id)",
                "CREATE TABLE parted.orders_a PARTITION OF parted.orders FOR VALUES FROM (MINVALUE) TO (1001)",
                "CREATE TABLE parted.orders_b PARTITION OF parted.orders FOR VALUES FROM (1001) TO (2001)"
                        + " PARTITION BY HASH (id)",
                "CREATE TABLE parted.orders_b0 PARTITION OF parted.orders_b FOR VALUES WITH (MODULUS 2, REMAINDER 0)",
                "CREATE TABLE parted.orders_b1 PARTITION OF parted.orders_b FOR VALUES WITH (MODULUS 2, REMAINDER 1)",
                "CREATE TABLE parted_archive.orders_c PARTITION OF parted.orders FOR VALUES FROM (2001) TO (MAXVALUE)",
                "INSERT INTO parted.orders SELECT i, i FROM generate_series(1, 3000) i",
                "ANALYZE parted.orders");

        assertThat(read(engine, db, Map.of("split.mode", "partition")))
                .as("four leaves: a, b0, b1 and c in another schema")
                .isEqualTo(4);
        assertThat(read(engine, db, Map.of("split.mode", "partition", "partition.max-rows", 700)))
                .as("a and c of 1,000 rows in two ranges; b0 and b1 of about 500 whole")
                .isEqualTo(6);
        assertThat(read(engine, db, Map.of("split.mode", "auto")))
                .as("auto: a partitioned table by its partitions")
                .isEqualTo(4);
    }
}
