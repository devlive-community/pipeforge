/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.table;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.jspecify.annotations.Nullable;

/**
 * The column options with which a transform says where an output column came from (unified schema
 * design, section 11): the input column it took the value from, and what made the column. Explain
 * and {@code schema mapping} follow a renamed column back by {@link #MAPPED_FROM} and show {@link
 * #MAPPED_BY} as the rule each column matched. A transform that sets neither is followed by name.
 */
@Evolving
public final class ColumnOrigins {

    /** The input column of the same table the value comes from, when the transform renamed it. */
    public static final String MAPPED_FROM = "mapped-from";

    /** What made the column, as people read it, e.g. {@code rules[2]: match-type TINYINT(1)}. */
    public static final String MAPPED_BY = "mapped-by";

    private ColumnOrigins() {}

    /** {@code column} with where it came from; a null part is left out. */
    public static Column withOrigin(Column column, @Nullable String from, @Nullable String by) {
        Map<String, String> options = new HashMap<>(column.options());
        options.remove(MAPPED_FROM);
        options.remove(MAPPED_BY);
        if (from != null) {
            options.put(MAPPED_FROM, from);
        }
        if (by != null) {
            options.put(MAPPED_BY, by);
        }
        return new Column(column.name(), column.type(), column.comment(), column.defaultValue(), options);
    }

    /** The input column {@code column} was taken from, if the transform said. */
    public static Optional<String> from(Column column) {
        return Optional.ofNullable(column.options().get(MAPPED_FROM));
    }

    /** What made {@code column}, if the transform said. */
    public static Optional<String> by(Column column) {
        return Optional.ofNullable(column.options().get(MAPPED_BY));
    }
}
