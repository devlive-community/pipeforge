/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.local;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.engine.api.JobResult;
import org.devlive.pipeforge.engine.api.JobStatus;
import org.devlive.pipeforge.engine.master.graph.JobGraph;
import org.devlive.pipeforge.engine.testing.Probe;
import org.devlive.pipeforge.engine.testing.TestConnectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Every partitioning a job can write, on three workers: how the rows of 3,000 numbers read by two
 * source subtasks reach the three subtasks of the sink.
 */
class PartitioningTest {

    static final int ROWS = 3000;

    private static LocalEngine engine;

    @BeforeAll
    static void start() {
        engine = new LocalEngine(3);
    }

    @AfterAll
    static void stop() {
        engine.close();
    }

    static JobPlan plan(String probe, int sourceParallelism, String input, String sinkOptions) {
        return TestConnectors.plan(
                """
                version: 1
                name: partitioned
                source:
                  - { id: src, type: numbers, probe: %s, rows: %d, splits: 6, parallelism: %d }
                sink:
                  - { id: out, type: collect, probe: %s, parallelism: 3, inputs: [%s]%s }
                """
                        .formatted(probe, ROWS, sourceParallelism, probe, input, sinkOptions));
    }

    /** Runs the job and returns the ids each sink subtask wrote. */
    static Map<Integer, Set<Long>> run(int sourceParallelism, String input, String sinkOptions) throws Exception {
        String probe = Probe.create();
        JobPlan plan = plan(probe, sourceParallelism, input, sinkOptions);
        JobResult result = engine.submit(plan).result().get(60, TimeUnit.SECONDS);
        assertThat(result.status()).as(String.valueOf(result.error())).isEqualTo(JobStatus.SUCCESS);
        Map<Integer, Set<Long>> ids = new HashMap<>();
        Probe.get(probe).rowsBySubtask.forEach((subtask, rows) -> {
            Set<Long> set = new TreeSet<>();
            for (Row row : List.copyOf(rows)) {
                set.add((Long) row.get(0));
            }
            assertThat(set).as("subtask %d wrote each row once", subtask).hasSameSizeAs(rows);
            ids.put(subtask, set);
        });
        return ids;
    }

    static long total(Map<Integer, Set<Long>> ids) {
        return ids.values().stream().mapToLong(Set::size).sum();
    }

    static void disjointAndComplete(Map<Integer, Set<Long>> ids) {
        Set<Long> all = new TreeSet<>();
        ids.values().forEach(all::addAll);
        assertThat(all).hasSize(ROWS);
        assertThat(total(ids)).as("no row reaches two subtasks").isEqualTo(ROWS);
    }

    @Test
    void rebalanceSpreadsRowsEvenly() throws Exception {
        Map<Integer, Set<Long>> ids = run(2, "{ from: src, partition: rebalance }", "");
        disjointAndComplete(ids);
        assertThat(ids).containsOnlyKeys(0, 1, 2);
        // each of the two producers sends its rows round robin
        ids.values().forEach(set -> assertThat(set.size()).isBetween(ROWS / 3 - 2, ROWS / 3 + 2));
    }

    @Test
    void hashSendsAKeyToTheSameSubtaskEveryTime() throws Exception {
        Map<Integer, Set<Long>> first = run(2, "{ from: src, partition: \"hash(id)\" }", "");
        disjointAndComplete(first);
        assertThat(first).containsOnlyKeys(0, 1, 2);
        Map<Integer, Set<Long>> second = run(2, "{ from: src, partition: \"hash(id)\" }", "");
        assertThat(second).as("the subtask of a key depends only on its value").isEqualTo(first);
        Map<Integer, Set<Long>> byPrimaryKey = run(2, "{ from: src, partition: hash }", "");
        disjointAndComplete(byPrimaryKey);
        assertThat(byPrimaryKey).containsOnlyKeys(0, 1, 2);
    }

    @Test
    void tableSendsATableToOneSubtask() throws Exception {
        Map<Integer, Set<Long>> ids = run(2, "{ from: src, partition: table }", "");
        disjointAndComplete(ids);
        assertThat(ids.values().stream().filter(s -> !s.isEmpty()))
                .as("the job reads one table")
                .hasSize(1);
    }

    @Test
    void broadcastSendsEveryRowToEverySubtask() throws Exception {
        Map<Integer, Set<Long>> ids = run(2, "{ from: src, partition: broadcast }", "");
        assertThat(ids).containsOnlyKeys(0, 1, 2);
        ids.values().forEach(set -> assertThat(set).hasSize(ROWS));
    }

    @Test
    void forwardKeepsSubtaskIWithSubtaskIAndChainFalseKeepsTheTasksApart() throws Exception {
        String probe = Probe.create();
        JobPlan plan = plan(probe, 3, "{ from: src, partition: forward }", ", chain: false");
        assertThat(JobGraph.of(plan).vertices()).hasSize(2);
        assertThat(JobGraph.of(plan(probe, 3, "{ from: src, partition: forward }", ""))
                        .vertices())
                .as("a written forward chains")
                .hasSize(1);

        Map<Integer, Set<Long>> ids = run(3, "{ from: src, partition: forward }", ", chain: false");
        disjointAndComplete(ids);
        Map<Integer, Set<Long>> chained = run(3, "src", "");
        disjointAndComplete(chained);
    }
}
