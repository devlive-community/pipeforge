/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.type;

import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/**
 * What a sink does with a column that does not fit the type it is written to ({@code type.lossy},
 * unified schema design, section 3). Fractional seconds are truncated with a warning under every
 * policy.
 */
@Evolving
public enum LossyPolicy {
    /** Planning fails with {@code PF-TYPE-0002}, or {@code PF-TYPE-0001} when the types do not convert. */
    FAIL,
    /** Values are rounded or truncated; planning warns about the column. */
    WARN,
    /** The column is written as a string; planning warns about it. */
    ALLOW;

    /**
     * The type a column is written as, with the warning planning gives.
     *
     * @param type the logical type to write
     * @param warning what happens to the values, or {@code null} when they fit
     */
    public record Resolution(DataType type, @Nullable String warning) {}

    /**
     * Applies the policy to a column of type {@code from} written as {@code to}.
     *
     * @throws PipeForgeException {@code PF-TYPE-0002} or {@code PF-TYPE-0001} under {@link #FAIL}
     */
    public Resolution resolve(String column, DataType from, DataType to) {
        TypeFit fit = TypeFit.of(from, to);
        return switch (fit.kind()) {
            case FITS -> new Resolution(to, null);
            case LOSSY_PRECISION -> new Resolution(to, warning(column, from, to, fit.reason()));
            case LOSSY -> switch (this) {
                case FAIL -> throw PipeForgeException.of(ErrorCode.TYPE_LOSSY)
                        .param("column", column)
                        .param("from", from.toString())
                        .param("to", to.toString())
                        .param("reason", fit.reason())
                        .build();
                case WARN -> new Resolution(to, warning(column, from, to, fit.reason()));
                case ALLOW -> asString(column, from, to, fit.reason());
            };
            case INCOMPATIBLE -> {
                if (this == ALLOW) {
                    yield asString(column, from, to, fit.reason());
                }
                throw PipeForgeException.of(ErrorCode.TYPE_UNSUPPORTED)
                        .param("column", column)
                        .param("type", from.toString())
                        .param("target", to.toString())
                        .param("reason", fit.reason())
                        .build();
            }
        };
    }

    private static Resolution asString(String column, DataType from, DataType to, String reason) {
        DataType text = DataTypes.STRING().withNullability(from.isNullable());
        return new Resolution(
                text,
                "column '" + column + "' (" + from + ") is written as " + text + " instead of " + to + ": " + reason);
    }

    private static String warning(String column, DataType from, DataType to, String reason) {
        return "column '" + column + "' (" + from + ") written as " + to + ": " + reason;
    }
}
