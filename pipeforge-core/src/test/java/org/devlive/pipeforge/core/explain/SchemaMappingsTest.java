/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.explain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.devlive.pipeforge.core.TestComponents;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.junit.jupiter.api.Test;

/** Columns followed from the sources through the transforms to the sinks, with the sinks' mappings. */
class SchemaMappingsTest {

    static JobPlan plan(String yaml) {
        return TestComponents.plan("version: 1\nname: copy\n" + yaml);
    }

    @Test
    void followsEveryColumnToItsSourceAndShowsHowTheSinkWritesIt() {
        JobPlan plan = plan("source:\n  - { id: src, type: fake }\n"
                + "transform:\n  - { id: map, type: rename, from: name, to: customer }\n"
                + "sink:\n  - { id: out, type: tables, target: dw.orders }\n");
        List<SchemaMappings.MappedTable> tables = SchemaMappings.of(plan, null);
        assertThat(tables).singleElement().satisfies(table -> {
            assertThat(table.sink()).isEqualTo("out");
            assertThat(table.target()).isEqualTo("dw.orders");
            assertThat(table.exists()).isFalse();
            assertThat(table.saveMode()).isEqualTo("CREATE_IF_NOT_EXISTS / APPEND");
            assertThat(table.statements()).singleElement().asString().startsWith("CREATE TABLE dw.orders");
            assertThat(table.columns())
                    .extracting(
                            SchemaMappings.MappedColumn::column,
                            SchemaMappings.MappedColumn::source,
                            SchemaMappings.MappedColumn::rule)
                    .containsExactly(
                            org.assertj.core.groups.Tuple.tuple("id", "src.demo.orders.id", "mapping table"),
                            org.assertj.core.groups.Tuple.tuple("customer", null, "mapping table"),
                            org.assertj.core.groups.Tuple.tuple("amount", "src.demo.orders.amount", "mapping table"),
                            org.assertj.core.groups.Tuple.tuple(
                                    "created_at", "src.demo.orders.created_at", "mapping table"));
            assertThat(table.columns().get(1).conversions())
                    .as("a renamed column is followed to the transform that names it")
                    .containsExactly("[map] produces customer");
        });
        assertThat(SchemaMappings.text(tables))
                .startsWith("[out] <- demo.orders  -> dw.orders  does not exist  CREATE_IF_NOT_EXISTS / APPEND\n"
                        + "  COLUMN      SOURCE")
                .contains("  id          src.demo.orders.id          INT64 NOT NULL  INT64 NOT NULL  -  ")
                .contains("[map] produces customer");
        assertThat(SchemaMappings.ddl(tables))
                .startsWith("-- [out] dw.orders does not exist, create_if_not_exists, append\nCREATE TABLE dw.orders (")
                .endsWith(");\n\n");
    }

    @Test
    void aMergeThatWidensATypeIsAConversionAndSinksWithoutSaveModesSayNothing() {
        JobPlan plan = plan("source:\n  - { id: a, type: fake }\n  - { id: b, type: events }\n"
                + "sink:\n  - { id: out, type: console, inputs: [a, b] }\n");
        List<SchemaMappings.MappedTable> tables = SchemaMappings.of(plan, null);
        assertThat(tables).singleElement().satisfies(table -> {
            assertThat(table.target()).isNull();
            assertThat(table.columns())
                    .filteredOn(c -> c.column().equals("name"))
                    .singleElement()
                    .satisfies(c -> {
                        assertThat(c.source()).isEqualTo("a.demo.orders.name");
                        assertThat(c.rule()).isNull();
                    });
        });
        assertThat(SchemaMappings.text(tables)).contains("(the sink does not say how it writes the columns)");
        assertThat(SchemaMappings.ddl(tables)).isEqualTo("-- [out] demo.orders: the sink does not prepare tables\n\n");
    }

    @Test
    void selectsTablesByTheNameTheSinkReceivesOrWrites() {
        JobPlan plan = plan("source:\n  - { id: src, type: fake }\n"
                + "sink:\n  - { id: out, type: tables, target: dw.orders, exists: true }\n"
                + "  - { id: copy, type: console, inputs: [src] }\n");
        assertThat(SchemaMappings.of(plan, "dw.orders"))
                .extracting(SchemaMappings.MappedTable::sink)
                .containsExactly("out");
        assertThat(SchemaMappings.of(plan, "demo.orders"))
                .extracting(SchemaMappings.MappedTable::sink)
                .containsExactly("out", "copy");
        assertThat(SchemaMappings.of(plan, "nowhere")).isEmpty();
        assertThat(SchemaMappings.ddl(SchemaMappings.of(plan, "dw.orders")))
                .isEqualTo("-- [out] dw.orders exists, create_if_not_exists, append\n-- nothing to run\n\n");
        assertThat(SchemaMappings.of(plan, "dw.orders").get(0).columns())
                .extracting(SchemaMappings.MappedColumn::rule)
                .containsOnly("existing table");
    }

    @Test
    void followsARenamedColumnToItsSourceAndShowsWhatMadeIt() {
        JobPlan plan = plan("source:\n  - { id: src, type: fake }\n"
                + "transform:\n  - { id: map, type: mark, from: amount, to: amount_text, by: \"rules[1]: match-column"
                + " ^amount$\" }\n"
                + "sink:\n  - { id: out, type: tables, target: dw.orders }\n");
        assertThat(SchemaMappings.of(plan, null).get(0).columns())
                .filteredOn(c -> c.column().equals("amount_text"))
                .singleElement()
                .satisfies(c -> {
                    assertThat(c.source()).isEqualTo("src.demo.orders.amount");
                    assertThat(c.conversions())
                            .containsExactly(
                                    "[map] by rules[1]: match-column ^amount$",
                                    "[map] " + c.sourceType() + " -> STRING");
                });
    }

    @Test
    void aTransformThatPassesAColumnOnDropsTheOriginAnEarlierOneGaveIt() {
        JobPlan plan = plan("source:\n  - { id: src, type: fake }\n"
                + "transform:\n  - { id: map, type: mark, from: amount, to: amount_text, by: \"rules[1]\" }\n"
                + "  - { id: later, type: rename, from: name, to: customer, inputs: [map] }\n"
                + "sink:\n  - { id: out, type: tables, target: dw.orders, inputs: [later] }\n");
        assertThat(plan.node("later").orElseThrow().outputTables().get(0).column("amount_text"))
                .hasValueSatisfying(c -> assertThat(c.options()).doesNotContainKeys("mapped-from", "mapped-by"));
        assertThat(SchemaMappings.of(plan, null).get(0).columns())
                .filteredOn(c -> c.column().equals("amount_text"))
                .singleElement()
                .satisfies(c -> {
                    assertThat(c.source()).isEqualTo("src.demo.orders.amount");
                    assertThat(c.conversions()).first().isEqualTo("[map] by rules[1]");
                });
    }
}
