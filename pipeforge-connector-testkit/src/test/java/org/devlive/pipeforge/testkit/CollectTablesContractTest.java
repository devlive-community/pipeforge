/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.testkit;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.devlive.pipeforge.testkit.data.TestTable;

/**
 * The sink of many tables on {@code MultiTableSinkWriter} passes the sink contract. One open table
 * writer at a time makes every table of the multi-table group close and open again between
 * checkpoints, so the group checks that the pool loses no row.
 */
class CollectTablesContractTest extends SinkContract {

    @Override
    protected SinkUnderTest sink() {
        return new SinkUnderTest() {
            @Override
            public SinkFactory factory() {
                return TestkitConnectors.collectTables();
            }

            @Override
            public Map<String, Object> options(TestTable table) {
                return Map.of("dataset", Datasets.output(), "max-open-tables", 1);
            }

            @Override
            public Optional<Map<String, Object>> options(List<TestTable> tables) {
                return Optional.of(Map.of("dataset", Datasets.output(), "max-open-tables", 1));
            }

            @Override
            public Optional<List<Row>> readBack(TestTable table, Map<String, Object> options) {
                return Optional.of(Datasets.written((String) options.get("dataset")).stream()
                        .filter(row -> row.table().equals(table.table().id()))
                        .toList());
            }

            @Override
            public void cleanup(TestTable table, Map<String, Object> options) {
                Datasets.release((String) options.get("dataset"));
            }

            @Override
            public int largeRowCount() {
                return 20_000;
            }
        };
    }

    @Override
    protected Map<String, String> skippedGroups(SinkUnderTest sink) {
        return Map.of(
                "state-compat", "the writer keeps no state of its own",
                "schema", "the sink has no save modes",
                "dirty", "the target refuses no rows");
    }
}
