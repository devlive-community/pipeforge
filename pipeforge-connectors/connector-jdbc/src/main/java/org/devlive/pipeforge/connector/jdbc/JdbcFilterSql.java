/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.devlive.pipeforge.api.expression.FilterExpression;
import org.devlive.pipeforge.api.type.TypeRoot;
import org.jspecify.annotations.Nullable;

/**
 * Translates the parts of a filter condition into a WHERE clause of a dialect (filter push-down).
 *
 * <p>The filter after the source tests every row again, so a translation may let the database
 * return more rows than the condition, never fewer. Text is therefore only compared where more rows
 * do no harm: with {@code =}, {@code IN} and {@code LIKE} outside {@code NOT}, because databases
 * compare text by collation (MySQL without regard to case and trailing spaces) while the expression
 * language compares characters. Arithmetic, which a database may fail on where the language does not,
 * conversions, {@code TIMESTAMP_LTZ} values and functions the dialect does not map are not
 * translated.
 */
final class JdbcFilterSql {

    private static final Set<String> COMPARISONS = Set.of("=", "<>", "<", "<=", ">", ">=");
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSSSSS");

    private final JdbcDialect dialect;

    JdbcFilterSql(JdbcDialect dialect) {
        this.dialect = dialect;
    }

    /** The SQL of a part of a condition, or {@code null} when it cannot be translated. */
    @Nullable
    String translate(FilterExpression expression) {
        return sql(expression, true);
    }

    /**
     * @param positive whether more rows than the expression selects do no harm here: outside an odd
     *     number of NOT
     */
    private @Nullable String sql(FilterExpression expression, boolean positive) {
        return switch (expression) {
            case FilterExpression.Column column -> dialect.quote(column.name());
            case FilterExpression.Literal literal -> literal(literal);
            case FilterExpression.Call call -> call(call, positive);
        };
    }

    private @Nullable String call(FilterExpression.Call call, boolean positive) {
        String function = call.function();
        List<FilterExpression> args = call.args();
        boolean text = args.stream().anyMatch(a -> a.type().root() == TypeRoot.STRING);
        if (COMPARISONS.contains(function)) {
            if (text && !(positive && function.equals("="))) {
                return null;
            }
            return binary(args, " " + function + " ", positive);
        }
        return switch (function) {
            case "AND" -> join(args, " AND ", positive);
            case "OR" -> join(args, " OR ", positive);
            case "NOT" -> {
                String operand = sql(args.get(0), !positive);
                yield operand == null ? null : "(NOT " + operand + ")";
            }
            case "IS NULL", "IS NOT NULL" -> {
                String operand = sql(args.get(0), positive);
                yield operand == null ? null : "(" + operand + " " + function + ")";
            }
            case "IN" -> {
                if (text && !positive) {
                    yield null;
                }
                List<String> parts = parts(args, positive);
                yield parts == null
                        ? null
                        : "(" + parts.get(0) + " IN (" + String.join(", ", parts.subList(1, parts.size())) + "))";
            }
            case "LIKE" -> {
                if (!positive) {
                    yield null;
                }
                List<String> parts = parts(args, positive);
                yield parts == null
                        ? null
                        : "(" + parts.get(0) + " LIKE " + parts.get(1)
                                + (parts.size() > 2 ? " ESCAPE " + parts.get(2) : "") + ")";
            }
            default -> {
                List<String> parts = parts(args, positive);
                yield parts == null ? null : dialect.filterFunction(function, parts);
            }
        };
    }

    private @Nullable String binary(List<FilterExpression> args, String operator, boolean positive) {
        List<String> parts = parts(args, positive);
        return parts == null ? null : "(" + parts.get(0) + operator + parts.get(1) + ")";
    }

    private @Nullable String join(List<FilterExpression> args, String operator, boolean positive) {
        List<String> parts = parts(args, positive);
        return parts == null ? null : "(" + String.join(operator, parts) + ")";
    }

    private @Nullable List<String> parts(List<FilterExpression> args, boolean positive) {
        List<String> parts = new ArrayList<>(args.size());
        for (FilterExpression arg : args) {
            String sql = sql(arg, positive);
            if (sql == null) {
                return null;
            }
            parts.add(sql);
        }
        return parts;
    }

    private @Nullable String literal(FilterExpression.Literal literal) {
        Object value = literal.value();
        return switch (value) {
            case null -> "NULL";
            case Boolean b -> b ? "TRUE" : "FALSE";
            case Integer n -> n.toString();
            case Long n -> n.toString();
            case Short n -> n.toString();
            case Byte n -> n.toString();
            case BigDecimal n -> n.toPlainString();
            case Double n -> Double.isFinite(n) ? n.toString() : null;
            case Float n -> Float.isFinite(n) ? n.toString() : null;
            case String s -> dialect.stringLiteral(s);
            case LocalDate d -> "DATE '" + d + "'";
            case LocalTime t -> "TIME '" + t + "'";
            case LocalDateTime t -> "TIMESTAMP '" + TIMESTAMP.format(t) + "'";
            default -> null;
        };
    }
}
