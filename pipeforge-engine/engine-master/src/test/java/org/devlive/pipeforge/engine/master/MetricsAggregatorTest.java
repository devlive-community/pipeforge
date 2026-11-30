/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.master;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.engine.api.EdgeMetrics;
import org.devlive.pipeforge.engine.api.JobMetrics;
import org.devlive.pipeforge.engine.api.SubtaskMetrics;
import org.devlive.pipeforge.engine.api.TableMetrics;
import org.devlive.pipeforge.engine.rpc.OperatorSnapshot;
import org.devlive.pipeforge.engine.rpc.OutputSnapshot;
import org.devlive.pipeforge.engine.rpc.TableSnapshot;
import org.devlive.pipeforge.engine.rpc.TaskMetricsSnapshot;
import org.devlive.pipeforge.engine.testing.Probe;
import org.devlive.pipeforge.engine.testing.TestConnectors;
import org.junit.jupiter.api.Test;

/**
 * Live metrics reconcile even when the counters of a task were read while it moved rows: the
 * reporter thread reads them one operator after the other, so a downstream counter can be ahead of
 * what the source counter showed a moment before.
 */
class MetricsAggregatorTest {

    static MetricsAggregator aggregator() {
        JobPlan plan = TestConnectors.job(Probe.create(), "rows: 100", "", "", 2);
        return new MetricsAggregator(org.devlive.pipeforge.engine.master.graph.JobGraph.of(plan), 0);
    }

    static TaskMetricsSnapshot task(long sourceOut, long filtered, long expanded, long sinkIn, long sinkOut) {
        return new TaskMetricsSnapshot(
                List.of(
                        new OperatorSnapshot("src", sourceOut, sourceOut, 0, 0, 0),
                        new OperatorSnapshot("up", sourceOut, sourceOut - filtered + expanded, filtered, expanded, 0),
                        new OperatorSnapshot("out", sinkIn, sinkOut, 0, 0, 0)),
                1_000_000,
                0,
                0,
                0);
    }

    @Test
    void aLiveSnapshotReconcilesWhenDownstreamCountersAreAhead() {
        MetricsAggregator metrics = aggregator();
        // read in one order, the counters of task 0 would say 10 - 1 + 3 = 12 rows reached the sink;
        // the sink counter was read later and has seen 2 more
        metrics.update("src", 0, task(10, 1, 3, 14, 8));
        metrics.update("src", 1, task(5, 0, 0, 5, 5));

        JobMetrics live = metrics.sample(1_000_000_000L, 2, MetricsAggregator.Phase.RUNNING);

        assertThat(live.rowsRead()).isEqualTo(15);
        assertThat(live.rowsWritten()).isEqualTo(13);
        assertThat(live.rowsFiltered()).isEqualTo(1);
        assertThat(live.rowsExpanded()).isEqualTo(3);
        // read + expanded - filtered - accepted
        assertThat(live.rowsInFlight()).isEqualTo(4);
        assertThat(live.reconciled()).isTrue();
    }

    @Test
    void theEndOfARunStillCountsWhatDidNotArrive() {
        MetricsAggregator metrics = aggregator();
        metrics.update("src", 0, task(10, 0, 0, 10, 7));
        metrics.update("src", 1, task(10, 0, 0, 10, 10));

        JobMetrics stopped = metrics.sample(2_000_000_000L, 0, MetricsAggregator.Phase.STOPPED);

        assertThat(stopped.rowsInFlight()).isZero();
        assertThat(stopped.rowsFailed()).isEqualTo(3);
        assertThat(stopped.reconciled()).isTrue();
    }

    @Test
    void sumsTheExchangeTheQueuesAndTheSplitsOfAPipeline() {
        JobPlan plan = TestConnectors.plan(
                """
                version: 1
                name: rescale
                source:
                  - { id: src, type: numbers, probe: x, parallelism: 2 }
                sink:
                  - { id: out, type: collect, probe: x, parallelism: 3 }
                """);
        MetricsAggregator metrics =
                new MetricsAggregator(org.devlive.pipeforge.engine.master.graph.JobGraph.of(plan), 0);
        assertThat(metrics.sample(1, 0, MetricsAggregator.Phase.RUNNING).backpressuredRatio())
                .as("nothing ran yet")
                .isEqualTo(-1);
        for (int i = 0; i < 2; i++) {
            metrics.update(
                    "src",
                    i,
                    new TaskMetricsSnapshot(
                            List.of(new OperatorSnapshot("src", 100, 100, 0, 0, 0)),
                            1_000_000_000L,
                            0,
                            0,
                            0,
                            250_000_000L,
                            4_000,
                            0,
                            0,
                            0));
        }
        for (int i = 0; i < 3; i++) {
            metrics.update(
                    "out",
                    i,
                    new TaskMetricsSnapshot(
                            List.of(new OperatorSnapshot("out", 60, 60, 0, 0, 0)),
                            1_000_000_000L,
                            0,
                            5_000_000L,
                            0,
                            0,
                            0,
                            2_000,
                            1,
                            4));
        }
        metrics.splits(6, 2);
        JobMetrics live = metrics.sample(2_000_000_000L, 5, MetricsAggregator.Phase.RUNNING);

        assertThat(live.exchangedBytes()).isEqualTo(8_000);
        assertThat(live.backpressuredMs()).isEqualTo(500);
        assertThat(live.backpressuredRatio()).isEqualTo(0.1);
        assertThat(live.readerWaitMs()).as("waiting for the write queue only").isEqualTo(15);
        assertThat(live.queueDepth()).isEqualTo(3);
        assertThat(live.queueCapacity()).isEqualTo(12);
        assertThat(live.splitsAssigned()).isEqualTo(6);
        assertThat(live.splitsFinished()).isEqualTo(2);
        assertThat(live.node("src")).hasValueSatisfying(n -> {
            assertThat(n.bytesOut()).isEqualTo(8_000);
            assertThat(n.bytesIn()).isZero();
        });
        assertThat(live.node("out")).hasValueSatisfying(n -> {
            assertThat(n.bytesIn()).isEqualTo(6_000);
            assertThat(n.bytesOut()).isZero();
        });
        assertThat(live.rowsRead()).isEqualTo(200);
        assertThat(live.rowsWritten()).isEqualTo(180);
        assertThat(live.rowsInFlight()).isEqualTo(20);
        assertThat(live.reconciled()).isTrue();
    }

    static TaskMetricsSnapshot producer(long rows, long running, long idle, long backpressured, OutputSnapshot... out) {
        long bytes = 0;
        for (OutputSnapshot o : out) {
            bytes += o.localBytes() + o.remoteBytes();
        }
        return new TaskMetricsSnapshot(
                List.of(new OperatorSnapshot("src", rows, rows, 0, 0, 0)),
                running,
                idle,
                0,
                0,
                backpressured,
                bytes,
                0,
                0,
                0,
                0,
                List.of(),
                0,
                List.of(out));
    }

    @Test
    void breaksTheMetricsDownByTaskAndEdge() {
        JobPlan plan = TestConnectors.plan(
                """
                version: 1
                name: rescale
                source:
                  - { id: src, type: numbers, probe: x, parallelism: 2 }
                sink:
                  - { id: out, type: collect, probe: x, parallelism: 3 }
                """);
        MetricsAggregator metrics =
                new MetricsAggregator(org.devlive.pipeforge.engine.master.graph.JobGraph.of(plan), 0);
        metrics.update(
                "src",
                1,
                "worker-b",
                producer(70, 2_000_000_000L, 0, 500_000_000L, new OutputSnapshot(0, 1_000, 3_000, 40_000_000L, 2)));
        metrics.update(
                "src",
                0,
                "worker-a",
                producer(30, 1_000_000_000L, 100_000_000L, 0, new OutputSnapshot(0, 2_000, 1_000, 10_000_000L, 1)));
        metrics.update(
                "out",
                2,
                "worker-a",
                new TaskMetricsSnapshot(
                        List.of(new OperatorSnapshot("out", 40, 38, 0, 0, 0)), 1_500_000_000L, 0, 0, 0));

        JobMetrics live = metrics.sample(2_000_000_000L, 3, MetricsAggregator.Phase.RUNNING);

        assertThat(live.subtasks())
                .as("by vertex in the order of the graph, then by subtask; tasks that did not report are left out")
                .containsExactly(
                        new SubtaskMetrics("src", 0, "worker-a", 30, 30, 1_000, 100, 0),
                        new SubtaskMetrics("src", 1, "worker-b", 70, 70, 2_000, 0, 500),
                        new SubtaskMetrics("out", 2, "worker-a", 40, 38, 1_500, 0, 0));
        assertThat(live.edges()).containsExactly(new EdgeMetrics("src", "out", 3_000, 4_000, 50, 3));
        EdgeMetrics edge = live.edges().get(0);
        assertThat(edge.localBytes() + edge.remoteBytes())
                .as("an edge carries what the tasks of its source sent")
                .isEqualTo(live.exchangedBytes())
                .isEqualTo(live.node("src").orElseThrow().bytesOut());
        assertThat(metrics.sample(3_000_000_000L, 0, MetricsAggregator.Phase.SUCCEEDED)
                        .withCheckpoints(1, 2, 3, 0)
                        .edges())
                .as("kept with the checkpoint metrics")
                .hasSize(1);
    }

    @Test
    void aChainWithoutEdgesHasNone() {
        MetricsAggregator metrics = aggregator();
        metrics.update("src", 0, task(10, 0, 0, 10, 10));
        JobMetrics live = metrics.sample(1_000_000_000L, 1, MetricsAggregator.Phase.RUNNING);
        assertThat(live.edges()).isEmpty();
        assertThat(live.subtasks()).singleElement().satisfies(t -> {
            assertThat(t.worker()).isEqualTo("local");
            assertThat(t.rowsIn()).isEqualTo(10);
            assertThat(t.rowsOut()).isEqualTo(10);
        });
    }

    static TaskMetricsSnapshot tables(long runningNanos, TableSnapshot... tables) {
        return new TaskMetricsSnapshot(
                List.of(), runningNanos, 0, 0, 0, 0, 0, 0, 0, 0, 0, List.of(), 0, List.of(), List.of(tables));
    }

    static TableSnapshot table(String node, String table, long rows) {
        return new TableSnapshot(node, table, rows, 0, null, null, false);
    }

    @Test
    void sumsTheTablesOfEveryTaskAndDerivesTheirStates() {
        JobPlan plan = TestConnectors.job(Probe.create(), "rows: 100", "", "", 2);
        MetricsAggregator metrics =
                new MetricsAggregator(org.devlive.pipeforge.engine.master.graph.JobGraph.of(plan), 0);
        String planned = plan.nodes(org.devlive.pipeforge.core.job.NodeKind.SOURCE)
                .get(0)
                .outputTables()
                .get(0)
                .id()
                .toQualifiedName();
        assertThat(metrics.sample(1, 2, MetricsAggregator.Phase.RUNNING).tables())
                .as("the tables of the plan wait for their first row")
                .extracting(TableMetrics::node, TableMetrics::table, TableMetrics::state)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("src", planned, TableMetrics.State.WAITING),
                        org.assertj.core.groups.Tuple.tuple("out", planned, TableMetrics.State.WAITING));

        metrics.update("src", 0, tables(1_000, table("src", "db.a", 10), table("out", "db.a", 7)));
        metrics.update("src", 1, tables(1_000, table("src", "db.a", 5), table("src", "db.b", 3)));
        // a periodic report holds only what changed: db.a of task 0 stays as it was
        metrics.update(
                "src",
                0,
                tables(
                        2_000,
                        new TableSnapshot("out", "db.b", 0, 2, "PF-SINK-0001", "duplicate key", false),
                        new TableSnapshot("src", "db.c", 0, 0, null, "access denied", true)));
        metrics.skipped("src", "db.d", "no such table");

        JobMetrics live = metrics.sample(2_000_000_000L, 2, MetricsAggregator.Phase.RUNNING);
        assertThat(live.table("src", "db.a")).hasValueSatisfying(t -> {
            assertThat(t.rows()).isEqualTo(15);
            assertThat(t.state()).isEqualTo(TableMetrics.State.RUNNING);
            assertThat(t.rowsPerSecond()).as("15 rows in 2 s").isEqualTo(7.5);
        });
        assertThat(live.table("out", "db.a"))
                .hasValueSatisfying(t -> assertThat(t.rows()).isEqualTo(7));
        assertThat(live.table("out", "db.b")).hasValueSatisfying(t -> {
            assertThat(t.failedBatches()).isEqualTo(2);
            assertThat(t.errorCode()).isEqualTo("PF-SINK-0001");
            assertThat(t.state()).isEqualTo(TableMetrics.State.WAITING);
        });
        assertThat(live.table("src", "db.c")).hasValueSatisfying(t -> {
            assertThat(t.state()).isEqualTo(TableMetrics.State.SKIPPED);
            assertThat(t.errorMessage()).isEqualTo("access denied");
        });
        assertThat(live.table("src", "db.d"))
                .as("skipped by the enumerator before any task read it")
                .hasValueSatisfying(t -> {
                    assertThat(t.state()).isEqualTo(TableMetrics.State.SKIPPED);
                    assertThat(t.errorMessage()).isEqualTo("no such table");
                });
        assertThat(live.tablesTruncated()).isFalse();

        // task 1 starts again: what its earlier attempt reported no longer counts
        metrics.update("src", 1, tables(500, table("src", "db.a", 1)));
        JobMetrics ended = metrics.sample(3_000_000_000L, 0, MetricsAggregator.Phase.SUCCEEDED);
        assertThat(ended.table("src", "db.a")).hasValueSatisfying(t -> {
            assertThat(t.rows()).isEqualTo(11);
            assertThat(t.state()).isEqualTo(TableMetrics.State.FINISHED);
            assertThat(t.rowsPerSecond()).isZero();
        });
        assertThat(ended.table("src", "db.b"))
                .as("reported by the earlier attempt only")
                .isEmpty();
        assertThat(ended.table("src", "db.c"))
                .hasValueSatisfying(t -> assertThat(t.state()).isEqualTo(TableMetrics.State.SKIPPED));
        assertThat(metrics.sample(4_000_000_000L, 0, MetricsAggregator.Phase.STOPPED)
                        .table("out", "db.a"))
                .hasValueSatisfying(t -> assertThat(t.state()).isEqualTo(TableMetrics.State.FAILED));
    }

    @Test
    void keepsTheTablesWithTheMostRowsWhenThereAreTooMany() {
        MetricsAggregator metrics = aggregator();
        TableSnapshot[] many = new TableSnapshot[JobMetrics.MAX_TABLES + 5];
        for (int i = 0; i < many.length; i++) {
            many[i] = table("src", "db.t" + i, i);
        }
        metrics.update("src", 0, tables(1_000, many));
        JobMetrics live = metrics.sample(1_000_000_000L, 1, MetricsAggregator.Phase.RUNNING);
        assertThat(live.tablesTruncated()).isTrue();
        assertThat(live.tables()).hasSize(JobMetrics.MAX_TABLES);
        assertThat(live.table("src", "db.t0")).as("among the fewest rows").isEmpty();
        assertThat(live.table("src", "db.t" + (many.length - 1))).isPresent();
    }
}
