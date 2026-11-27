/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WorkerHealthTest {

    @Test
    void measuresTheHeapInPercent() {
        assertThat(health(512, 1024).heapPercent()).isEqualTo(50);
        assertThat(health(2048, 1024).heapPercent()).isEqualTo(100);
        assertThat(health(512, 0).heapPercent()).isZero();
        assertThat(WorkerHealth.UNKNOWN.heapPercent()).isZero();
    }

    @Test
    void keepsTheOrderOfTheRunsAndCopiesWhatItIsGiven() {
        Map<String, Long> disk = new LinkedHashMap<>();
        disk.put("b", 1L);
        disk.put("a", 2L);
        List<String> holders = new ArrayList<>(List.of("thread x"));
        WorkerHealth health = new WorkerHealth(
                0,
                0,
                Map.of(),
                WorkerHealth.HeapGuard.OFF,
                1,
                List.of(new WorkerHealth.Leak("p@1", "r", holders)),
                0,
                disk);
        disk.put("c", 3L);
        holders.clear();
        assertThat(health.jobDiskUsedBytes().keySet()).containsExactly("b", "a");
        assertThat(health.recentLeaks().get(0).holders()).containsExactly("thread x");
        assertThatThrownBy(() -> health.jobDiskUsedBytes().put("d", 4L))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    private static WorkerHealth health(long used, long max) {
        return new WorkerHealth(used, max, Map.of(), WorkerHealth.HeapGuard.OFF, 0, List.of(), 0, Map.of());
    }
}
