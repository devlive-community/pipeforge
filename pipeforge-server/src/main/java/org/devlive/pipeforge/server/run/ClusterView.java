/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.run;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The cluster as the master sees it: the master and its registered workers, with their slots.
 *
 * @param slots the slots of all workers
 * @param slotsUsed the slots a run holds
 * @param usage {@code slotsUsed / slots}, from 0 to 1; 0 without slots
 */
public record ClusterView(
        Master master,
        List<MasterNode> masters,
        @Nullable Leadership leadership,
        List<Worker> workers,
        int slots,
        int slotsUsed,
        double usage) {

    public ClusterView {
        masters = List.copyOf(masters);
        workers = List.copyOf(workers);
    }

    /** The cluster of {@code master}, the only master it knows of, and {@code workers}, with the totals. */
    public static ClusterView of(Master master, List<Worker> workers) {
        return of(master, List.of(new MasterNode(master.address(), MasterRole.LEADER, null)), workers);
    }

    /** The cluster of {@code master} among {@code masters} and {@code workers}, with the totals. */
    public static ClusterView of(Master master, List<MasterNode> masters, List<Worker> workers) {
        int slots = workers.stream().mapToInt(w -> w.slots().size()).sum();
        int used = workers.stream().mapToInt(Worker::slotsUsed).sum();
        return new ClusterView(master, masters, null, workers, slots, used, slots == 0 ? 0 : (double) used / slots);
    }

    /** This view with the lease of the leading master, as the metastore has it. */
    public ClusterView withLeadership(@Nullable Leadership lease) {
        return new ClusterView(master, masters, lease, workers, slots, slotsUsed, usage);
    }

    /** What a master of the cluster is now. */
    public enum MasterRole {
        /** It leads: runs are submitted to it and workers register with it. */
        LEADER,
        /** It waits to take the lead over; it refuses calls. */
        STANDBY,
        /** It does not answer. */
        UNREACHABLE
    }

    /**
     * A master the server is configured with ({@code pipeforge.master.address}).
     *
     * @param problem why it does not answer, for an unreachable one
     */
    public record MasterNode(String address, MasterRole role, @Nullable String problem) {}

    /**
     * The lease of the leading master in the metastore.
     *
     * @param address where the leader is, as it registered
     * @param epoch the leader epoch: one more with every new leader
     * @param acquiredAt when the leader took the lease, the last failover
     * @param renewedAt when the leader last renewed it
     * @param released whether the leader gave it up and no standby took it over yet
     */
    public record Leadership(String address, long epoch, Instant acquiredAt, Instant renewedAt, boolean released) {}

    /**
     * @param address where the server reaches the master
     * @param version the engine version of the master
     * @param protocol the protocol version of the master
     * @param startedAt when the master started
     */
    public record Master(String address, String version, String protocol, Instant startedAt) {}

    /**
     * A worker.
     *
     * @param resourceGroup the group of workers it belongs to
     * @param taskHeapBytes the memory for tasks
     * @param tasksRunning the tasks running on it now
     * @param sinceHeartbeatMs the time since its last heartbeat
     * @param draining whether it takes no new tasks ({@code pipeforge cluster drain})
     * @param health how it is doing at its last heartbeat; {@code null} before it reported it
     */
    public record Worker(
            String id,
            String version,
            String rpcAddress,
            String dataAddress,
            Map<String, String> labels,
            String resourceGroup,
            int cpuCores,
            long taskHeapBytes,
            long networkBytes,
            long managedBytes,
            List<Slot> slots,
            int tasksRunning,
            long sinceHeartbeatMs,
            boolean draining,
            @Nullable WorkerHealth health) {

        public Worker {
            labels = Map.copyOf(labels);
            slots = List.copyOf(slots);
        }

        public int slotsUsed() {
            return (int) slots.stream().filter(Slot::allocated).count();
        }
    }

    /**
     * How a worker is doing.
     *
     * @param heapUsedBytes the heap in use, garbage included
     * @param heapMaxBytes the maximum heap
     * @param heapPercent {@code heapUsedBytes} in percent of {@code heapMaxBytes}, from 0 to 100
     * @param heapGuard what the heap guard is set to, the run it holds back and how often it acted
     * @param leakedClassLoaders the plugin class loaders that leaked since the worker started
     * @param recentLeaks the latest of them, newest first
     * @param diskQuotaBytes what one run may hold on the disk of the worker, or {@code null} without
     *     a quota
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
            recentLeaks = List.copyOf(recentLeaks);
            runs = List.copyOf(runs);
        }

        /** The health a worker reported, as the API shows it. */
        public static WorkerHealth of(org.devlive.pipeforge.engine.api.WorkerHealth health) {
            var guard = health.heapGuard();
            Long quota = health.diskQuotaBytes() > 0 ? health.diskQuotaBytes() : null;
            return new WorkerHealth(
                    health.heapUsedBytes(),
                    health.heapMaxBytes(),
                    health.heapPercent(),
                    new HeapGuardStatus(
                            guard.enabled(),
                            guard.pausePercent(),
                            guard.failPercent(),
                            guard.pausedRun(),
                            health.heapGuardActions().getOrDefault("pause", 0L),
                            health.heapGuardActions().getOrDefault("fail", 0L)),
                    health.leakedClassLoaders(),
                    health.recentLeaks().stream()
                            .map(l -> new LeakedClassLoader(l.plugin(), l.run(), l.holders()))
                            .toList(),
                    quota,
                    health.jobDiskUsedBytes().entrySet().stream()
                            .map(e -> new RunDiskUsage(
                                    e.getKey(),
                                    e.getValue(),
                                    quota == null ? null : Math.min(100, (int) (e.getValue() * 100 / quota))))
                            .toList());
        }
    }

    /**
     * The heap guard of a worker.
     *
     * @param enabled whether it runs at all ({@code worker.heap-guard.enabled})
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
            holders = List.copyOf(holders);
        }
    }

    /**
     * What a run holds on the disk of a worker.
     *
     * @param usedBytes its work directories and task logs
     * @param quotaPercent {@code usedBytes} in percent of the quota, from 0 to 100; {@code null}
     *     without a quota
     */
    public record RunDiskUsage(String run, long usedBytes, @Nullable Integer quotaPercent) {}

    /**
     * A slot of a worker.
     *
     * @param job the job whose run holds it, or {@code null} when it is free
     */
    public record Slot(int index, boolean allocated, @Nullable String job) {}
}
