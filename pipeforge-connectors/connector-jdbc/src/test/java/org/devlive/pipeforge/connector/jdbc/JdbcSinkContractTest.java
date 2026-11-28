/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.type.TypeRoot;
import org.devlive.pipeforge.testkit.NativeConfig;
import org.devlive.pipeforge.testkit.SinkContract;
import org.devlive.pipeforge.testkit.SinkUnderTest;
import org.devlive.pipeforge.testkit.data.TestData;
import org.devlive.pipeforge.testkit.data.TestTable;

/** The testkit's sink groups over H2 with the generic dialect. */
class JdbcSinkContractTest extends SinkContract {

    private final H2 h2 = new H2("sink-contract");

    @Override
    protected SinkUnderTest sink() {
        return new SinkUnderTest() {
            @Override
            public SinkFactory factory() {
                return new TestFactories.Sink();
            }

            @Override
            public Map<String, Object> options(TestTable table) throws Exception {
                h2.drop(table.table().id());
                h2.create(table.table(), List.of());
                return h2.options(table.table().id());
            }

            @Override
            public Optional<List<Row>> readBack(TestTable table, Map<String, Object> options) throws Exception {
                return Optional.of(h2.rows(table.table()));
            }

            @Override
            public void cleanup(TestTable table, Map<String, Object> options) throws Exception {
                h2.drop(table.table().id());
            }

            @Override
            public Optional<Map<String, Object>> optionsRefusingNull(TestTable table, String column) throws Exception {
                h2.drop(table.table().id());
                h2.create(TestData.requiring(table.table(), column), List.of());
                return Optional.of(h2.options(table.table().id()));
            }

            @Override
            public Optional<NativeConfig> nativeConfig(TestTable table) {
                return Optional.of(JdbcSourceContractTest.NATIVE);
            }

            @Override
            public Set<TypeRoot> supportedTypes() {
                return JdbcSourceContractTest.TYPES;
            }

            @Override
            public int largeRowCount() {
                return 20_000;
            }
        };
    }

    /** The test sink has no plugin.yaml; its skips are those of the JDBC plugins. */
    @Override
    protected java.util.Map<String, String> skippedGroups(SinkUnderTest sink) {
        return java.util.Map.of("state-compat", "the writer keeps no state");
    }
}
