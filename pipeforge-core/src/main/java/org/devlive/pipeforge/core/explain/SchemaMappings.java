/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.explain;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.devlive.pipeforge.api.capability.SaveModeOptions;
import org.devlive.pipeforge.api.capability.SupportsSaveMode;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.ColumnOrigins;
import org.devlive.pipeforge.api.type.NativeTypes;
import org.devlive.pipeforge.core.job.NodeKind;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.core.plan.PlannedNode;
import org.jspecify.annotations.Nullable;

/**
 * The column mappings of a plan (unified schema design, section 11), for {@code schema mapping}
 * and {@code schema ddl}: for every table a sink receives, each column from its source column and
 * the source's native type, through the logical types and the transforms that changed it, to the
 * target column, the target's native type and the rule that chose it. A column is followed back by
 * its name, through a transform that renamed it by the input column the transform names ({@link
 * ColumnOrigins#MAPPED_FROM}); what made it there ({@link ColumnOrigins#MAPPED_BY}) is a conversion.
 * One that a transform produces from no input column of its name is followed to that transform.
 */
public final class SchemaMappings {

    private SchemaMappings() {}

    /**
     * A table a sink receives.
     *
     * @param sink the sink node
     * @param input the table the sink receives
     * @param target the table it writes into, when the sink has save modes; else {@code null}
     * @param exists whether the target exists while planning, when the sink says
     * @param saveMode the save modes, e.g. {@code CREATE_IF_NOT_EXISTS / APPEND}, when the sink has them
     * @param statements what the sink runs before the first write
     */
    public record MappedTable(
            String sink,
            String input,
            @Nullable String target,
            @Nullable Boolean exists,
            @Nullable String saveMode,
            List<MappedColumn> columns,
            List<String> statements,
            List<String> warnings) {}

    /**
     * A column of a table a sink receives.
     *
     * @param source where it comes from, {@code node.table.column}; {@code null} when a transform
     *     produces it
     * @param sourceNativeType the source's native type of it, when the source records it
     * @param sourceType its logical type at the source
     * @param conversions how its type changed on the way, e.g. {@code [cast] STRING -> INT64}
     * @param type its logical type at the sink
     * @param target the target column, the target type and the rule, when the sink says
     */
    public record MappedColumn(
            String column,
            @Nullable String source,
            @Nullable String sourceNativeType,
            @Nullable String sourceType,
            List<String> conversions,
            String type,
            @Nullable String target,
            @Nullable String targetType,
            @Nullable String rule) {}

    /** The tables of every sink, in the order of the plan; only those named {@code table} when given. */
    public static List<MappedTable> of(JobPlan plan, @Nullable String table) {
        List<MappedTable> tables = new ArrayList<>();
        for (PlannedNode sink : plan.nodes(NodeKind.SINK)) {
            List<CatalogTable> inputs = sink.inputTables();
            for (int i = 0; i < inputs.size(); i++) {
                CatalogTable input = inputs.get(i);
                SupportsSaveMode.Plan saving = sink.saveModes().size() == inputs.size()
                        ? sink.saveModes().get(i)
                        : null;
                String name = input.id().toQualifiedName();
                String target = saving == null ? null : saving.table().toQualifiedName();
                if (table != null && !table.equals(name) && !table.equals(target)) {
                    continue;
                }
                List<MappedColumn> columns = new ArrayList<>();
                for (org.devlive.pipeforge.api.table.Column column : input.columns()) {
                    columns.add(column(plan, sink, input, column, saving));
                }
                tables.add(new MappedTable(
                        sink.id(),
                        name,
                        target,
                        saving == null ? null : saving.exists(),
                        saving == null
                                ? null
                                : sink.config().get(SaveModeOptions.SAVE_MODE).name() + " / "
                                        + sink.config()
                                                .get(SaveModeOptions.DATA_SAVE_MODE)
                                                .name(),
                        columns,
                        saving == null
                                ? List.of()
                                : saving.statements().stream()
                                        .map(SupportsSaveMode.Statement::text)
                                        .toList(),
                        saving == null ? List.of() : saving.warnings()));
            }
        }
        return tables;
    }

    private static MappedColumn column(
            JobPlan plan,
            PlannedNode sink,
            CatalogTable input,
            org.devlive.pipeforge.api.table.Column column,
            SupportsSaveMode.@Nullable Plan saving) {
        List<String> conversions = new ArrayList<>();
        String source = null;
        String sourceNative = null;
        String sourceType = null;
        PlannedNode node = sink;
        CatalogTable table = input;
        org.devlive.pipeforge.api.table.Column current = column;
        while (true) {
            // a transform's output column names the input column it was renamed from
            String name = node.kind() == NodeKind.TRANSFORM
                    ? ColumnOrigins.from(current).orElse(current.name())
                    : current.name();
            Optional<Found> upstream = upstream(plan, node, table, name);
            if (upstream.isEmpty()) {
                break;
            }
            Found found = upstream.get();
            if (!found.column().type().equals(current.type())) {
                conversions.add(0, "[" + node.id() + "] " + found.column().type() + " -> " + current.type());
            }
            if (node.kind() == NodeKind.TRANSFORM) {
                String by = ColumnOrigins.by(current).orElse(null);
                if (by != null) {
                    conversions.add(0, "[" + node.id() + "] by " + by);
                }
            }
            if (found.node().kind() == NodeKind.SOURCE) {
                source = found.node().id() + "." + found.table().id().toQualifiedName() + "."
                        + found.column().name();
                sourceNative = found.column().options().get(NativeTypes.NATIVE_TYPE);
                sourceType = found.column().type().toString();
                break;
            }
            String inputName =
                    ColumnOrigins.from(found.column()).orElse(found.column().name());
            Optional<org.devlive.pipeforge.api.table.Column> before = found.node().inputTables().stream()
                    .flatMap(t -> t.column(inputName).stream())
                    .findFirst();
            if (before.isEmpty()) {
                conversions.add(
                        0,
                        "[" + found.node().id() + "] produces " + found.column().name()
                                + ColumnOrigins.by(found.column())
                                        .map(by -> " by " + by)
                                        .orElse(""));
                break;
            }
            node = found.node();
            table = found.table();
            current = found.column();
        }
        SupportsSaveMode.ColumnMapping mapping = saving == null
                ? null
                : saving.columns().stream()
                        .filter(c -> c.column().equals(column.name()))
                        .findFirst()
                        .orElse(null);
        return new MappedColumn(
                column.name(),
                source,
                sourceNative,
                sourceType,
                conversions,
                column.type().toString(),
                mapping == null ? null : mapping.target(),
                mapping == null ? null : mapping.nativeType(),
                mapping == null ? null : mapping.rule());
    }

    private record Found(PlannedNode node, CatalogTable table, org.devlive.pipeforge.api.table.Column column) {}

    /** The upstream table of {@code node} with the column, the table of the same name first. */
    private static Optional<Found> upstream(JobPlan plan, PlannedNode node, CatalogTable table, String column) {
        Found other = null;
        for (String id : node.inputs()) {
            PlannedNode input = plan.node(id).orElseThrow();
            for (CatalogTable produced : input.outputTables()) {
                Optional<org.devlive.pipeforge.api.table.Column> found = produced.column(column);
                if (found.isEmpty()) {
                    continue;
                }
                if (produced.id().equals(table.id())) {
                    return Optional.of(new Found(input, produced, found.get()));
                }
                if (other == null) {
                    other = new Found(input, produced, found.get());
                }
            }
        }
        return Optional.ofNullable(other);
    }

    /** The mappings as {@code schema mapping} prints them. */
    public static String text(List<MappedTable> tables) {
        StringBuilder out = new StringBuilder();
        for (MappedTable table : tables) {
            out.append('[').append(table.sink()).append("] <- ").append(table.input());
            if (table.target() != null) {
                out.append("  -> ")
                        .append(table.target())
                        .append(Boolean.TRUE.equals(table.exists()) ? "  exists" : "  does not exist")
                        .append("  ")
                        .append(table.saveMode());
            } else {
                out.append("  (the sink does not say how it writes the columns)");
            }
            out.append('\n');
            PlanExplainer.Table rows = new PlanExplainer.Table();
            rows.row("  COLUMN", "SOURCE", "SOURCE TYPE", "LOGICAL", "CONVERSIONS", "TARGET", "TARGET TYPE", "RULE");
            for (MappedColumn column : table.columns()) {
                rows.row(
                        "  " + column.column(),
                        dash(column.source()),
                        column.sourceNativeType() == null
                                ? dash(column.sourceType())
                                : column.sourceNativeType() + " (" + column.sourceType() + ")",
                        column.type(),
                        column.conversions().isEmpty() ? "-" : String.join("; ", column.conversions()),
                        dash(column.target()),
                        dash(column.targetType()),
                        dash(column.rule()));
            }
            rows.appendTo(out);
            table.warnings().forEach(w -> out.append("  ! ").append(w).append('\n'));
            out.append('\n');
        }
        if (tables.isEmpty()) {
            out.append("No table matches.\n");
        }
        return out.toString();
    }

    /** The statements as {@code schema ddl} prints them: a comment per table, then its statements. */
    public static String ddl(List<MappedTable> tables) {
        StringBuilder out = new StringBuilder();
        for (MappedTable table : tables) {
            out.append("-- [").append(table.sink()).append("] ");
            if (table.target() == null) {
                out.append(table.input()).append(": the sink does not prepare tables\n\n");
                continue;
            }
            out.append(table.target())
                    .append(Boolean.TRUE.equals(table.exists()) ? " exists" : " does not exist")
                    .append(", ")
                    .append(table.saveMode().toLowerCase(Locale.ROOT).replace(" / ", ", "))
                    .append('\n');
            if (table.statements().isEmpty()) {
                out.append("-- nothing to run\n");
            }
            table.statements().forEach(s -> out.append(s).append(";\n"));
            out.append('\n');
        }
        if (tables.isEmpty()) {
            out.append("-- no table matches\n");
        }
        return out.toString();
    }

    private static String dash(@Nullable String value) {
        return value == null ? "-" : value;
    }
}
