/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.expressions.function.builtin;

import org.devlive.pipeforge.api.function.ScalarFunction;
import org.devlive.pipeforge.expressions.runtime.ExprError;

/**
 * Masking functions: they replace characters (Unicode code points) with a mask character, {@code
 * *} by default, keeping the length of the text.
 */
public final class MaskFunctions {

    private static final String STAR = "*";

    private MaskFunctions() {}

    private static int maskChar(String character) {
        if (character.codePointCount(0, character.length()) != 1) {
            throw new ExprError("the mask must be one character, got '" + character + "'");
        }
        return character.codePointAt(0);
    }

    /** Masks the code points of {@code value} from position {@code from} (0-based) before {@code to}. */
    private static String masked(String value, long from, long to, int mask) {
        int[] points = value.codePoints().toArray();
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < points.length; i++) {
            out.appendCodePoint(i >= from && i < to ? mask : points[i]);
        }
        return out.toString();
    }

    private static int length(String value) {
        return value.codePointCount(0, value.length());
    }

    private static void notNegative(String function, long... counts) {
        for (long count : counts) {
            if (count < 0) {
                throw new ExprError(function + " keeps or masks a count of characters, not " + count);
            }
        }
    }

    /** Masks every character. */
    @ScalarFunction(name = "MASK")
    public static String mask(String value) {
        return masked(value, 0, Long.MAX_VALUE, '*');
    }

    /** Masks every character but the first {@code keepLeft} and the last {@code keepRight}. */
    @ScalarFunction(name = "MASK")
    public static String mask(String value, int keepLeft, int keepRight) {
        return mask(value, keepLeft, keepRight, STAR);
    }

    @ScalarFunction(name = "MASK")
    public static String mask(String value, int keepLeft, int keepRight, String character) {
        notNegative("MASK", keepLeft, keepRight);
        return masked(value, keepLeft, (long) length(value) - keepRight, maskChar(character));
    }

    /** Masks the first {@code count} characters. */
    @ScalarFunction(name = "MASK_LEFT")
    public static String maskLeft(String value, int count) {
        return maskLeft(value, count, STAR);
    }

    @ScalarFunction(name = "MASK_LEFT")
    public static String maskLeft(String value, int count, String character) {
        notNegative("MASK_LEFT", count);
        return masked(value, 0, count, maskChar(character));
    }

    /** Masks the last {@code count} characters. */
    @ScalarFunction(name = "MASK_RIGHT")
    public static String maskRight(String value, int count) {
        return maskRight(value, count, STAR);
    }

    @ScalarFunction(name = "MASK_RIGHT")
    public static String maskRight(String value, int count, String character) {
        notNegative("MASK_RIGHT", count);
        return masked(value, (long) length(value) - count, Long.MAX_VALUE, maskChar(character));
    }

    /**
     * Keeps the first character of the local part and the domain; masks the rest of the local
     * part. A text without {@code @} is masked whole.
     */
    @ScalarFunction(name = "MASK_EMAIL")
    public static String maskEmail(String value) {
        int at = value.lastIndexOf('@');
        if (at <= 0) {
            return mask(value);
        }
        String local = value.substring(0, at);
        return masked(local, 1, Long.MAX_VALUE, '*') + value.substring(at);
    }

    /**
     * Keeps the first 3 and the last 4 digits of a phone number and masks the digits between;
     * other characters stay. A number of fewer than 8 digits keeps only its last 4 digits.
     */
    @ScalarFunction(name = "MASK_PHONE")
    public static String maskPhone(String value) {
        int[] points = value.codePoints().toArray();
        int digits = 0;
        for (int point : points) {
            if (Character.isDigit(point)) {
                digits++;
            }
        }
        int keepLeft = digits >= 8 ? 3 : 0;
        int keepRight = Math.min(4, digits);
        StringBuilder out = new StringBuilder(value.length());
        int seen = 0;
        for (int point : points) {
            if (!Character.isDigit(point)) {
                out.appendCodePoint(point);
                continue;
            }
            boolean kept = seen < keepLeft || seen >= digits - keepRight;
            out.appendCodePoint(kept ? point : '*');
            seen++;
        }
        return out.toString();
    }
}
