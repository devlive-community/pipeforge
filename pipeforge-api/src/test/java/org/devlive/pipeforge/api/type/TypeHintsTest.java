/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.type;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.junit.jupiter.api.Test;

class TypeHintsTest {

    static final TableId ORDERS = TableId.of("ods_shop", "ods_orders");

    /** The hints of the design's example, as a job writes them. */
    static TypeHints example() {
        return TypeHints.of(ReadonlyConfig.of(Map.of(
                "type-hints.columns.ods_shop.ods_orders.remark",
                "VARCHAR(2048)",
                "type-hints.columns.*.*.description",
                "STRING",
                "type-hints.rules",
                List.of(
                        Map.of("logical", "STRING(<=255)", "native", "VARCHAR(255)"),
                        Map.of("logical", "STRING", "native", "VARCHAR(65533)"),
                        Map.of("logical", "DECIMAL(38,*)", "native", "DECIMAL(38,10)"),
                        Map.of("logical", "TIMESTAMP_LTZ(*)", "native", "DATETIME(3)")))));
    }

    static Column column(String name, String type) {
        return Column.of(name, DataTypes.parse(type));
    }

    @Test
    void aColumnHintComesFirstThenTheFirstMatchingRuleThenNothing() {
        TypeHints hints = example();
        assertThat(hints.resolve(ORDERS, column("remark", "STRING(100)")))
                .hasValue(new TypeHints.Hit("VARCHAR(2048)", "columns: ods_shop.ods_orders.remark"));
        assertThat(hints.resolve(ORDERS, column("name", "STRING(100)")))
                .hasValue(new TypeHints.Hit("VARCHAR(255)", "rules[0]: STRING(<=255)"));
        assertThat(hints.resolve(ORDERS, column("body", "STRING")))
                .as("the first rule wants at most 255")
                .hasValue(new TypeHints.Hit("VARCHAR(65533)", "rules[1]: STRING"));
        assertThat(hints.resolve(ORDERS, column("amount", "DECIMAL(38, 4)")))
                .map(TypeHints.Hit::nativeType)
                .hasValue("DECIMAL(38,10)");
        assertThat(hints.resolve(ORDERS, column("id", "INT64 NOT NULL"))).isEmpty();
        assertThat(hints.resolve(TableId.of("crm", "users"), column("description", "STRING(10)")))
                .as("* matches any database and table")
                .hasValue(new TypeHints.Hit("STRING", "columns: *.*.description"));
        assertThat(TypeHints.NONE.resolve(ORDERS, column("remark", "STRING"))).isEmpty();
        assertThat(TypeHints.NONE.isEmpty()).isTrue();
        assertThat(hints.isEmpty()).isFalse();
    }

    @Test
    void aMoreExactColumnHintWinsAndPartsCount() {
        TypeHints hints = new TypeHints(
                List.of(
                        new TypeHints.ColumnHint("*.*.note", "TEXT"),
                        new TypeHints.ColumnHint("ods_*.ods_orders.note", "VARCHAR(10)"),
                        new TypeHints.ColumnHint("ods_shop.ods_orders.note", "VARCHAR(20)"),
                        new TypeHints.ColumnHint("tag", "VARCHAR(5)")),
                List.of());
        assertThat(hints.resolve(ORDERS, column("note", "STRING")))
                .map(TypeHints.Hit::nativeType)
                .hasValue("VARCHAR(20)");
        assertThat(hints.resolve(TableId.of("ods_crm", "ods_orders"), column("note", "STRING")))
                .map(TypeHints.Hit::nativeType)
                .hasValue("VARCHAR(10)");
        assertThat(hints.resolve(TableId.of("orders"), column("note", "STRING")))
                .as("a table of one part does not match a pattern of two")
                .isEmpty();
        assertThat(hints.resolve(TableId.parse("cat.db.schema.t"), column("tag", "STRING")))
                .as("only the column: every table")
                .map(TypeHints.Hit::nativeType)
                .hasValue("VARCHAR(5)");
        assertThat(new TypeHints.ColumnHint("a.b.c", "X").matches(TableId.of("a", "b"), "c"))
                .isTrue();
        assertThat(new TypeHints.ColumnHint("a.b.c", "X").matches(TableId.of("a", "bb"), "c"))
                .isFalse();
        assertThat(new TypeHints.ColumnHint("a.b*.c", "X").matches(TableId.of("a", "b.x"), "c"))
                .as("a part never spans a dot")
                .isFalse();
    }

    @Test
    void refusesRulesWithoutTheirTypes() {
        record Case(Map<String, String> rule, String reason) {}
        for (Case c : List.of(
                new Case(Map.of("native", "VARCHAR(10)"), "a rule needs logical"),
                new Case(Map.of("logical", "STRING"), "the hint names no native type"),
                new Case(Map.of("logical", "STRING", "native", "X", "when", "y"), "unknown key 'when'"),
                new Case(Map.of("logical", "TEXT", "native", "X"), "'TEXT' is not a logical type"))) {
            assertThatThrownBy(() -> TypeHints.of(ReadonlyConfig.of(Map.of("type-hints.rules", List.of(c.rule())))))
                    .isInstanceOfSatisfying(
                            PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.TYPE_HINT_INVALID))
                    .hasMessageContaining(c.reason());
        }
        assertThat(TypeHints.of(ReadonlyConfig.of(Map.of()))).isEqualTo(TypeHints.NONE);
    }
}
