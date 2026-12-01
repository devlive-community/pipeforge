/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

/** What a JDBC source or sink does with bytes it cannot decode or characters the target cannot hold. */
public enum JdbcCharsetPolicy {
    /** The row is a bad row ({@code PF-DATA-0008}), handled by the job's dirty data policy. */
    FAIL,
    /** Replaced: by U+FFFD when reading, by {@code ?} when writing; counted in {@code charsetReplacements}. */
    REPLACE,
    /** Left out; counted in {@code charsetReplacements}. */
    SKIP
}
