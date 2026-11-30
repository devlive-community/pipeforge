/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import org.devlive.pipeforge.api.factory.FactoryContext;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.api.factory.SourceFactory;
import org.devlive.pipeforge.api.option.OptionRule;

/** A source and a sink over the base with a dialect, as a plugin wires them; {@code jdbc-test}. */
final class TestFactories {

    private TestFactories() {}

    static final class Source implements SourceFactory {
        private final JdbcDialect dialect;

        Source() {
            this(H2.DIALECT);
        }

        Source(JdbcDialect dialect) {
            this.dialect = dialect;
        }

        @Override
        public String identifier() {
            return "jdbc-test";
        }

        @Override
        public OptionRule optionRule() {
            return JdbcOptions.sourceRule().build();
        }

        @Override
        public JdbcSource createSource(FactoryContext context) {
            return new JdbcSource(JdbcSourceConfig.of(context.options(), dialect, context.nodeName()), dialect);
        }
    }

    /** The sink with save modes over the base with a dialect; {@code jdbc-test}. */
    static final class SavingSink implements SinkFactory {
        private final JdbcDialect dialect;

        SavingSink() {
            this(H2.DIALECT);
        }

        SavingSink(JdbcDialect dialect) {
            this.dialect = dialect;
        }

        @Override
        public String identifier() {
            return "jdbc-test";
        }

        @Override
        public OptionRule optionRule() {
            return JdbcOptions.sinkRule(
                            JdbcOptions.SAVE_MODES.toArray(org.devlive.pipeforge.api.option.Option<?>[]::new))
                    .build();
        }

        @Override
        public JdbcSaveModeSink createSink(FactoryContext context) {
            return new JdbcSaveModeSink(
                    JdbcSinkConfig.of(context.options(), dialect, context.nodeName()), dialect, context.inputTables());
        }
    }

    /** The sink with save modes that writes many tables, as a plugin opts in; {@code jdbc-test}. */
    static final class TablesSink implements SinkFactory {
        @Override
        public String identifier() {
            return "jdbc-test";
        }

        @Override
        public OptionRule optionRule() {
            return JdbcOptions.sinkRule(
                            JdbcOptions.SAVE_MODES.toArray(org.devlive.pipeforge.api.option.Option<?>[]::new))
                    .optional(org.devlive.pipeforge.api.sink.MultiTableOptions.ALL.toArray(
                            org.devlive.pipeforge.api.option.Option<?>[]::new))
                    .build();
        }

        @Override
        public JdbcSaveModeSink createSink(FactoryContext context) {
            return new Tables(
                    JdbcSinkConfig.of(context.options(), H2.DIALECT, context.nodeName()), context.inputTables());
        }
    }

    static final class Tables extends JdbcSaveModeSink
            implements org.devlive.pipeforge.api.capability.SupportsMultiTable {
        private static final long serialVersionUID = 1L;

        Tables(JdbcSinkConfig config, java.util.List<org.devlive.pipeforge.api.table.CatalogTable> inputs) {
            super(config, H2.DIALECT, inputs);
        }
    }

    static final class Sink implements SinkFactory {
        private final JdbcDialect dialect;

        Sink() {
            this(H2.DIALECT);
        }

        Sink(JdbcDialect dialect) {
            this.dialect = dialect;
        }

        @Override
        public String identifier() {
            return "jdbc-test";
        }

        @Override
        public OptionRule optionRule() {
            return JdbcOptions.sinkRule().build();
        }

        @Override
        public JdbcSink createSink(FactoryContext context) {
            return new JdbcSink(
                    JdbcSinkConfig.of(context.options(), dialect, context.nodeName()), dialect, context.inputTables());
        }
    }
}
