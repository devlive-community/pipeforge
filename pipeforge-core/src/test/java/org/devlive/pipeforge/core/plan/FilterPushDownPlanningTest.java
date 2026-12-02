/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.ZoneId;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.core.TestComponents;
import org.devlive.pipeforge.core.explain.PlanExplainer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The conditions of a filter right after a source, offered to the source while planning. */
class FilterPushDownPlanningTest {

    static final TableId ORDERS = TableId.parse("demo.orders");

    static JobPlan plan(String source, String transforms, String sinks) {
        return TestComponents.plan("version: 1\nname: p\nsource: [{ id: src, type: " + source
                + ", table: demo.orders }]\ntransform: [" + transforms + "]\nsink: [" + sinks + "]");
    }

    @BeforeEach
    void forget() {
        TestComponents.OFFERED.clear();
    }

    @Test
    void theSourceAppliesThePartsItAccepts() {
        JobPlan plan = plan(
                "pushing",
                "{ id: keep, type: keep, condition: \"amount > 10 AND UPPER(name) = 'ADA' AND RAND() < 2"
                        + " AND id <> 3\" }",
                "{ id: out, type: console }");
        PushedFilter pushed = plan.node("src").orElseThrow().pushedFilters().get(ORDERS);
        assertThat(pushed).isNotNull();
        assertThat(pushed.condition()).startsWith("amount > 10");
        assertThat(pushed.applied())
                .extracting(PushedFilter::text)
                .containsExactly("(`amount` > 10.00)", "(`id` <> 3)");
        assertThat(TestComponents.OFFERED)
                .as("RAND() is not deterministic: not offered")
                .containsExactly(
                        "demo.orders: (`amount` > 10.00)",
                        "demo.orders: (UPPER(`name`) = 'ADA')",
                        "demo.orders: (`id` <> 3)");
        assertThat(PlanExplainer.text(plan))
                .contains("Pushed to sources (the filter still tests every row)")
                .contains("[src]  demo.orders  (`amount` > 10.00)");
        assertThat(PlanExplainer.json(plan)).contains("\"pushedFilters\"").contains("(`id` <> 3)");
    }

    @Test
    void nothingIsPushedWhenAnotherNodeReadsTheSourceOrTheSourceCannot() {
        JobPlan shared = plan(
                "pushing",
                "{ id: keep, type: keep, condition: \"amount > 10\" }",
                "{ id: out, type: console }, { id: raw, type: console, inputs: [src] }");
        assertThat(shared.node("src").orElseThrow().pushedFilters())
                .as("the other sink must see every row")
                .isEmpty();
        assertThat(PlanExplainer.text(shared)).doesNotContain("Pushed to sources");

        assertThat(plan("fake", "{ id: keep, type: keep, condition: \"amount > 10\" }", "{ id: out, type: console }")
                        .node("src")
                        .orElseThrow()
                        .pushedFilters())
                .isEmpty();
        assertThat(plan(
                                "pushing",
                                "{ id: keep, type: keep, condition: \"UPPER(name) = 'A'\" }",
                                "{ id: out, type: console }")
                        .node("src")
                        .orElseThrow()
                        .pushedFilters())
                .as("the source accepts no part")
                .isEmpty();
    }

    @Test
    void everyInstanceOffersTheSamePartsAgain() {
        JobPlan plan = plan(
                "pushing",
                "{ id: keep, type: keep, condition: \"amount > 10 AND id = 2\" }",
                "{ id: out, type: console }");
        PlannedNode source = plan.node("src").orElseThrow();
        TestComponents.OFFERED.clear();
        PushedFilter.offer(new TestComponents.PushingSourceProbe().source(source), source, ZoneId.of("UTC"));
        assertThat(TestComponents.OFFERED)
                .containsExactly("demo.orders: (`amount` > 10.00)", "demo.orders: (`id` = 2)");
    }
}
