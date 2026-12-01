/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.postgres;

import org.devlive.pipeforge.api.factory.FactoryContext;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.api.option.Option;
import org.devlive.pipeforge.api.option.OptionRule;
import org.devlive.pipeforge.connector.jdbc.JdbcOptions;
import org.devlive.pipeforge.connector.jdbc.JdbcSink;
import org.devlive.pipeforge.connector.jdbc.JdbcSinkConfig;

/**
 * Creates the PostgreSQL sink: {@code type: jdbc-postgres}. It inserts the rows of its input into a
 * table, or of many input tables into a table each, in batches, which the driver rewrites into
 * multi-row inserts, and prepares the tables with save modes: a missing one is created with the
 * types of the mapping table and the comments of the input.
 */
public final class PostgresSinkFactory implements SinkFactory {

    static final PostgresDialect DIALECT = new PostgresDialect();

    @Override
    public String identifier() {
        return "jdbc-postgres";
    }

    @Override
    public OptionRule optionRule() {
        return JdbcOptions.sinkRule(JdbcOptions.SAVE_MODES.toArray(Option<?>[]::new))
                .optional(org.devlive.pipeforge.api.sink.MultiTableOptions.ALL.toArray(Option<?>[]::new))
                .build();
    }

    @Override
    public JdbcSink createSink(FactoryContext context) {
        return new PostgresSink(
                JdbcSinkConfig.of(
                        context.options(),
                        DIALECT,
                        context.nodeName(),
                        context.job().timeZone()),
                context.inputTables());
    }
}
