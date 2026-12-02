/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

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
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.engine.api.JobStatus;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestRun;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.TestkitExtension;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.devlive.pipeforge.testkit.data.TestData;
import org.devlive.pipeforge.testkit.group.ApiDriver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Rollbacks of the JDBC sink on H2, stage by stage as a job master that fails over would call
 * them: before the run wrote, after it wrote and before it was finalized, finalized twice, rolled
 * back twice; a table recreated under {@code staging-swap} and a table the run created.
 */
@ExtendWith(TestkitExtension.class)
class JdbcRollbackTest {

    static final TableId ORDERS = TableId.parse("rb.orders");
    static final CatalogTable INPUT = CatalogTable.of(
                    ORDERS,
                    List.of(Column.of("id", DataTypes.INT64().notNull()), Column.of("name", DataTypes.STRING(20))))
            .withPrimaryKey("id");
    static final String RUN = "11111111-2222-3333-4444-555555555555";

    private final H2 h2 = new H2("rollbacks");

    @BeforeEach
    void target() throws Exception {
        h2.execute(
                "CREATE SCHEMA IF NOT EXISTS \"rb\"",
                "DROP ALL OBJECTS",
                "CREATE SCHEMA IF NOT EXISTS \"rb\"",
                "CREATE TABLE \"rb\".\"orders\" (\"id\" BIGINT PRIMARY KEY, \"name\" VARCHAR(20))",
                "INSERT INTO \"rb\".\"orders\" VALUES (1000, 'old'), (1001, 'old')");
    }

    long count(String where) throws Exception {
        try (Connection connection = h2.connect();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT COUNT(*) FROM \"rb\".\"orders\"" + (where.isEmpty() ? "" : " WHERE " + where))) {
            rs.next();
            return rs.getLong(1);
        }
    }

    boolean exists(String table) throws Exception {
        try (Connection connection = h2.connect();
                ResultSet rs = connection.getMetaData().getTables(null, "rb", table, null)) {
            return rs.next();
        }
    }

    TestJob job(String in, String strategy, boolean fail, Map<String, Object> extra) {
        Map<String, Object> sink = new HashMap<>(h2.options(ORDERS));
        sink.put("on-failure", "rollback");
        sink.put("rollback.strategy", strategy);
        sink.putAll(extra);
        return TestJob.named("rb")
                .source(TestkitConnectors.rows(), Map.of("dataset", in, "fail-at-end", fail))
                .sink(new TestFactories.SavingSink(), sink)
                .env("restart", Map.of("strategy", "none"));
    }

    /** The sink of {@code job}, as the job master creates it to call SupportsRollback. */
    static SupportsRollback sink(TestJob job) throws Exception {
        JobPlan plan = job.plan();
        return (SupportsRollback) new TestFactories.SavingSink().createSink(ApiDriver.context(plan, "out"));
    }

    @Test
    void everyStageOfEveryStrategyEndsWithTheTargetAsBeforeOrWithTheRun() throws Exception {
        for (SupportsRollback.Mode mode :
                List.of(SupportsRollback.Mode.STAGING_APPEND, SupportsRollback.Mode.DELETE_BY_RUN)) {
            target();
            String in = Datasets.input(TestData.rows("rb", INPUT, 3, 1));
            try {
                SupportsRollback sink = sink(job(in, mode.name().toLowerCase().replace('_', '-'), false, Map.of()));
                // a master that failed before the tasks ran: prepared, nothing written
                sink.prepare(mode, RUN);
                sink.prepare(mode, RUN);
                sink.rollback(mode, RUN);
                assertThat(count("")).as("%s: nothing written", mode).isEqualTo(2);

                // written, then the master failed before it finalized: a new master rolls back, twice
                sink.prepare(mode, RUN);
                write(mode, 3);
                sink.rollback(mode, RUN);
                sink.rollback(mode, RUN);
                assertThat(count("")).as("%s: rolled back", mode).isEqualTo(2);
                assertThat(exists("orders__pf_111111112222")).isFalse();

                // written and finalized; a new master finalizes again
                sink.prepare(mode, RUN);
                write(mode, 3);
                sink.finalizeSuccess(mode, RUN);
                sink.finalizeSuccess(mode, RUN);
                assertThat(count(""))
                        .as("%s: the run's rows are the target's", mode)
                        .isEqualTo(5);
                assertThat(count("\"name\" = 'old'")).isEqualTo(2);
            } finally {
                Datasets.release(in);
            }
        }
    }

    @Test
    void aRunThatPreparedIsALeftoverUntilItIsFinalizedOrRolledBack() throws Exception {
        String in = Datasets.input(TestData.rows("rb", INPUT, 3, 1));
        try {
            SupportsRollback.Mode swap = SupportsRollback.Mode.STAGING_SWAP;
            SupportsRollback sink = sink(job(in, "staging-append", false, Map.of()));
            assertThat(sink.leftovers(swap)).isEmpty();
            sink.prepare(swap, RUN);
            write(swap, 2);
            assertThat(sink.leftovers(swap)).singleElement().satisfies(left -> {
                assertThat(left.runId()).isEqualTo(RUN);
                assertThat(left.objects()).containsExactly("rb.orders__pf_111111112222");
            });
            sink.rollback(swap, RUN);
            assertThat(sink.leftovers(swap)).as("rolled back: forgotten").isEmpty();

            SupportsRollback.Mode delete = SupportsRollback.Mode.DELETE_BY_RUN;
            sink.prepare(delete, RUN);
            write(delete, 2);
            assertThat(sink.leftovers(delete)).singleElement().satisfies(left -> assertThat(left.objects())
                    .containsExactly("rows of the run in rb.orders"));
            sink.finalizeSuccess(delete, RUN);
            assertThat(sink.leftovers(delete)).as("finalized: forgotten").isEmpty();
            assertThat(count("")).isEqualTo(4);
        } finally {
            Datasets.release(in);
        }
    }

    /** Writes {@code rows} rows as the writers of run {@link #RUN} would. */
    void write(SupportsRollback.Mode mode, int rows) throws Exception {
        for (int i = 0; i < rows; i++) {
            if (mode == SupportsRollback.Mode.DELETE_BY_RUN) {
                h2.execute("INSERT INTO \"rb\".\"orders\" (\"id\", \"name\", \"_pf_run_id\") VALUES (" + i
                        + ", 'new', '" + RUN + "')");
            } else {
                h2.execute("INSERT INTO \"rb\".\"orders__pf_111111112222\" VALUES (" + i + ", 'new')");
            }
        }
    }

    @Test
    void aTableTheRunCreatedIsDroppedWhenTheRunIsRolledBackAndKeptWhenItSucceeds(TestkitEngine engine)
            throws Exception {
        h2.execute("DROP TABLE \"rb\".\"orders\"");
        String in = Datasets.input(TestData.rows("rb", INPUT, 4, 1));
        try {
            TestRun failed = engine.run(job(in, "staging-append", true, Map.of()));
            assertThat(failed.status()).isEqualTo(JobStatus.FAILED);
            assertThat(exists("orders"))
                    .as("created by the failed run: dropped")
                    .isFalse();
            assertThat(exists("orders__pf_111111112222")).isFalse();

            engine.run(job(in, "delete-by-run", false, Map.of())).requireSuccess();
            assertThat(count("")).isEqualTo(4);
            TestRun later = engine.run(job(in, "delete-by-run", true, Map.of()));
            assertThat(later.status()).isEqualTo(JobStatus.FAILED);
            assertThat(exists("orders"))
                    .as("created by a run that succeeded: kept")
                    .isTrue();
            assertThat(count("")).isEqualTo(4);
        } finally {
            Datasets.release(in);
        }
    }
}
