/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.type.TypeRoot;
import org.devlive.pipeforge.testkit.SinkContract;
import org.devlive.pipeforge.testkit.SinkUnderTest;
import org.devlive.pipeforge.testkit.data.TestTable;

/** The testkit's sink groups, the schema group among them, over H2 with the sink that has save modes. */
class JdbcSaveModeSinkContractTest extends SinkContract {

    private final H2 h2 = new H2("save-mode-contract");

    @Override
    protected SinkUnderTest sink() {
        return new SinkUnderTest() {
            @Override
            public SinkFactory factory() {
                return new TestFactories.SavingSink();
            }

            @Override
            public Map<String, Object> options(TestTable table) throws Exception {
                h2.drop(table.table().id());
                h2.create(table.table(), List.of());
                return h2.options(table.table().id());
            }

            @Override
            public Optional<Map<String, Object>> optionsCreating(TestTable table) throws Exception {
                h2.drop(table.table().id());
                return Optional.of(h2.options(table.table().id()));
            }

            @Override
            public Optional<Map<String, String>> nativeTypes(TestTable table, Map<String, Object> options)
                    throws Exception {
                try (Connection connection = h2.connect()) {
                    var described = JdbcSchemas.describe(
                            connection, H2.DIALECT, table.table().id(), "h2");
                    Map<String, String> types = new LinkedHashMap<>();
                    var converter = H2.DIALECT.types(JdbcTypeSettings.DEFAULT);
                    described.natives().forEach(c -> types.put(c.name(), converter.ddl(c)));
                    return Optional.of(types);
                }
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
            public Set<TypeRoot> supportedTypes() {
                return JdbcSourceContractTest.TYPES;
            }

            @Override
            public int largeRowCount() {
                return 5_000;
            }
        };
    }

    @Override
    protected Map<String, String> skippedGroups(SinkUnderTest sink) {
        return Map.of(
                "state-compat", "the writer keeps no state",
                "dirty", "the plain sink's contract test covers it",
                "native-config", "the plain sink's contract test covers it");
    }
}
