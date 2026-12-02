/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.expression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.devlive.pipeforge.api.expression.FilterExpression.Call;
import org.devlive.pipeforge.api.expression.FilterExpression.Column;
import org.devlive.pipeforge.api.expression.FilterExpression.Literal;
import org.devlive.pipeforge.api.type.DataTypes;
import org.junit.jupiter.api.Test;

class FilterExpressionTest {

    @Test
    void listsTheColumnsItReadsOnceInOrder() {
        Column id = new Column("id", DataTypes.INT64());
        Column name = new Column("name", DataTypes.STRING());
        FilterExpression condition = new Call(
                "OR",
                List.of(
                        new Call(">", List.of(id, new Literal(5L, DataTypes.INT64())), DataTypes.BOOLEAN()),
                        new Call("IS NULL", List.of(name), DataTypes.BOOLEAN()),
                        new Call("=", List.of(id, new Literal(null, DataTypes.INT64())), DataTypes.BOOLEAN())),
                DataTypes.BOOLEAN());
        assertThat(condition.columns()).containsExactly("id", "name");
        assertThat(new Literal("x", DataTypes.STRING()).columns()).isEmpty();
        assertThat(condition.type()).isEqualTo(DataTypes.BOOLEAN());
    }

    @Test
    void copiesItsArgumentsAndRefusesMissingParts() {
        List<FilterExpression> args = new ArrayList<>(List.of(new Column("id", DataTypes.INT64())));
        Call call = new Call("NOT", args, DataTypes.BOOLEAN());
        args.clear();
        assertThat(call.args()).hasSize(1);
        assertThatThrownBy(() -> new Column(null, DataTypes.INT64())).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Column("id", null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Literal(1, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Call(null, List.of(), DataTypes.BOOLEAN()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Call("NOT", List.of(), null)).isInstanceOf(NullPointerException.class);
    }
}
