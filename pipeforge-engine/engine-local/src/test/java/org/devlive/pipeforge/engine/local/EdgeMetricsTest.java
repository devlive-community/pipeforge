/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.local;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.TimeUnit;
import org.devlive.pipeforge.engine.api.EdgeMetrics;
import org.devlive.pipeforge.engine.api.JobMetrics;
import org.devlive.pipeforge.engine.api.JobResult;
import org.devlive.pipeforge.engine.api.JobStatus;
import org.devlive.pipeforge.engine.api.SubtaskMetrics;
import org.devlive.pipeforge.engine.testing.Probe;
import org.junit.jupiter.api.Test;

/** The metrics of every task and edge of a job whose rows go from two source tasks to three sinks. */
class EdgeMetricsTest {

    static JobMetrics run(LocalEngine engine) throws Exception {
        String probe = Probe.create();
        JobResult result =
                engine.submit(LocalClusterTest.rescale(probe)).result().get(60, TimeUnit.SECONDS);
        assertThat(result.status()).as(String.valueOf(result.error())).isEqualTo(JobStatus.SUCCESS);
        return result.metrics();
    }

    @Test
    void onThreeWorkersTheEdgeCarriesTheBytesOfItsSourceInMemoryAndOverTheNetwork() throws Exception {
        try (LocalEngine engine = new LocalEngine(3)) {
            JobMetrics metrics = run(engine);

            assertThat(metrics.edges()).singleElement().satisfies(edge -> {
                assertThat(edge.source()).isEqualTo("a");
                assertThat(edge.target()).isEqualTo("out");
                assertThat(edge.localBytes() + edge.remoteBytes())
                        .as("the edge reconciles with the bytes its source sent")
                        .isEqualTo(metrics.exchangedBytes())
                        .isEqualTo(metrics.node("a").orElseThrow().bytesOut())
                        .isEqualTo(metrics.node("out").orElseThrow().bytesIn())
                        .isPositive();
                assertThat(edge.remoteBytes())
                        .as("some sinks run on other workers")
                        .isPositive();
                assertThat(edge.queuedBuffers()).as("everything was read").isZero();
                assertThat(edge.creditWaitMs()).isNotNegative();
            });

            assertThat(metrics.subtasks())
                    .extracting(SubtaskMetrics::vertex, SubtaskMetrics::subtask)
                    .containsExactly(
                            org.assertj.core.groups.Tuple.tuple("a", 0),
                            org.assertj.core.groups.Tuple.tuple("a", 1),
                            org.assertj.core.groups.Tuple.tuple("out", 0),
                            org.assertj.core.groups.Tuple.tuple("out", 1),
                            org.assertj.core.groups.Tuple.tuple("out", 2));
            assertThat(metrics.subtasks().stream().map(SubtaskMetrics::worker).distinct())
                    .as("the tasks are spread over the workers")
                    .hasSizeGreaterThan(1);
            assertThat(metrics.subtasks().stream()
                            .filter(t -> t.vertex().equals("a"))
                            .mapToLong(SubtaskMetrics::rowsIn)
                            .sum())
                    .isEqualTo(metrics.rowsRead());
            assertThat(metrics.subtasks().stream()
                            .filter(t -> t.vertex().equals("out"))
                            .mapToLong(SubtaskMetrics::rowsOut)
                            .sum())
                    .isEqualTo(metrics.rowsWritten());
            assertThat(metrics.subtasks()).allSatisfy(t -> assertThat(t.runningMs())
                    .isGreaterThanOrEqualTo(t.idleMs() + t.backpressuredMs()));
        }
    }

    @Test
    void onOneWorkerEveryByteStaysInMemory() throws Exception {
        try (LocalEngine engine = new LocalEngine()) {
            JobMetrics metrics = run(engine);
            EdgeMetrics edge = metrics.edges().get(0);
            assertThat(edge.remoteBytes()).isZero();
            assertThat(edge.localBytes()).isEqualTo(metrics.exchangedBytes());
            assertThat(edge.creditWaitMs()).as("no credit in memory").isZero();
        }
    }
}
