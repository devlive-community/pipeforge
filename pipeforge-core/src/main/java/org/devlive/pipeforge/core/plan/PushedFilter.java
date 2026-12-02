/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.plan;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.devlive.pipeforge.api.capability.SupportsFilterPushDown;
import org.devlive.pipeforge.api.expression.FilterExpression;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.core.expression.EngineExpressions;

/**
 * The condition of a filter that a source applies to a table (filter push-down, design 30 section
 * 7).
 *
 * @param condition the condition of the filter for the table, as written
 * @param applied the parts of it the source accepted while planning; empty where the plan was
 *     decoded from a chain, since every instance offers the parts again
 */
public record PushedFilter(String condition, List<FilterExpression> applied) {

    public PushedFilter {
        Objects.requireNonNull(condition, "condition");
        applied = List.copyOf(applied);
    }

    /**
     * Offers the parts of the conditions of {@code node} to {@code source}, as every instance of a
     * source does before it reads; the source accepts the parts it accepted while planning.
     */
    public static void offer(Object source, PlannedNode node, ZoneId timeZone) {
        if (node.pushedFilters().isEmpty() || !(source instanceof SupportsFilterPushDown pushing)) {
            return;
        }
        EngineExpressions expressions = EngineExpressions.planning(timeZone);
        for (Map.Entry<TableId, PushedFilter> entry : node.pushedFilters().entrySet()) {
            CatalogTable table = node.outputTables().stream()
                    .filter(t -> t.id().equals(entry.getKey()))
                    .findFirst()
                    .orElse(null);
            if (table == null) {
                continue;
            }
            pushing.applyFilters(
                    table.id(), expressions.conjuncts(entry.getValue().condition(), table.columns()));
        }
    }

    /** The parts of {@code offered} that are not in {@code remaining}. */
    static List<FilterExpression> applied(List<FilterExpression> offered, List<FilterExpression> remaining) {
        List<FilterExpression> applied = new ArrayList<>(offered);
        remaining.forEach(applied::remove);
        return applied;
    }

    /** An expression as text in the syntax of the expression language, for explain. */
    public static String text(FilterExpression expression) {
        return switch (expression) {
            case FilterExpression.Column column -> "`" + column.name() + "`";
            case FilterExpression.Literal literal -> literal(literal);
            case FilterExpression.Call call -> call(call);
        };
    }

    private static String literal(FilterExpression.Literal literal) {
        Object value = literal.value();
        if (value == null) {
            return "NULL";
        }
        if (value instanceof String text) {
            return "'" + text.replace("'", "''") + "'";
        }
        if (value instanceof Boolean b) {
            return b ? "TRUE" : "FALSE";
        }
        if (value instanceof Number) {
            return value.toString();
        }
        return literal.type().nullable().toString().replaceAll("\\(.*", "") + " '" + value + "'";
    }

    private static String call(FilterExpression.Call call) {
        List<String> args = call.args().stream().map(PushedFilter::text).toList();
        return switch (call.function()) {
            case "AND", "OR", "=", "<>", "<", "<=", ">", ">=", "+", "-", "*", "/", "%", "||" -> "("
                    + String.join(" " + call.function() + " ", args) + ")";
            case "NOT" -> "NOT " + args.get(0);
            case "NEGATE" -> "-" + args.get(0);
            case "IS NULL", "IS NOT NULL" -> args.get(0) + " " + call.function();
            case "IN" -> args.get(0) + " IN (" + String.join(", ", args.subList(1, args.size())) + ")";
            case "LIKE" -> args.get(0) + " LIKE " + args.get(1) + (args.size() > 2 ? " ESCAPE " + args.get(2) : "");
            case "CAST" -> "CAST(" + args.get(0) + " AS " + call.type().nullable() + ")";
            case "CASE" -> {
                StringBuilder text = new StringBuilder("CASE");
                for (int i = 0; i + 1 < args.size(); i += 2) {
                    text.append(" WHEN ").append(args.get(i)).append(" THEN ").append(args.get(i + 1));
                }
                yield text.append(" ELSE ")
                        .append(args.get(args.size() - 1))
                        .append(" END")
                        .toString();
            }
            default -> call.function() + "(" + args.stream().collect(Collectors.joining(", ")) + ")";
        };
    }
}
