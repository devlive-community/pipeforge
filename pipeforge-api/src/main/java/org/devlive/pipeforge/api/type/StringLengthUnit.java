/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.type;

import org.devlive.pipeforge.api.annotation.Evolving;

/**
 * How the target counts the length of a string type ({@code type.string-length-unit}). Logical
 * lengths count characters; a target that counts bytes needs room for the widest character of its
 * character set.
 */
@Evolving
public enum StringLengthUnit {
    /** The target counts characters, like the logical type. */
    CHAR,
    /** The target counts bytes, like Oracle's {@code VARCHAR2(n BYTE)}. */
    BYTE;

    /** The native length of a string of {@code characters} characters. */
    public long nativeLength(int characters, int maxBytesPerCharacter) {
        if (maxBytesPerCharacter < 1) {
            throw new IllegalArgumentException("A character takes at least one byte, not " + maxBytesPerCharacter);
        }
        return this == CHAR ? characters : (long) characters * maxBytesPerCharacter;
    }
}
