/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.transform.filter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.capability.FiltersRows;
import org.devlive.pipeforge.api.expression.ExpressionCompiler;
import org.devlive.pipeforge.api.expression.ExpressionInfo;
import org.devlive.pipeforge.api.expression.RowEvaluator;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.AddColumn;
import org.devlive.pipeforge.api.table.AlterColumnType;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.table.CreateTable;
import org.devlive.pipeforge.api.table.DropColumn;
import org.devlive.pipeforge.api.table.DropTable;
import org.devlive.pipeforge.api.table.RenameColumn;
import org.devlive.pipeforge.api.table.RenameTable;
import org.devlive.pipeforge.api.table.SchemaChangeEvent;
import org.devlive.pipeforge.api.transform.Collector;
import org.devlive.pipeforge.api.transform.Transform;
import org.devlive.pipeforge.api.transform.TransformContext;
import org.devlive.pipeforge.api.type.TypeRoot;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/**
 * Passes the rows of every table for which its condition is TRUE. The tables pass unchanged.
 *
 * <p>Every row is tested on its own, changes of CDC sources included: an update whose new values no
 * longer hold passes its {@code UPDATE_BEFORE} and drops its {@code UPDATE_AFTER}, so a sink that
 * applies {@code UPDATE_BEFORE} as a retraction removes the row. A schema change passes; one after
 * which a condition no longer type-checks, such as dropping a column it reads, fails with {@code
 * PF-PLAN-0002}.
 *
 * <p>A source right before the filter may apply the conditions too ({@link FiltersRows}); the
 * filter tests every row all the same, so the result does not depend on how the source compares.
 */
final class FilterTransform implements Transform, FiltersRows {

    private static final long serialVersionUID = 1L;

    private final transient FilterConfig config;
    private final transient @Nullable ExpressionCompiler planning;
    private transient @Nullable ExpressionCompiler expressions;
    /** The evaluator of every input table with a condition; created by {@link #open}. */
    private transient @Nullable Map<TableId, RowEvaluator> evaluators;
    /** The tables of the input, for schema changes. */
    private transient @Nullable Map<TableId, CatalogTable> tables;

    FilterTransform(FilterConfig config, @Nullable ExpressionCompiler planning) {
        this.config = config;
        this.planning = planning;
    }

    @Override
    public List<CatalogTable> transformSchema(List<CatalogTable> inputs) {
        ExpressionCompiler compiler = planning;
        if (compiler == null) {
            throw new IllegalStateException("The filter needs the expression language of the engine");
        }
        List<String> names = inputs.stream().map(t -> t.id().toQualifiedName()).toList();
        for (String table : config.perTable().keySet()) {
            if (!names.contains(table)) {
                throw config.invalid(
                        FilterOptions.PER_TABLE,
                        table + " is not an input table" + suggestion(table, names) + " (tables: "
                                + String.join(", ", names) + ")");
            }
        }
        for (CatalogTable table : inputs) {
            check(table, compiler);
        }
        return inputs;
    }

    /** Type-checks the condition of {@code table}: it must be BOOLEAN. */
    private void check(CatalogTable table, ExpressionCompiler compiler) {
        String condition = config.conditionOf(table.id());
        if (condition == null) {
            return;
        }
        ExpressionInfo info =
                compiler.analyze(List.of(condition), table.columns()).get(0);
        TypeRoot root = info.type().root();
        if (root != TypeRoot.BOOLEAN && root != TypeRoot.NULL) {
            throw config.invalid(
                    config.optionOf(table.id()),
                    "the condition of " + table.id().toQualifiedName() + " must be BOOLEAN, but " + condition + " is "
                            + info.type().nullable());
        }
    }

    /** The condition of {@code table}, which a source right before the filter may apply too. */
    @Override
    public @Nullable String condition(TableId table) {
        return config.conditionOf(table);
    }

    @Override
    public void open(TransformContext context) {
        expressions = context.expressions();
        evaluators = new HashMap<>();
        tables = new HashMap<>();
        for (CatalogTable table : context.inputTables()) {
            install(table);
        }
    }

    private void install(CatalogTable table) {
        ExpressionCompiler compiler = expressions;
        if (compiler == null) {
            throw new IllegalStateException("The filter is not open");
        }
        tables().put(table.id(), table);
        String condition = config.conditionOf(table.id());
        if (condition == null) {
            evaluators().remove(table.id());
            return;
        }
        check(table, compiler);
        evaluators().put(table.id(), compiler.compile(List.of(condition), table.columns(), config.onError()));
    }

    @Override
    public void process(Row row, Collector<Row> out) {
        RowEvaluator evaluator = evaluators().get(row.table());
        boolean pass = evaluator != null ? evaluator.test(row) : config.others() == FilterOptions.Others.KEEP;
        if (pass) {
            out.collect(row);
        }
    }

    @Override
    public @Nullable SchemaChangeEvent transformSchemaChange(SchemaChangeEvent event) {
        if (event instanceof CreateTable create) {
            install(create.definition());
            return event;
        }
        if (event instanceof DropTable) {
            tables().remove(event.table());
            evaluators().remove(event.table());
            return event;
        }
        if (event instanceof RenameTable rename) {
            CatalogTable table = tables().remove(rename.table());
            evaluators().remove(rename.table());
            if (table != null) {
                install(table.withId(rename.newId()));
            }
            return event;
        }
        CatalogTable table = tables().get(event.table());
        if (table == null) {
            return event;
        }
        CatalogTable changed = applied(table, event);
        if (changed == null) {
            return event;
        }
        try {
            install(changed);
        } catch (PipeForgeException e) {
            throw PipeForgeException.of(ErrorCode.SCHEMA_INCOMPATIBLE)
                    .param("node", config.node())
                    .param("upstream", event.table().toString())
                    .param("reason", "after the schema change the condition no longer holds: " + e.getMessage())
                    .cause(e)
                    .build();
        }
        return event;
    }

    /** {@code table} after a change of its columns; {@code null} for changes that leave the columns alone. */
    static @Nullable CatalogTable applied(CatalogTable table, SchemaChangeEvent event) {
        List<Column> columns = new ArrayList<>(table.columns());
        switch (event) {
            case AddColumn add -> {
                int at = add.afterColumn() == null ? columns.size() : table.indexOf(add.afterColumn()) + 1;
                columns.add(at <= 0 ? columns.size() : at, add.column());
            }
            case DropColumn drop -> columns.removeIf(c -> c.name().equals(drop.column()));
            case RenameColumn rename -> columns.replaceAll(
                    c -> c.name().equals(rename.column()) ? c.withName(rename.newName()) : c);
            case AlterColumnType alter -> columns.replaceAll(
                    c -> c.name().equals(alter.column()) ? c.withType(alter.newType()) : c);
            default -> {
                return null;
            }
        }
        return table.withColumns(columns);
    }

    private Map<TableId, RowEvaluator> evaluators() {
        Map<TableId, RowEvaluator> current = evaluators;
        if (current == null) {
            throw new IllegalStateException("The filter is not open");
        }
        return current;
    }

    private Map<TableId, CatalogTable> tables() {
        Map<TableId, CatalogTable> current = tables;
        if (current == null) {
            throw new IllegalStateException("The filter is not open");
        }
        return current;
    }

    /** {@code ; did you mean 'x'?} for the closest of {@code names}, or nothing. */
    static String suggestion(String name, List<String> names) {
        String best = null;
        int distance = Integer.MAX_VALUE;
        for (String candidate : names) {
            int d = distance(name.toLowerCase(java.util.Locale.ROOT), candidate.toLowerCase(java.util.Locale.ROOT));
            if (d < distance) {
                distance = d;
                best = candidate;
            }
        }
        return best != null && distance <= Math.max(2, name.length() / 3) ? "; did you mean '" + best + "'?" : "";
    }

    private static int distance(String a, String b) {
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1), previous[j - 1] + cost);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[b.length()];
    }
}
