/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.devlive.pipeforge.api.row.TableId;
import org.jspecify.annotations.Nullable;

/**
 * A table a sink creates, as the dialect writes {@code CREATE TABLE}: its columns with their native
 * types, the primary key, the comment, and the table options of {@code create-table-options}.
 *
 * @param table the table to create
 * @param primaryKey the columns of the primary key; empty without one
 * @param options what {@code create-table-options} gives, as the user wrote it
 */
public record JdbcTableDefinition(
        TableId table,
        List<ColumnDefinition> columns,
        List<String> primaryKey,
        @Nullable String comment,
        Map<String, String> options) {

    /**
     * A column of the table.
     *
     * @param type the native type as DDL writes it, e.g. {@code VARCHAR(255)}
     */
    public record ColumnDefinition(String name, String type, boolean nullable, @Nullable String comment) {
        public ColumnDefinition {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(type, "type");
        }
    }

    public JdbcTableDefinition {
        Objects.requireNonNull(table, "table");
        columns = List.copyOf(columns);
        primaryKey = List.copyOf(primaryKey);
        options = Map.copyOf(options);
    }
}
