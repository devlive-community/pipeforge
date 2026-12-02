/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.transform.filter;

import java.util.Map;
import org.devlive.pipeforge.api.expression.OnError;
import org.devlive.pipeforge.api.option.Option;
import org.devlive.pipeforge.api.option.Options;

/** The options of the filter. */
final class FilterOptions {

    /** What happens to the rows of a table that neither condition nor per-table covers. */
    enum Others {
        KEEP,
        DROP
    }

    private FilterOptions() {}

    static final Option<String> CONDITION = Options.key("condition")
            .stringType()
            .noDefault()
            .withGroup("conditions")
            .withDescription("A BOOLEAN expression over the columns of a row; rows for which it is TRUE pass, rows for"
                    + " which it is FALSE or NULL are dropped. It applies to every table that per-table does not"
                    + " name.");

    static final Option<Map<String, String>> PER_TABLE = Options.key("per-table")
            .mapType()
            .noDefault()
            .withGroup("conditions")
            .withDescription("Conditions for single tables, by qualified name, e.g. {\"shop.orders\": \"amount > 0\"};"
                    + " they replace condition for that table.");

    static final Option<Others> OTHERS = Options.key("others")
            .enumType(Others.class)
            .defaultValue(Others.KEEP)
            .withGroup("conditions")
            .withDescription("Rows of tables that per-table does not name, when there is no condition: keep them or"
                    + " drop them.");

    static final Option<OnError> ON_ERROR = Options.key("on-error")
            .enumType(OnError.class)
            .defaultValue(OnError.DIRTY)
            .withGroup("errors")
            .withDescription("When a condition fails on a row: dirty (a bad row), null (the condition is NULL and the"
                    + " row is dropped) or fail (the job fails).");
}
