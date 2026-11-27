/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.devlive.pipeforge.e2e.chaos.ChaosPlan;
import org.devlive.pipeforge.e2e.chaos.Target;
import org.junit.jupiter.api.Test;

/** The plan of the recovery scenario: its timing, the kinds of targets and that it covers them all. */
class ChaosRecoveryPlanTest {

    static List<Target> targets() {
        List<Target> targets = new ArrayList<>();
        for (int n = 1; n <= 3; n++) {
            targets.add(Target.process("worker-" + n));
            targets.add(Target.link("masters->worker-" + n));
            targets.add(Target.link("workers->worker-" + n));
            targets.add(Target.link("worker-" + n + "->master-1"));
            targets.add(Target.link("worker-" + n + "->master-2"));
        }
        for (int i = 0; i < 3; i++) {
            targets.add(Target.process("leader"));
            targets.add(Target.storage("checkpoints"));
        }
        return targets;
    }

    @Test
    void namesTheKindOfEveryTarget() {
        assertThat(targets().stream()
                        .map(t -> ChaosRecoveryIT.category(t.name()))
                        .collect(Collectors.toSet()))
                .isEqualTo(Set.copyOf(ChaosRecoveryIT.CATEGORIES));
        assertThat(ChaosRecoveryIT.category("worker-2")).isEqualTo("worker");
        assertThat(ChaosRecoveryIT.category("worker-2->master-1")).isEqualTo("worker->master");
        assertThat(ChaosRecoveryIT.category("masters->worker-2")).isEqualTo("master->worker");
        assertThat(ChaosRecoveryIT.category("workers->worker-2")).isEqualTo("worker<->worker");
    }

    @Test
    void theNightlyRunIsTwentyMinutesAndShorterRunsScaleDown() {
        assertThat(ChaosRecoveryIT.settings(Duration.ofMinutes(20))).isSameAs(ChaosPlan.NIGHTLY);
        ChaosPlan.Settings four = ChaosRecoveryIT.settings(Duration.ofMinutes(4));
        assertThat(four.minGap()).isEqualTo(Duration.ofSeconds(12));
        assertThat(four.maxGap()).isEqualTo(Duration.ofSeconds(36));
        assertThat(four.minFault()).isEqualTo(Duration.ofSeconds(10));
        assertThat(four.maxFault()).isEqualTo(Duration.ofSeconds(20));
        assertThat(ChaosRecoveryIT.settings(Duration.ofMinutes(1)).minGap()).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void picksTheFirstPlanThatCoversEveryKindTheSameEveryTime() {
        for (Duration length : List.of(Duration.ofMinutes(4), Duration.ofMinutes(20))) {
            ChaosPlan plan = ChaosRecoveryIT.covering(42, ChaosRecoveryIT.settings(length), targets());
            assertThat(plan.seed()).isGreaterThanOrEqualTo(42);
            assertThat(plan.injections().stream()
                            .map(i -> ChaosRecoveryIT.category(i.target()))
                            .collect(Collectors.toSet()))
                    .containsAll(ChaosRecoveryIT.CATEGORIES);
            assertThat(ChaosRecoveryIT.covering(42, ChaosRecoveryIT.settings(length), targets()))
                    .isEqualTo(plan);
            assertThat(plan.injections().get(plan.injections().size() - 1).atMs())
                    .isLessThan(length.toMillis());
        }
        // a run too short for six faults has no such plan
        assertThatThrownBy(() -> ChaosRecoveryIT.covering(
                        1,
                        new ChaosPlan.Settings(
                                Duration.ofSeconds(30),
                                Duration.ofSeconds(10),
                                Duration.ofSeconds(10),
                                Duration.ofSeconds(10),
                                Duration.ofSeconds(10)),
                        targets()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("make the run longer");
    }
}
