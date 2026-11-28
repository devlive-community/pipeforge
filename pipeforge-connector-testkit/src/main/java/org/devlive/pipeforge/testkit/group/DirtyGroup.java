/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.testkit.group;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.dirty.DirtySample;
import org.devlive.pipeforge.engine.api.JobStatus;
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
 * The {@code dirty} group of sinks: the target refuses some rows (NULL in a column it requires, see
 * {@link SinkUnderTest#optionsRefusingNull}); under the {@code skip} policy the sink finds exactly
 * those rows, reports them as bad rows with samples and writes all others; under {@code fail} the
 * first one fails the job; more than {@code max-rows} fail it too.
 */
public final class DirtyGroup {

    /** The refused rows of the cases: spread over the input, so that they fall into different batches. */
    static final long[] REFUSED = {13, 57, 90};

    private DirtyGroup() {}

    public static ContractGroup sink(SinkUnderTest sink) {
        return new ContractGroup("dirty", engine -> {
            TestTable probe = TestData.refusable(1);
            Optional<Map<String, Object>> options =
                    SourceGroups.call(() -> sink.optionsRefusingNull(probe, TestData.REFUSED_COLUMN));
            if (options.isEmpty()) {
                return List.of(Cases.skipped(
                        "rows the target refuses", "the test names no way to make the target refuse rows"));
            }
            SourceGroups.call(() -> {
                sink.cleanup(probe, options.get());
                return null;
            });
            List<DynamicNode> cases = new ArrayList<>();
            cases.add(Cases.test("skips and counts the rows the target refuses", () -> {
                TestTable table = TestData.refusable(100, REFUSED);
                skips(engine, sink, table, REFUSED.length, 1);
            }));
            cases.add(Cases.test("finds the refused rows of many batches at parallelism 4", () -> {
                long[] refused = new long[25];
                for (int i = 0; i < refused.length; i++) {
                    refused[i] = 7L + i * 397;
                }
                skips(engine, sink, TestData.refusable(10_000, refused), refused.length, 4);
            }));
            cases.add(Cases.test("the first refused row fails the job under the fail policy", () -> {
                TestRun run = run(engine, sink, TestData.refusable(100, REFUSED), Map.of("policy", "fail"), 1);
                assertEquals(JobStatus.FAILED, run.status(), "status");
                PipeForgeException error = run.result().error();
                assertEquals(ErrorCode.BAD_ROW, error.code(), "error code: " + error.getMessage());
                assertEquals("out", error.scope().node(), "the node of the error");
            }));
            cases.add(Cases.test("more refused rows than max-rows fail the job", () -> {
                TestRun run = run(
                        engine,
                        sink,
                        TestData.refusable(100, REFUSED),
                        Map.of("policy", "skip", "max-rows", REFUSED.length - 1),
                        1);
                assertEquals(JobStatus.FAILED, run.status(), "status");
                PipeForgeException error = run.result().error();
                assertEquals(ErrorCode.TOO_MANY_DIRTY_ROWS, error.code(), "error code: " + error.getMessage());
            }));
            return cases;
        });
    }

    private static void skips(TestkitEngine engine, SinkUnderTest sink, TestTable table, int refused, int parallelism)
            throws Exception {
        run(engine, sink, table, Map.of("policy", "skip"), parallelism, (run, written) -> {
            run.requireSuccess().requireReconciled();
            int good = table.rows().size() - refused;
            assertEquals(good, run.metrics().rowsWritten(), "rowsWritten");
            assertEquals(refused, run.metrics().rowsDirty(), "rowsDirty");
            assertEquals(refused, run.metrics().node("out").orElseThrow().rowsDirty(), "rowsDirty of the sink node");
            List<DirtySample> samples = run.metrics().dirtySamples();
            assertEquals(Math.min(refused, 20), samples.size(), "dirty samples: " + samples);
            for (DirtySample sample : samples) {
                assertEquals("out", sample.node(), "node of " + sample);
                assertTrue(sample.code().startsWith("PF-DATA-"), "error code of " + sample);
                assertTrue(!sample.message().isBlank(), "message of " + sample);
                assertTrue(sample.row().contains("null"), "the sample is a refused row: " + sample);
            }
            Optional<List<Row>> back = written.call();
            if (back.isPresent()) {
                List<Row> kept =
                        table.rows().stream().filter(r -> r.get(1) != null).toList();
                RowAssertions.assertSameRows("rows written by the sink", table.table(), kept, back.get());
            }
        });
    }

    /** Checks a run; {@code written} reads back what the sink wrote, before the target is removed. */
    private interface Check {
        void check(TestRun run, SourceGroups.Call<Optional<List<Row>>> written) throws Exception;
    }

    private static TestRun run(
            TestkitEngine engine, SinkUnderTest sink, TestTable table, Map<String, Object> dirty, int parallelism)
            throws Exception {
        return run(engine, sink, table, dirty, parallelism, (run, written) -> {});
    }

    /** Writes {@code table} into a target that refuses NULL notes and checks the run before cleaning up. */
    private static TestRun run(
            TestkitEngine engine,
            SinkUnderTest sink,
            TestTable table,
            Map<String, Object> dirty,
            int parallelism,
            Check check)
            throws Exception {
        String in = Datasets.input(table);
        Map<String, Object> options =
                sink.optionsRefusingNull(table, TestData.REFUSED_COLUMN).orElseThrow();
        try {
            TestRun run = engine.run(TestJob.named("dirty-" + table.name())
                    .source(TestkitConnectors.rows(), Map.of("dataset", in, "splits", Math.max(1, parallelism * 2)))
                    .sink(sink.factory(), options)
                    .parallelism(parallelism)
                    .env("dirty", dirty));
            check.check(run, () -> sink.readBack(table, options));
            return run;
        } finally {
            Datasets.release(in);
            sink.cleanup(table, options);
        }
    }
}
