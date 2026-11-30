/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.testkit.group;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.devlive.pipeforge.api.capability.SupportsSaveMode;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.type.TypeMappingTable;
import org.devlive.pipeforge.api.type.TypePattern;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.testkit.ContractGroup;
import org.devlive.pipeforge.testkit.SinkUnderTest;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.devlive.pipeforge.testkit.data.RowAssertions;
import org.devlive.pipeforge.testkit.data.TestData;
import org.devlive.pipeforge.testkit.data.TestTable;
import org.junit.jupiter.api.DynamicNode;
import org.opentest4j.AssertionFailedError;
import org.opentest4j.TestAbortedException;

/**
 * The {@code schema} group: save modes of a sink that implements {@code SupportsSaveMode} (parallel
 * batch design, section 7). A missing table is created, as the plugin's type mapping table says
 * when the sink can describe it; {@code RECREATE} and {@code TRUNCATE} leave only the rows of the
 * last run; {@code ERROR_IF_EXISTS}, {@code ERROR_IF_NOT_EMPTY} and {@code IGNORE} refuse what they
 * should while planning. That a run from a checkpoint applies nothing is the engine's part and
 * tested there. Schema evolution joins the group with its milestone.
 */
public final class SchemaGroup {

    private SchemaGroup() {}

    public static ContractGroup sink(SinkUnderTest sink) {
        return new ContractGroup("schema", engine -> {
            TestTable table = TestData.rows("schema", TestData.wideTable(), 5, 7);
            Optional<Map<String, Object>> creating = SourceGroups.call(() -> {
                Optional<Map<String, Object>> options = sink.optionsCreating(table);
                if (options.isPresent()) {
                    sink.cleanup(table, options.get());
                }
                return options;
            });
            if (creating.isEmpty()) {
                return List.of(Cases.test("save modes", () -> {
                    if (!declares(sink, table)) {
                        throw new TestAbortedException("the sink does not implement SupportsSaveMode");
                    }
                    throw new AssertionFailedError("The sink implements SupportsSaveMode, but the test gives no"
                            + " SinkUnderTest.optionsCreating(TestTable) to write a table that does not exist");
                }));
            }
            List<DynamicNode> cases = new ArrayList<>();
            cases.add(Cases.test("creates a missing table", () -> creates(engine, sink, table)));
            cases.add(Cases.test(
                    "TRUNCATE keeps only the rows of the last run",
                    () -> twice(
                            engine,
                            sink,
                            table,
                            Map.of("data-save-mode", "TRUNCATE"),
                            SupportsSaveMode.Action.TRUNCATE)));
            cases.add(Cases.test(
                    "RECREATE keeps only the rows of the last run",
                    () -> twice(engine, sink, table, Map.of("save-mode", "RECREATE"), SupportsSaveMode.Action.CREATE)));
            cases.add(Cases.test(
                    "ERROR_IF_EXISTS refuses an existing table",
                    () -> refuses(sink, table, Map.of("save-mode", "ERROR_IF_EXISTS"), false, ErrorCode.TABLE_EXISTS)));
            cases.add(Cases.test("ERROR_IF_NOT_EMPTY refuses a table with rows", () -> refuses(engine, sink, table)));
            cases.add(Cases.test(
                    "IGNORE needs the table",
                    () -> refuses(sink, table, Map.of("save-mode", "IGNORE"), true, ErrorCode.TABLE_NOT_FOUND)));
            return cases;
        });
    }

    private static boolean declares(SinkUnderTest sink, TestTable table) throws Exception {
        String in = Datasets.input(table);
        Map<String, Object> options = sink.options(table);
        try {
            JobPlan plan = job(sink, in, options).plan();
            return sink.factory().createSink(ApiDriver.context(plan, "out")) instanceof SupportsSaveMode;
        } finally {
            Datasets.release(in);
            sink.cleanup(table, options);
        }
    }

    private static TestJob job(SinkUnderTest sink, String in, Map<String, Object> options) {
        return TestJob.named("schema")
                .source(TestkitConnectors.rows(), Map.of("dataset", in))
                .sink(sink.factory(), options);
    }

    private static Map<String, Object> with(Map<String, Object> options, Map<String, Object> more) {
        Map<String, Object> all = new HashMap<>(options);
        all.putAll(more);
        return all;
    }

    /** The plan of the sink's only target table. */
    private static SupportsSaveMode.Plan plan(TestJob job) {
        List<SupportsSaveMode.Plan> plans = job.plan().node("out").orElseThrow().saveModes();
        assertEquals(1, plans.size(), "the save mode plans of the sink: " + plans);
        return plans.get(0);
    }

    static void creates(TestkitEngine engine, SinkUnderTest sink, TestTable table) throws Exception {
        String in = Datasets.input(table);
        Map<String, Object> options = sink.optionsCreating(table).orElseThrow();
        try {
            TestJob job = job(sink, in, options);
            SupportsSaveMode.Plan plan = plan(job);
            assertFalse(plan.exists(), "the target does not exist while planning: " + plan);
            assertTrue(
                    plan.statements().stream().anyMatch(s -> s.action() == SupportsSaveMode.Action.CREATE),
                    "the plan creates the table: " + plan.statements());
            engine.run(job).requireSuccess().requireReconciled();
            sink.readBack(table, options)
                    .ifPresent(back -> RowAssertions.assertSameRows(
                            "rows written into the created table", table.table(), table.rows(), back));
            Optional<Map<String, String>> natives = sink.nativeTypes(table, options);
            Optional<TypeMappingTable> mapping = mapping(sink);
            if (natives.isPresent() && mapping.isPresent()) {
                checkTypes(table, natives.get(), mapping.get());
            }
            assertTrue(
                    plan(job).statements().stream().noneMatch(s -> s.action() == SupportsSaveMode.Action.CREATE),
                    "once created, the table is kept");
        } finally {
            Datasets.release(in);
            sink.cleanup(table, options);
        }
    }

    /** Every column of the created table has the native type the first matching write row gives. */
    static void checkTypes(TestTable table, Map<String, String> natives, TypeMappingTable mapping) {
        List<String> wrong = new ArrayList<>();
        for (Column column : table.table().columns()) {
            String actual = natives.entrySet().stream()
                    .filter(e -> e.getKey().equalsIgnoreCase(column.name()))
                    .map(Map.Entry::getValue)
                    .findFirst()
                    .orElse(null);
            Optional<TypeMappingTable.WriteRow> row = mapping.write().stream()
                    .filter(r -> TypePattern.parse(r.logical()).matches(column.type()))
                    .findFirst();
            if (actual == null || row.isEmpty()) {
                continue;
            }
            String expected = TypeMappingTable.sample(row.get().nativeType(), column.type());
            if (!normalized(expected).equals(normalized(actual))) {
                wrong.add(column.name() + " " + column.type() + ": created as " + actual + ", the mapping table says "
                        + expected);
            }
        }
        if (!wrong.isEmpty()) {
            throw new AssertionFailedError("Columns of the created table differ from the type mapping table: " + wrong);
        }
    }

    private static String normalized(String type) {
        return type.replace(" ", "").toUpperCase(Locale.ROOT);
    }

    private static Optional<TypeMappingTable> mapping(SinkUnderTest sink) throws IOException {
        ClassLoader loader = sink.factory().getClass().getClassLoader();
        try (InputStream in = loader == null ? null : loader.getResourceAsStream(TypeMappingTable.RESOURCE)) {
            if (in == null) {
                return Optional.empty();
            }
            List<String> problems = new ArrayList<>();
            TypeMappingTable table =
                    TypeMappingTable.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8), problems);
            if (!problems.isEmpty() || table == null) {
                throw new AssertionFailedError("The type mapping table is not valid: " + problems);
            }
            return Optional.of(table);
        }
    }

    /** Runs twice with {@code mode}: the second run plans {@code action}, and only its rows remain. */
    static void twice(
            TestkitEngine engine,
            SinkUnderTest sink,
            TestTable table,
            Map<String, Object> mode,
            SupportsSaveMode.Action action)
            throws Exception {
        String in = Datasets.input(table);
        Map<String, Object> options = with(sink.options(table), mode);
        try {
            engine.run(job(sink, in, options)).requireSuccess();
            TestJob again = job(sink, in, options);
            assertTrue(
                    plan(again).statements().stream().anyMatch(s -> s.action() == action),
                    "the plan of an existing table with " + mode + " runs " + action + ": "
                            + plan(again).statements());
            engine.run(again).requireSuccess().requireReconciled();
            Optional<List<Row>> back = sink.readBack(table, options);
            if (back.isPresent()) {
                RowAssertions.assertSameRows(
                        "rows after the second run with " + mode, table.table(), table.rows(), back.get());
            }
        } finally {
            Datasets.release(in);
            sink.cleanup(table, options);
        }
    }

    static void refuses(SinkUnderTest sink, TestTable table, Map<String, Object> mode, boolean missing, ErrorCode code)
            throws Exception {
        String in = Datasets.input(table);
        Map<String, Object> options =
                with(missing ? sink.optionsCreating(table).orElseThrow() : sink.options(table), mode);
        try {
            PipeForgeException error = assertThrows(
                    PipeForgeException.class, () -> job(sink, in, options).plan());
            assertEquals(code, error.code(), "the error of " + mode + ": " + error.getMessage());
        } finally {
            Datasets.release(in);
            sink.cleanup(table, options);
        }
    }

    /** A table with rows from a first run is refused by {@code ERROR_IF_NOT_EMPTY}. */
    static void refuses(TestkitEngine engine, SinkUnderTest sink, TestTable table) throws Exception {
        String in = Datasets.input(table);
        Map<String, Object> options = sink.options(table);
        try {
            if (table.rows().isEmpty()) {
                throw new TestAbortedException("the table has no rows");
            }
            engine.run(job(sink, in, options)).requireSuccess();
            Map<String, Object> strict = with(options, Map.of("data-save-mode", "ERROR_IF_NOT_EMPTY"));
            PipeForgeException error = assertThrows(
                    PipeForgeException.class, () -> job(sink, in, strict).plan());
            assertEquals(ErrorCode.TABLE_NOT_EMPTY, error.code(), error.getMessage());
        } finally {
            Datasets.release(in);
            sink.cleanup(table, options);
        }
    }
}
