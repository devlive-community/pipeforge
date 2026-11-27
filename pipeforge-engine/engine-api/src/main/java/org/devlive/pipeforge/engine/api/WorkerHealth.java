/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.api;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * How a worker is doing, as its last heartbeat reported it: its heap, what its heap guard did,
 * the plugin class loaders that leaked and what each run holds on its disk. The worker metrics of
 * the metric catalog ({@code scope: worker}) are the number components of this record.
 *
 * @param heapUsedBytes the heap in use, garbage included
 * @param heapMaxBytes the maximum heap; its committed size when the JVM has no maximum
 * @param heapGuardActions how often the heap guard acted since the worker started, by action:
 *     {@code pause} (a run stopped reading) and {@code fail} (a run's tasks failed)
 * @param heapGuard what the heap guard is set to and doing now
 * @param leakedClassLoaders the plugin class loaders reported as leaked since the worker started
 * @param recentLeaks the latest of them, newest first; at most {@link #RECENT_LEAKS}
 * @param diskQuotaBytes what one run may hold on the disk of the worker; 0 without a quota
 * @param jobDiskUsedBytes what each run with running tasks holds on the disk of the worker
 */
public record WorkerHealth(
        long heapUsedBytes,
        long heapMaxBytes,
        Map<String, Long> heapGuardActions,
        HeapGuard heapGuard,
        long leakedClassLoaders,
        List<Leak> recentLeaks,
        long diskQuotaBytes,
        Map<String, Long> jobDiskUsedBytes) {

    /** The leaks a heartbeat carries at most. */
    public static final int RECENT_LEAKS = 10;

    /** Nothing known yet: a worker that has not reported its health. */
    public static final WorkerHealth UNKNOWN =
            new WorkerHealth(0, 0, Map.of(), HeapGuard.OFF, 0, List.of(), 0, Map.of());

    public WorkerHealth {
        heapGuardActions = Map.copyOf(heapGuardActions);
        Objects.requireNonNull(heapGuard, "heapGuard");
        recentLeaks = List.copyOf(recentLeaks);
        // the order of the runs is kept: the order the worker reported them in
        jobDiskUsedBytes = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(jobDiskUsedBytes));
    }

    /**
     * The heap guard of the worker.
     *
     * @param enabled whether it runs at all
     * @param pausePercent the heap use at which the run holding the most stops reading
     * @param failPercent the heap use at which that run fails once it lasted
     * @param pausedRun the run whose sources are held back now, or {@code null}
     */
    public record HeapGuard(boolean enabled, int pausePercent, int failPercent, @Nullable String pausedRun) {

        /** A guard that never acts. */
        public static final HeapGuard OFF = new HeapGuard(false, 0, 0, null);
    }

    /**
     * A plugin class loader that was not collected after its run ended.
     *
     * @param plugin {@code id@version} of its plugin
     * @param run the run it was loaded for
     * @param holders the threads that hold it, with how; empty when a static cache or a JVM-wide
     *     registration does
     */
    public record Leak(String plugin, String run, List<String> holders) {

        public Leak {
            holders = List.copyOf(holders);
        }
    }

    /** The heap in use in percent of the maximum, from 0 to 100; 0 without a maximum. */
    public int heapPercent() {
        return heapMaxBytes <= 0 ? 0 : (int) Math.min(100, heapUsedBytes * 100 / heapMaxBytes);
    }
}
