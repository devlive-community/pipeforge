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
 * {@code split.mode: partition} and {@code auto} on MySQL: a split per partition read with {@code
 * PARTITION (p)}, partitions larger than {@code partition.max-rows} by {@code TABLE_ROWS} cut into
 * ranges, and sub-partitions read one by one; every row is read once.
 */
@ExtendWith(TestkitExtension.class)
class MySqlPartitionTest {

    static final TableId ORDERS = TableId.of("parted", "orders");
    static final TableId EVENTS = TableId.of("parted", "events");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    /** The splits a job of {@code extra} assigns, after checking that it reads each of {@code rows} once. */
    static long read(TestkitEngine engine, MySql db, TableId table, Map<String, Object> extra, int rows) {
        Map<String, Object> options = new HashMap<>(db.options(table));
        options.putAll(extra);
        String out = Datasets.output();
        try {
            long splits = engine.run(TestJob.named("partitions")
                            .source(new MySqlSourceFactory(), options)
                            .sink(TestkitConnectors.collect(), Map.of("dataset", out))
                            .parallelism(3))
                    .requireSuccess()
                    .metrics()
                    .splitsAssigned();
            List<Row> written = Datasets.written(out);
            assertThat(written).hasSize(rows);
            assertThat(new HashSet<>(written.stream().map(r -> r.get(0)).toList()))
                    .hasSize(rows);
            return splits;
        } finally {
            Datasets.release(out);
        }
    }

    @ParameterizedTest(name = "MySQL {0}")
    @ValueSource(strings = {"8.0", "8.4"})
    void readsAPartitionPerSplit(String version, TestkitEngine engine) throws Exception {
        MySql db = new MySql(version);
        db.drop(ORDERS);
        db.drop(EVENTS);
        db.execute(
                "CREATE TABLE parted.orders (id INT PRIMARY KEY, amount INT) PARTITION BY RANGE (id)"
                        + " (PARTITION p0 VALUES LESS THAN (1001), PARTITION p1 VALUES LESS THAN (2001),"
                        + " PARTITION p2 VALUES LESS THAN MAXVALUE)",
                "SET SESSION cte_max_recursion_depth = 10000",
                "INSERT INTO parted.orders WITH RECURSIVE n (i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 3000)"
                        + " SELECT i, i FROM n",
                "CREATE TABLE parted.events (id INT, at INT) PARTITION BY RANGE (at)"
                        + " SUBPARTITION BY HASH (id) SUBPARTITIONS 2"
                        + " (PARTITION early VALUES LESS THAN (50), PARTITION late VALUES LESS THAN MAXVALUE)",
                "INSERT INTO parted.events WITH RECURSIVE n (i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 400)"
                        + " SELECT i, MOD(i, 100) FROM n",
                "ANALYZE TABLE parted.orders, parted.events",
                // the statistics of information_schema are otherwise cached for a day
                "SET GLOBAL information_schema_stats_expiry = 0");

        assertThat(read(engine, db, ORDERS, Map.of("split.mode", "partition"), 3000))
                .as("one split per partition")
                .isEqualTo(3);
        assertThat(read(engine, db, ORDERS, Map.of("split.mode", "partition", "partition.max-rows", 600), 3000))
                .as("each partition of about 1,000 rows in two ranges")
                .isEqualTo(6);
        assertThat(read(engine, db, ORDERS, Map.of("split.mode", "auto"), 3000))
                .as("auto: a partitioned table by its partitions")
                .isEqualTo(3);
        assertThat(read(engine, db, EVENTS, Map.of("split.mode", "partition"), 400))
                .as("two partitions of two sub-partitions")
                .isEqualTo(4);
    }
}
