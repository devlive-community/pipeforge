/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.transform.filter;

import org.devlive.pipeforge.api.factory.FactoryContext;
import org.devlive.pipeforge.api.factory.TransformFactory;
import org.devlive.pipeforge.api.option.OptionRule;

/** T02 {@code filter}: keeps the rows for which a condition holds. */
public final class FilterFactory implements TransformFactory {

    @Override
    public String identifier() {
        return "filter";
    }

    @Override
    public OptionRule optionRule() {
        return OptionRule.builder()
                .optional(
                        FilterOptions.CONDITION, FilterOptions.PER_TABLE, FilterOptions.OTHERS, FilterOptions.ON_ERROR)
                .build();
    }

    @Override
    public FilterTransform createTransform(FactoryContext context) {
        return new FilterTransform(FilterConfig.read(context.options(), context.nodeName()), context.expressions());
    }
}
