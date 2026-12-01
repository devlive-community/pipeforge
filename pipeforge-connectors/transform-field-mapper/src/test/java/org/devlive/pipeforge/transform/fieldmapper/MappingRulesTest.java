/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.transform.fieldmapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.devlive.pipeforge.api.type.DataTypes.DECIMAL;
import static org.devlive.pipeforge.api.type.DataTypes.INT64;
import static org.devlive.pipeforge.api.type.DataTypes.INT8;
import static org.devlive.pipeforge.api.type.DataTypes.STRING;
import static org.devlive.pipeforge.api.type.DataTypes.TIMESTAMP;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.devlive.pipeforge.api.row.GenericRow;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.table.ColumnOrigins;
import org.devlive.pipeforge.api.type.NativeTypes;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The rules for many tables, {@code add-columns} and {@code per-table}, and the order in which they
 * apply: {@code per-table} entries and drops, then the node's, then the rules in their order, then
 * {@code name-case}.
 */
class MappingRulesTest {

    static final TableId ORDERS = TableId.of("shop", "orders");
    static final TableId EVENTS = TableId.of("shop", "log_events");

    /** A table with the native types a MySQL source records. */
    static CatalogTable table(TableId id) {
        return CatalogTable.of(
                        id,
                        List.of(
                                NativeTypes.withNativeType(Column.of("id", INT64().notNull()), "BIGINT"),
                                NativeTypes.withNativeType(Column.of("is_active", INT8()), "TINYINT(1)"),
                                NativeTypes.withNativeType(Column.of("price", DECIMAL(38, 18)), "DECIMAL(38, 18)"),
                                NativeTypes.withNativeType(Column.of("user_password", STRING()), "VARCHAR(64)"),
                                NativeTypes.withNativeType(Column.of("raw_payload", STRING()), "TEXT"),
                                NativeTypes.withNativeType(Column.of("createdAt", TIMESTAMP(3)), "DATETIME(3)")))
                .withPrimaryKey("id");
    }

    /** Every output column as {@code name TYPE [by]}. */
    static List<String> columns(Map<String, ?> options, TableId table) {
        TableMapping mapping = TableMapping.derive(Fixtures.config(options), table(table), Fixtures.EXPRESSIONS);
        List<String> out = new ArrayList<>();
        for (Column column : mapping.output().columns()) {
            out.add(column.name() + " " + column.type()
                    + ColumnOrigins.by(column).map(by -> " [" + by + "]").orElse(""));
        }
        return out;
    }

    static Map<String, String> rule(String... keysAndValues) {
        Map<String, String> rule = new java.util.LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            rule.put(keysAndValues[i], keysAndValues[i + 1]);
        }
        return rule;
    }

    static Stream<Arguments> precedence() {
        return Stream.of(
                Arguments.of(
                        "match-column renames with the groups of the pattern",
                        Map.of("rules", List.of(rule("match-column", "^is_(.*)$", "to", "${1}_flag"))),
                        ORDERS,
                        List.of(
                                "id INT64 NOT NULL",
                                "active_flag INT8 [rules[1]: match-column ^is_(.*)$ -> to ${1}_flag]",
                                "price DECIMAL(38, 18)",
                                "user_password STRING",
                                "raw_payload STRING",
                                "createdAt TIMESTAMP(3)")),
                Arguments.of(
                        "match-type casts by the native type the source recorded",
                        Map.of("rules", List.of(rule("match-type", "tinyint(1)", "type", "BOOLEAN"))),
                        ORDERS,
                        List.of(
                                "id INT64 NOT NULL",
                                "is_active BOOLEAN [rules[1]: match-type tinyint(1) -> type BOOLEAN]",
                                "price DECIMAL(38, 18)",
                                "user_password STRING",
                                "raw_payload STRING",
                                "createdAt TIMESTAMP(3)")),
                Arguments.of(
                        "match-logical with any scale, and the first rule that matches wins",
                        Map.of(
                                "rules",
                                List.of(
                                        rule("match-logical", "DECIMAL(38,*)", "type", "DECIMAL(38,10)"),
                                        rule("match-column", "price", "to", "never"))),
                        ORDERS,
                        List.of(
                                "id INT64 NOT NULL",
                                "is_active INT8",
                                "price DECIMAL(38, 10) [rules[1]: match-logical DECIMAL(38,*) -> type DECIMAL(38, 10)]",
                                "user_password STRING",
                                "raw_payload STRING",
                                "createdAt TIMESTAMP(3)")),
                Arguments.of(
                        "drop removes the columns a pattern matches",
                        Map.of(
                                "rules",
                                List.of(rule("match-column", "(?i).*(password|secret|salt).*", "drop", "true"))),
                        ORDERS,
                        List.of(
                                "id INT64 NOT NULL",
                                "is_active INT8",
                                "price DECIMAL(38, 18)",
                                "raw_payload STRING",
                                "createdAt TIMESTAMP(3)")),
                Arguments.of(
                        "match-table limits a rule to some tables: not to orders",
                        Map.of(
                                "rules",
                                List.of(rule(
                                        "match-table", "shop\\.log_.*", "match-column", "^raw_.*", "drop", "true"))),
                        ORDERS,
                        List.of(
                                "id INT64 NOT NULL",
                                "is_active INT8",
                                "price DECIMAL(38, 18)",
                                "user_password STRING",
                                "raw_payload STRING",
                                "createdAt TIMESTAMP(3)")),
                Arguments.of(
                        "match-table limits a rule to some tables: to the log tables",
                        Map.of(
                                "rules",
                                List.of(rule(
                                        "match-table", "shop\\.log_.*", "match-column", "^raw_.*", "drop", "true"))),
                        EVENTS,
                        List.of(
                                "id INT64 NOT NULL",
                                "is_active INT8",
                                "price DECIMAL(38, 18)",
                                "user_password STRING",
                                "createdAt TIMESTAMP(3)")),
                Arguments.of(
                        "a mapping entry comes before the rules",
                        Map.of(
                                "mapping",
                                List.of(Map.of("from", "is_active", "to", "enabled")),
                                "rules",
                                List.of(rule("match-column", "^is_(.*)$", "to", "${1}_flag"))),
                        ORDERS,
                        List.of(
                                "id INT64 NOT NULL",
                                "enabled INT8 [mapping entry 1]",
                                "price DECIMAL(38, 18)",
                                "user_password STRING",
                                "raw_payload STRING",
                                "createdAt TIMESTAMP(3)")),
                Arguments.of(
                        "per-table replaces the node's entries and drops for its table, before the rules",
                        Map.of(
                                "mapping",
                                List.of(Map.of("from", "price", "to", "unit_price")),
                                "rules",
                                List.of(rule("match-column", "^is_(.*)$", "to", "${1}_flag")),
                                "per-table",
                                Map.of(
                                        "shop.orders",
                                        Map.of(
                                                "mapping",
                                                List.of(Map.of("from", "is_active", "to", "live")),
                                                "drop",
                                                List.of("raw_payload")))),
                        ORDERS,
                        List.of(
                                "id INT64 NOT NULL",
                                "live INT8 [per-table shop.orders entry 1]",
                                "price DECIMAL(38, 18)",
                                "user_password STRING",
                                "createdAt TIMESTAMP(3)")),
                Arguments.of(
                        "name-case applies after the rules, but not to a name a rule gives",
                        Map.of(
                                "rules",
                                List.of(
                                        rule("match-column", "^is_(.*)$", "to", "${1}Flag"),
                                        rule("match-type", "TEXT", "type", "STRING(200)")),
                                "name-case",
                                "snake"),
                        ORDERS,
                        List.of(
                                "id INT64 NOT NULL",
                                "activeFlag INT8 [rules[1]: match-column ^is_(.*)$ -> to ${1}Flag]",
                                "price DECIMAL(38, 18)",
                                "user_password STRING",
                                "raw_payload STRING(200) [rules[2]: match-type TEXT -> type STRING(200)]",
                                "created_at TIMESTAMP(3) [name-case snake]")),
                Arguments.of(
                        "add-columns go last, with the parts of the table's name",
                        Map.of(
                                "add-columns",
                                new java.util.LinkedHashMap<>(Map.of("_source_db", "${db}")),
                                "others",
                                "drop",
                                "mapping",
                                List.of(Map.of("from", "id"))),
                        EVENTS,
                        List.of("id INT64 NOT NULL [mapping entry 1]", "_source_db STRING NOT NULL [add-columns]")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("precedence")
    void appliesInTheOrderOfTheDesign(String what, Map<String, ?> options, TableId table, List<String> expected) {
        assertThat(columns(options, table)).as(what).containsExactlyElementsOf(expected);
    }

    @Test
    void mapsTheRowsAsTheRulesSay() {
        Map<String, Object> options = new java.util.LinkedHashMap<>();
        options.put(
                "rules",
                List.of(
                        rule("match-type", "TINYINT(1)", "type", "BOOLEAN"),
                        rule("match-column", ".*password", "drop", "true"),
                        rule("match-column", "raw_(.*)", "to", "${1}")));
        options.put("add-columns", new java.util.LinkedHashMap<>(Map.of("_source_table", "${db}.${table}")));
        TableMapping mapping = TableMapping.derive(Fixtures.config(options), table(ORDERS), Fixtures.EXPRESSIONS);
        assertThat(mapping.output().columnNames())
                .containsExactly("id", "is_active", "price", "payload", "createdAt", "_source_table");
        assertThat(mapping.output().primaryKey()).as("id passes unchanged").containsExactly("id");
        Row row = GenericRow.of(
                ORDERS, 7L, (byte) 1, new BigDecimal("1.5"), "pw", "{}", LocalDateTime.parse("2026-11-30T10:00:00"));
        Row mapped = mapping.mapper(Fixtures.EXPRESSIONS).map(row);
        assertThat(mapped.get(1)).isEqualTo(Boolean.TRUE);
        assertThat(mapped.get(3)).isEqualTo("{}");
        assertThat(mapped.get(5)).isEqualTo("shop.orders");
        Column renamed = mapping.output().column("payload").orElseThrow();
        assertThat(ColumnOrigins.from(renamed)).contains("raw_payload");
        assertThat(mapping.keptName(Column.of("is_deleted", INT8()))).isEqualTo("is_deleted");
        assertThat(mapping.keptName(Column.of("raw_extra", STRING()))).isEqualTo("extra");
        assertThat(mapping.keptName(Column.of("old_password", STRING()))).isNull();
    }

    @Test
    void perTableMustNameAnInputTable() {
        FieldMapperTransform transform = new FieldMapperTransform(
                Fixtures.config(Map.of("per-table", Map.of("shop.order", Map.of("drop", List.of("price"))))),
                Fixtures.EXPRESSIONS);
        assertThatThrownBy(() -> transform.transformSchema(List.of(table(ORDERS))))
                .isInstanceOfSatisfying(PipeForgeException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.OPTION_INVALID);
                    assertThat(String.valueOf(e.params().get("reason")))
                            .isEqualTo("shop.order is not an input table; did you mean 'shop.orders'? (tables:"
                                    + " shop.orders)");
                });
    }

    static String problem(Map<String, ?> options) {
        try {
            columns(options, ORDERS);
        } catch (PipeForgeException e) {
            assertThat(e.code()).isEqualTo(ErrorCode.OPTION_INVALID);
            return e.params().get("option") + ": " + e.params().get("reason");
        }
        throw new AssertionError("no problem with " + options);
    }

    @Test
    void rejectsRulesAndTablesItCannotApply() {
        assertThat(problem(Map.of("rules", List.of(rule("match-colum", "x", "drop", "true")))))
                .startsWith("rules: rule 1: unknown key 'match-colum'; did you mean 'match-column'?");
        assertThat(problem(Map.of("rules", List.of(rule("match-column", "x")))))
                .isEqualTo("rules: rule 1: give to, type or drop: true");
        assertThat(problem(Map.of("rules", List.of(rule("to", "x")))))
                .isEqualTo("rules: rule 1: give match-table, match-column, match-type or match-logical");
        assertThat(problem(Map.of("rules", List.of(rule("match-column", "x", "to", "y", "drop", "true")))))
                .isEqualTo("rules: rule 1: a rule that drops columns cannot also rename or retype them");
        assertThat(problem(Map.of("rules", List.of(rule("match-column", "is_(.*)", "to", "${2}")))))
                .isEqualTo("rules: rule 1: to uses ${2}, but match-column has 1 group(s)");
        assertThat(problem(Map.of("rules", List.of(rule("match-column", "(", "drop", "true")))))
                .startsWith("rules: rule 1: match-column '(' is not a regular expression");
        assertThat(problem(Map.of("rules", List.of(rule("match-logical", "DECIMAL(", "drop", "true")))))
                .startsWith("rules: rule 1: match-logical 'DECIMAL(' is not a type pattern");
        assertThat(problem(Map.of("rules", List.of(rule("match-column", "id|price", "to", "same")))))
                .isEqualTo("rules: two output columns of shop.orders are named same");
        assertThat(problem(Map.of("per-table", Map.of("shop.orders", Map.of("mapings", List.of())))))
                .isEqualTo("per-table: shop.orders: unknown key 'mapings'; did you mean 'mapping'? (keys: mapping,"
                        + " drop, others)");
        TableMapping schema = TableMapping.derive(
                Fixtures.config(Map.of("add-columns", Map.of("_schema", "${schema}"))),
                table(ORDERS),
                Fixtures.EXPRESSIONS);
        assertThat(schema.mapper(Fixtures.EXPRESSIONS)
                        .map(GenericRow.of(ORDERS, 1L, null, null, null, null, null))
                        .get(6))
                .as("a two-part name's schema is its first part")
                .isEqualTo("shop");
        assertThatThrownBy(() -> TableMapping.derive(
                        Fixtures.config(Map.of("add-columns", Map.of("_db", "${db}"))),
                        table(TableId.of("orders")),
                        Fixtures.EXPRESSIONS))
                .isInstanceOfSatisfying(PipeForgeException.class, e -> assertThat(e.params())
                        .containsEntry("reason", "_db: table orders has no db for ${db}"));
    }
}
