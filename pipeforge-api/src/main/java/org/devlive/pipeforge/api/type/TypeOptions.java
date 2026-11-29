/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.type;

import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.option.Option;
import org.devlive.pipeforge.api.option.Options;

/**
 * The type options of sinks and sources that map types (unified schema design, sections 3 and
 * 10). A connector declares those it honors in its option rule, usually {@link #SINK} or
 * {@link #SOURCE}.
 */
@Evolving
public final class TypeOptions {

    public static final Option<LossyPolicy> LOSSY = Options.key("type.lossy")
            .enumType(LossyPolicy.class)
            .defaultValue(LossyPolicy.FAIL)
            .withDescription("What to do with a column that does not fit the type it is written to: fail, warn"
                    + " (round or truncate the values) or allow (write it as a string)");

    public static final Option<ZeroDatePolicy> ZERO_DATE = Options.key("type.zero-date")
            .enumType(ZeroDatePolicy.class)
            .defaultValue(ZeroDatePolicy.NULL)
            .withDescription(
                    "What to read the zero date 0000-00-00 as: null, fail (a bad row) or epoch" + " (1970-01-01)");

    public static final Option<StringLengthUnit> STRING_LENGTH_UNIT = Options.key("type.string-length-unit")
            .enumType(StringLengthUnit.class)
            .defaultValue(StringLengthUnit.CHAR)
            .withDescription("How the target counts string lengths: char, or byte to make room for the widest"
                    + " character of its character set");

    public static final Option<Map<String, String>> HINT_COLUMNS = Options.key("type-hints.columns")
            .mapType()
            .noDefault()
            .withDescription("Native types of single columns, by database.table.column; * matches a part");

    public static final Option<List<Map<String, String>>> HINT_RULES = Options.key("type-hints.rules")
            .objectListType()
            .noDefault()
            .withDescription("Native types of logical types, the first matching rule wins: {logical:"
                    + " STRING(<=255), native: VARCHAR(255)}");

    /** The options of a sink that maps types. */
    public static final List<Option<?>> SINK = List.of(LOSSY, STRING_LENGTH_UNIT, HINT_COLUMNS, HINT_RULES);

    /** The options of a source that maps types. */
    public static final List<Option<?>> SOURCE = List.of(ZERO_DATE);

    private TypeOptions() {}
}
