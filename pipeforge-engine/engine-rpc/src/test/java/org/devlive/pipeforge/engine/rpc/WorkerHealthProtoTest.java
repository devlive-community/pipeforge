/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.rpc;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.engine.api.WorkerHealth;
import org.junit.jupiter.api.Test;

class WorkerHealthProtoTest {

    @Test
    void goesOverTheWireAndBack() throws Exception {
        Map<String, Long> disk = new LinkedHashMap<>();
        disk.put("run-b", 2048L);
        disk.put("run-a", 1024L);
        WorkerHealth health = new WorkerHealth(
                900,
                1000,
                Map.of("pause", 3L, "fail", 1L),
                new WorkerHealth.HeapGuard(true, 85, 92, "run-b"),
                12,
                List.of(
                        new WorkerHealth.Leak(
                                "jdbc@0.1.0", "run-0", List.of("thread pool-1 (its context class loader)")),
                        new WorkerHealth.Leak("kafka@0.1.0", "run-9", List.of())),
                4096,
                disk);
        var proto = WorkerHealthProto.toProto(health);
        var parsed = org.devlive.pipeforge.engine.rpc.proto.WorkerHealth.parseFrom(proto.toByteArray());

        WorkerHealth back = WorkerHealthProto.fromProto(parsed);
        assertThat(back).isEqualTo(health);
        assertThat(back.jobDiskUsedBytes().keySet()).containsExactly("run-b", "run-a");
        assertThat(back.heapPercent()).isEqualTo(90);
    }

    @Test
    void aWorkerWithoutHealthReportsNothingKnown() {
        assertThat(WorkerHealthProto.fromProto(
                        org.devlive.pipeforge.engine.rpc.proto.WorkerHealth.getDefaultInstance()))
                .isSameAs(WorkerHealth.UNKNOWN);
        // a guard that holds no run back has no paused run on the wire
        var idle = WorkerHealthProto.toProto(new WorkerHealth(
                1, 2, Map.of(), new WorkerHealth.HeapGuard(false, 85, 92, null), 0, List.of(), 0, Map.of()));
        assertThat(idle.getHeapGuard().getPausedRun()).isEmpty();
        assertThat(WorkerHealthProto.fromProto(idle).heapGuard().pausedRun()).isNull();
        assertThat(WorkerHealthProto.fromProto(idle).heapGuardActions())
                .containsEntry("pause", 0L)
                .containsEntry("fail", 0L);
    }
}
