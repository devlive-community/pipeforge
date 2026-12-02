/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.expressions.pushdown;

import java.util.ArrayList;
import java.util.List;
import org.devlive.pipeforge.api.expression.FilterExpression;
import org.devlive.pipeforge.expressions.Expression;
import org.devlive.pipeforge.expressions.InputSchema;
import org.devlive.pipeforge.expressions.ast.Kind;
import org.devlive.pipeforge.expressions.ast.Node;
import org.devlive.pipeforge.expressions.function.FunctionCall;
import org.jspecify.annotations.Nullable;

/**
 * The parts of a condition that a source may apply (filter push-down, design 30 section 7): the operands of its top-level {@code AND}, each as a {@link FilterExpression}. A part that
 * is not deterministic or reads anything but the columns of the row (metadata columns, fields of
 * rows, elements of arrays and maps) is left out.
 */
public final class FilterTrees {

    private FilterTrees() {}

    /** The parts of {@code condition}, analyzed over {@code schema}, that a source may apply. */
    public static List<FilterExpression> conjuncts(Expression condition, InputSchema schema) {
        List<Node> parts = new ArrayList<>();
        split(condition.root(), parts);
        List<FilterExpression> out = new ArrayList<>();
        for (Node part : parts) {
            FilterExpression tree = part.deterministic() ? tree(part, schema) : null;
            if (tree != null) {
                out.add(tree);
            }
        }
        return out;
    }

    /** Whether converting {@code from} to {@code to} keeps every value: numbers to wider numbers, text to longer text. */
    static boolean widening(org.devlive.pipeforge.api.type.DataType from, org.devlive.pipeforge.api.type.DataType to) {
        org.devlive.pipeforge.api.type.TypeRoot x = from.root();
        org.devlive.pipeforge.api.type.TypeRoot y = to.root();
        boolean numbers = x.isNumeric() && y.isNumeric();
        boolean text = x == org.devlive.pipeforge.api.type.TypeRoot.STRING && y == x;
        return (numbers || text) && org.devlive.pipeforge.expressions.analysis.TypeRules.implicitlyCastable(from, to);
    }

    private static void split(Node node, List<Node> parts) {
        if (node.kind() == Kind.AND) {
            node.args().forEach(arg -> split(arg, parts));
        } else {
            parts.add(node);
        }
    }

    /** The tree of {@code node}, or {@code null} when part of it cannot be offered. */
    static @Nullable FilterExpression tree(Node node, InputSchema schema) {
        String function =
                switch (node.kind()) {
                    case INPUT, LITERAL -> null;
                    case CAST -> Boolean.TRUE.equals(node.payload()) ? "" : "CAST";
                    case PLUS -> "+";
                    case MINUS -> "-";
                    case TIMES -> "*";
                    case DIVIDE -> "/";
                    case MOD -> "%";
                    case NEGATE -> "NEGATE";
                    case CONCAT -> "||";
                    case EQ -> "=";
                    case NE -> "<>";
                    case LT -> "<";
                    case LE -> "<=";
                    case GT -> ">";
                    case GE -> ">=";
                    case AND -> "AND";
                    case OR -> "OR";
                    case NOT -> "NOT";
                    case IS_NULL -> "IS NULL";
                    case IS_NOT_NULL -> "IS NOT NULL";
                    case IN -> "IN";
                    case LIKE -> "LIKE";
                    case CASE -> "CASE";
                    case COALESCE -> "COALESCE";
                    case FUNCTION -> node.payload() instanceof FunctionCall call
                            ? call.definition().name()
                            : "";
                    default -> "";
                };
        if (node.kind() == Kind.INPUT) {
            int index = (Integer) java.util.Objects.requireNonNull(node.payload());
            return new FilterExpression.Column(schema.columns().get(index).name(), node.type());
        }
        if (node.kind() == Kind.LITERAL) {
            return new FilterExpression.Literal(node.payload(), node.type());
        }
        if (node.kind() == Kind.CAST && widening(node.arg(0).type(), node.type())) {
            // a conversion that keeps every value, such as the analyzer inserts to compare INT32 with
            // DECIMAL: the database compares the values as they are
            return tree(node.arg(0), schema);
        }
        if (function == null || function.isEmpty()) {
            return null;
        }
        List<FilterExpression> args = new ArrayList<>();
        for (Node arg : node.args()) {
            FilterExpression tree = tree(arg, schema);
            if (tree == null) {
                return null;
            }
            args.add(tree);
        }
        return new FilterExpression.Call(function, args, node.type());
    }
}
