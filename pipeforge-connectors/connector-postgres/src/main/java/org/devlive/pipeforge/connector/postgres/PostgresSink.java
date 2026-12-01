/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.postgres;

import java.util.List;
import org.devlive.pipeforge.api.capability.SupportsMultiTable;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.connector.jdbc.JdbcSaveModeSink;
import org.devlive.pipeforge.connector.jdbc.JdbcSinkConfig;

/** The PostgreSQL sink: the JDBC sink with save modes, writing one table or many. */
final class PostgresSink extends JdbcSaveModeSink implements SupportsMultiTable {

    private static final long serialVersionUID = 1L;

    PostgresSink(JdbcSinkConfig config, List<CatalogTable> inputs) {
        super(config, PostgresSinkFactory.DIALECT, inputs);
    }
}
