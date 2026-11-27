/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.master;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.engine.rpc.ExecutionAttemptId;
import org.devlive.pipeforge.engine.rpc.TaskState;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The workers of a cluster as the master knows them: who registered, when each last sent a
 * heartbeat, which slots it has and what runs in them. A worker that sends no heartbeat for the
 * heartbeat timeout is removed, and the listeners learn about it with {@link
 * ErrorCode#WORKER_LOST}.
 *
 * <p>The state changes only through the methods of this class, one at a time; the gRPC service and
 * the job masters call it from their own threads.
 */
public final class ResourceManager {

    private static final Logger LOG = LoggerFactory.getLogger(ResourceManager.class);

    /**
     * How workers prove that they live.
     *
     * @param heartbeatInterval how often a worker sends a heartbeat
     * @param heartbeatTimeout after how long without one a worker counts as lost
     * @param leaderEpoch the epoch of this master at the start; 1 while there is one master, and
     *     replaced through {@link ResourceManager#leaderEpoch(long)} when it wins an election
     */
    public record Settings(Duration heartbeatInterval, Duration heartbeatTimeout, long leaderEpoch) {
        public static final Settings DEFAULTS = new Settings(Duration.ofSeconds(5), Duration.ofSeconds(30), 1);

        public Settings {
            if (heartbeatInterval.isNegative()
                    || heartbeatInterval.isZero()
                    || heartbeatTimeout.compareTo(heartbeatInterval) <= 0) {
                throw new IllegalArgumentException(
                        "The heartbeat timeout must be longer than the positive heartbeat interval");
            }
        }
    }

    /**
     * What a worker tells about itself when it registers.
     *
     * @param rpcAddress where the master calls the worker, {@code host:port}
     * @param dataAddress where other workers fetch its data, {@code host:port}
     * @param slots how many tasks it runs at the same time
     * @param publicKey the X25519 key that sensitive options are sealed for
     * @param previousWorkerId the ID it had before, when it registers again
     */
    @SuppressWarnings("ArrayRecordComponent") // copied in and out, never shared
    public record WorkerSpec(
            String engineVersion,
            String rpcAddress,
            String dataAddress,
            Resources resources,
            int slots,
            Map<String, String> labels,
            String resourceGroup,
            byte[] publicKey,
            @Nullable String previousWorkerId) {

        public WorkerSpec {
            Objects.requireNonNull(rpcAddress, "rpcAddress");
            if (slots < 1) {
                throw new IllegalArgumentException("A worker offers at least one slot, not " + slots);
            }
            labels = Map.copyOf(labels);
            publicKey = publicKey.clone();
        }

        @Override
        public byte[] publicKey() {
            return publicKey.clone();
        }
    }

    /** The resources of a worker: cores and the memory for tasks, the network and managed state. */
    public record Resources(int cpuCores, long taskHeapBytes, long networkBytes, long managedBytes) {}

    /** One slot as the worker reports it. */
    public record Slot(int index, boolean allocated, @Nullable String jobId, @Nullable String allocationId) {
        public static Slot free(int index) {
            return new Slot(index, false, null, null);
        }
    }

    /** A task a worker runs. */
    public record RunningTask(ExecutionAttemptId id, TaskState state) {}

    /** The answer to a registration. */
    public record Registration(
            String workerId, long leaderEpoch, Duration heartbeatInterval, Duration heartbeatTimeout) {}

    /** The answer to a heartbeat: {@code reregister} when this master does not know the worker. */
    public record HeartbeatAck(long leaderEpoch, boolean reregister) {}

    /** A free slot of a worker. */
    public record FreeSlot(String workerId, String rpcAddress, String dataAddress, int index) {}

    /** A registered worker, as seen at one moment. */
    public record Worker(
            String id,
            WorkerSpec spec,
            List<Slot> slots,
            List<RunningTask> tasks,
            Duration sinceHeartbeat,
            boolean draining,
            org.devlive.pipeforge.engine.api.WorkerHealth health) {

        /** A worker that takes new tasks and has not reported its health. */
        public Worker(String id, WorkerSpec spec, List<Slot> slots, List<RunningTask> tasks, Duration sinceHeartbeat) {
            this(id, spec, slots, tasks, sinceHeartbeat, false, org.devlive.pipeforge.engine.api.WorkerHealth.UNKNOWN);
        }

        public long freeSlots() {
            return slots.stream().filter(s -> !s.allocated()).count();
        }
    }

    /** A worker that was removed because it sent no heartbeat. */
    public record WorkerLost(String workerId, String rpcAddress, List<RunningTask> tasks, PipeForgeException error) {}

    /** Learns about lost workers, e.g. a job master whose tasks ran there. */
    @FunctionalInterface
    public interface Listener {
        void workerLost(WorkerLost lost);
    }

    /** How long a reservation of the master waits for the worker to report it. */
    static final Duration PENDING = Duration.ofSeconds(60);

    private static final class Entry {
        final String id;
        final WorkerSpec spec;
        List<Slot> slots;
        /** Reservations of the master that the worker has not reported yet: index to deadline. */
        final Map<Integer, Long> pending = new LinkedHashMap<>();

        List<RunningTask> tasks = List.of();
        org.devlive.pipeforge.engine.api.WorkerHealth health = org.devlive.pipeforge.engine.api.WorkerHealth.UNKNOWN;
        long lastHeartbeat;

        Entry(String id, WorkerSpec spec, long now) {
            this.id = id;
            this.spec = spec;
            this.lastHeartbeat = now;
            List<Slot> free = new ArrayList<>();
            for (int i = 0; i < spec.slots(); i++) {
                free.add(Slot.free(i));
            }
            this.slots = List.copyOf(free);
        }
    }

    private final Settings settings;
    /** The epoch of this master's leadership, which its answers carry; starts at the settings' one. */
    private volatile long leaderEpoch;
    /** Until when, by {@link #nanoTime}, no slots are offered after taking over; 0 when there is no wait. */
    private volatile long settledAt;

    private final LongSupplier nanoTime;
    private final Map<String, Entry> workers = new LinkedHashMap<>();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    /** Workers that take no new tasks, by ID; kept while they register again. */
    private final java.util.Set<String> draining = new java.util.HashSet<>();

    public ResourceManager(Settings settings) {
        this(settings, System::nanoTime);
    }

    ResourceManager(Settings settings, LongSupplier nanoTime) {
        this.settings = settings;
        this.leaderEpoch = settings.leaderEpoch;
        this.nanoTime = nanoTime;
    }

    /**
     * Leads with a new epoch, after this master won an election: workers learn it from the next
     * answer and reject requests of the masters before.
     *
     * <p>After an earlier leader (an epoch above 1), the tasks it deployed may still run on workers
     * that have not registered with this master yet, and write to the same targets as the runs that
     * go on here from their checkpoints. Such a worker cancels them a heartbeat timeout after its
     * leader stopped answering, at the latest, or when it registers here. So for a heartbeat timeout
     * and interval this master offers no slots: runs wait in the queue rather than start next to the
     * tasks of the leader before.
     */
    public void leaderEpoch(long epoch) {
        if (epoch > 1) {
            long settled = nanoTime.getAsLong()
                    + settings.heartbeatTimeout()
                            .plus(settings.heartbeatInterval())
                            .toNanos();
            settledAt = settled == 0 ? 1 : settled;
            LOG.info(
                    "Leading with epoch {}: no slots are offered for {} ms, until the tasks of the leader before"
                            + " have ended on every worker",
                    epoch,
                    settings.heartbeatTimeout()
                            .plus(settings.heartbeatInterval())
                            .toMillis());
        }
        this.leaderEpoch = epoch;
    }

    /** Whether this master still waits for the tasks of the leader before to end; no slots are offered meanwhile. */
    public boolean settling() {
        long settled = settledAt;
        return settled != 0 && nanoTime.getAsLong() - settled < 0;
    }

    /** The epoch the answers to workers carry. */
    public long leaderEpoch() {
        return leaderEpoch;
    }

    public Settings settings() {
        return settings;
    }

    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    /**
     * Registers a worker, or registers it again: a worker that comes back with its previous ID
     * keeps it, and its slots start free.
     */
    public synchronized Registration register(WorkerSpec spec) {
        String id = spec.previousWorkerId() != null && !spec.previousWorkerId().isBlank()
                ? spec.previousWorkerId()
                : UUID.randomUUID().toString();
        boolean again = workers.containsKey(id);
        workers.put(id, new Entry(id, spec, nanoTime.getAsLong()));
        LOG.info(
                "Worker {} at {} {} with {} slot(s), labels {}",
                id,
                spec.rpcAddress(),
                again ? "registered again" : "registered",
                spec.slots(),
                spec.labels());
        return new Registration(id, leaderEpoch, settings.heartbeatInterval(), settings.heartbeatTimeout());
    }

    /** Records a heartbeat with the state of the worker's slots and tasks. */
    public HeartbeatAck heartbeat(String workerId, List<Slot> slots, List<RunningTask> tasks) {
        return heartbeat(workerId, slots, tasks, null);
    }

    /**
     * Records a heartbeat with the state of the worker's slots and tasks, and its health; a
     * heartbeat without the health keeps the one reported before.
     */
    public synchronized HeartbeatAck heartbeat(
            String workerId,
            List<Slot> slots,
            List<RunningTask> tasks,
            org.devlive.pipeforge.engine.api.@Nullable WorkerHealth health) {
        Entry entry = workers.get(workerId);
        if (entry == null) {
            return new HeartbeatAck(leaderEpoch, true);
        }
        entry.lastHeartbeat = nanoTime.getAsLong();
        if (!slots.isEmpty()) {
            entry.slots = merge(entry, slots);
        }
        entry.tasks = List.copyOf(tasks);
        if (health != null) {
            entry.health = health;
        }
        return new HeartbeatAck(leaderEpoch, false);
    }

    /**
     * Records the slots a worker offers; returns {@code false} when the worker is not registered,
     * which then registers again after its next heartbeat.
     */
    public synchronized boolean offerSlots(String workerId, List<Slot> slots) {
        Entry entry = workers.get(workerId);
        if (entry == null) {
            return false;
        }
        entry.slots = merge(entry, slots);
        return true;
    }

    /**
     * The reported slots, limited to the slots the worker registered with. A reservation of the
     * master that the worker has not reported yet stays, until the worker reports it or the
     * reservation is older than {@link #PENDING}: a report may have left the worker before the
     * reservation arrived.
     */
    private List<Slot> merge(Entry entry, List<Slot> reported) {
        long now = nanoTime.getAsLong();
        Map<Integer, Slot> byIndex = new LinkedHashMap<>();
        entry.slots.forEach(s -> byIndex.put(s.index(), s));
        for (Slot slot : reported) {
            if (slot.index() < 0 || slot.index() >= entry.spec.slots()) {
                continue;
            }
            Long deadline = entry.pending.get(slot.index());
            Slot known = byIndex.get(slot.index());
            if (deadline != null) {
                boolean confirmed = slot.allocated() && Objects.equals(slot.allocationId(), known.allocationId());
                if (!confirmed && now - deadline < 0) {
                    continue;
                }
                entry.pending.remove(slot.index());
            }
            byIndex.put(slot.index(), slot);
        }
        return List.copyOf(byIndex.values());
    }

    /**
     * Records that the master reserved {@code slot} for a job, before the worker reports it;
     * returns {@code false} when the slot is no longer free or the worker is gone.
     */
    public synchronized boolean reserve(FreeSlot slot, String jobId, String allocationId) {
        Entry entry = workers.get(slot.workerId());
        if (entry == null) {
            return false;
        }
        List<Slot> slots = new ArrayList<>(entry.slots);
        for (int i = 0; i < slots.size(); i++) {
            Slot current = slots.get(i);
            if (current.index() == slot.index()) {
                if (current.allocated()) {
                    return false;
                }
                slots.set(i, new Slot(slot.index(), true, jobId, allocationId));
                entry.slots = List.copyOf(slots);
                entry.pending.put(slot.index(), nanoTime.getAsLong() + PENDING.toNanos());
                return true;
            }
        }
        return false;
    }

    /** Frees the slot that {@code allocationId} holds on a worker, if it still does. */
    public synchronized void release(String workerId, int index, String allocationId) {
        Entry entry = workers.get(workerId);
        if (entry == null) {
            return;
        }
        List<Slot> slots = new ArrayList<>(entry.slots);
        for (int i = 0; i < slots.size(); i++) {
            Slot current = slots.get(i);
            if (current.index() == index && allocationId.equals(current.allocationId())) {
                slots.set(i, Slot.free(index));
                entry.pending.remove(index);
            }
        }
        entry.slots = List.copyOf(slots);
    }

    /**
     * Removes the workers whose last heartbeat is older than the timeout and tells the listeners;
     * returns what was removed.
     */
    public List<WorkerLost> expire() {
        List<WorkerLost> lost = new ArrayList<>();
        synchronized (this) {
            long now = nanoTime.getAsLong();
            long timeout = settings.heartbeatTimeout().toNanos();
            var iterator = workers.values().iterator();
            while (iterator.hasNext()) {
                Entry entry = iterator.next();
                long silent = now - entry.lastHeartbeat;
                if (silent >= timeout) {
                    iterator.remove();
                    lost.add(new WorkerLost(
                            entry.id,
                            entry.spec.rpcAddress(),
                            entry.tasks,
                            PipeForgeException.of(ErrorCode.WORKER_LOST)
                                    .param("worker", entry.id)
                                    .param("address", entry.spec.rpcAddress())
                                    .param("seconds", TimeUnit.NANOSECONDS.toSeconds(silent))
                                    .build()));
                }
            }
        }
        for (WorkerLost worker : lost) {
            LOG.warn("{}", worker.error().getMessage());
            for (Listener listener : listeners) {
                try {
                    listener.workerLost(worker);
                } catch (RuntimeException e) {
                    LOG.error("A listener failed on the loss of worker {}", worker.workerId(), e);
                }
            }
        }
        return lost;
    }

    /** Checks for lost workers once per heartbeat interval, on {@code scheduler}. */
    public ScheduledFuture<?> scheduleChecks(ScheduledExecutorService scheduler) {
        long interval = settings.heartbeatInterval().toMillis();
        return scheduler.scheduleAtFixedRate(this::expire, interval, interval, TimeUnit.MILLISECONDS);
    }

    /** The registered workers, in the order they registered. */
    public synchronized List<Worker> workers() {
        long now = nanoTime.getAsLong();
        List<Worker> list = new ArrayList<>();
        for (Entry entry : workers.values()) {
            list.add(new Worker(
                    entry.id,
                    entry.spec,
                    entry.slots,
                    entry.tasks,
                    Duration.ofNanos(now - entry.lastHeartbeat),
                    draining.contains(entry.id),
                    entry.health));
        }
        return list;
    }

    /**
     * Gives a worker no new tasks: its free slots are offered to no run, and its running tasks
     * finish where they are. It stays drained while it registers again with the same ID, until
     * {@link #uncordon}.
     *
     * @throws PipeForgeException {@code PF-CLUS-0020} for a worker that is not registered
     */
    public synchronized void drain(String workerId) {
        known(workerId);
        if (draining.add(workerId)) {
            LOG.info("Worker {} is drained: it takes no new tasks", workerId);
        }
    }

    /**
     * Gives a drained worker new tasks again.
     *
     * @throws PipeForgeException {@code PF-CLUS-0020} for a worker that is not registered
     */
    public synchronized void uncordon(String workerId) {
        known(workerId);
        if (draining.remove(workerId)) {
            LOG.info("Worker {} takes new tasks again", workerId);
        }
    }

    private void known(String workerId) {
        if (!workers.containsKey(workerId)) {
            throw org.devlive.pipeforge.common.error.PipeForgeException.of(
                            org.devlive.pipeforge.common.error.ErrorCode.WORKER_NOT_FOUND)
                    .param("worker", workerId)
                    .build();
        }
    }

    /**
     * The free slots of the workers that carry every label of {@code labels}, worker by worker in
     * the order they registered.
     */
    public synchronized List<FreeSlot> freeSlots(Map<String, String> labels) {
        if (settling()) {
            return List.of();
        }
        List<FreeSlot> free = new ArrayList<>();
        for (Entry entry : workers.values()) {
            if (draining.contains(entry.id) || !entry.spec.labels().entrySet().containsAll(labels.entrySet())) {
                continue;
            }
            entry.slots.stream()
                    .filter(s -> !s.allocated())
                    .sorted(Comparator.comparingInt(Slot::index))
                    .forEach(s -> free.add(
                            new FreeSlot(entry.id, entry.spec.rpcAddress(), entry.spec.dataAddress(), s.index())));
        }
        return free;
    }
}
