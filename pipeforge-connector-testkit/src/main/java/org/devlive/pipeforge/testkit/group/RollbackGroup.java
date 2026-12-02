/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.testkit.group;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.devlive.pipeforge.api.capability.SupportsRollback;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.plan.SinkRollback;
import org.devlive.pipeforge.engine.api.JobStatus;
import org.devlive.pipeforge.engine.api.RollbackResult;
import org.devlive.pipeforge.testkit.ContractGroup;
import org.devlive.pipeforge.testkit.SinkUnderTest;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestRun;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.devlive.pipeforge.testkit.data.RowAssertions;
import org.devlive.pipeforge.testkit.data.TestData;
import org.devlive.pipeforge.testkit.data.TestTable;
import org.junit.jupiter.api.DynamicNode;

/**
 * The {@code rollback} group (failure handling design, section 4): for every strategy a sink that
 * implements {@code SupportsRollback} supports, a run that succeeds keeps its rows, and a run that
 * fails after the sink got every row leaves the target as it was, with the rollback reported as
 * succeeded. A sink without rollback is skipped.
 */
public final class RollbackGroup {

    private RollbackGroup() {}

    public static ContractGroup sink(SinkUnderTest sink) {
        return new ContractGroup("rollback", engine -> {
            TestTable table =
                    TestData.rows("rollback", TestData.wideTable(), 20, 1).keeping(sink::holds);
            List<DynamicNode> cases = new ArrayList<>();
            for (SupportsRollback.Mode mode : SupportsRollback.Mode.values()) {
                String name = SinkRollback.id(mode);
                if (!supports(sink, table, mode)) {
                    cases.add(Cases.skipped(name, "the sink does not roll back with " + name));
                    continue;
                }
                cases.add(Cases.test(
                        name + ": a run that succeeds keeps its rows", () -> run(engine, sink, table, mode, false)));
                cases.add(Cases.test(
                        name + ": a failed run leaves the target as it was",
                        () -> run(engine, sink, table, mode, true)));
            }
            return cases;
        });
    }

    /** Whether the planner takes {@code mode} for the sink. */
    private static boolean supports(SinkUnderTest sink, TestTable table, SupportsRollback.Mode mode) {
        String in = Datasets.input(table);
        Map<String, Object> options = SourceGroups.call(() -> sink.options(table));
        try {
            return job(sink, in, options, mode, false)
                            .plan()
                            .node("out")
                            .orElseThrow()
                            .rollback()
                    != null;
        } catch (PipeForgeException e) {
            return false;
        } finally {
            Datasets.release(in);
            SourceGroups.call(() -> {
                sink.cleanup(table, options);
                return null;
            });
        }
    }

    private static TestJob job(
            SinkUnderTest sink, String in, Map<String, Object> options, SupportsRollback.Mode mode, boolean fail) {
        Map<String, Object> written = new java.util.HashMap<>(options);
        written.put("on-failure", "rollback");
        written.put("rollback.strategy", SinkRollback.id(mode));
        return TestJob.named("rollback")
                .source(TestkitConnectors.rows(), Map.of("dataset", in, "fail-at-end", fail))
                .sink(sink.factory(), written)
                .env("restart", Map.of("strategy", "none"));
    }

    private static void run(
            TestkitEngine engine, SinkUnderTest sink, TestTable table, SupportsRollback.Mode mode, boolean fail)
            throws Exception {
        String in = Datasets.input(table);
        Map<String, Object> options = sink.options(table);
        try {
            TestRun run = engine.run(job(sink, in, options, mode, fail));
            Optional<List<Row>> written = sink.readBack(table, options);
            if (!fail) {
                run.requireSuccess();
                if (written.isPresent()) {
                    RowAssertions.assertSameRows(
                            "rows of a run that succeeded", table.table(), table.rows(), written.get());
                }
                return;
            }
            assertEquals(JobStatus.FAILED, run.status(), "a run whose source fails at its end fails");
            RollbackResult rollback = run.result().rollback();
            assertNotNull(rollback, "the failed run was rolled back");
            assertEquals(RollbackResult.State.SUCCEEDED, rollback.state(), "the rollback succeeded: " + rollback);
            written.ifPresent(rows -> assertTrue(rows.isEmpty(), "the target holds no row of the failed run: " + rows));
        } finally {
            Datasets.release(in);
            sink.cleanup(table, options);
        }
    }
}
