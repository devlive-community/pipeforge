/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.type;

import org.devlive.pipeforge.api.annotation.Evolving;
import org.jspecify.annotations.Nullable;

/**
 * Converts the values of one column between their native and their logical representation. A
 * {@link TypeConverter} makes one per column when a reader or writer starts, so that each row
 * costs one call and no type checks.
 */
@Evolving
@FunctionalInterface
public interface ValueConverter {

    /** Converts one value; {@code null} stays {@code null} unless a converter says otherwise. */
    @Nullable
    Object convert(@Nullable Object value) throws Exception;

    /** Passes values through unchanged. */
    static ValueConverter identity() {
        return value -> value;
    }
}
