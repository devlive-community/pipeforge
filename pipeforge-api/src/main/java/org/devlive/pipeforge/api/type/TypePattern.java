/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.type;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/**
 * A set of logical types, as type hints write it (unified schema design, section 10):
 *
 * <ul>
 *   <li>{@code STRING}: any string; a type without parameters matches every type of its root;
 *   <li>{@code STRING(<=255)}: a length of at most 255; {@code <}, {@code >=}, {@code >} and a
 *       plain number work the same; an unbounded string matches only {@code *};
 *   <li>{@code DECIMAL(38,*)}: precision 38 with any scale; {@code DECIMAL(<=18)} any scale too;
 *   <li>{@code TIMESTAMP_LTZ(*)}: any precision.
 * </ul>
 *
 * <p>Nullability is ignored. {@code ARRAY}, {@code MAP} and {@code ROW} match by their root only.
 */
@Evolving
public final class TypePattern {

    private static final Pattern FORM = Pattern.compile("\\s*([A-Za-z_0-9]+)\\s*(?:\\((.*)\\))?\\s*");
    private static final Pattern BOUND = Pattern.compile("\\s*(\\*|<=|>=|<|>|=)?\\s*(\\d+)?\\s*");

    /** A condition on one parameter. */
    private record Bound(String op, long value) {

        boolean matches(@Nullable Integer actual) {
            if (op.equals("*")) {
                return true;
            }
            // an unbounded length is larger than any number
            long value = actual == null ? Long.MAX_VALUE : actual;
            return switch (op) {
                case "<=" -> value <= this.value;
                case "<" -> value < this.value;
                case ">=" -> value >= this.value;
                case ">" -> value > this.value;
                default -> value == this.value;
            };
        }

        @Override
        public String toString() {
            return op.equals("*") ? "*" : (op.equals("=") ? "" : op) + value;
        }
    }

    private final String text;
    private final TypeRoot root;
    private final List<Bound> bounds;

    private TypePattern(String text, TypeRoot root, List<Bound> bounds) {
        this.text = text;
        this.root = root;
        this.bounds = List.copyOf(bounds);
    }

    /**
     * Reads a pattern.
     *
     * @throws PipeForgeException {@code PF-TYPE-0003} for text that is not a pattern
     */
    public static TypePattern parse(String text) {
        Matcher form = FORM.matcher(text);
        if (!form.matches()) {
            throw invalid(text, "write a logical type, optionally with conditions in parentheses");
        }
        TypeRoot root;
        try {
            root = TypeRoot.valueOf(form.group(1).toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw invalid(text, "'" + form.group(1) + "' is not a logical type");
        }
        List<Bound> bounds = new ArrayList<>();
        if (form.group(2) != null) {
            for (String part : form.group(2).split(",", -1)) {
                Matcher bound = BOUND.matcher(part);
                if (!bound.matches() || (bound.group(1) == null && bound.group(2) == null)) {
                    throw invalid(
                            text,
                            "'" + part.strip() + "' is not a condition: write *, a number, or <=, <, >=, >"
                                    + " with a number");
                }
                String op = bound.group(1) == null ? "=" : bound.group(1);
                if (op.equals("*") != (bound.group(2) == null)) {
                    throw invalid(
                            text,
                            "'" + part.strip() + "' is not a condition: * stands alone, an operator needs"
                                    + " a number");
                }
                bounds.add(new Bound(op, bound.group(2) == null ? 0 : Long.parseLong(bound.group(2))));
            }
        }
        int allowed = parameters(root);
        if (bounds.size() > allowed) {
            throw invalid(
                    text,
                    allowed == 0
                            ? root + " takes no conditions"
                            : root + " takes at most " + allowed + (allowed == 1 ? " condition" : " conditions"));
        }
        return new TypePattern(text.strip(), root, bounds);
    }

    /** How many parameters a root has: length, precision and scale, or precision. */
    private static int parameters(TypeRoot root) {
        return switch (root) {
            case STRING, BYTES, TIME, TIMESTAMP, TIMESTAMP_LTZ -> 1;
            case DECIMAL -> 2;
            default -> 0;
        };
    }

    private static PipeForgeException invalid(String text, String reason) {
        return PipeForgeException.of(ErrorCode.TYPE_HINT_INVALID)
                .param("hint", text)
                .param("reason", reason)
                .build();
    }

    public TypeRoot root() {
        return root;
    }

    /** Whether {@code type} is one of the types of this pattern; nullability does not matter. */
    public boolean matches(DataType type) {
        if (type.root() != root) {
            return false;
        }
        return switch (root) {
            case STRING, BYTES -> bounds.isEmpty() || bounds.get(0).matches(type.length());
            case TIME, TIMESTAMP, TIMESTAMP_LTZ -> bounds.isEmpty()
                    || bounds.get(0).matches(type.precision());
            case DECIMAL -> (bounds.isEmpty() || bounds.get(0).matches(type.precision()))
                    && (bounds.size() < 2 || bounds.get(1).matches(type.scale()));
            default -> true;
        };
    }

    /** The pattern as written. */
    @Override
    public String toString() {
        return text;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof TypePattern pattern && pattern.root == root && pattern.bounds.equals(bounds);
    }

    @Override
    public int hashCode() {
        return root.hashCode() * 31 + bounds.hashCode();
    }
}
