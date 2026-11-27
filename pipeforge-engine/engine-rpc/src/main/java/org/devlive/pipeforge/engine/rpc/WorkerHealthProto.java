/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.rpc;

import java.util.LinkedHashMap;
import java.util.Map;
import org.devlive.pipeforge.engine.api.WorkerHealth;
import org.devlive.pipeforge.engine.rpc.proto.HeapGuardStatus;
import org.devlive.pipeforge.engine.rpc.proto.LeakedClassLoader;
import org.devlive.pipeforge.engine.rpc.proto.RunDiskUsage;

/** {@link WorkerHealth} on the wire: in the heartbeat of a worker and the {@code WorkerInfo} of the master. */
public final class WorkerHealthProto {

    private WorkerHealthProto() {}

    public static org.devlive.pipeforge.engine.rpc.proto.WorkerHealth toProto(WorkerHealth health) {
        WorkerHealth.HeapGuard guard = health.heapGuard();
        var status = HeapGuardStatus.newBuilder()
                .setEnabled(guard.enabled())
                .setPausePercent(guard.pausePercent())
                .setFailPercent(guard.failPercent())
                .setPauses(health.heapGuardActions().getOrDefault("pause", 0L))
                .setFailures(health.heapGuardActions().getOrDefault("fail", 0L));
        if (guard.pausedRun() != null) {
            status.setPausedRun(guard.pausedRun());
        }
        var proto = org.devlive.pipeforge.engine.rpc.proto.WorkerHealth.newBuilder()
                .setHeapUsedBytes(health.heapUsedBytes())
                .setHeapMaxBytes(health.heapMaxBytes())
                .setHeapGuard(status)
                .setLeakedClassLoaders(health.leakedClassLoaders())
                .setDiskQuotaBytes(health.diskQuotaBytes());
        for (WorkerHealth.Leak leak : health.recentLeaks()) {
            proto.addRecentLeaks(LeakedClassLoader.newBuilder()
                    .setPlugin(leak.plugin())
                    .setRunId(leak.run())
                    .addAllHolders(leak.holders()));
        }
        health.jobDiskUsedBytes()
                .forEach((run, bytes) ->
                        proto.addRuns(RunDiskUsage.newBuilder().setRunId(run).setUsedBytes(bytes)));
        return proto.build();
    }

    /** The health in {@code proto}; {@link WorkerHealth#UNKNOWN} from a worker that did not report it. */
    public static WorkerHealth fromProto(org.devlive.pipeforge.engine.rpc.proto.WorkerHealth proto) {
        if (proto.equals(org.devlive.pipeforge.engine.rpc.proto.WorkerHealth.getDefaultInstance())) {
            return WorkerHealth.UNKNOWN;
        }
        HeapGuardStatus status = proto.getHeapGuard();
        Map<String, Long> actions = new LinkedHashMap<>();
        actions.put("pause", status.getPauses());
        actions.put("fail", status.getFailures());
        Map<String, Long> disk = new LinkedHashMap<>();
        proto.getRunsList().forEach(run -> disk.put(run.getRunId(), run.getUsedBytes()));
        return new WorkerHealth(
                proto.getHeapUsedBytes(),
                proto.getHeapMaxBytes(),
                actions,
                new WorkerHealth.HeapGuard(
                        status.getEnabled(),
                        status.getPausePercent(),
                        status.getFailPercent(),
                        status.getPausedRun().isEmpty() ? null : status.getPausedRun()),
                proto.getLeakedClassLoaders(),
                proto.getRecentLeaksList().stream()
                        .map(leak -> new WorkerHealth.Leak(leak.getPlugin(), leak.getRunId(), leak.getHoldersList()))
                        .toList(),
                proto.getDiskQuotaBytes(),
                disk);
    }
}
