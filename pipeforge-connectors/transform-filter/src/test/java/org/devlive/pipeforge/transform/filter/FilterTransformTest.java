/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.transform.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.expression.ExpressionCompiler;
import org.devlive.pipeforge.api.factory.JobContext;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.GenericRow;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.RowKind;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.AddColumn;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.table.CreateTable;
import org.devlive.pipeforge.api.table.DropColumn;
import org.devlive.pipeforge.api.table.RenameColumn;
import org.devlive.pipeforge.api.table.RenameTable;
import org.devlive.pipeforge.api.transform.TransformContext;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.expression.EngineExpressions;
import org.junit.jupiter.api.Test;

class FilterTransformTest {

    static final ExpressionCompiler EXPRESSIONS = EngineExpressions.planning(ZoneId.of("UTC"));
    static final TableId ORDERS = TableId.of("shop", "orders");
    static final TableId USERS = TableId.of("shop", "users");
    static final CatalogTable ORDERS_TABLE = CatalogTable.of(
                    ORDERS,
                    List.of(
                            Column.of("id", DataTypes.INT64().notNull()),
                            Column.of("status", DataTypes.STRING()),
                            Column.of("amount", DataTypes.DECIMAL(10, 2))))
            .withPrimaryKey("id");
    static final CatalogTable USERS_TABLE = CatalogTable.of(
            USERS, List.of(Column.of("id", DataTypes.INT64().notNull()), Column.of("age", DataTypes.INT32())));

    static FilterConfig config(Map<String, ?> options) {
        return FilterConfig.read(ReadonlyConfig.of(options), "keep");
    }

    static FilterTransform open(Map<String, ?> options, CatalogTable... tables) {
        FilterTransform transform = new FilterTransform(config(options), EXPRESSIONS);
        transform.transformSchema(List.of(tables));
        transform.open(new TransformContext() {
            @Override
            public JobContext job() {
                return JobContext.local("test");
            }

            @Override
            public int subtaskIndex() {
                return 0;
            }

            @Override
            public int parallelism() {
                return 1;
            }

            @Override
            public List<CatalogTable> inputTables() {
                return List.of(tables);
            }

            @Override
            public ClassLoader classLoader() {
                return getClass().getClassLoader();
            }

            @Override
            public ExpressionCompiler expressions() {
                return EXPRESSIONS;
            }
        });
        return transform;
    }

    static Row order(long id, String status, String amount) {
        return GenericRow.of(ORDERS, id, status, amount == null ? null : new BigDecimal(amount));
    }

    static List<Row> process(FilterTransform transform, Row... rows) {
        List<Row> out = new ArrayList<>();
        for (Row row : rows) {
            transform.process(row, out::add);
        }
        return out;
    }

    @Test
    void passesTheRowsForWhichTheConditionIsTrueAndDropsFalseAndNull() {
        FilterTransform transform = open(Map.of("condition", "status = 'PAID' AND amount > 10"), ORDERS_TABLE);
        List<Row> out = process(
                transform,
                order(1, "PAID", "20.00"),
                order(2, "PAID", "5.00"),
                order(3, "NEW", "20.00"),
                order(4, null, "20.00"),
                order(5, "PAID", null));
        assertThat(out).extracting(r -> r.get(0)).containsExactly(1L);
        assertThat(transform.transformSchema(List.of(ORDERS_TABLE)))
                .as("the tables pass unchanged")
                .containsExactly(ORDERS_TABLE);
    }

    @Test
    void tablesGetTheirOwnConditionsAndTheOthersAreKeptOrDropped() {
        Map<String, Object> perTable = Map.of("per-table", Map.of("shop.users", "age >= 18"));
        Row adult = GenericRow.of(USERS, 1L, 30);
        Row child = GenericRow.of(USERS, 2L, 9);
        Row anyOrder = order(1, "NEW", "1.00");
        assertThat(process(open(perTable, ORDERS_TABLE, USERS_TABLE), adult, child, anyOrder))
                .as("orders have no condition: kept")
                .containsExactly(adult, anyOrder);
        Map<String, Object> dropOthers = new HashMap<>(perTable);
        dropOthers.put("others", "drop");
        assertThat(process(open(dropOthers, ORDERS_TABLE, USERS_TABLE), adult, child, anyOrder))
                .containsExactly(adult);
        Map<String, Object> both = new HashMap<>(perTable);
        both.put("condition", "id = 1");
        assertThat(process(open(both, ORDERS_TABLE, USERS_TABLE), adult, child, anyOrder, order(2, "NEW", "1.00")))
                .as("condition for the orders, per-table for the users")
                .containsExactly(adult, anyOrder);
    }

    @Test
    void refusesConditionsThatAreMissingNotBooleanOrForTablesThatAreNotThere() {
        assertThatThrownBy(() -> config(Map.of()))
                .isInstanceOfSatisfying(
                        PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.OPTION_INVALID))
                .hasMessageContaining("give a condition, or conditions in per-table");
        assertThatThrownBy(() -> config(Map.of("condition", " "))).hasMessageContaining("the condition is empty");
        assertThatThrownBy(() -> open(Map.of("condition", "amount * 2"), ORDERS_TABLE))
                .hasMessageContaining("the condition of shop.orders must be BOOLEAN, but amount * 2 is DECIMAL");
        assertThatThrownBy(() -> open(Map.of("per-table", Map.of("shop.order", "id > 1")), ORDERS_TABLE))
                .hasMessageContaining("shop.order is not an input table; did you mean 'shop.orders'?");
        assertThatThrownBy(() -> open(Map.of("condition", "amout > 1"), ORDERS_TABLE))
                .isInstanceOfSatisfying(
                        PipeForgeException.class, e -> assertThat(e.code().id()).isEqualTo("PF-PLAN-0007"));
        // a condition that is NULL whatever the row: valid, and it drops every row
        assertThat(process(open(Map.of("condition", "NULL"), ORDERS_TABLE), order(1, "PAID", "1.00")))
                .isEmpty();
    }

    @Test
    void aConditionThatFailsOnARowFollowsOnError() {
        Row row = order(1, "PAID", "0.00");
        String failing = "10 / amount > 1";
        assertThat(process(open(Map.of("condition", failing, "on-error", "null"), ORDERS_TABLE), row))
                .as("NULL: dropped")
                .isEmpty();
        for (String mode : List.of("fail", "dirty")) {
            FilterTransform transform = open(Map.of("condition", failing, "on-error", mode), ORDERS_TABLE);
            assertThatThrownBy(() -> process(transform, row))
                    .isInstanceOfSatisfying(
                            PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.EXPRESSION_ERROR));
        }
    }

    @Test
    void testsEveryChangeOfACdcSourceOnItsOwn() {
        FilterTransform transform = open(Map.of("condition", "status = 'PAID'"), ORDERS_TABLE);
        Row before = order(1, "PAID", "1.00").withKind(RowKind.UPDATE_BEFORE);
        Row after = order(1, "REFUNDED", "1.00").withKind(RowKind.UPDATE_AFTER);
        Row deleted = order(2, "PAID", "1.00").withKind(RowKind.DELETE);
        assertThat(process(transform, before, after, deleted))
                .as("the row leaves the condition: its retraction passes")
                .containsExactly(before, deleted);
    }

    @Test
    void schemaChangesPassAndOnesThatBreakTheConditionFail() {
        FilterTransform transform = open(Map.of("condition", "amount > 1"), ORDERS_TABLE);
        AddColumn add = new AddColumn(ORDERS, Column.of("note", DataTypes.STRING()), null);
        assertThat(transform.transformSchemaChange(add)).isEqualTo(add);
        assertThat(process(transform, GenericRow.of(ORDERS, 1L, "PAID", new BigDecimal("5.00"), "x")))
                .as("the row with the added column is tested")
                .hasSize(1);
        RenameColumn renameOther = new RenameColumn(ORDERS, "status", "state");
        assertThat(transform.transformSchemaChange(renameOther)).isEqualTo(renameOther);
        assertThatThrownBy(() -> transform.transformSchemaChange(new DropColumn(ORDERS, "amount")))
                .isInstanceOfSatisfying(
                        PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.SCHEMA_INCOMPATIBLE))
                .hasMessageContaining("after the schema change the condition no longer holds");

        TableId fresh = TableId.of("shop", "fresh");
        CatalogTable table = ORDERS_TABLE.withId(fresh);
        transform.transformSchemaChange(new CreateTable(table));
        assertThat(process(transform, GenericRow.of(fresh, 1L, "x", new BigDecimal("0.50"))))
                .as("a new table gets the condition")
                .isEmpty();
        TableId renamed = TableId.of("shop", "renamed");
        transform.transformSchemaChange(new RenameTable(fresh, renamed));
        assertThat(process(transform, GenericRow.of(renamed, 1L, "x", new BigDecimal("2.00"))))
                .hasSize(1);
    }

    @Test
    void tellsThePlannerTheConditionOfEachTable() {
        FilterTransform transform = new FilterTransform(
                config(Map.of("condition", "amount > 1", "per-table", Map.of("shop.users", "age > 1"))), EXPRESSIONS);
        assertThat(transform.condition(ORDERS)).isEqualTo("amount > 1");
        assertThat(transform.condition(USERS)).isEqualTo("age > 1");
        assertThat(new FilterTransform(config(Map.of("per-table", Map.of("shop.users", "age > 1"))), EXPRESSIONS)
                        .condition(ORDERS))
                .as("no condition: nothing to offer")
                .isNull();
    }

    @Test
    void createdByTheFactoryWithTheOptionsOfTheNode() {
        FilterFactory factory = new FilterFactory();
        assertThat(factory.identifier()).isEqualTo("filter");
        assertThat(factory.optionRule().options())
                .extracting(o -> o.key())
                .containsExactly("condition", "per-table", "others", "on-error");
    }
}
