/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.mysql;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.connector.jdbc.JdbcSaveModeSink;
import org.devlive.pipeforge.connector.jdbc.JdbcSinkConfig;
import org.devlive.pipeforge.connector.jdbc.JdbcTableDefinition;

/**
 * The MySQL sink: the JDBC sink with save modes, which warns while planning about a key column of a
 * type MySQL cannot index as a whole, such as an unbounded string created as {@code LONGTEXT}.
 */
final class MySqlSink extends JdbcSaveModeSink implements org.devlive.pipeforge.api.capability.SupportsMultiTable {

    private static final long serialVersionUID = 1L;

    /** Types MySQL indexes only by a prefix, so a primary key on them fails (error 1170). */
    static final Set<String> UNINDEXED =
            Set.of("TINYTEXT", "TEXT", "MEDIUMTEXT", "LONGTEXT", "TINYBLOB", "BLOB", "MEDIUMBLOB", "LONGBLOB", "JSON");

    MySqlSink(JdbcSinkConfig config, List<CatalogTable> inputs) {
        super(config, MySqlSinkFactory.DIALECT, inputs);
    }

    @Override
    protected JdbcTableDefinition definition(CatalogTable input, List<String> warnings) {
        JdbcTableDefinition definition = super.definition(input, warnings);
        for (JdbcTableDefinition.ColumnDefinition column : definition.columns()) {
            if (definition.primaryKey().contains(column.name())
                    && UNINDEXED.contains(column.type().toUpperCase(Locale.ROOT))) {
                warnings.add("key column '" + column.name() + "' would be created as " + column.type()
                        + ", which MySQL cannot use in a primary key; give it a length in the source or a type"
                        + " hint such as VARCHAR(255)");
            }
        }
        return definition;
    }
}
