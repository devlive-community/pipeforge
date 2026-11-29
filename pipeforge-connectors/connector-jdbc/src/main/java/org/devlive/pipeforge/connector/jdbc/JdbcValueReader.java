/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.sql.ResultSet;
import java.sql.SQLException;
import org.jspecify.annotations.Nullable;

/** Reads the value of one column of the current row, made once per column by {@link JdbcTypeConverter}. */
@FunctionalInterface
public interface JdbcValueReader {

    /** The value of column {@code index} (from 1), as the engine represents the column's logical type. */
    @Nullable
    Object read(ResultSet rs, int index) throws SQLException;
}
