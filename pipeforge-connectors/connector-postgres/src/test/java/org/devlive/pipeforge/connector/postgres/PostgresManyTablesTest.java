/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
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
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Many tables on PostgreSQL: the largest first by {@code pg_relation_size}, options per table, and
 * a table the user may not read, which the source skips.
 */
class PostgresManyTablesTest {

    static final TableId BIG = TableId.of("fleet", "big");
    static final TableId SMALL = TableId.of("fleet", "small");
    static final TableId BROKEN = TableId.of("fleet", "broken");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    static PostgreSQLContainer fleet(String version) throws Exception {
        PostgreSQLContainer server = PostgresDatabaseTest.server(version);
        try (Connection connection = PostgresDatabaseTest.connect(server)) {
            PostgresDatabaseTest.execute(
                    connection,
                    "DROP SCHEMA IF EXISTS fleet CASCADE",
                    "CREATE SCHEMA fleet",
                    "CREATE TABLE fleet.big (id bigint PRIMARY KEY, name text)",
                    "CREATE TABLE fleet.small (id bigint PRIMARY KEY, name text)",
                    "CREATE TABLE fleet.broken (id bigint PRIMARY KEY, name text)",
                    "INSERT INTO fleet.big SELECT i, repeat('b', 80) FROM generate_series(1, 3000) i",
                    "INSERT INTO fleet.small SELECT i, 's' || i FROM generate_series(1, 5) i",
                    "INSERT INTO fleet.broken VALUES (1, 'x')",
                    "DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'reader') THEN"
                            + " CREATE ROLE reader LOGIN PASSWORD 'r3ader'; END IF; END $$",
                    "GRANT USAGE ON SCHEMA fleet TO reader",
                    "GRANT SELECT ON fleet.big, fleet.small TO reader");
        }
        return server;
    }

    static TestRun read(TestkitEngine engine, PostgreSQLContainer server, Map<String, Object> extra, String out) {
        Map<String, Object> options = new HashMap<>();
        options.put("url", server.getJdbcUrl());
        options.put("username", "reader");
        options.put("password", "r3ader");
        options.put("tables.include", List.of("fleet\\..*"));
        options.put("split.count", 2);
        options.putAll(extra);
        return engine.run(TestJob.named("fleet")
                .source(new PostgresSourceFactory(), options)
                .sink(TestkitConnectors.collect(), Map.of("dataset", out))
                .parallelism(2));
    }

    @ParameterizedTest(name = "PostgreSQL {0}")
    @ValueSource(strings = {"14", "16", "17"})
    void readsTheLargestTableFirstAndSkipsOneTheUserMayNotRead(String version) throws Exception {
        PostgreSQLContainer server = fleet(version);
        try (Connection connection = PostgresDatabaseTest.connect(server)) {
            PostgresDialect dialect = new PostgresDialect();
            assertThat(dialect.tableSize(connection, BIG).orElseThrow())
                    .isGreaterThan(dialect.tableSize(connection, SMALL).orElseThrow());
        }
        try (TestkitEngine engine = new TestkitEngine()) {
            String out = Datasets.output();
            try {
                TestRun run = read(
                                engine,
                                server,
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
                assertThat(read(engine, server, Map.of(), failing).status()).isEqualTo(JobStatus.FAILED);
            } finally {
                Datasets.release(failing);
            }
        }
    }
}
