/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.devlive.pipeforge.api.capability.SupportsSaveMode;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.TestComponents;
import org.junit.jupiter.api.Test;

/** The planner asks sinks with save modes what they would run, and keeps it in the plan. */
class SaveModePlanningTest {

    static JobPlan plan(String sink) {
        return TestComponents.plan("version: 1\nname: copy\nsource:\n  - { id: src, type: fake }\n"
                + "sink:\n  - { id: out, type: " + sink + " }\n");
    }

    static PlannedNode out(JobPlan plan) {
        return plan.node("out").orElseThrow();
    }

    @Test
    void aMissingTableIsCreatedByDefault() {
        PlannedNode out = out(plan("tables"));
        assertThat(out.saveModes()).singleElement().satisfies(table -> {
            assertThat(table.table()).hasToString("dw.orders");
            assertThat(table.exists()).isFalse();
            assertThat(table.statements())
                    .extracting(SupportsSaveMode.Statement::action)
                    .containsExactly(SupportsSaveMode.Action.CREATE);
            assertThat(table.statements().get(0).text()).startsWith("CREATE TABLE dw.orders (");
        });
    }

    @Test
    void theModesComeFromTheOptionsOfTheSink() {
        PlannedNode out = out(plan("tables, exists: true, save-mode: RECREATE, data-save-mode: TRUNCATE"));
        assertThat(out.saveModes().get(0).statements())
                .as("a recreated table is empty already")
                .extracting(SupportsSaveMode.Statement::action)
                .containsExactly(SupportsSaveMode.Action.DROP, SupportsSaveMode.Action.CREATE);
        assertThat(out(plan("tables, exists: true, data-save-mode: truncate"))
                        .saveModes()
                        .get(0)
                        .statements())
                .as("modes are read without regard to case")
                .extracting(SupportsSaveMode.Statement::action)
                .containsExactly(SupportsSaveMode.Action.TRUNCATE);
        assertThat(out(plan("tables, exists: true")).saveModes().get(0).statements())
                .as("an existing table is kept as it is")
                .isEmpty();
    }

    @Test
    void whatTheSinkRefusesFailsThePlan() {
        assertThatThrownBy(() -> plan("tables, exists: true, save-mode: ERROR_IF_EXISTS"))
                .isInstanceOfSatisfying(
                        PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.TABLE_EXISTS))
                .hasMessageContaining("PF-META-0003");
        assertThatThrownBy(() -> plan("tables, exists: true, rows: 3, data-save-mode: ERROR_IF_NOT_EMPTY"))
                .hasMessageContaining("PF-META-0004");
        assertThatThrownBy(() -> plan("tables, save-mode: IGNORE")).hasMessageContaining("PF-META-0001");
        assertThatThrownBy(() -> plan("tables, save-mode: KEEP"))
                .as("an unknown mode")
                .hasMessageContaining("save-mode");
    }

    @Test
    void theWarningsOfTheSinkAreWarningsOfThePlan() {
        JobPlan plan = TestComponents.plan("version: 1\nname: copy\nsource:\n  - { id: src, type: events }\n"
                + "sink:\n  - { id: out, type: tables }\n");
        assertThat(plan.warnings())
                .contains("node 'out', table dw.orders: column 'channel' has no length and is created as TEXT");
    }

    @Test
    void sinksWithoutTheCapabilityHaveNoSaveModes() {
        assertThat(out(plan("console")).saveModes()).isEmpty();
        assertThatThrownBy(() -> plan("console, save-mode: RECREATE"))
                .as("a sink that does not prepare tables does not take the option")
                .hasMessageContaining("save-mode");
    }
}
