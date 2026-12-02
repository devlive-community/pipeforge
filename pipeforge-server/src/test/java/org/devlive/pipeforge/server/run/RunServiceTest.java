/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.server.config.ServerProperties;
import org.devlive.pipeforge.server.metastore.MetastoreDataSources;
import org.devlive.pipeforge.server.metastore.MetastoreMigrations;
import org.devlive.pipeforge.server.metastore.MetastoreVendor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The runs in the metastore, and the tracker, without a master. */
class RunServiceTest {

    final HikariDataSource data = MetastoreDataSources.create(new ServerProperties.Metastore(
            "jdbc:h2:mem:runs-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1",
            "sa",
            "",
            null,
            2,
            true,
            java.time.Duration.ofDays(30)));
    final RunRepository runs;
    final Instant now = Instant.parse("2026-11-17T08:00:00.123Z");
    static final tools.jackson.databind.json.JsonMapper JSON =
            tools.jackson.databind.json.JsonMapper.builder().build();

    RunServiceTest() {
        new MetastoreMigrations(data, MetastoreVendor.H2, "test").migrate();
        runs = new RunRepository(data, new TransactionTemplate(new DataSourceTransactionManager(data)));
    }

    @AfterEach
    void close() {
        data.close();
    }

    @Test
    void readingRunsAndSamplesGivesTheConnectionsBack() {
        runs.insert("r1", "job", "yaml", null, now);
        runs.sample("r1", RunMetrics.none(now), "{}");
        // the pool has two connections; polling pages read far more often than that
        for (int i = 0; i < 20; i++) {
            assertThat(runs.list(java.util.Set.of(), null, 1, null).runs()).hasSize(1);
            assertThat(runs.list(java.util.Set.of(), "job", 50, null).runs()).hasSize(1);
            assertThat(runs.samples("r1", null, 100)).hasSize(1);
        }
        assertThat(data.getHikariPoolMXBean().getActiveConnections())
                .as("connections still borrowed")
                .isZero();
    }

    @Test
    void aStateChangesOnceWhenServersRaceForIt() {
        runs.insert("r1", "job", "yaml", null, now);
        assertThat(runs.transition("r1", RunState.QUEUE, RunState.RUNNING, now.plusSeconds(1), now, null, "a"))
                .isTrue();
        assertThat(runs.transition("r1", RunState.QUEUE, RunState.RUNNING, now.plusSeconds(1), now, null, "b"))
                .as("the second server sees the run moved on")
                .isFalse();
        Runs.RunDetail detail = runs.detail("r1");
        assertThat(detail.transitions())
                .extracting(Runs.Transition::to)
                .containsExactly(RunState.QUEUE, RunState.RUNNING);
        assertThat(detail.run().startedAt()).isEqualTo(now);
        assertThat(detail.run().submittedAt()).as("UTC, to the millisecond").isEqualTo(now);
        assertThat(runs.live()).extracting(Runs.Run::id).containsExactly("r1");
        runs.transition(
                "r1",
                RunState.RUNNING,
                RunState.FAILED,
                now.plusSeconds(2),
                null,
                new Runs.RunError("PF-X", "m"),
                "PF-X");
        assertThat(runs.live()).isEmpty();
        assertThat(runs.find("r1").orElseThrow().endedAt()).isEqualTo(now.plusSeconds(2));
        assertThat(runs.list(EnumSet.of(RunState.FAILED), "job", 10, null).runs())
                .hasSize(1);
    }

    @Test
    void withoutAMasterNothingIsSubmittedAndTheTrackerWaits() {
        RunTracker tracker = new RunTracker(runs, MasterClient.none(), java.time.Clock.systemUTC(), properties(), JSON);
        runs.insert("r2", "job", "yaml", null, now);
        tracker.poll();
        assertThat(runs.find("r2").orElseThrow().status()).isEqualTo(RunState.QUEUE);
        assertThatThrownBy(() -> MasterClient.none().submit(null))
                .isInstanceOfSatisfying(
                        PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.MASTER_NOT_CONFIGURED));
    }

    @Test
    void anUnreachableMasterLeavesRunsAsTheyAre() {
        MasterClient unreachable = new StubMaster() {
            @Override
            public String address() {
                return "master:1";
            }

            @Override
            public void submit(Submission submission) {}

            @Override
            public void cancel(String runId, String reason) {}

            @Override
            public Optional<Status> status(String runId) {
                throw PipeForgeException.of(ErrorCode.RPC_UNAVAILABLE)
                        .param("target", "master:1")
                        .param("reason", "down")
                        .build();
            }

            @Override
            public void close() {}
        };
        runs.insert("r3", "job", "yaml", null, now);
        new RunTracker(runs, unreachable, java.time.Clock.systemUTC(), properties(), JSON).poll();
        assertThat(runs.find("r3").orElseThrow().status()).isEqualTo(RunState.QUEUE);
    }

    @Test
    void theRollbacksOfAnAttemptComeFromItsChangesOfState() {
        java.util.function.BiFunction<Integer, String[], Runs.Transition> at = (second, change) -> new Runs.Transition(
                Integer.parseInt(change[0]),
                change[1].isEmpty() ? null : RunState.valueOf(change[1]),
                RunState.valueOf(change[2]),
                now.plusSeconds(second),
                change[3]);
        List<Runs.Transition> transitions = List.of(
                at.apply(0, new String[] {"1", "", "QUEUE", "submitted"}),
                at.apply(1, new String[] {"1", "QUEUE", "RUNNING", "reported by the master"}),
                at.apply(2, new String[] {"1", "RUNNING", "ROLLING_BACK", "rolling back what the run wrote"}),
                at.apply(5, new String[] {"1", "ROLLING_BACK", "FAILED", "rollback failed: PF-SINK-0004 down"}),
                at.apply(9, new String[] {"1", "FAILED", "ROLLING_BACK", RunService.BY_HAND}),
                at.apply(10, new String[] {"2", "QUEUE", "RUNNING", "other attempt"}));
        assertThat(RunService.rollbacks(transitions, 1))
                .containsExactly(
                        new Runs.AttemptRollback(
                                now.plusSeconds(2),
                                now.plusSeconds(5),
                                Runs.AttemptRollback.Result.FAILED,
                                false,
                                "PF-SINK-0004 down"),
                        new Runs.AttemptRollback(
                                now.plusSeconds(9), null, Runs.AttemptRollback.Result.IN_PROGRESS, true, null));
        assertThat(RunService.rollbacks(transitions, 2)).isEmpty();
    }

    static ServerProperties properties() {
        return new ServerProperties(
                new ServerProperties.Plugin(
                        java.util.List.of(), java.nio.file.Path.of("cache"), new ServerProperties.Dev(false, null)),
                new ServerProperties.Job("UTC", java.util.Map.of()),
                new ServerProperties.Metastore(
                        "jdbc:h2:mem:x", null, null, null, 1, true, java.time.Duration.ofDays(30)),
                new ServerProperties.Master(
                        null,
                        "",
                        new ServerProperties.Tls(false, null, "", null, ""),
                        java.time.Duration.ofMillis(50),
                        java.time.Duration.ofMillis(50)),
                new ServerProperties.Rollback(java.time.Duration.ZERO, java.time.Duration.ofDays(7)));
    }

    @Test
    void aRunTheMasterHasNotReceivedYetIsNotLost() {
        MasterClient forgetful = new StubMaster() {
            @Override
            public String address() {
                return "master:1";
            }

            @Override
            public void submit(Submission submission) {}

            @Override
            public void cancel(String runId, String reason) {}

            @Override
            public Optional<Status> status(String runId) {
                return Optional.empty();
            }

            @Override
            public void close() {}
        };
        java.time.Clock clock = java.time.Clock.fixed(now.plusSeconds(5), java.time.ZoneOffset.UTC);
        runs.insert("fresh", "job", "yaml", null, now);
        runs.insert("old", "job", "yaml", null, now.minus(RunTracker.SUBMIT_GRACE));
        runs.insert("running", "job", "yaml", null, now);
        runs.transition("running", RunState.QUEUE, RunState.RUNNING, now, now, null, null);
        new RunTracker(runs, forgetful, clock, properties(), JSON).poll();
        assertThat(runs.find("fresh").orElseThrow().status())
                .as("just submitted")
                .isEqualTo(RunState.QUEUE);
        assertThat(runs.find("old").orElseThrow().status()).isEqualTo(RunState.FAILED);
        assertThat(runs.find("running").orElseThrow().error().code()).isEqualTo(ErrorCode.RUN_LOST.id());
    }

    @Test
    void withoutAMasterTheClusterIsUnavailable() {
        assertThatThrownBy(() -> MasterClient.none().cluster())
                .isInstanceOfSatisfying(
                        PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.MASTER_NOT_CONFIGURED));
        ClusterView empty = new StubMaster().cluster();
        assertThat(empty.slots()).isZero();
        assertThat(empty.usage()).isZero();
    }

    @Test
    void aRunShowsTheRowCountsOfItsLastSample() {
        runs.insert("counted", "job", "yaml", null, now);
        assertThat(runs.find("counted").orElseThrow().rowsRead())
                .as("no sample yet")
                .isNull();
        RunMetrics first = RunMetrics.none(now.plusSeconds(1));
        RunMetrics later = new RunMetrics(
                now.plusSeconds(2),
                2000,
                70,
                60,
                0,
                0,
                1,
                0,
                9,
                35,
                30,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                1,
                1,
                1,
                0,
                java.util.List.of(),
                java.util.List.of());
        runs.sample("counted", first, "{}");
        runs.sample("counted", later, "{}");
        Runs.Run run = runs.list(java.util.EnumSet.noneOf(RunState.class), "job", 10, null).runs().stream()
                .filter(r -> r.id().equals("counted"))
                .findFirst()
                .orElseThrow();
        assertThat(run.rowsRead()).isEqualTo(70);
        assertThat(run.rowsWritten()).isEqualTo(60);
    }

    @Test
    void samplesStoredBeforeTasksAndEdgesWereReportedReadWithoutThem() {
        String stored = JSON.writeValueAsString(RunMetrics.none(now))
                .replace(",\"subtasks\":[]", "")
                .replace(",\"edges\":[]", "");
        assertThat(stored).doesNotContain("subtasks").doesNotContain("edges");
        RunMetrics read = JSON.readValue(stored, RunMetrics.class);
        assertThat(read.subtasks()).isEmpty();
        assertThat(read.edges()).isEmpty();

        RunMetrics withEdge = new RunMetrics(
                        now,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        0,
                        java.util.List.of(),
                        java.util.List.of(),
                        0,
                        0,
                        0,
                        0,
                        java.util.List.of(new RunMetrics.SubtaskMetrics("a", 0, "w1", 5, 5, 10, 1, 2)),
                        java.util.List.of(new RunMetrics.EdgeMetrics("a", "out", 30, 70, 4, 1)))
                .after(new RunMetrics.Sample(now, 1, 1, 1, 0, 0));
        assertThat(JSON.readValue(JSON.writeValueAsString(withEdge), RunMetrics.class))
                .as("an attempt after others keeps its tasks and edges, and they survive storage")
                .isEqualTo(withEdge);
        assertThat(withEdge.edges())
                .singleElement()
                .extracting(RunMetrics.EdgeMetrics::remoteBytes)
                .isEqualTo(70L);
    }
}
