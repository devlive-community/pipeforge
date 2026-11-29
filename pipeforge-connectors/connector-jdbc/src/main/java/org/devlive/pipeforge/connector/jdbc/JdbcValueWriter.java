/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.jspecify.annotations.Nullable;

/** Binds the value of one column, made once per column by {@link JdbcTypeConverter}. */
@FunctionalInterface
public interface JdbcValueWriter {

    /** Binds {@code value}, as the engine represents the column's logical type, to parameter {@code index}. */
    void write(PreparedStatement statement, int index, @Nullable Object value) throws SQLException;
}
