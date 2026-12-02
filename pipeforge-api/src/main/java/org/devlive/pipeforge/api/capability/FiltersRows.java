/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.capability;

import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.row.TableId;
import org.jspecify.annotations.Nullable;

/**
 * Transform capability: drops the rows of a table for which a condition in the expression language
 * does not hold. When the transform reads a source and nothing else reads that source, the planner
 * offers the condition to a source that implements {@link SupportsFilterPushDown}; the transform
 * goes on testing every row.
 */
@Evolving
public interface FiltersRows {
    /** The condition rows of {@code table} must meet, or {@code null} when the transform tests none. */
    @Nullable
    String condition(TableId table);
}
