/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.type;

import java.util.Objects;
import org.devlive.pipeforge.api.annotation.Evolving;

/**
 * Whether the values of one logical type fit another (unified schema design, section 3): every
 * value fits, some values lose precision or length, or the types do not convert. Nullability is
 * ignored.
 *
 * @param kind the verdict
 * @param reason what is lost or why the types do not convert, in English; empty when it fits
 */
@Evolving
public record TypeFit(Kind kind, String reason) {

    /** The verdicts. */
    public enum Kind {
        /** Every value of the first type is a value of the second. */
        FITS,
        /** Some values lose digits, length or precision: {@code type.lossy} decides. */
        LOSSY,
        /** Lossy only in the fractional seconds: truncated with a warning, whatever {@code type.lossy} says. */
        LOSSY_PRECISION,
        /** The types do not convert. */
        INCOMPATIBLE
    }

    public TypeFit {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(reason, "reason");
    }

    /** Whether the values of {@code from} fit {@code to}. */
    public static TypeFit of(DataType from, DataType to) {
        if (from.equalsIgnoreNullability(to)) {
            return fits();
        }
        TypeRoot a = from.root();
        TypeRoot b = to.root();
        if (b == TypeRoot.STRING && a != TypeRoot.STRING) {
            boolean scalar = a != TypeRoot.ARRAY && a != TypeRoot.MAP && a != TypeRoot.ROW && a != TypeRoot.BYTES;
            if (!scalar) {
                return incompatible(from, to);
            }
            return to.length() == null ? fits() : lossy("the text of a value may be longer than " + to.length());
        }
        if (a == b) {
            return sameRoot(from, to);
        }
        if (a.isIntegral() && b.isIntegral()) {
            return digits(a) <= digits(b) ? fits() : lossy("values beyond the range of " + to + " do not fit");
        }
        if (a.isIntegral() && b == TypeRoot.DECIMAL) {
            return digits(a) <= to.precision() - to.scale()
                    ? fits()
                    : lossy("values with more than " + (to.precision() - to.scale()) + " integer digits do not fit");
        }
        if (a.isIntegral() && (b == TypeRoot.FLOAT32 || b == TypeRoot.FLOAT64)) {
            int exact = b == TypeRoot.FLOAT32 ? 7 : 15;
            return digits(a) <= exact ? fits() : lossy("integers above " + exact + " digits lose precision in " + b);
        }
        if (a == TypeRoot.FLOAT32 && b == TypeRoot.FLOAT64) {
            return fits();
        }
        if (a.isNumeric() && b.isNumeric()) {
            return lossy("values are rounded or out of range in " + to);
        }
        if (a == TypeRoot.DATE && (b == TypeRoot.TIMESTAMP || b == TypeRoot.TIMESTAMP_LTZ)) {
            return fits();
        }
        if ((a == TypeRoot.TIMESTAMP || a == TypeRoot.TIMESTAMP_LTZ)
                && (b == TypeRoot.TIMESTAMP || b == TypeRoot.TIMESTAMP_LTZ)) {
            // converted in the time zone of the job
            return precision(from, to);
        }
        if ((a == TypeRoot.TIMESTAMP || a == TypeRoot.TIMESTAMP_LTZ) && b == TypeRoot.DATE) {
            return lossy("the time of day is dropped");
        }
        if (a == TypeRoot.JSON && b == TypeRoot.STRING) {
            return fits();
        }
        return incompatible(from, to);
    }

    private static TypeFit sameRoot(DataType from, DataType to) {
        return switch (from.root()) {
            case STRING, BYTES -> to.length() == null || (from.length() != null && from.length() <= to.length())
                    ? fits()
                    : lossy("values longer than " + to.length() + " are truncated");
            case DECIMAL -> {
                int integers = from.precision() - from.scale();
                if (integers > to.precision() - to.scale()) {
                    yield lossy(
                            "values with more than " + (to.precision() - to.scale()) + " integer digits do not fit");
                }
                yield from.scale() <= to.scale() ? fits() : lossy("values are rounded to " + to.scale() + " decimals");
            }
            case TIME, TIMESTAMP, TIMESTAMP_LTZ -> precision(from, to);
                // ARRAY, MAP and ROW fit when their parts fit; the first part that does not decides
            case ARRAY -> of(from.elementType(), to.elementType());
            case MAP -> worse(of(from.keyType(), to.keyType()), of(from.valueType(), to.valueType()));
            case ROW -> row(from, to);
            default -> fits();
        };
    }

    private static TypeFit row(DataType from, DataType to) {
        if (from.fields().size() != to.fields().size()) {
            return incompatible(from, to);
        }
        TypeFit result = fits();
        for (int i = 0; i < from.fields().size(); i++) {
            result = worse(
                    result, of(from.fields().get(i).type(), to.fields().get(i).type()));
        }
        return result;
    }

    private static TypeFit worse(TypeFit first, TypeFit second) {
        return second.kind.ordinal() > first.kind.ordinal() ? second : first;
    }

    private static TypeFit precision(DataType from, DataType to) {
        return from.precision() <= to.precision()
                ? fits()
                : new TypeFit(
                        Kind.LOSSY_PRECISION, "fractional seconds beyond " + to.precision() + " digits are truncated");
    }

    /** The decimal digits of the largest value of an integer type. */
    private static int digits(TypeRoot root) {
        return switch (root) {
            case INT8 -> 3;
            case INT16 -> 5;
            case INT32 -> 10;
            default -> 19;
        };
    }

    private static TypeFit fits() {
        return new TypeFit(Kind.FITS, "");
    }

    private static TypeFit lossy(String reason) {
        return new TypeFit(Kind.LOSSY, reason);
    }

    private static TypeFit incompatible(DataType from, DataType to) {
        return new TypeFit(Kind.INCOMPATIBLE, from.root() + " does not convert to " + to.root());
    }
}
