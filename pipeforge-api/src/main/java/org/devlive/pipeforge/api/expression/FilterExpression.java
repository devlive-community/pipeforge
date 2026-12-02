/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.expression;

import java.util.List;
import java.util.Objects;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.type.DataType;
import org.jspecify.annotations.Nullable;

/**
 * A typed condition, or a part of one, offered to a source that supports filter push-down: the
 * expression language after type checking, with the implicit conversions it inserted. Only
 * deterministic expressions over the columns of a table are offered.
 */
@Evolving
public sealed interface FilterExpression {

    /** The logical type of the value. */
    DataType type();

    /** A column of the table, by its name in the table. */
    record Column(String name, DataType type) implements FilterExpression {
        public Column {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(type, "type");
        }
    }

    /** A constant, in the Java representation of its type as in rows; {@code null} for NULL. */
    record Literal(@Nullable Object value, DataType type) implements FilterExpression {
        public Literal {
            Objects.requireNonNull(type, "type");
        }
    }

    /**
     * An operator or function applied to its arguments. {@code function} is an operator ({@code =},
     * {@code <>}, {@code <}, {@code <=}, {@code >}, {@code >=}, {@code AND}, {@code OR}, {@code
     * NOT}, {@code IS NULL}, {@code IS NOT NULL}, {@code IN} with the value first, {@code LIKE} with
     * an optional escape, {@code +}, {@code -}, {@code *}, {@code /}, {@code %}, {@code NEGATE},
     * {@code ||}), {@code CAST} to {@link #type()}, {@code CASE} with conditions and results
     * alternating and the default last, or the upper-case name of a built-in function such as
     * {@code UPPER} or {@code COALESCE}.
     */
    record Call(String function, List<FilterExpression> args, DataType type) implements FilterExpression {
        public Call {
            Objects.requireNonNull(function, "function");
            Objects.requireNonNull(type, "type");
            args = List.copyOf(args);
        }
    }

    /** The columns the expression reads, in order of first use. */
    default List<String> columns() {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        collect(this, out);
        return List.copyOf(out);
    }

    private static void collect(FilterExpression expression, java.util.Set<String> out) {
        switch (expression) {
            case Column column -> out.add(column.name());
            case Literal literal -> {
                // reads nothing
            }
            case Call call -> call.args().forEach(arg -> collect(arg, out));
        }
    }
}
