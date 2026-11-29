/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.type;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/** What a source reads the zero date {@code 0000-00-00} of some databases as ({@code type.zero-date}). */
@Evolving
public enum ZeroDatePolicy {
    /** {@code NULL}. */
    NULL,
    /** A bad row, {@code PF-TYPE-0004}: the dirty data policy decides. */
    FAIL,
    /** 1970-01-01, at midnight for timestamps. */
    EPOCH;

    /**
     * The value of a zero date in a column of type {@code root}.
     *
     * @throws PipeForgeException {@code PF-TYPE-0004} under {@link #FAIL}
     */
    public @Nullable Object value(String column, TypeRoot root) {
        return switch (this) {
            case NULL -> null;
            case FAIL -> throw PipeForgeException.of(ErrorCode.ZERO_DATE)
                    .param("column", column)
                    .build();
            case EPOCH -> switch (root) {
                case DATE -> LocalDate.EPOCH;
                case TIMESTAMP -> LocalDateTime.of(1970, 1, 1, 0, 0);
                case TIMESTAMP_LTZ -> Instant.EPOCH;
                default -> throw new IllegalArgumentException("A zero date is no value of " + root);
            };
        };
    }
}
