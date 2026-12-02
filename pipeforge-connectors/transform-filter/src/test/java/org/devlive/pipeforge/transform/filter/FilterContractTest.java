/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.transform.filter;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.devlive.pipeforge.api.factory.TransformFactory;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.testkit.TransformContract;
import org.devlive.pipeforge.testkit.TransformUnderTest;

/**
 * The testkit contract of the filter: {@code MOD(id, 3) <> 0}, which every table of the testkit can
 * evaluate, drops a third of the rows and passes the tables unchanged.
 */
class FilterContractTest extends TransformContract {

    @Override
    protected TransformUnderTest transform() {
        return new TransformUnderTest() {
            @Override
            public TransformFactory factory() {
                return new FilterFactory();
            }

            @Override
            public Map<String, Object> options() {
                return Map.of("condition", "MOD(id, 3) <> 0");
            }

            @Override
            public List<CatalogTable> expectedTables(List<CatalogTable> inputs) {
                return inputs;
            }

            @Override
            public List<Row> expectedRows(CatalogTable table, Row row) {
                long id = ((Number) row.get(table.indexOf("id"))).longValue();
                return id % 3 != 0 ? List.of(row) : List.of();
            }

            @Override
            public Optional<Map<String, Object>> failingOptions() {
                return Optional.of(Map.of("condition", "1 / (id - id) > 0", "on-error", "fail"));
            }
        };
    }
}
