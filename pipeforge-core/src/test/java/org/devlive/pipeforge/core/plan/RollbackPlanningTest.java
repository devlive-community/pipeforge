/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.devlive.pipeforge.api.capability.SupportsRollback;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.TestComponents;
import org.devlive.pipeforge.core.explain.PlanExplainer;
import org.junit.jupiter.api.Test;

/** {@code on-failure} and {@code rollback.*} of sinks, as the planner checks and explains them. */
class RollbackPlanningTest {

    static JobPlan plan(String sink, String source) {
        return TestComponents.plan("version: 1\nname: r\nsource: [{ id: src, type: " + source
                + ", table: demo.orders }]\n" + "sink: [" + sink + "]");
    }

    static JobPlan plan(String sink) {
        return plan(sink, "fake");
    }

    @Test
    void choosesTheStrategyOfASinkThatRollsBack() {
        JobPlan chosen = plan("{ id: out, type: staged, on-failure: rollback }");
        SinkRollback rollback = chosen.node("out").orElseThrow().rollback();
        assertThat(rollback).isNotNull();
        assertThat(rollback.mode()).as("the first it supports").isEqualTo(SupportsRollback.Mode.STAGING_SWAP);
        assertThat(rollback.keepStaging()).isEqualTo(Duration.ofHours(24));
        assertThat(chosen.node("out").orElseThrow().config().keys())
                .as("the plugin does not get the engine's options")
                .doesNotContain("on-failure");

        JobPlan written = plan("{ id: out, type: staged, on-failure: rollback, rollback: { strategy: delete-by-run,"
                + " keep-staging: 2h } }");
        assertThat(written.node("out").orElseThrow().rollback())
                .isEqualTo(new SinkRollback(SupportsRollback.Mode.DELETE_BY_RUN, Duration.ofHours(2)));
        assertThat(PlanExplainer.text(written))
                .contains("Failure handling")
                .contains("on-failure=rollback")
                .contains("strategy=delete-by-run");
        assertThat(PlanExplainer.json(written)).contains("\"rollback\"").contains("\"strategy\" : \"delete-by-run\"");

        assertThat(plan("{ id: out, type: staged }").node("out").orElseThrow().rollback())
                .as("keep by default")
                .isNull();
        assertThat(PlanExplainer.text(plan("{ id: out, type: staged }"))).doesNotContain("Failure handling");
    }

    @Test
    void refusesWhatTheSinkOrTheJobCannotDoAndWarnsAboutSinksWithoutRollback() {
        assertThatThrownBy(() -> plan(
                        "{ id: out, type: staged, on-failure: rollback, rollback.strategy:" + " partition-overwrite }"))
                .isInstanceOfSatisfying(PipeForgeException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.ROLLBACK_UNSUPPORTED);
                    assertThat(e.params()).containsEntry("mode", "partition-overwrite");
                });
        assertThatThrownBy(() -> plan("{ id: out, type: staged, on-failure: undo }"))
                .isInstanceOfSatisfying(
                        PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.OPTION_INVALID));
        assertThatThrownBy(() -> plan("{ id: out, type: staged, on-failure: rollback }", "events"))
                .isInstanceOfSatisfying(PipeForgeException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.OPTION_INVALID);
                    assertThat(e.getMessage()).contains("streaming job");
                });

        JobPlan kept = plan("{ id: out, type: console, on-failure: rollback }");
        assertThat(kept.node("out").orElseThrow().rollback()).isNull();
        assertThat(kept.warnings()).anyMatch(w -> w.startsWith("node 'out' cannot roll back"));
    }
}
