/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.capability;

import java.util.List;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.expression.FilterExpression;
import org.devlive.pipeforge.api.row.TableId;

/**
 * Source capability: reads only the rows of a table for which conditions hold, such as by adding
 * them to the WHERE clause of a query. The planner offers the parts of a condition that a filter
 * right after the source applies to a table (the operands of its top-level {@code AND}); the
 * filter still tests every row, so a source may also read rows for which a part does not hold, for
 * example where its database compares text without regard to case.
 *
 * <p>The engine calls {@link #applyFilters} on every instance of the source, while planning and
 * before it reads, with the same parts; it must accept the same ones each time.
 */
@Evolving
public interface SupportsFilterPushDown {
    /**
     * Offers parts of the condition of {@code table}.
     *
     * @return the parts the source cannot apply, which it ignores
     */
    List<FilterExpression> applyFilters(TableId table, List<FilterExpression> conditions);
}
