/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.client;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * How a worker is doing at its last heartbeat.
 *
 * @param heapUsedBytes the heap in use, garbage included
 * @param heapMaxBytes the maximum heap
 * @param heapPercent the heap in use in percent of the maximum, from 0 to 100
 * @param heapGuard the heap guard: its settings, the run it holds back and how often it acted
 * @param leakedClassLoaders the plugin class loaders that leaked since the worker started
 * @param recentLeaks the latest of them, newest first
 * @param diskQuotaBytes what one run may hold on the disk of the worker; {@code null} without a quota
 * @param runs what each run with running tasks holds on the disk of the worker
 */
public record WorkerHealth(
        long heapUsedBytes,
        long heapMaxBytes,
        int heapPercent,
        HeapGuardStatus heapGuard,
        long leakedClassLoaders,
        List<LeakedClassLoader> recentLeaks,
        @Nullable Long diskQuotaBytes,
        List<RunDiskUsage> runs) {

    public WorkerHealth {
        recentLeaks = recentLeaks == null ? List.of() : List.copyOf(recentLeaks);
        runs = runs == null ? List.of() : List.copyOf(runs);
    }

    /**
     * The heap guard of a worker.
     *
     * @param enabled whether it runs at all
     * @param pausePercent the heap use at which the run holding the most memory stops reading
     * @param failPercent the heap use at which that run fails once it lasted
     * @param pausedRun the run that stopped reading now, or {@code null}
     * @param pauses how often a run stopped reading since the worker started
     * @param failures how often a run failed for the heap since the worker started
     */
    public record HeapGuardStatus(
            boolean enabled,
            int pausePercent,
            int failPercent,
            @Nullable String pausedRun,
            long pauses,
            long failures) {}

    /**
     * A plugin class loader that was not collected after its run ended.
     *
     * @param plugin {@code id@version} of the plugin
     * @param run the run it was loaded for
     * @param holders the threads that hold it, with how; empty when a static cache or a JVM-wide
     *     registration of the plugin does
     */
    public record LeakedClassLoader(String plugin, String run, List<String> holders) {

        public LeakedClassLoader {
            holders = holders == null ? List.of() : List.copyOf(holders);
        }
    }

    /**
     * What a run holds on the disk of a worker.
     *
     * @param usedBytes its work directories and task logs
     * @param quotaPercent {@code usedBytes} in percent of the quota; {@code null} without a quota
     */
    public record RunDiskUsage(String run, long usedBytes, @Nullable Integer quotaPercent) {}
}
