/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.expressions.pushdown;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;
import org.devlive.pipeforge.api.expression.FilterExpression;
import org.devlive.pipeforge.api.expression.FilterExpression.Call;
import org.devlive.pipeforge.api.expression.FilterExpression.Column;
import org.devlive.pipeforge.api.expression.FilterExpression.Literal;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.expressions.ExpressionEngine;
import org.devlive.pipeforge.expressions.InputSchema;
import org.junit.jupiter.api.Test;

class FilterTreesTest {

    static final ExpressionEngine ENGINE = new ExpressionEngine();
    static final InputSchema SCHEMA = InputSchema.of(List.of(
            org.devlive.pipeforge.api.table.Column.of("id", DataTypes.INT32().notNull()),
            org.devlive.pipeforge.api.table.Column.of("name", DataTypes.STRING(20)),
            org.devlive.pipeforge.api.table.Column.of("amount", DataTypes.DECIMAL(10, 2)),
            org.devlive.pipeforge.api.table.Column.of("tags", DataTypes.ARRAY(DataTypes.STRING()))));

    static List<FilterExpression> parts(String condition) {
        return FilterTrees.conjuncts(ENGINE.analyze(condition, SCHEMA), SCHEMA);
    }

    @Test
    void splitsTheTopLevelAndIntoTypedParts() {
        List<FilterExpression> parts = parts("id > 5 AND (name = 'a' OR name IS NULL) AND amount BETWEEN 1 AND 2");
        assertThat(parts).hasSize(4);
        assertThat(parts.get(0))
                .as("the INT32 column is compared as it is; the literal has its own type")
                .isEqualTo(new Call(
                        ">",
                        List.of(
                                new Column("id", DataTypes.INT32().notNull()),
                                new Literal(5, DataTypes.INT32().notNull())),
                        DataTypes.BOOLEAN().notNull()));
        assertThat(parts.get(1)).isInstanceOfSatisfying(Call.class, or -> {
            assertThat(or.function()).isEqualTo("OR");
            assertThat(or.columns()).containsExactly("name");
        });
        assertThat(parts.get(2)).as("BETWEEN is two comparisons").isInstanceOfSatisfying(Call.class, c -> assertThat(
                        c.function())
                .isEqualTo(">="));
    }

    @Test
    void wideningConversionsAreLeftOutAndOthersKept() {
        Call compared = (Call) parts("amount > 10.555").get(0);
        assertThat(compared.args().get(0))
                .as("DECIMAL(10, 2) widened to compare with DECIMAL(5, 3): the column as it is")
                .isEqualTo(new Column("amount", DataTypes.DECIMAL(10, 2)));
        assertThat(((Literal) compared.args().get(1)).value()).isEqualTo(new BigDecimal("10.555"));
        Call cast = (Call) ((Call) parts("CAST(name AS INT) = 3").get(0)).args().get(0);
        assertThat(cast.function()).isEqualTo("CAST");
        assertThat(cast.type().nullable()).isEqualTo(DataTypes.INT32());
    }

    @Test
    void partsThatAreNotDeterministicOrReadMoreThanColumnsAreLeftOut() {
        assertThat(parts("id = 1 AND RAND() < 0.5 AND $table = 'x' AND tags[1] = 'a' AND TRY_CAST(name AS INT) = 1"))
                .extracting(FilterExpression::columns)
                .containsExactly(List.of("id"));
        assertThat(parts("UPPER(name) LIKE 'A%' AND COALESCE(amount, 0) > 1 AND id IN (1, 2) AND NOT id = 3"))
                .extracting(p -> ((Call) p).function())
                .containsExactly("LIKE", ">", "IN", "NOT");
        assertThat(((Call) ((Call) parts("UPPER(name) = 'A'").get(0)).args().get(0)).function())
                .isEqualTo("UPPER");
        assertThat(parts("RAND() < 2")).isEmpty();
    }
}
