/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.transform.fieldmapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.devlive.pipeforge.api.factory.TransformFactory;
import org.devlive.pipeforge.api.row.GenericRow;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.table.AddColumn;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.table.SchemaChangeEvent;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.testkit.TransformContract;
import org.devlive.pipeforge.testkit.TransformUnderTest;

/**
 * The testkit contract of the field mapper with rules for many tables on the testkit's wide table:
 * a column renamed by a pattern with a group, a type changed by its logical type, a column dropped by
 * name, and a column with the name of each table; the testkit runs it on two tables at once.
 */
class FieldMapperRulesContractTest extends TransformContract {

    private static final Map<String, Object> OPTIONS = Map.of(
            "rules",
            List.of(
                    Map.of("match-column", "^(created)_at$", "to", "${1}_time"),
                    Map.of("match-logical", "DECIMAL(12,*)", "type", "DECIMAL(20, 4)"),
                    Map.of("match-column", "active", "drop", "true")),
            "add-columns",
            Map.of("_source_table", "${table}"));

    @Override
    protected TransformUnderTest transform() {
        return new TransformUnderTest() {
            @Override
            public TransformFactory factory() {
                return new FieldMapperFactory();
            }

            @Override
            public Map<String, Object> options() {
                return OPTIONS;
            }

            @Override
            public List<CatalogTable> expectedTables(List<CatalogTable> inputs) {
                List<CatalogTable> out = new ArrayList<>();
                for (CatalogTable table : inputs) {
                    out.add(new CatalogTable(
                            table.id(),
                            List.of(
                                    Column.of("id", DataTypes.INT64().notNull()),
                                    Column.of("name", DataTypes.STRING()),
                                    Column.of("amount", DataTypes.DECIMAL(20, 4)),
                                    Column.of("created_time", DataTypes.TIMESTAMP(3)),
                                    Column.of(
                                            "_source_table", DataTypes.STRING().notNull())),
                            List.of("id"),
                            List.of(),
                            table.options(),
                            table.comment()));
                }
                return out;
            }

            @Override
            public List<Row> expectedRows(CatalogTable table, Row row) {
                BigDecimal amount = (BigDecimal) row.get(2);
                return List.of(GenericRow.ofKind(
                        row.table(),
                        row.kind(),
                        row.get(0),
                        row.get(1),
                        amount == null ? null : amount.setScale(4),
                        row.get(3),
                        row.table().table()));
            }

            @Override
            public Optional<SchemaChangeEvent> expectedSchemaChange(
                    List<CatalogTable> inputs, SchemaChangeEvent event) {
                // a kept column follows the kept columns, before the added ones
                AddColumn add = (AddColumn) event;
                return Optional.of(new AddColumn(add.table(), add.column(), "created_time"));
            }

            @Override
            public Optional<Map<String, Object>> failingOptions() {
                return Optional.of(
                        Map.of("rules", List.of(Map.of("match-column", "name", "type", "INT64")), "on-error", "fail"));
            }
        };
    }
}
