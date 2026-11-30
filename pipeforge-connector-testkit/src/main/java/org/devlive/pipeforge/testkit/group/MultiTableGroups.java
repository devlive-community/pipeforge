/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.testkit.group;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.devlive.pipeforge.api.capability.SupportsMultiTable;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.testkit.ContractGroup;
import org.devlive.pipeforge.testkit.SinkUnderTest;
import org.devlive.pipeforge.testkit.SourceUnderTest;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestRun;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.devlive.pipeforge.testkit.data.RowAssertions;
import org.devlive.pipeforge.testkit.data.TestData;
import org.devlive.pipeforge.testkit.data.TestTable;
import org.junit.jupiter.api.DynamicNode;
import org.opentest4j.AssertionFailedError;

/**
 * The {@code multi-table} group: one node reads or writes several tables, each with its own schema
 * and rows, one of them empty. It runs for the connectors whose source or sink implements {@link
 * SupportsMultiTable}; such a connector must prepare several tables ({@code options(List)}).
 */
public final class MultiTableGroups {

    /** The parallelism of the cases. */
    static final List<Integer> PARALLELISM = List.of(1, 4);

    private MultiTableGroups() {}

    public static ContractGroup source(SourceUnderTest source) {
        return new ContractGroup("multi-table", engine -> {
            List<TestTable> tables = keeping(TestData.multiTables(), source::holds);
            Optional<Map<String, Object>> options = SourceGroups.call(() -> {
                try {
                    return source.options(tables);
                } finally {
                    source.cleanup(tables);
                }
            });
            if (options.isEmpty()) {
                return List.of(missing(
                        () -> declaresSource(source, tables.get(0)), "source", "SourceUnderTest.options(List)"));
            }
            List<DynamicNode> cases = new ArrayList<>();
            for (int parallelism : PARALLELISM) {
                cases.add(Cases.test(
                        "reads " + tables.size() + " tables at parallelism " + parallelism,
                        () -> read(engine, source, tables, parallelism)));
            }
            return cases;
        });
    }

    public static ContractGroup sink(SinkUnderTest sink) {
        return new ContractGroup("multi-table", engine -> {
            List<TestTable> tables = keeping(TestData.multiTables(), sink::holds);
            Optional<Map<String, Object>> options = SourceGroups.call(() -> {
                Optional<Map<String, Object>> prepared = sink.options(tables);
                if (prepared.isPresent()) {
                    for (TestTable table : tables) {
                        sink.cleanup(table, prepared.get());
                    }
                }
                return prepared;
            });
            if (options.isEmpty()) {
                return List.of(missing(() -> declaresSink(sink, tables.get(0)), "sink", "SinkUnderTest.options(List)"));
            }
            List<DynamicNode> cases = new ArrayList<>();
            for (int parallelism : PARALLELISM) {
                cases.add(Cases.test(
                        "writes " + tables.size() + " tables at parallelism " + parallelism,
                        () -> write(engine, sink, tables, parallelism)));
            }
            return cases;
        });
    }

    /** Skipped for a connector that handles one table; a failure for one that declares more. */
    private static DynamicNode missing(SourceGroups.Call<Boolean> declared, String kind, String hook) {
        return Cases.test("several tables", () -> {
            if (!declared.call()) {
                throw new org.opentest4j.TestAbortedException("the " + kind + " does not implement SupportsMultiTable");
            }
            throw new AssertionFailedError("The " + kind + " implements SupportsMultiTable, but the test gives no "
                    + hook + " to prepare several tables");
        });
    }

    private static List<TestTable> keeping(
            List<TestTable> tables,
            java.util.function.BiPredicate<org.devlive.pipeforge.api.type.DataType, Object> holds) {
        return tables.stream().map(t -> t.keeping(holds)).toList();
    }

    private static boolean declaresSource(SourceUnderTest source, TestTable table) throws Exception {
        try {
            Map<String, Object> options = source.options(table);
            JobPlan plan = TestJob.named("multi-table-probe")
                    .source(source.factory(), options)
                    .sink(TestkitConnectors.collect(), Map.of("dataset", "unused"))
                    .plan();
            return source.factory().createSource(ApiDriver.context(plan, "src")) instanceof SupportsMultiTable;
        } finally {
            source.cleanup(table);
        }
    }

    private static boolean declaresSink(SinkUnderTest sink, TestTable table) throws Exception {
        String in = Datasets.input(table);
        Map<String, Object> options = sink.options(table);
        try {
            JobPlan plan = TestJob.named("multi-table-probe")
                    .source(TestkitConnectors.rows(), Map.of("dataset", in))
                    .sink(sink.factory(), options)
                    .plan();
            return sink.factory().createSink(ApiDriver.context(plan, "out")) instanceof SupportsMultiTable;
        } finally {
            Datasets.release(in);
            sink.cleanup(table, options);
        }
    }

    /** Reads all tables with one source node: every table with its schema and rows, and the row counters. */
    static TestRun read(TestkitEngine engine, SourceUnderTest source, List<TestTable> tables, int parallelism)
            throws Exception {
        Map<String, Object> options = source.options(tables).orElseThrow();
        String out = Datasets.output();
        try {
            TestJob job = TestJob.named("read-tables")
                    .source(source.factory(), options)
                    .sink(TestkitConnectors.collect(), Map.of("dataset", out))
                    .parallelism(parallelism);
            var produced = job.plan().node("src").orElseThrow().outputTables();
            for (TestTable table : tables) {
                SourceGroups.checkSchema(table.table(), produced);
            }
            assertEquals(tables.size(), produced.size(), "tables the source produces: " + produced);
            TestRun run = engine.run(job).requireSuccess().requireReconciled();
            List<Row> written = Datasets.written(out);
            check("read by the source", tables, written);
            assertEquals(total(tables), run.metrics().rowsRead(), "rowsRead");
            checkTables(run, "src", tables);
            return run;
        } finally {
            Datasets.release(out);
            source.cleanup(tables);
        }
    }

    /** Writes all tables with one sink node and reads each table back. */
    static TestRun write(TestkitEngine engine, SinkUnderTest sink, List<TestTable> tables, int parallelism)
            throws Exception {
        List<String> inputs = tables.stream().map(Datasets::input).toList();
        Map<String, Object> options = sink.options(tables).orElseThrow();
        try {
            TestJob job = TestJob.named("write-tables")
                    .source(
                            TestkitConnectors.rows(),
                            Map.of("dataset", String.join(",", inputs), "splits", Math.max(1, parallelism * 2)))
                    .sink(sink.factory(), options)
                    .parallelism(parallelism);
            TestRun run = engine.run(job).requireSuccess().requireReconciled();
            assertEquals(total(tables), run.metrics().rowsWritten(), "rowsWritten");
            checkTables(run, "out", tables);
            for (TestTable table : tables) {
                Optional<List<Row>> back = sink.readBack(table, options);
                if (back.isEmpty()) {
                    return run;
                }
                RowAssertions.assertSameRows(
                        "rows of " + table.table().id() + " written by the sink",
                        table.table(),
                        table.rows(),
                        back.get());
            }
            return run;
        } finally {
            inputs.forEach(Datasets::release);
            for (TestTable table : tables) {
                sink.cleanup(table, options);
            }
        }
    }

    /** Every table got exactly its rows, and no row went to a table it does not belong to. */
    private static void check(String what, List<TestTable> tables, List<Row> rows) {
        for (TestTable table : tables) {
            List<Row> of = rows.stream()
                    .filter(r -> r.table().equals(table.table().id()))
                    .toList();
            RowAssertions.assertSameRows("rows of " + table.table().id() + " " + what, table.table(), table.rows(), of);
        }
        long known = rows.stream()
                .filter(r -> tables.stream().anyMatch(t -> t.table().id().equals(r.table())))
                .count();
        assertEquals(rows.size(), known, "rows of tables that were not asked for");
    }

    /**
     * The table metrics of {@code node} reconcile: each table has its rows and is finished, and the
     * rows of all tables add up to what the node read or wrote.
     */
    private static void checkTables(TestRun run, String node, List<TestTable> tables) {
        var metrics = run.metrics();
        long sum = 0;
        for (TestTable table : tables) {
            String name = table.table().id().toQualifiedName();
            var of = metrics.table(node, name)
                    .orElseThrow(() -> new AssertionFailedError(
                            "no table metrics of " + name + " at " + node + ": " + metrics.tables()));
            assertEquals(table.rows().size(), of.rows(), "rows of table " + name + " at " + node);
            assertEquals(
                    org.devlive.pipeforge.engine.api.TableMetrics.State.FINISHED,
                    of.state(),
                    "state of table " + name + " at " + node);
        }
        for (var of : metrics.tables()) {
            if (of.node().equals(node)) {
                sum += of.rows();
            }
        }
        assertEquals(
                node.equals("src") ? metrics.rowsRead() : metrics.rowsWritten(),
                sum,
                "the rows of all tables at " + node);
    }

    private static long total(List<TestTable> tables) {
        return tables.stream().mapToLong(t -> t.rows().size()).sum();
    }
}
