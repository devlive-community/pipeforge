/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.expressions.function.builtin;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.expressions.runtime.R;
import org.jspecify.annotations.Nullable;

/**
 * Array functions. They take arrays of any element type, so the analyzer types their calls ({@code
 * CARDINALITY}, {@code ARRAY_CONTAINS}, {@code ARRAY_CONCAT}) and calls these methods with
 * arguments already cast to a common type. {@code ARRAY[...]} builds an array and {@code
 * array[i]} (from 1) reads an element.
 */
public final class ArrayFunctions {

    private ArrayFunctions() {}

    /** The number of elements of an array or entries of a map. */
    public static Object cardinality(Object... args) {
        return switch (args[0]) {
            case List<?> list -> list.size();
            case Map<?, ?> map -> map.size();
            default -> throw new IllegalStateException(
                    "CARDINALITY of " + args[0].getClass().getName());
        };
    }

    /**
     * Whether an array holds a value: NULL for a NULL array or value, and when no element is equal
     * but one is NULL, as {@code value IN (...)}.
     */
    public static @Nullable Object arrayContains(Object... args) {
        if (args[0] == null || args[1] == null) {
            return null;
        }
        boolean unknown = false;
        for (Object element : (List<?>) args[0]) {
            if (element == null) {
                unknown = true;
            } else if (R.same(element, args[1])) {
                return Boolean.TRUE;
            }
        }
        return unknown ? null : Boolean.FALSE;
    }

    /** The elements of the arrays, one after the other. */
    public static Object arrayConcat(Object... args) {
        List<Object> all = new ArrayList<>();
        for (Object array : args) {
            all.addAll((List<?>) array);
        }
        return all;
    }
}
