/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.capability.SupportsRollback;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.engine.api.JobStatus;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.TestkitExtension;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.devlive.pipeforge.testkit.data.TestData;
import org.devlive.pipeforge.testkit.group.ApiDriver;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.DockerClientFactory;

/**
 * Rollbacks of the PostgreSQL sink: a recreated table under {@code staging-swap} that a failed run
 * leaves as it was and a successful run replaces, a swap that replaces the rows, a table the failed
 * run created dropped again, and every step run twice, as a job master that fails over would.
 */
@ExtendWith(TestkitExtension.class)
class PostgresRollbackTest {

    static final TableId ORDERS = TableId.of("rb", "orders");
    static final CatalogTable INPUT = CatalogTable.of(
                    ORDERS,
                    List.of(Column.of("id", DataTypes.INT64().notNull()), Column.of("name", DataTypes.STRING(20))))
            .withPrimaryKey("id");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    static long count(Postgres db, String sql) throws Exception {
        try (Connection connection = db.connect();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    static TestJob job(Postgres db, String in, String strategy, boolean fail, String saveMode) {
        Map<String, Object> sink = new HashMap<>(db.options(ORDERS));
        sink.put("on-failure", "rollback");
        sink.put("rollback.strategy", strategy);
        sink.put("save-mode", saveMode);
        return TestJob.named("rb")
                .source(TestkitConnectors.rows(), Map.of("dataset", in, "fail-at-end", fail))
                .sink(new PostgresSinkFactory(), sink)
                .env("restart", Map.of("strategy", "none"));
    }

    @ParameterizedTest(name = "PostgreSQL {0}")
    @ValueSource(strings = {"14", "16", "17"})
    void rollsBackRecreatedAndCreatedTablesAndRunsEveryStepAgain(String version, TestkitEngine engine)
            throws Exception {
        Postgres db = new Postgres(version);
        String in = Datasets.input(TestData.rows("rb", INPUT, 4, 1));
        try {
            db.drop(ORDERS);
            db.execute(
                    "CREATE TABLE rb.orders (id BIGINT PRIMARY KEY, name VARCHAR(20), legacy INT)",
                    "INSERT INTO rb.orders VALUES (1000, 'old', 1), (1001, 'old', 1)");
            assertThat(engine.run(job(db, in, "staging-swap", true, "RECREATE")).status())
                    .isEqualTo(JobStatus.FAILED);
            assertThat(count(db, "SELECT COUNT(*) FROM rb.orders WHERE name = 'old' AND legacy = 1"))
                    .as("a failed recreate leaves the table as it was")
                    .isEqualTo(2);

            engine.run(job(db, in, "staging-swap", false, "RECREATE")).requireSuccess();
            assertThat(count(db, "SELECT COUNT(*) FROM rb.orders")).isEqualTo(4);
            assertThat(
                            count(
                                    db,
                                    "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = 'rb' AND table_name = 'orders' AND column_name = 'legacy'"))
                    .as("the recreated table has the job's columns")
                    .isZero();

            engine.run(job(db, in, "staging-swap", false, "CREATE_IF_NOT_EXISTS"))
                    .requireSuccess();
            assertThat(count(db, "SELECT COUNT(*) FROM rb.orders"))
                    .as("a swap replaces the rows")
                    .isEqualTo(4);

            db.drop(ORDERS);
            assertThat(engine.run(job(db, in, "staging-swap", true, "CREATE_IF_NOT_EXISTS"))
                            .status())
                    .isEqualTo(JobStatus.FAILED);
            assertThat(
                            count(
                                    db,
                                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'rb' AND table_name = 'orders'"))
                    .as("the table the failed run created is dropped")
                    .isZero();

            db.execute("CREATE TABLE rb.orders (id BIGINT PRIMARY KEY, name VARCHAR(20))");
            for (SupportsRollback.Mode mode : SupportsRollback.Mode.values()) {
                if (mode == SupportsRollback.Mode.PARTITION_OVERWRITE
                        || mode == SupportsRollback.Mode.COMMIT_ON_FINISH) {
                    continue;
                }
                String strategy = mode.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
                SupportsRollback sink = (SupportsRollback) new PostgresSinkFactory()
                        .createSink(ApiDriver.context(
                                job(db, in, strategy, false, "CREATE_IF_NOT_EXISTS")
                                        .plan(),
                                "out"));
                String run = java.util.UUID.randomUUID().toString();
                sink.prepare(mode, run);
                sink.prepare(mode, run);
                sink.rollback(mode, run);
                sink.rollback(mode, run);
                sink.prepare(mode, run);
                sink.finalizeSuccess(mode, run);
                sink.finalizeSuccess(mode, run);
                assertThat(count(db, "SELECT COUNT(*) FROM rb.orders"))
                        .as("%s: every step again changes nothing; the run wrote no row", strategy)
                        .isZero();
            }
        } finally {
            Datasets.release(in);
        }
    }
}
