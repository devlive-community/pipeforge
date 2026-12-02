/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.master;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.devlive.pipeforge.api.expression.ExpressionCompiler;
import org.devlive.pipeforge.api.factory.FactoryContext;
import org.devlive.pipeforge.api.factory.JobContext;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.api.factory.SourceFactory;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.sink.GlobalCommitter;
import org.devlive.pipeforge.api.sink.Sink;
import org.devlive.pipeforge.api.sink.SinkCommitter;
import org.devlive.pipeforge.api.source.EnumeratorContext;
import org.devlive.pipeforge.api.source.Source;
import org.devlive.pipeforge.api.source.SourceSplit;
import org.devlive.pipeforge.api.source.SplitEnumerator;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorScope;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.expression.EngineExpressions;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.core.plan.PlannedNode;
import org.devlive.pipeforge.engine.api.JobHandle;
import org.devlive.pipeforge.engine.api.JobId;
import org.devlive.pipeforge.engine.api.JobMetrics;
import org.devlive.pipeforge.engine.api.JobResult;
import org.devlive.pipeforge.engine.api.JobStatus;
import org.devlive.pipeforge.engine.api.SubmitOptions;
import org.devlive.pipeforge.engine.master.failure.FailureHandler;
import org.devlive.pipeforge.engine.master.graph.ExecutionGraph;
import org.devlive.pipeforge.engine.master.graph.JobGraph;
import org.devlive.pipeforge.engine.rpc.ChainCodec;
import org.devlive.pipeforge.engine.rpc.ChainDescriptor;
import org.devlive.pipeforge.engine.rpc.ExecutionAttemptId;
import org.devlive.pipeforge.engine.rpc.OperatorEvent;
import org.devlive.pipeforge.engine.rpc.ReaderMessage;
import org.devlive.pipeforge.engine.rpc.RunContext;
import org.devlive.pipeforge.engine.rpc.SerializedValue;
import org.devlive.pipeforge.engine.rpc.TaskDeployment;
import org.devlive.pipeforge.engine.rpc.TaskExecutorGateway;
import org.devlive.pipeforge.engine.rpc.TaskMetricsSnapshot;
import org.devlive.pipeforge.engine.rpc.TaskSettings;
import org.devlive.pipeforge.engine.rpc.TaskState;
import org.devlive.pipeforge.engine.rpc.TaskStateUpdate;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The job master of one run: gets the slots of the job from its {@link Placement}, runs the split
 * enumerator, deploys the tasks of every vertex into the slots with the connections between them,
 * follows their states and decides how the run ends.
 * Everything it does runs on its own thread, one event at a time, so the enumerator and the run
 * state are never touched concurrently.
 *
 * <ul>
 *   <li>Readers pull splits: a split request from a task reaches {@code handleSplitRequest}, and
 *       the splits the enumerator assigns travel to the task serialized, as they would over the
 *       network.
 *   <li>When every task has finished, the committables of the sink are committed (by its
 *       committer, then its global committer) and the job ends with {@code SUCCESS}.
 *   <li>A failed task, or the tasks of a lost worker ({@code PF-CLUS-0001}), go to the {@link
 *       FailureHandler}. When it allows a restart and the run takes checkpoints, only their
 *       regions restart (design 04 section 10.3): their tasks are cancelled, the splits their
 *       readers got since the last completed checkpoint go back to the enumerator, and after the
 *       strategy's wait they are deployed again, on new slots where their worker was lost, with
 *       the states of that checkpoint. The other regions run on.
 *   <li>Any other failure, or one that may not restart, cancels the other tasks; the job ends with
 *       {@code FAILED} and that error.
 *   <li>The slots go back to the placement when the run ends.
 * </ul>
 */
public final class JobMaster {

    private static final Logger LOG = LoggerFactory.getLogger(JobMaster.class);
    private static final int COMMIT_ATTEMPTS = 3;

    private final JobId id;
    private final JobPlan plan;
    private final JobGraph graph;
    private final ExecutionGraph execution;
    private final JobGraph.Vertex sourceVertex;
    private final JobGraph.Vertex sinkVertex;
    private final JobContext job;
    /** What the tasks of every vertex receive: their chain written and read in the task description format. */
    private final Map<String, ChainDescriptor> deployed = new LinkedHashMap<>();

    private final RunContext run;

    /** The number of readers: the parallelism of the source. */
    private final int parallelism;

    private final TaskSettings settings;
    private final Placement placement;
    /** Written once on the job master thread; read by log readers on other threads. */
    private volatile List<Placement.Slot> slots = List.of();

    private final ScheduledExecutorService thread;
    private final MetricsAggregator aggregator;
    private final Handle handle = new Handle();
    private final long started = System.nanoTime();
    private final Instant runStartTime = Instant.now();
    private final ExpressionCompiler expressions;
    private final Map<ExecutionGraph.Task, TaskState> states = new LinkedHashMap<>();
    private final Set<Integer> readers = new LinkedHashSet<>();
    /** How often the quotas of the rate limit are split again. */
    static final Duration QUOTA_PERIOD = Duration.ofSeconds(1);

    private org.devlive.pipeforge.core.plan.RateLimit limit;
    private final QuotaAllocator.Usage usage = new QuotaAllocator.Usage();
    /** The quota each reader has now: rows and bytes per second. */
    private final Map<Integer, double[]> quotas = new HashMap<>();
    /**
     * Messages of readers that are not registered yet: state updates and reader messages travel as
     * separate calls, so a split request can arrive before the RUNNING it follows.
     */
    private final Map<Integer, List<ReaderMessage>> early = new LinkedHashMap<>();

    /** The final committables of the sink tasks that finished, by task. */
    private final Map<ExecutionGraph.Task, List<SerializedValue>> committables = new LinkedHashMap<>();
    /** The attempt of every task that was restarted; 0 for the others. */
    private final Map<ExecutionGraph.Task, Integer> attempts = new HashMap<>();
    /** The regions waiting to be deployed again. */
    private final List<RegionRestart> restarts = new ArrayList<>();
    /** Workers that were lost; slots there are replaced before their tasks are deployed again. */
    private final Set<String> lostWorkers = new java.util.HashSet<>();
    /**
     * The splits of every reader in the order they were assigned, since the enumerator's snapshot of
     * the last completed checkpoint: a restarted reader restores what it held at that checkpoint, so
     * these go back to the enumerator.
     */
    private final Map<Integer, List<SourceSplit>> assignedSince = new HashMap<>();
    /** For checkpoints in progress: how many splits of every reader were assigned before the enumerator's snapshot. */
    private final Map<Long, Map<Integer, Integer>> marks = new HashMap<>();

    private final Runnable onEnded;
    private volatile JobStatus status = JobStatus.CREATED;
    private volatile java.util.function.Consumer<JobStatus> statusListener = s -> {};
    /** The tasks as other threads see them, replaced on every change. */
    private volatile List<TaskView> taskView = List.of();

    private volatile JobMetrics published = JobMetrics.EMPTY;
    /** The samples a run analysis looks back on: one window and the sample before it. */
    private final java.util.ArrayDeque<JobMetrics> history = new java.util.ArrayDeque<>();

    private @Nullable PipeForgeException failure;

    /** The sinks of the run that roll back, and how to call them. */
    private final Rollbacks rollbacks;
    /** Whether a failed run waits for the server to roll it back ({@code rollback_by_request}). */
    private volatile boolean rollbackByRequest;
    /** Whether the run rolls back after it was cancelled: cancelled with rollback, or timed out. */
    private volatile boolean rollbackOnCancel;
    /** Whether the run starts over in a later attempt: what an earlier attempt wrote is taken back first. */
    private volatile boolean startsOver;
    /** What the sinks took back, once they did. */
    private volatile org.devlive.pipeforge.engine.api.@Nullable RollbackResult rollback;
    /** Classifies failures and decides on restarts. */
    private final FailureHandler failureHandler;
    /** What the handler decided about the failure, or {@code null}. */
    private FailureHandler.@Nullable Decision decision;

    private @Nullable SplitEnumerator<SourceSplit, ?> enumerator;
    /** Runs every call of the enumerator, one at a time, so that a blocked call can time out. */
    private final ExecutorService enumeratorThread;

    private final Duration enumeratorTimeout;
    private volatile boolean enumeratorStuck;
    /** The splits every reader was given; a restarted reader's splits go back to the enumerator (M2). */
    private final Map<Integer, Set<String>> owners = new ConcurrentHashMap<>();
    /** Splits the readers reported as read to their end. */
    private final Set<String> finishedSplits = ConcurrentHashMap.newKeySet();
    /** The splits the enumerator makes in all, or -1 while it does not know. */
    private volatile int totalSplits = -1;
    /** The rows the source said it will read, or -1; and how it knows them, or null. */
    private volatile long rowsExpected = -1;

    private volatile @org.jspecify.annotations.Nullable String rowsExpectedSource;

    private @Nullable Source<SourceSplit, ?> source;
    /** The sink the job master commits with, while it commits. */
    private @Nullable Object committingSink;

    /** Where the run starts from, or {@code null} for the beginning. */
    private final org.devlive.pipeforge.engine.master.checkpoint.RestorePoint.@Nullable Settings restoreFrom;

    /** The answer to a pause, completed once the run is paused; {@code null} without a pause. */
    private java.util.concurrent.@Nullable CompletableFuture<
                    org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Completed>
            pausing;

    /** The savepoint the run paused with, once it completed; {@code null} otherwise. */
    private volatile org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.@Nullable Completed
            pausedWith;

    /** The restore point the run started from, once read; {@code null} without one. */
    private org.devlive.pipeforge.engine.master.checkpoint.@Nullable RestorePoint restored;
    /** The schema registry versions of the tables of the run; every checkpoint records them. */
    private List<org.devlive.pipeforge.engine.master.checkpoint.SchemaRegistry.Version> schemas = List.of();

    /** The storage and the metastore of checkpoints, or {@code null} on a master without them. */
    private final org.devlive.pipeforge.engine.master.checkpoint.@Nullable Checkpoints checkpointing;

    /** Sends split events to the readers, held while a checkpoint needs it. */
    private final org.devlive.pipeforge.engine.master.checkpoint.SplitAssignmentValve splitEvents =
            new org.devlive.pipeforge.engine.master.checkpoint.SplitAssignmentValve(
                    (reader, event) -> deliver(reader, event));

    /** Takes the checkpoints once the tasks are deployed; {@code null} without checkpoints. */
    private org.devlive.pipeforge.engine.master.checkpoint.@Nullable CheckpointCoordinator checkpoints;

    /** The checkpoint metrics, published with the job metrics. */
    private volatile org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Stats checkpointStats =
            org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Stats.NONE;

    /**
     * @param graph the job graph, from {@link ChainTopology#graph}
     * @param onEnded runs once the run has ended and its slots were given back
     */
    public JobMaster(
            JobId id, JobPlan plan, JobGraph graph, SubmitOptions options, Placement placement, Runnable onEnded) {
        this(id, plan, graph, options, placement, onEnded, null);
    }

    /**
     * @param checkpointing the storage and metastore of checkpoints; without them the run takes none
     */
    public JobMaster(
            JobId id,
            JobPlan plan,
            JobGraph graph,
            SubmitOptions options,
            Placement placement,
            Runnable onEnded,
            org.devlive.pipeforge.engine.master.checkpoint.@Nullable Checkpoints checkpointing) {
        this(id, plan, graph, options, placement, onEnded, checkpointing, null);
    }

    /**
     * @param restoreFrom the checkpoint or savepoint the run starts from, or {@code null} to start
     *     from the beginning
     */
    public JobMaster(
            JobId id,
            JobPlan plan,
            JobGraph graph,
            SubmitOptions options,
            Placement placement,
            Runnable onEnded,
            org.devlive.pipeforge.engine.master.checkpoint.@Nullable Checkpoints checkpointing,
            org.devlive.pipeforge.engine.master.checkpoint.RestorePoint.@Nullable Settings restoreFrom) {
        this.restoreFrom = restoreFrom;
        this.checkpointing = checkpointing;
        this.id = id;
        this.plan = plan;
        this.failureHandler = new FailureHandler(plan.restart(), System::currentTimeMillis);
        this.graph = graph;
        this.execution = ExecutionGraph.of(graph);
        this.sourceVertex = graph.vertices().get(0);
        this.sinkVertex = graph.vertices().get(graph.vertices().size() - 1);
        this.parallelism = sourceVertex.parallelism();
        this.job = new JobContext(plan.name(), plan.parallelism(), plan.timeZone());
        this.run = new RunContext(
                id.value(),
                id.value(),
                plan.variables(),
                runStartTime,
                null,
                plan.mode().id(),
                plan.delivery().id());
        for (JobGraph.Vertex vertex : graph.vertices()) {
            deployed.put(vertex.id(), described(chain(vertex), run));
        }
        this.limit = plan.limit();
        this.settings = new TaskSettings(
                        options.asyncWriteBuffer(),
                        options.writeBatchSize(),
                        options.writeQueueCapacity(),
                        options.cancelTimeout(),
                        options.metricsInterval())
                .withSkipDirtyRows(plan.dirty().skips());
        this.placement = placement;
        this.onEnded = onEnded;
        this.expressions = EngineExpressions.forRun(plan.timeZone(), runStartTime);
        this.aggregator = new MetricsAggregator(graph, started);
        this.thread = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread t = new Thread(runnable, "jobmaster-" + plan.name());
            t.setDaemon(true);
            return t;
        });
        this.enumeratorThread = Executors.newSingleThreadExecutor(runnable -> {
            Thread t = new Thread(runnable, "enumerator-" + plan.name());
            t.setDaemon(true);
            return t;
        });
        this.enumeratorTimeout = options.enumeratorTimeout();
        this.rollbacks = new Rollbacks(plan, id.value(), this::context);
    }

    /**
     * A failed run is rolled back only when the server asks ({@code RollbackRun}), since it decides
     * whether the run is retried; timeouts and cancels with rollback are rolled back anyway.
     */
    public JobMaster rollbackByRequest(boolean value) {
        this.rollbackByRequest = value;
        return this;
    }

    /** The run is a later attempt that starts from the beginning: earlier attempts' rows are taken back first. */
    public JobMaster startsOver(boolean value) {
        this.startsOver = value;
        return this;
    }

    /** What the sinks took back, or {@code null} when nothing was rolled back. */
    public org.devlive.pipeforge.engine.api.@Nullable RollbackResult rollback() {
        return rollback;
    }

    /**
     * Rolls back a run whose tasks are not running here, such as one the server decided not to retry
     * or one a failed-over master finds rolling back, then ends it as {@code end} with {@code error}.
     * Takes no slots.
     */
    @SuppressWarnings("FutureReturnValueIgnored")
    public void rollbackOnly(JobStatus end, @Nullable PipeForgeException error) {
        thread.execute(() -> {
            status(JobStatus.ROLLING_BACK);
            var result = rollbacks.rollback(java.time.Clock.systemUTC());
            rollback = result;
            JobStatus last = end;
            PipeForgeException reported = error;
            if (result.state() == org.devlive.pipeforge.engine.api.RollbackResult.State.FAILED) {
                last = JobStatus.FAILED;
                reported = error != null ? error : result.firstError();
            }
            if (last == JobStatus.FAILED && reported == null) {
                reported = PipeForgeException.of(ErrorCode.INTERNAL)
                        .param("detail", "the run failed before it was rolled back")
                        .build();
            }
            JobMetrics metrics =
                    withCheckpoints(aggregator.sample(System.nanoTime(), 0, MetricsAggregator.Phase.STOPPED));
            published = metrics;
            failure = last == JobStatus.FAILED ? reported : null;
            status(last);
            LOG.info("Run {} of job {} rolled back: {}", id, plan.name(), result.state());
            handle.result.complete(
                    new JobResult(id, last, last == JobStatus.FAILED ? reported : null, metrics, result));
            thread.shutdown();
            enumeratorThread.shutdownNow();
            onEnded.run();
        });
    }

    public JobHandle handle() {
        return handle;
    }

    public String runId() {
        return id.value();
    }

    /**
     * Gets the slots, then starts the enumerator and deploys the tasks. Slots that arrive after the
     * run ended (it was cancelled while it waited) are given back at once.
     */
    @SuppressWarnings("FutureReturnValueIgnored") // the callback posts to the job master thread
    public void start() {
        placement.acquire(id.value(), id.value(), execution.slots()).whenComplete((acquired, error) -> {
            Runnable arrived = () -> {
                if (status.isTerminal()) {
                    placement.release();
                } else if (error != null) {
                    fail(PipeForgeException.wrap(
                            error instanceof java.util.concurrent.CompletionException && error.getCause() != null
                                    ? error.getCause()
                                    : error));
                } else {
                    slots = acquired;
                    deploy();
                }
            };
            if (!tryPost(arrived)) {
                placement.release();
            }
        });
    }

    /**
     * A worker was lost: the tasks that still ran there are gone. Their regions restart, or the run
     * fails with {@code error}, scoped to the first of them.
     */
    public void workerLost(String workerId, PipeForgeException error) {
        post(() -> {
            List<ExecutionGraph.Task> gone = new ArrayList<>();
            states.forEach((task, state) -> {
                if (slots.get(task.slot()).workerId().equals(workerId) && !state.isTerminal()) {
                    gone.add(task);
                }
            });
            if (gone.isEmpty()) {
                return;
            }
            PipeForgeException.Builder scoped = PipeForgeException.of(error.code())
                    .scope(ErrorScope.node(gone.get(0).vertex())
                            .withJob(plan.name())
                            .withRun(id.value())
                            .withSubtask(gone.get(0).subtask()))
                    .kind(error.kind());
            error.params().forEach(scoped::param);
            lostWorkers.add(workerId);
            gone.forEach(task -> states.put(task, TaskState.FAILED));
            refreshTasks();
            // the worker may still run them, cut off from the master: it stops them by itself, and
            // gives up on one that does not stop within twice the cancel timeout
            tasksFailed(gone, scoped.build(), settings.cancelTimeout().multipliedBy(2));
        });
    }

    public void onTaskState(TaskStateUpdate update) {
        post(() -> handleTaskState(update));
    }

    public void onMetrics(ExecutionAttemptId attempt, TaskMetricsSnapshot metrics) {
        post(() -> {
            ExecutionGraph.Task task = task(attempt);
            TaskState state = states.get(task);
            // a periodic report can arrive after the final one; the final one wins
            if (state != null && !state.isTerminal() && attempt.equals(attempt(task))) {
                aggregator.update(task.vertex(), task.subtask(), workerOf(task), metrics);
                checkDirtyRows();
            }
        });
    }

    public void onReaderMessage(ReaderMessage message) {
        post(() -> handleReaderMessage(message));
    }

    public void onCheckpointAck(org.devlive.pipeforge.engine.rpc.CheckpointAck ack) {
        post(() -> {
            if (checkpoints != null) {
                checkpoints.acknowledge(ack);
                checkpointStats = checkpoints.stats();
            }
        });
    }

    public void onCheckpointDecline(ExecutionAttemptId task, long checkpointId, PipeForgeException reason) {
        post(() -> {
            if (checkpoints != null) {
                checkpoints.decline(task, checkpointId, reason);
                checkpointStats = checkpoints.stats();
            }
        });
    }

    /** The checkpoint metrics of the run. */
    public org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Stats checkpointStats() {
        return checkpointStats;
    }

    // ------------------------------------------------------------------ checkpoints

    /** Starts the periodic checkpoints, on a master with checkpoint storage and a job that wants them. */
    @SuppressWarnings("FutureReturnValueIgnored") // the timer runs the action on the job master thread
    private void startCheckpoints() {
        var services = checkpointing;
        if (services == null || !plan.checkpoint().enabled()) {
            return;
        }
        List<org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Node> nodes = new ArrayList<>();
        for (JobGraph.Vertex vertex : graph.vertices()) {
            for (PlannedNode node : vertex.nodes()) {
                nodes.add(new org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Node(
                        node.id(),
                        node.kind().name().toLowerCase(java.util.Locale.ROOT),
                        node.plugin(),
                        vertex.parallelism()));
            }
        }
        var context = new org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Context(
                services.storage(),
                services.store(),
                new org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Tasks() {
                    @Override
                    public List<ExecutionAttemptId> sources() {
                        return execution.tasks().stream()
                                .filter(t -> t.vertex().equals(sourceVertex.id()))
                                .map(JobMaster.this::attempt)
                                .toList();
                    }

                    @Override
                    public List<ExecutionAttemptId> all() {
                        return execution.tasks().stream()
                                .map(JobMaster.this::attempt)
                                .toList();
                    }

                    @Override
                    public boolean running() {
                        return !status.isTerminal()
                                && status != JobStatus.CANCELLING
                                && states.values().stream().allMatch(s -> s == TaskState.RUNNING);
                    }

                    @Override
                    public TaskExecutorGateway gateway(ExecutionAttemptId task) {
                        return JobMaster.this.gateway(task(task));
                    }
                },
                this::snapshotEnumerator,
                new org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Committer() {
                    @Override
                    public void commit(long checkpointId, List<SerializedValue> values) {
                        LOG.info("Job {} ({}) commits checkpoint {}", plan.name(), id, checkpointId);
                        JobMaster.this.commit(values);
                    }

                    @Override
                    public void completed(long checkpointId) {
                        checkpointed(checkpointId);
                    }
                },
                new org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Valve() {
                    @Override
                    public java.util.concurrent.CompletableFuture<Void> close(long checkpointId) {
                        List<Integer> all = new ArrayList<>();
                        for (int reader = 0; reader < parallelism; reader++) {
                            all.add(reader);
                        }
                        return splitEvents.close(checkpointId, all);
                    }

                    @Override
                    public void open(ExecutionAttemptId source, long checkpointId) {
                        splitEvents.open(source.subtask(), checkpointId);
                    }

                    @Override
                    public void openAll(long checkpointId) {
                        splitEvents.openAll(checkpointId);
                    }
                },
                (action, delayMs) -> {
                    var scheduled = thread.schedule(() -> run(action), delayMs, TimeUnit.MILLISECONDS);
                    return () -> scheduled.cancel(false);
                },
                this::post,
                services.io(),
                System::currentTimeMillis,
                this::fail);
        try {
            checkpoints = new org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator(
                    plan.checkpoint(),
                    new org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Run(
                            id.value(),
                            plan.name(),
                            1,
                            plan.variables(),
                            DispatcherService.engineVersion(),
                            nodes,
                            schemas),
                    context,
                    restored == null ? 0 : restored.checkpointId());
        } catch (PipeForgeException e) {
            fail(e);
            return;
        }
        var point = restored;
        if (point != null) {
            checkpoints.restoredFrom(new org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Latest(
                    point.checkpointId(), byVertex(point), point.directory()));
        }
        checkpoints.start();
    }

    /** The state of the split enumerator, written with the source's serializer. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private Map<String, SerializedValue> snapshotEnumerator(long checkpointId) {
        SplitEnumerator current = enumerator;
        Source owner = source;
        PlannedNode node = sourceVertex.head();
        if (current == null || owner == null || enumeratorStuck) {
            throw PipeForgeException.of(ErrorCode.CHECKPOINT_FAILED)
                    .param("checkpoint", checkpointId)
                    .param("reason", "the enumerator of " + node.id() + " is not running")
                    .build();
        }
        SerializedValue state = onEnumerator(
                "snapshot the enumerator for checkpoint " + checkpointId,
                () -> SerializedValue.of(owner.enumeratorStateSerializer(), current.snapshotState(checkpointId)));
        marked(checkpointId);
        return Map.of(node.id(), state);
    }

    /** Cancels the run; with {@code rollback} its sinks take back what it wrote. */
    public void cancel(boolean rollback) {
        if (rollback) {
            rollbackOnCancel = true;
        }
        cancel();
    }

    public void cancel() {
        post(() -> {
            if (status.isTerminal() || status == JobStatus.CANCELLING) {
                return;
            }
            LOG.info("Cancelling job {} ({})", plan.name(), id);
            status(JobStatus.CANCELLING);
            restarts.clear();
            cancelTasks();
            endIfDone();
        });
    }

    // ------------------------------------------------------------------ lifecycle

    // deployment failures post back; the metrics task runs until the thread stops
    @SuppressWarnings({"unchecked", "FutureReturnValueIgnored"})
    private void deploy() {
        PlannedNode node = sourceVertex.head();
        try {
            restored = readRestorePoint();
            registerSchemas();
            applySaveModes();
            if (rollbacks.any()) {
                if (startsOver && restored == null) {
                    // resume: restart: the earlier attempt's rows go first
                    var earlier = rollbacks.rollback(java.time.Clock.systemUTC());
                    if (earlier.state() == org.devlive.pipeforge.engine.api.RollbackResult.State.FAILED) {
                        throw java.util.Objects.requireNonNull(earlier.firstError());
                    }
                }
                rollbacks.prepare();
            }
            SourceFactory factory = (SourceFactory) node.component().factory();
            Source<SourceSplit, ?> created = (Source<SourceSplit, ?>)
                    onEnumerator("create the source", () -> factory.createSource(context(node)));
            source = created;
            onEnumerator("offer the pushed filters", () -> {
                org.devlive.pipeforge.core.plan.PushedFilter.offer(created, node, plan.timeZone());
                return null;
            });
            estimateRows(node, created);
            SerializedValue enumeratorState = restored == null ? null : restored.enumerator(node.id());
            SplitEnumerator<SourceSplit, ?> opened = enumeratorState == null
                    ? onEnumerator(
                            "create the enumerator", () -> created.createEnumerator(new LocalEnumeratorContext()))
                    : onEnumerator("restore the enumerator", () -> ((Source) created)
                            .restoreEnumerator(
                                    new LocalEnumeratorContext(),
                                    enumeratorState.deserialize(created.enumeratorStateSerializer())));
            if (restored != null && !restored.committables().isEmpty()) {
                // the run may have stopped between recording the point and committing it
                commit(restored.committables());
            }
            enumerator = opened;
            onEnumerator("start the enumerator", () -> {
                opened.start();
                totalSplits = opened.totalSplits().orElse(-1);
                return null;
            });
            if (restored != null && restored.rescaled(node.id(), sourceVertex.parallelism())) {
                // the readers' splits, each where it had got to, are handed out to the new readers
                List<SourceSplit> splits = new ArrayList<>();
                for (var handle : restored.all(node.id(), "source")) {
                    for (byte[] element : restored.elements(
                            java.util.Objects.requireNonNull(checkpointing).storage(), handle)) {
                        splits.add(onEnumerator("read a restored split", () -> created.splitSerializer()
                                .deserialize(handle.serializerVersion(), element)));
                    }
                }
                LOG.info(
                        "Job {} ({}) restores {} split(s) of {} reader(s) on {}",
                        plan.name(),
                        id,
                        splits.size(),
                        restored.parallelismOf(node.id()),
                        sourceVertex.parallelism());
                if (!splits.isEmpty()) {
                    callEnumerator("give the restored splits back", e -> addBack(e, splits, 0));
                }
            }
        } catch (PipeForgeException e) {
            fail(e);
            return;
        }
        for (ExecutionGraph.Task task : execution.tasks()) {
            states.put(task, TaskState.DEPLOYING);
        }
        // consumers may ask for an output before its producer runs; the worker waits for it
        var startFrom = restored == null
                ? org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Latest.NONE
                : new org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Latest(
                        restored.checkpointId(), byVertex(restored), restored.directory());
        for (ExecutionGraph.Task task : execution.tasks()) {
            Placement.Slot slot = slots.get(task.slot());
            JobGraph.Vertex vertex = graph.vertex(task.vertex()).orElseThrow();
            TaskDeployment deployment = new TaskDeployment(
                            attempt(task),
                            deployed.get(task.vertex()),
                            vertex.parallelism(),
                            settings,
                            run,
                            slot.allocationId(),
                            inputs(task))
                    .restoring(restore(task, startFrom));
            slot.gateway().deployTask(deployment).whenComplete((ignored, error) -> {
                if (error != null) {
                    post(() -> fail(PipeForgeException.wrap(error)));
                }
            });
        }
        status(JobStatus.RUNNING);
        refreshTasks();
        startCheckpoints();
        long interval = settings.metricsInterval().toMillis();
        thread.scheduleAtFixedRate(() -> run(this::publish), interval, interval, TimeUnit.MILLISECONDS);
        long period = QUOTA_PERIOD.toMillis();
        thread.scheduleAtFixedRate(() -> run(() -> sendQuotas(false)), period, period, TimeUnit.MILLISECONDS);
        LOG.info(
                "Job {} ({}) is running with {} task(s) in {} vertices",
                plan.name(),
                id,
                execution.tasks().size(),
                graph.vertices().size());
    }

    /** The worker a task runs on, or {@code local} before it has a slot. */
    private String workerOf(ExecutionGraph.Task task) {
        return task.slot() < slots.size() ? slots.get(task.slot()).workerId() : "local";
    }

    /** The chain of a vertex, with an output for every edge that leaves it. */
    private ChainDescriptor chain(JobGraph.Vertex vertex) {
        List<ChainDescriptor.Output> outputs = new ArrayList<>();
        List<JobGraph.Edge> edges = graph.outputs(vertex.id());
        for (int i = 0; i < edges.size(); i++) {
            JobGraph.Edge edge = edges.get(i);
            int consumers = graph.vertex(edge.target()).orElseThrow().parallelism();
            outputs.add(new ChainDescriptor.Output(
                    i, edge.target(), edge.partitioning(), edge.partitioning().allToAll() ? consumers : 1));
        }
        return new ChainDescriptor(vertex.id(), job, vertex.nodes(), outputs);
    }

    /**
     * The inputs of a task: one channel per upstream task connected to it, local when the producer
     * runs on the same worker.
     */
    private List<TaskDeployment.Input> inputs(ExecutionGraph.Task task) {
        List<TaskDeployment.Input> inputs = new ArrayList<>();
        for (JobGraph.Edge edge : graph.inputs(task.vertex())) {
            int output = graph.outputs(edge.source()).indexOf(edge);
            String worker = slots.get(task.slot()).workerId();
            List<TaskDeployment.Channel> channels = execution.connections().stream()
                    .filter(c -> c.target().equals(task) && c.source().vertex().equals(edge.source()))
                    .sorted(Comparator.comparingInt(c -> c.source().subtask()))
                    .map(c -> {
                        Placement.Slot producer = slots.get(c.source().slot());
                        return new TaskDeployment.Channel(
                                attempt(c.source()),
                                output,
                                c.partitioning().allToAll() ? task.subtask() : 0,
                                producer.workerId().equals(worker) ? null : producer.dataAddress());
                    })
                    .toList();
            inputs.add(new TaskDeployment.Input(edge.input(), edge.source(), channels));
        }
        return inputs;
    }

    private void handleTaskState(TaskStateUpdate update) {
        ExecutionGraph.Task task = task(update.id());
        TaskState previous = states.get(task);
        if (previous == null || previous.isTerminal() || !update.id().equals(attempt(task))) {
            return;
        }
        RegionRestart restarting = restartOf(task);
        if (restarting != null) {
            // a task of a region that restarts: only its end matters
            if (update.state().isTerminal()) {
                states.put(task, update.state());
                refreshTasks();
                deployIfReady(restarting);
            }
            return;
        }
        boolean reader = task.vertex().equals(sourceVertex.id());
        int subtask = task.subtask();
        states.put(task, update.state());
        refreshTasks();
        if (update.metrics() != null) {
            aggregator.update(task.vertex(), subtask, workerOf(task), update.metrics());
            checkDirtyRows();
        }
        switch (update.state()) {
            case RUNNING -> {
                if (reader) {
                    readers.add(subtask);
                    // the quota reaches the reader before its first split
                    sendQuotas(false);
                    callEnumerator("register reader " + subtask, e -> e.addReader(subtask));
                    List<ReaderMessage> waiting = early.remove(subtask);
                    if (waiting != null) {
                        waiting.forEach(this::handleReaderMessage);
                    }
                }
            }
            case FINISHED -> {
                committables.put(task, List.copyOf(update.committables()));
                if (!update.committables().isEmpty()) {
                    aggregator.twoPhase();
                }
            }
            case FAILED -> tasksFailed(List.of(task), update.error());
            case CANCELED -> {
                if (status != JobStatus.CANCELLING && failure == null && pausedWith == null) {
                    // the master cancels tasks only to fail or cancel the run, or to restart them: its
                    // worker stopped this one, and what it had to do is not done
                    tasksFailed(
                            List.of(task),
                            PipeForgeException.of(ErrorCode.TASK_STOPPED_BY_WORKER)
                                    .param("worker", slots.get(task.slot()).workerId())
                                    .param("task", update.id().toString())
                                    .scope(ErrorScope.node(task.vertex())
                                            .withJob(plan.name())
                                            .withRun(id.value())
                                            .withSubtask(task.subtask()))
                                    .build());
                }
            }
            case DEPLOYING -> {
                // nothing to do until every task has ended
            }
        }
        if (update.state().isTerminal() && reader) {
            readers.remove(subtask);
            early.remove(subtask);
        }
        endIfDone();
    }

    /** The task of an attempt; every task of a vertex runs in the slot of its subtask. */
    private static ExecutionGraph.Task task(ExecutionAttemptId attempt) {
        return new ExecutionGraph.Task(attempt.vertexId(), attempt.subtask(), attempt.subtask());
    }

    private void handleReaderMessage(ReaderMessage message) {
        int subtask = message.task().subtask();
        if (status.isTerminal() || !message.task().equals(reader(subtask))) {
            return;
        }
        if (!readers.contains(subtask)) {
            TaskState state = states.get(readerTask(subtask));
            if (state == TaskState.DEPLOYING) {
                early.computeIfAbsent(subtask, s -> new ArrayList<>()).add(message);
            }
            return;
        }
        switch (message) {
            case ReaderMessage.SplitRequest request -> callEnumerator(
                    "handle a split request", e -> e.handleSplitRequest(subtask));
            case ReaderMessage.Custom custom -> callEnumerator(
                    "handle a reader event", e -> e.handleReaderEvent(subtask, custom.event()));
                // only splits the reader was given count
            case ReaderMessage.SplitsFinished done -> {
                Set<String> owned = owners.getOrDefault(subtask, Set.of());
                done.splitIds().stream().filter(owned::contains).forEach(finishedSplits::add);
            }
        }
    }

    /**
     * Changes the rate limit of the running job; {@link org.devlive.pipeforge.core.plan.RateLimit#NONE}
     * lifts it. The readers get their new quotas at once.
     */
    public void changeRateLimit(org.devlive.pipeforge.core.plan.RateLimit changed) {
        post(() -> {
            LOG.info("Job {} ({}) changes its rate limit to {}", plan.name(), id, changed);
            limit = changed;
            sendQuotas(true);
        });
    }

    /** The rate limit the job runs with now. */
    public org.devlive.pipeforge.core.plan.RateLimit rateLimit() {
        return limit;
    }

    /**
     * Splits the rate limit among the running readers and sends each its quota when it changed by
     * more than a twentieth, or when {@code always}.
     */
    @SuppressWarnings("FutureReturnValueIgnored") // a lost event fails its task, which reports it
    private void sendQuotas(boolean always) {
        if (status.isTerminal() || (!limit.limited() && quotas.isEmpty())) {
            return;
        }
        List<Integer> active = new ArrayList<>(readers);
        quotas.keySet().retainAll(readers);
        Map<Integer, long[]> counters = new HashMap<>();
        for (int reader : active) {
            TaskMetricsSnapshot latest = aggregator.latest(sourceVertex.id(), reader);
            if (latest != null && !latest.operators().isEmpty()) {
                counters.put(reader, new long[] {latest.operators().get(0).rowsIn(), latest.throttleWaitNanos()});
            }
        }
        Set<Integer> throttled = new java.util.HashSet<>();
        Map<Integer, Double> used = usage.since(counters, System.nanoTime(), throttled);
        Map<Integer, Double> rows;
        if (limit.rowsPerSecond() > 0) {
            rows = QuotaAllocator.split(limit.rowsPerSecond(), active, used, throttled);
        } else {
            // without a row limit the shares are equal
            rows = QuotaAllocator.split(active.size(), active, Map.of(), Set.of());
        }
        double rowsTotal =
                rows.values().stream().mapToDouble(Double::doubleValue).sum();
        for (int reader : active) {
            double share = rowsTotal == 0 ? 0 : rows.get(reader) / rowsTotal;
            double[] quota = {limit.rowsPerSecond() > 0 ? rows.get(reader) : 0, limit.bytesPerSecond() * share};
            double[] before = quotas.get(reader);
            if (always || before == null || changed(before[0], quota[0]) || changed(before[1], quota[1])) {
                quotas.put(reader, quota);
                deliver(reader, new OperatorEvent.RateLimit(sourceVertex.head().id(), quota[0], quota[1]));
            }
        }
        if (!limit.limited()) {
            // the limit was lifted and every reader heard it
            quotas.clear();
        }
    }

    /**
     * Sends an event to a reader. An event that does not reach it, as when the link to its worker is
     * cut for longer than the calls retry, fails the reader's task: a split it never got would
     * otherwise be counted as given and the run would wait for it for good. The region restarts, and
     * the splits the reader got since the last checkpoint go back to the enumerator.
     */
    @SuppressWarnings("FutureReturnValueIgnored") // the callback posts to the job master thread
    private CompletableFuture<Void> deliver(int reader, OperatorEvent event) {
        ExecutionGraph.Task task = readerTask(reader);
        ExecutionAttemptId target = attempt(task);
        CompletableFuture<Void> delivered = gateway(task).sendOperatorEvent(reader(reader), event);
        delivered.whenComplete((ignored, error) -> {
            if (error != null) {
                post(() -> eventLost(task, target, error));
            }
        });
        return delivered;
    }

    private void eventLost(ExecutionGraph.Task task, ExecutionAttemptId target, Throwable error) {
        TaskState state = states.get(task);
        if (!target.equals(attempt(task)) || state == null || state.isTerminal() || restartOf(task) != null) {
            // an attempt that ended or restarts already: the next one gets its own events
            return;
        }
        Throwable cause = error instanceof java.util.concurrent.CompletionException && error.getCause() != null
                ? error.getCause()
                : error;
        LOG.warn(
                "Job {} ({}): an event did not reach reader {} ({}); it restarts",
                plan.name(),
                id,
                task.subtask(),
                cause.getMessage());
        tasksFailed(List.of(task), PipeForgeException.wrap(cause));
    }

    private static boolean changed(double before, double after) {
        return Math.abs(after - before) > Math.max(before, after) / 20;
    }

    /** Fails the job once its tasks skipped more bad rows than {@code env.dirty.max-rows}. */
    private void checkDirtyRows() {
        long skipped = aggregator.rowsDirty();
        if (plan.dirty().exceeded(skipped)) {
            fail(PipeForgeException.of(ErrorCode.TOO_MANY_DIRTY_ROWS)
                    .param("rows", skipped)
                    .param("limit", plan.dirty().maxRows())
                    .scope(ErrorScope.none().withJob(plan.name()).withRun(id.value()))
                    .build());
        }
    }

    /** Records the first failure and cancels the tasks that are still running. */
    private void fail(@Nullable PipeForgeException error) {
        if (failure == null && error != null && !status.isTerminal()) {
            // the job master, the enumerator or a commit failed: only tasks restart
            failRun(error, new FailureHandler.Fail(error, false));
        }
        endIfDone();
    }

    /** Fails the run with {@code error}: the tasks that still run are cancelled, restarts are given up. */
    private void failRun(PipeForgeException error, FailureHandler.Decision decided) {
        failure = error;
        decision = decided;
        if (decided instanceof FailureHandler.Fail fail && fail.exhausted()) {
            LOG.warn(
                    "Job {} ({}) failed: {}; env.restart allows no more restarts", plan.name(), id, error.getMessage());
        } else if (decided instanceof FailureHandler.Fail) {
            LOG.warn(
                    "Job {} ({}) failed with a {} error, which is not retried: {}",
                    plan.name(),
                    id,
                    error.kind().name().toLowerCase(java.util.Locale.ROOT),
                    error.getMessage());
        }
        restarts.clear();
        cancelTasks();
    }

    /**
     * Tasks failed with {@code error}: their regions restart when the strategy allows and the run
     * takes checkpoints; otherwise the run fails.
     */
    private void tasksFailed(List<ExecutionGraph.Task> failed, PipeForgeException error) {
        tasksFailed(failed, error, Duration.ZERO);
    }

    /**
     * @param fence the least time before the tasks are deployed again, for tasks that may still be
     *     running on a worker that was lost
     */
    private void tasksFailed(List<ExecutionGraph.Task> failed, PipeForgeException error, Duration fence) {
        if (failure != null || status.isTerminal() || status == JobStatus.CANCELLING || status == JobStatus.PAUSING) {
            // a task that fails while the run stops still fails the run, as before
            fail(error);
            return;
        }
        if (checkpoints == null) {
            // without checkpoints a run cannot restart its tasks: it fails as a whole
            if (error.kind() == org.devlive.pipeforge.common.error.ErrorKind.TRANSIENT) {
                LOG.warn(
                        "Job {} ({}) takes no checkpoints, so its tasks cannot restart after: {}",
                        plan.name(),
                        id,
                        error.getMessage());
            }
            failRun(error, new FailureHandler.Fail(error, false));
            endIfDone();
            return;
        }
        FailureHandler.Decision decided = failureHandler.onFailure(error);
        if (decided instanceof FailureHandler.Restart restart) {
            decision = decided;
            restartRegions(failed, error, restart.delay().compareTo(fence) >= 0 ? restart.delay() : fence);
            return;
        }
        failRun(error, decided);
        endIfDone();
    }

    // ------------------------------------------------------------------ region restarts

    /** Regions that restart together: deployed again once all their tasks ended and the wait is over. */
    private static final class RegionRestart {
        final List<ExecutionGraph.Task> tasks;
        boolean waited;

        RegionRestart(List<ExecutionGraph.Task> tasks) {
            this.tasks = tasks;
        }
    }

    /**
     * Restarts the regions of {@code failed}: cancels their tasks, gives the checkpoints in
     * progress up, returns the splits their readers got since the last completed checkpoint, and
     * deploys them again after {@code delay}.
     *
     * <p>A restart that waits already for some of these tasks, as when a worker is found lost while
     * its tasks wait to restart after another failure, is taken into this one: the tasks restart
     * once, after the new wait. Two restarts of the same task would deploy it twice, or leave the
     * first one waiting for good and the updates of the deployed tasks ignored.
     */
    @SuppressWarnings("FutureReturnValueIgnored") // the timer posts to the job master thread
    private void restartRegions(List<ExecutionGraph.Task> failed, PipeForgeException error, Duration delay) {
        Set<ExecutionGraph.Task> tasks = new LinkedHashSet<>();
        for (ExecutionGraph.Task task : failed) {
            tasks.addAll(execution.regionOf(task));
        }
        for (RegionRestart pending : List.copyOf(restarts)) {
            if (pending.tasks.stream().anyMatch(tasks::contains)) {
                restarts.remove(pending);
                tasks.addAll(pending.tasks);
            }
        }
        RegionRestart restart = new RegionRestart(List.copyOf(tasks));
        restarts.add(restart);
        LOG.warn(
                "Job {} ({}): {} failed: {}; restarting {} task(s) of its region(s) in {}",
                plan.name(),
                id,
                failed,
                error.getMessage(),
                tasks.size(),
                delay);
        var coordinator = checkpoints;
        for (ExecutionGraph.Task task : tasks) {
            committables.remove(task);
            if (task.vertex().equals(sourceVertex.id())) {
                int reader = task.subtask();
                readers.remove(reader);
                early.remove(reader);
                quotas.remove(reader);
                splitEvents.drop(reader);
            }
        }
        if (coordinator != null) {
            coordinator.abortAll("tasks of the run restart");
        }
        marks.clear();
        for (ExecutionGraph.Task task : tasks) {
            if (task.vertex().equals(sourceVertex.id())) {
                giveSplitsBack(task.subtask());
            }
        }
        cancelRegion(tasks);
        refreshTasks();
        thread.schedule(
                () -> run(() -> {
                    restart.waited = true;
                    deployIfReady(restart);
                }),
                delay.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    @SuppressWarnings("FutureReturnValueIgnored") // each task reports its end itself
    private void cancelRegion(Set<ExecutionGraph.Task> tasks) {
        for (ExecutionGraph.Task task : tasks) {
            if (!states.get(task).isTerminal()) {
                gateway(task).cancelTask(attempt(task));
            }
        }
    }

    /** The splits reader {@code reader} got since the last completed checkpoint go back to the enumerator. */
    private void giveSplitsBack(int reader) {
        List<SourceSplit> splits = assignedSince.remove(reader);
        if (splits == null || splits.isEmpty()) {
            return;
        }
        Set<String> ids = new java.util.HashSet<>();
        splits.forEach(split -> ids.add(split.splitId()));
        Set<String> owned = owners.get(reader);
        if (owned != null) {
            owned.removeAll(ids);
        }
        finishedSplits.removeAll(ids);
        LOG.info(
                "Job {} ({}): {} split(s) of reader {} go back to the enumerator", plan.name(), id, ids.size(), reader);
        callEnumerator("give the splits of reader " + reader + " back", e -> addBack(e, splits, reader));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void addBack(SplitEnumerator enumerator, List<SourceSplit> splits, int reader) {
        enumerator.addSplitsBack(splits, reader);
    }

    /** Deploys the tasks of a restart once they all ended and the wait is over. */
    @SuppressWarnings("FutureReturnValueIgnored") // the callback posts to the job master thread
    private void deployIfReady(RegionRestart restart) {
        if (!restarts.contains(restart)
                || !restart.waited
                || !restart.tasks.stream().allMatch(t -> states.get(t).isTerminal())) {
            return;
        }
        restarts.remove(restart);
        List<Integer> lost = restart.tasks.stream()
                .map(ExecutionGraph.Task::slot)
                .distinct()
                .filter(slot -> lostWorkers.contains(slots.get(slot).workerId()))
                .sorted()
                .toList();
        if (lost.isEmpty()) {
            redeploy(restart);
            return;
        }
        restarts.add(restart);
        restart.waited = false;
        placement
                .replace(id.value(), id.value(), lost)
                .whenComplete((replaced, error) -> post(() -> {
                    if (!restarts.remove(restart)) {
                        // taken into a later restart: the slots replace the lost ones for it
                        if (error == null && restarts.stream().anyMatch(r -> r.tasks.containsAll(restart.tasks))) {
                            List<Placement.Slot> updated = new ArrayList<>(slots);
                            replaced.forEach(slot -> updated.set(slot.index(), slot));
                            slots = List.copyOf(updated);
                        }
                        return;
                    }
                    if (error != null) {
                        fail(PipeForgeException.wrap(
                                error instanceof java.util.concurrent.CompletionException && error.getCause() != null
                                        ? error.getCause()
                                        : error));
                        return;
                    }
                    List<Placement.Slot> updated = new ArrayList<>(slots);
                    replaced.forEach(slot -> updated.set(slot.index(), slot));
                    slots = List.copyOf(updated);
                    redeploy(restart);
                }));
    }

    /** Deploys the tasks of a restart as new attempts, from the last completed checkpoint. */
    @SuppressWarnings("FutureReturnValueIgnored") // deployment failures post back
    private void redeploy(RegionRestart restart) {
        if (status.isTerminal() || status == JobStatus.CANCELLING || failure != null) {
            endIfDone();
            return;
        }
        var coordinator = checkpoints;
        var latest = coordinator == null
                ? org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Latest.NONE
                : coordinator.latest();
        for (ExecutionGraph.Task task : restart.tasks) {
            attempts.merge(task, 1, Integer::sum);
            states.put(task, TaskState.DEPLOYING);
        }
        for (ExecutionGraph.Task task : restart.tasks) {
            Placement.Slot slot = slots.get(task.slot());
            JobGraph.Vertex vertex = graph.vertex(task.vertex()).orElseThrow();
            TaskDeployment deployment = new TaskDeployment(
                            attempt(task),
                            deployed.get(task.vertex()),
                            vertex.parallelism(),
                            settings,
                            run,
                            slot.allocationId(),
                            inputs(task))
                    .restoring(restore(task, latest));
            slot.gateway().deployTask(deployment).whenComplete((ignored, error) -> {
                if (error != null) {
                    post(() -> fail(PipeForgeException.wrap(error)));
                }
            });
        }
        refreshTasks();
        LOG.info(
                "Job {} ({}) deployed {} task(s) again from checkpoint {}",
                plan.name(),
                id,
                restart.tasks.size(),
                latest.checkpointId());
    }

    /** What a restarted task restores: its states in the last completed checkpoint, by node. */
    private static TaskDeployment.Restore restore(
            ExecutionGraph.Task task,
            org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Latest latest) {
        if (latest.checkpointId() == 0) {
            return TaskDeployment.Restore.NONE;
        }
        Map<String, List<org.devlive.pipeforge.engine.rpc.StateHandle>> byNode = new LinkedHashMap<>();
        for (var handle : latest.of(task.vertex(), task.subtask())) {
            byNode.computeIfAbsent(handle.nodeId(), n -> new ArrayList<>()).add(handle);
        }
        return new TaskDeployment.Restore(latest.checkpointId(), byNode, latest.directory());
    }

    /**
     * Registers the source and sink tables of the run in the schema registry, and checks that the
     * source tables are those the restore point was taken with (unified schema design, section 6).
     *
     * @throws PipeForgeException {@code PF-SCHEMA-0001} when a source table changed since the point
     */
    private void registerSchemas() {
        var services = checkpointing;
        if (services == null) {
            return;
        }
        List<org.devlive.pipeforge.engine.master.checkpoint.SchemaRegistry.Entry> tables = new ArrayList<>();
        for (PlannedNode node : plan.nodes()) {
            switch (node.kind()) {
                case SOURCE -> node.outputTables()
                        .forEach(
                                t -> tables.add(new org.devlive.pipeforge.engine.master.checkpoint.SchemaRegistry.Entry(
                                        node.id(),
                                        org.devlive.pipeforge.engine.master.checkpoint.SchemaRegistry.Side.SOURCE,
                                        t)));
                case SINK -> node.inputTables()
                        .forEach(
                                t -> tables.add(new org.devlive.pipeforge.engine.master.checkpoint.SchemaRegistry.Entry(
                                        node.id(),
                                        org.devlive.pipeforge.engine.master.checkpoint.SchemaRegistry.Side.SINK,
                                        t)));
                default -> {}
            }
        }
        schemas = services.schemas().register(plan.name(), id.value(), tables, java.time.Instant.now());
        LOG.info("Job {} ({}) registered the schemas of {} table(s)", plan.name(), id, schemas.size());
        var point = restored;
        if (point == null) {
            return;
        }
        if (point.schemas() == null) {
            LOG.warn(
                    "Job {} ({}) starts from {}, which was taken before the schema registry; the schemas of its"
                            + " source tables are not checked",
                    plan.name(),
                    id,
                    point.directory());
            return;
        }
        point.checkSchemas(schemas);
    }

    /**
     * Has the sinks with save modes prepare their target tables (parallel batch design, section 7):
     * only when the run starts for the first time, so that a run going on from a checkpoint or
     * savepoint never drops or empties a table it wrote to.
     */
    private void applySaveModes() {
        for (PlannedNode node : plan.nodes()) {
            if (node.saveModes().isEmpty()) {
                continue;
            }
            if (restored != null) {
                LOG.info(
                        "Job {} ({}) starts from {}: the save modes of {} are not applied again",
                        plan.name(),
                        id,
                        restored.directory(),
                        node.id());
                continue;
            }
            SinkFactory factory = (SinkFactory) node.component().factory();
            Sink<?, ?> sink = callSink(node, "create the sink", () -> factory.createSink(context(node)));
            if (!(sink instanceof org.devlive.pipeforge.api.capability.SupportsSaveMode saving)) {
                continue;
            }
            var context = new MasterSinkContext(
                    job,
                    node.id(),
                    node.component().classLoader(),
                    id.value(),
                    node.rollback() == null ? null : node.rollback().mode());
            List<org.devlive.pipeforge.api.capability.SupportsSaveMode.Plan> plans = node.saveModes();
            if (node.rollback() != null
                    && node.rollback().mode()
                            == org.devlive.pipeforge.api.capability.SupportsRollback.Mode.STAGING_SWAP) {
                // the swap replaces the target when the run succeeds: emptying or dropping it first could
                // not be undone, and the sink builds a table it recreates as the run's staging table
                plans = plans.stream()
                        .map(p -> new org.devlive.pipeforge.api.capability.SupportsSaveMode.Plan(
                                p.table(),
                                p.exists(),
                                p.statements().stream()
                                        .filter(s -> switch (s.action()) {
                                            case TRUNCATE, DROP -> false;
                                            case CREATE -> !p.exists();
                                        })
                                        .toList(),
                                p.warnings(),
                                p.columns()))
                        .toList();
            }
            var applied = plans;
            callSink(node, "prepare the target tables", () -> {
                saving.applySaveMode(applied, context);
                return null;
            });
            LOG.info(
                    "Job {} ({}) prepared {} table(s) of {} with {} statement(s)",
                    plan.name(),
                    id,
                    node.saveModes().size(),
                    node.id(),
                    node.saveModes().stream()
                            .mapToInt(p -> p.statements().size())
                            .sum());
        }
    }

    /** Reads and checks the restore point the run starts from; {@code null} without one. */
    private org.devlive.pipeforge.engine.master.checkpoint.@Nullable RestorePoint readRestorePoint() {
        var settings = restoreFrom;
        if (settings == null) {
            return null;
        }
        var services = checkpointing;
        if (services == null) {
            throw PipeForgeException.of(ErrorCode.STORAGE_UNAVAILABLE)
                    .param("location", "checkpoint.dir")
                    .param("reason", "the master has no checkpoint storage to read " + settings.path() + " from")
                    .build();
        }
        var point =
                org.devlive.pipeforge.engine.master.checkpoint.RestorePoint.read(services.storage(), settings.path());
        Map<String, Integer> nodes = new LinkedHashMap<>();
        for (JobGraph.Vertex vertex : graph.vertices()) {
            vertex.nodes().forEach(n -> nodes.put(n.id(), vertex.parallelism()));
        }
        point.check(plan.name(), nodes, settings.allowNonRestoredState(), settings.allowOtherJob());
        LOG.info(
                "Job {} ({}) starts from {} (checkpoint {})", plan.name(), id, point.directory(), point.checkpointId());
        return point;
    }

    /** The states of a restore point by vertex and subtask, as tasks restore them. */
    private Map<String, Map<Integer, List<org.devlive.pipeforge.engine.rpc.StateHandle>>> byVertex(
            org.devlive.pipeforge.engine.master.checkpoint.RestorePoint point) {
        Map<String, Map<Integer, List<org.devlive.pipeforge.engine.rpc.StateHandle>>> states = new HashMap<>();
        String source = sourceVertex.head().id();
        for (JobGraph.Vertex vertex : graph.vertices()) {
            for (int subtask = 0; subtask < vertex.parallelism(); subtask++) {
                List<org.devlive.pipeforge.engine.rpc.StateHandle> handles = new ArrayList<>();
                for (PlannedNode node : vertex.nodes()) {
                    if (!point.rescaled(node.id(), vertex.parallelism())) {
                        point.of(List.of(node.id()), subtask).values().forEach(handles::addAll);
                    } else if (!node.id().equals(source)) {
                        // the states of the old subtasks are spread over the new ones
                        handles.addAll(point.spread(node.id(), subtask, vertex.parallelism()));
                    }
                    // the splits of a source with another parallelism go back to the enumerator
                }
                if (!handles.isEmpty()) {
                    states.computeIfAbsent(vertex.id(), v -> new HashMap<>()).put(subtask, handles);
                }
            }
        }
        return states;
    }

    /**
     * Takes a savepoint: a checkpoint kept until it is deleted by hand, in {@code
     * savepoints/<name>-<time>/} of the run.
     *
     * @param name its name, or {@code null} for {@code savepoint}
     * @return completes with the savepoint, or fails with why it could not be taken
     */
    public java.util.concurrent.CompletableFuture<
                    org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Completed>
            triggerSavepoint(@Nullable String name) {
        var result = new java.util.concurrent.CompletableFuture<
                org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Completed>();
        boolean posted = tryPost(() -> {
            var coordinator = checkpoints;
            if (coordinator == null) {
                result.completeExceptionally(PipeForgeException.of(ErrorCode.CHECKPOINT_FAILED)
                        .param("checkpoint", 0)
                        .param(
                                "reason",
                                "the run takes no checkpoints: the cluster has no checkpoint.dir, or the job"
                                        + " turned them off")
                        .build());
                return;
            }
            String named = name == null || name.isBlank() ? null : name;
            if (named != null && !named.matches("[A-Za-z0-9_.\\-]+")) {
                result.completeExceptionally(PipeForgeException.of(ErrorCode.REQUEST_INVALID)
                        .param(
                                "reason",
                                "a savepoint name has only letters, digits, '_', '-' and '.', not '" + named + "'")
                        .build());
                return;
            }
            coordinator
                    .trigger(org.devlive.pipeforge.engine.rpc.CheckpointType.SAVEPOINT, "SAVEPOINT", named)
                    .whenComplete((completed, error) -> {
                        if (error != null) {
                            result.completeExceptionally(error);
                        } else {
                            result.complete(completed);
                        }
                    });
        });
        if (!posted) {
            result.completeExceptionally(PipeForgeException.of(ErrorCode.CHECKPOINT_FAILED)
                    .param("checkpoint", 0)
                    .param("reason", "the run has ended")
                    .build());
        }
        return result;
    }

    /**
     * Pauses the run: its sources read no more after a savepoint; once the savepoint completed and
     * its sinks committed, the tasks are cancelled, the slots given back and the run ends {@code
     * PAUSED}. A new attempt of the run goes on from the savepoint. When the savepoint fails, the
     * sources read on and the run keeps running.
     *
     * @param name the savepoint's name, or {@code null} for {@code savepoint}
     * @return completes with the savepoint once the run is paused, or fails with why it did not pause
     */
    public java.util.concurrent.CompletableFuture<
                    org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Completed>
            pause(@Nullable String name) {
        var result = new java.util.concurrent.CompletableFuture<
                org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Completed>();
        boolean posted = tryPost(() -> {
            var coordinator = checkpoints;
            if (coordinator == null || status != JobStatus.RUNNING) {
                result.completeExceptionally(PipeForgeException.of(ErrorCode.CHECKPOINT_FAILED)
                        .param("checkpoint", 0)
                        .param(
                                "reason",
                                coordinator == null
                                        ? "the run takes no checkpoints, so it cannot pause"
                                        : "the run is " + status.name().toLowerCase(java.util.Locale.ROOT)
                                                + ", not running")
                        .build());
                return;
            }
            String named = name == null || name.isBlank() ? null : name;
            if (named != null && !named.matches("[A-Za-z0-9_.\\-]+")) {
                result.completeExceptionally(PipeForgeException.of(ErrorCode.REQUEST_INVALID)
                        .param(
                                "reason",
                                "a savepoint name has only letters, digits, '_', '-' and '.', not '" + named + "'")
                        .build());
                return;
            }
            LOG.info("Job {} ({}) pauses", plan.name(), id);
            status(JobStatus.PAUSING);
            coordinator
                    .trigger(org.devlive.pipeforge.engine.rpc.CheckpointType.SAVEPOINT, "PAUSE", named, true)
                    .whenComplete((completed, error) -> post(() -> {
                        if (error != null) {
                            if (status == JobStatus.PAUSING) {
                                LOG.warn("Job {} ({}) did not pause: {}", plan.name(), id, error.getMessage());
                                status(JobStatus.RUNNING);
                            }
                            result.completeExceptionally(error);
                            return;
                        }
                        if (status != JobStatus.PAUSING) {
                            // cancelled or failed meanwhile: the savepoint is kept, the run does not pause
                            result.completeExceptionally(PipeForgeException.of(ErrorCode.CHECKPOINT_FAILED)
                                    .param("checkpoint", completed.checkpointId())
                                    .param(
                                            "reason",
                                            "the run was " + status.name().toLowerCase(java.util.Locale.ROOT)
                                                    + " while it paused")
                                    .build());
                            return;
                        }
                        pausedWith = completed;
                        pausing = result;
                        LOG.info("Job {} ({}) paused with {}", plan.name(), id, completed.directory());
                        restarts.clear();
                        cancelTasks();
                        // answered once the tasks stopped and the run is paused
                        endIfDone();
                    }));
        });
        if (!posted) {
            result.completeExceptionally(PipeForgeException.of(ErrorCode.CHECKPOINT_FAILED)
                    .param("checkpoint", 0)
                    .param("reason", "the run has ended")
                    .build());
        }
        return result;
    }

    /** The savepoint the run paused with, or {@code null} when it did not pause. */
    public org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.@Nullable Completed pausedWith() {
        return pausedWith;
    }

    /** The enumerator's snapshot of checkpoint {@code checkpointId} was taken: remembers what was assigned before it. */
    private void marked(long checkpointId) {
        Map<Integer, Integer> sizes = new HashMap<>();
        assignedSince.forEach((reader, splits) -> sizes.put(reader, splits.size()));
        marks.put(checkpointId, sizes);
    }

    /** Checkpoint {@code checkpointId} completed: splits assigned before its snapshot are in its states. */
    private void checkpointed(long checkpointId) {
        Map<Integer, Integer> sizes = marks.remove(checkpointId);
        if (sizes == null) {
            return;
        }
        sizes.forEach((reader, size) -> {
            List<SourceSplit> splits = assignedSince.get(reader);
            if (splits != null) {
                splits.subList(0, Math.min(size, splits.size())).clear();
            }
        });
        marks.keySet().removeIf(other -> other < checkpointId);
        for (Map<Integer, Integer> later : marks.values()) {
            sizes.forEach((reader, size) -> later.computeIfPresent(reader, (r, n) -> Math.max(0, n - size)));
        }
    }

    /** The restarts decided so far, for tests and views. */
    int restarts() {
        return failureHandler.restarts();
    }

    @SuppressWarnings("FutureReturnValueIgnored") // each task reports its end itself
    private void cancelTasks() {
        states.forEach((task, state) -> {
            if (!state.isTerminal()) {
                gateway(task).cancelTask(attempt(task));
            }
        });
    }

    /** The restart a task waits in, or {@code null}. */
    private @Nullable RegionRestart restartOf(ExecutionGraph.Task task) {
        for (RegionRestart restart : restarts) {
            if (restart.tasks.contains(task)) {
                return restart;
            }
        }
        return null;
    }

    private void endIfDone() {
        if (status.isTerminal()
                || !restarts.isEmpty()
                || !states.values().stream().allMatch(TaskState::isTerminal)) {
            return;
        }
        if (failure == null && status != JobStatus.CANCELLING && pausedWith == null) {
            try {
                commit();
                if (rollbacks.any()) {
                    rollbacks.finalizeSuccess();
                }
            } catch (PipeForgeException e) {
                failure = e;
            }
        }
        closeEnumerator();
        JobStatus end = failure != null
                ? JobStatus.FAILED
                : pausedWith != null
                        ? JobStatus.PAUSED
                        : status == JobStatus.CANCELLING ? JobStatus.CANCELLED : JobStatus.SUCCESS;
        boolean rollingBack = rollbacks.any()
                && pausedWith == null
                && ((end == JobStatus.FAILED && !rollbackByRequest)
                        || (end == JobStatus.CANCELLED && rollbackOnCancel));
        if (rollingBack) {
            status(JobStatus.ROLLING_BACK);
            var result = rollbacks.rollback(java.time.Clock.systemUTC());
            rollback = result;
            if (result.state() == org.devlive.pipeforge.engine.api.RollbackResult.State.FAILED
                    && end != JobStatus.FAILED) {
                // a cancel whose rollback failed ends as a failure: the target is not as it was
                end = JobStatus.FAILED;
                failure = result.firstError();
            }
        }
        countSplits();
        if (checkpoints != null) {
            checkpoints.stop(end);
            checkpointStats = checkpoints.stats();
        }
        JobMetrics last = withCheckpoints(aggregator.sample(
                System.nanoTime(),
                0,
                end == JobStatus.SUCCESS ? MetricsAggregator.Phase.SUCCEEDED : MetricsAggregator.Phase.STOPPED));
        if (end == JobStatus.SUCCESS) {
            // a job that read everything knows its rows exactly
            last = last.withExpected(last.rowsRead(), "COMPLETED");
        }
        published = last;
        status(end);
        LOG.info("Job {} ({}) ended: {}", plan.name(), id, end);
        var answer = pausing;
        if (answer != null) {
            if (end == JobStatus.PAUSED) {
                answer.complete(java.util.Objects.requireNonNull(pausedWith));
            } else {
                answer.completeExceptionally(
                        failure != null
                                ? failure
                                : PipeForgeException.of(ErrorCode.CHECKPOINT_FAILED)
                                        .param(
                                                "checkpoint",
                                                java.util.Objects.requireNonNull(pausedWith)
                                                        .checkpointId())
                                        .param(
                                                "reason",
                                                "the run ended " + end.name().toLowerCase(java.util.Locale.ROOT))
                                        .build());
            }
        }
        placement.release();
        handle.result.complete(new JobResult(id, end, failure, last, rollback));
        thread.shutdown();
        enumeratorThread.shutdownNow();
        onEnded.run();
    }

    // ------------------------------------------------------------------ commit

    /** Commits what the sinks prepared after the last checkpoint, at the end of the run. */
    private void commit() {
        var coordinator = checkpoints;
        if (coordinator != null && plan.checkpoint().onFinish()) {
            // a last checkpoint records what the sinks prepared before it is committed
            Map<ExecutionAttemptId, List<SerializedValue>> prepared = new LinkedHashMap<>();
            committables.forEach((task, values) -> prepared.put(attempt(task), values));
            coordinator.finish(sinkVertex.tail().id(), prepared);
            checkpointStats = coordinator.stats();
            return;
        }
        List<SerializedValue> all = new ArrayList<>();
        committables.values().forEach(all::addAll);
        commit(all);
    }

    /**
     * Commits committables with the sink's committer, then its global committer; the committers
     * must take a committable they committed before as committed.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commit(List<SerializedValue> committables) {
        if (committables.isEmpty()) {
            return;
        }
        PlannedNode node = sinkVertex.tail();
        SinkFactory factory = (SinkFactory) node.component().factory();
        Sink<Object, Object> sink =
                (Sink<Object, Object>) callSink(node, "create the sink", () -> factory.createSink(context(node)));
        committingSink = sink;
        List<Object> values = new ArrayList<>();
        for (SerializedValue value : committables) {
            values.add(callSink(node, "read a committable", () -> value.deserialize(sink.committableSerializer())));
        }
        Optional<SinkCommitter<Object>> committer = callSink(node, "create the committer", sink::createCommitter);
        if (committer.isPresent()) {
            List<Object> pending = values;
            for (int attempt = 1; !pending.isEmpty(); attempt++) {
                List<Object> current = pending;
                pending = callSink(node, "commit", () -> committer.get().commit(current));
                if (!pending.isEmpty() && attempt >= COMMIT_ATTEMPTS) {
                    throw commitFailed(
                            node,
                            pending.size() + " committable(s) still failed after " + COMMIT_ATTEMPTS + " attempts",
                            null);
                }
            }
        }
        Optional<GlobalCommitter<Object, ?>> global =
                callSink(node, "create the global committer", sink::createGlobalCommitter);
        if (global.isPresent()) {
            GlobalCommitter raw = global.get();
            callSink(node, "commit globally", () -> {
                Object combined = raw.combine(values);
                raw.commit(List.of(combined));
                return null;
            });
        }
        aggregator.committed();
        LOG.info("Job {} ({}) committed {} committable(s) of {}", plan.name(), id, values.size(), node.id());
    }

    private <T> T callSink(PlannedNode node, String operation, PluginAction<T> action) {
        try {
            return call(node, action);
        } catch (PipeForgeException e) {
            throw e;
        } catch (Exception e) {
            PipeForgeException known = classified(node, e, committingSink);
            if (known != null) {
                throw withScope(known, scope(node), e);
            }
            throw commitFailed(node, operation + ": " + reason(e), e);
        }
    }

    /** What the plugin's classifiers, the created component first, make of {@code error}. */
    private static @Nullable PipeForgeException classified(
            PlannedNode node, Throwable error, @Nullable Object component) {
        try {
            return call(
                    node,
                    () -> org.devlive.pipeforge.core.plan.ErrorClassifiers.classify(
                            error, component, node.component().factory()));
        } catch (Exception e) {
            return null;
        }
    }

    private PipeForgeException commitFailed(PlannedNode node, String reason, @Nullable Throwable cause) {
        return PipeForgeException.of(ErrorCode.COMMIT_FAILED)
                .param("node", node.id())
                .param("reason", reason)
                .scope(scope(node))
                .cause(cause)
                .build();
    }

    // ------------------------------------------------------------------ enumerator

    private interface EnumeratorAction {
        void run(SplitEnumerator<SourceSplit, ?> enumerator) throws Exception;
    }

    private void callEnumerator(String operation, EnumeratorAction action) {
        SplitEnumerator<SourceSplit, ?> current = enumerator;
        if (current == null || enumeratorStuck) {
            return;
        }
        try {
            onEnumerator(operation, () -> {
                action.run(current);
                totalSplits = current.totalSplits().orElse(-1);
                return null;
            });
        } catch (PipeForgeException e) {
            fail(e);
        }
    }

    /**
     * Runs an enumerator call on the enumerator thread and waits for it up to the enumerator
     * timeout. A call that times out is interrupted and fails the job; the enumerator is not
     * called again, since it may still be blocked.
     */
    private <T> T onEnumerator(String operation, PluginAction<T> action) {
        java.util.concurrent.Future<T> call = enumeratorThread.submit(() -> callSource(operation, action));
        try {
            return call.get(enumeratorTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            call.cancel(true);
            enumeratorStuck = true;
            PlannedNode node = sourceVertex.head();
            throw PipeForgeException.of(ErrorCode.ENUMERATOR_TIMEOUT)
                    .param("node", node.id())
                    .param("operation", operation)
                    .param("timeoutMs", enumeratorTimeout.toMillis())
                    .scope(scope(node))
                    .build();
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw PipeForgeException.wrap(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            call.cancel(true);
            throw PipeForgeException.wrap(e);
        }
    }

    private <T> T callSource(String operation, PluginAction<T> action) {
        PlannedNode node = sourceVertex.head();
        try {
            return call(node, action);
        } catch (PipeForgeException e) {
            throw e.scope().node() != null ? e : withScope(e, scope(node));
        } catch (Exception e) {
            PipeForgeException known = classified(node, e, source);
            if (known != null) {
                throw known.scope().node() != null ? known : withScope(known, scope(node), e);
            }
            throw PipeForgeException.of(ErrorCode.SOURCE_FAILED)
                    .param("node", node.id())
                    .param("reason", operation + ": " + reason(e))
                    .scope(scope(node))
                    .cause(e)
                    .build();
        }
    }

    private void closeEnumerator() {
        SplitEnumerator<SourceSplit, ?> current = enumerator;
        if (enumeratorStuck) {
            LOG.warn("The enumerator of job {} timed out before; it is not closed", plan.name());
            enumerator = null;
        } else if (current != null) {
            enumerator = null;
            try {
                onEnumerator("close the enumerator", () -> {
                    current.close();
                    return null;
                });
            } catch (PipeForgeException e) {
                LOG.warn("Closing the enumerator of job {} failed", plan.name(), e);
            }
        }
    }

    @SuppressWarnings("FutureReturnValueIgnored") // a lost event fails its task, which reports it
    private void assign(Map<Integer, ? extends List<? extends SourceSplit>> assignment) {
        Source<SourceSplit, ?> owner = source;
        if (owner == null) {
            throw new IllegalStateException("The source is not created");
        }
        assignment.forEach((reader, splits) -> {
            if (reader < 0 || reader >= parallelism) {
                throw new IllegalArgumentException(
                        "Reader " + reader + " does not exist; parallelism is " + parallelism);
            }
            List<SerializedValue> values = new ArrayList<>(splits.size());
            Set<String> owned = owners.computeIfAbsent(reader, r -> ConcurrentHashMap.newKeySet());
            List<SourceSplit> since = assignedSince.computeIfAbsent(reader, r -> new ArrayList<>());
            for (SourceSplit split : splits) {
                owned.add(split.splitId());
                since.add(split);
                values.add(callSource(
                        "write split " + split.splitId(), () -> SerializedValue.of(owner.splitSerializer(), split)));
            }
            splitEvents.send(
                    reader, new OperatorEvent.AddSplits(sourceVertex.head().id(), values));
        });
    }

    /** The enumerator's view of the job; it is only called on the job master thread. */
    private final class LocalEnumeratorContext implements EnumeratorContext<SourceSplit> {
        @Override
        public JobContext job() {
            return job;
        }

        @Override
        public int parallelism() {
            return parallelism;
        }

        @Override
        public Set<Integer> registeredReaders() {
            return Set.copyOf(readers);
        }

        @Override
        public void assignSplits(Map<Integer, List<SourceSplit>> assignment) {
            assign(assignment);
        }

        @Override
        public void signalNoMoreSplits(int readerId) {
            splitEvents.send(
                    readerId, new OperatorEvent.NoMoreSplits(sourceVertex.head().id()));
        }

        @Override
        public void reportTableSkipped(org.devlive.pipeforge.api.row.TableId table, Throwable error) {
            String reason = error.getMessage() == null ? error.getClass().getName() : error.getMessage();
            aggregator.skipped(sourceVertex.head().id(), table.toQualifiedName(), reason);
        }
    }

    // ------------------------------------------------------------------ helpers

    @FunctionalInterface
    private interface PluginAction<T> {
        T call() throws Exception;
    }

    private static <T> T call(PlannedNode node, PluginAction<T> action) throws Exception {
        Thread current = Thread.currentThread();
        ClassLoader previous = current.getContextClassLoader();
        current.setContextClassLoader(node.component().classLoader());
        try {
            return action.call();
        } finally {
            current.setContextClassLoader(previous);
        }
    }

    private FactoryContext context(PlannedNode node) {
        return new MasterFactoryContext(
                node.id(),
                node.config(),
                job,
                node.inputTables(),
                node.component().classLoader(),
                expressions);
    }

    private ErrorScope scope(PlannedNode node) {
        return ErrorScope.node(node.id()).withJob(plan.name()).withRun(id.value());
    }

    private static PipeForgeException withScope(PipeForgeException error, ErrorScope scope) {
        return withScope(error, scope, null);
    }

    /** {@code error} in {@code scope}; {@code original} is the cause when the error has none. */
    private static PipeForgeException withScope(
            PipeForgeException error, ErrorScope scope, @Nullable Throwable original) {
        PipeForgeException.Builder builder = PipeForgeException.of(error.code())
                .scope(scope)
                .kind(error.kind())
                .cause(error.getCause() != null ? error.getCause() : original);
        error.params().forEach(builder::param);
        return builder.build();
    }

    private static String reason(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    /**
     * The chain as a worker receives it: written in the task description format and read back,
     * with components resolved from the ones of the plan, as a worker resolves them from its
     * plugins. Local runs check the format this way.
     */
    static ChainDescriptor described(ChainDescriptor chain, RunContext run) {
        ChainCodec.Encoded encoded = ChainCodec.encode(chain, run);
        return ChainCodec.decode(encoded.descriptor(), encoded.secrets(), (kind, type, plugin) -> chain.nodes().stream()
                        .filter(n -> n.kind() == kind
                                && n.type().equals(type)
                                && n.plugin().equals(plugin))
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException("The task description names " + kind.id() + " "
                                + type + " of " + plugin + ", which the plan does not use"))
                        .component())
                .chain();
    }

    /**
     * A split and where it is.
     *
     * @param finished whether the split was read: its reader reported it, or the reader finished
     */
    public record SplitView(String node, String split, int subtask, boolean finished) {}

    /** Every split the enumerator assigned, by reader and split ID; safe from any thread. */
    public List<SplitView> splits() {
        Set<Integer> finished = new java.util.HashSet<>();
        for (TaskView task : taskView) {
            if (task.attempt().vertexId().equals(sourceVertex.id()) && task.state() == TaskState.FINISHED) {
                finished.add(task.attempt().subtask());
            }
        }
        List<SplitView> splits = new ArrayList<>();
        String node = sourceVertex.head().id();
        splitOwners().forEach((reader, owned) -> owned.stream()
                .sorted()
                .forEach(split -> splits.add(new SplitView(
                        node, split, reader, finished.contains(reader) || finishedSplits.contains(split)))));
        return splits;
    }

    /**
     * Reads the log of a task of this run from the worker it ran on; safe from any thread.
     *
     * @throws PipeForgeException {@link ErrorCode#TASK_LOG_NOT_FOUND} for a task this run does not have
     */
    public java.util.concurrent.CompletableFuture<Void> readLog(
            ExecutionAttemptId attempt,
            org.devlive.pipeforge.engine.rpc.LogQuery query,
            java.util.function.Consumer<org.devlive.pipeforge.engine.rpc.LogChunk> chunks) {
        TaskView task = taskView.stream()
                .filter(t -> t.attempt().equals(attempt))
                .findFirst()
                .orElse(null);
        List<Placement.Slot> current = slots;
        if (task == null || attempt.subtask() >= current.size()) {
            throw PipeForgeException.of(ErrorCode.TASK_LOG_NOT_FOUND)
                    .param("task", attempt.toString())
                    .param("worker", task == null ? "-" : task.workerId())
                    .build();
        }
        // subtask i of every vertex runs in slot i
        return current.get(attempt.subtask()).gateway().readLog(attempt, query, chunks);
    }

    /** The splits every reader was given, by reader. */
    public Map<Integer, Set<String>> splitOwners() {
        Map<Integer, Set<String>> copy = new java.util.TreeMap<>();
        owners.forEach((reader, splits) -> copy.put(reader, Set.copyOf(splits)));
        return copy;
    }

    /**
     * A task of the run.
     *
     * @param workerId where it runs, or {@code local}
     */
    public record TaskView(ExecutionAttemptId attempt, TaskState state, String workerId) {}

    /** What the failure handler decided about the failure, or {@code null}; read it on the job master thread. */
    FailureHandler.@Nullable Decision decision() {
        return decision;
    }

    /** The error the run failed with, or {@code null}; read it on the job master thread. */
    @Nullable
    PipeForgeException failure() {
        return failure;
    }

    /** The tasks of the run with their states; empty before they are deployed. */
    public List<TaskView> tasks() {
        return taskView;
    }

    /** Learns every change of the run's status, on the job master thread; set before {@link #start}. */
    public void onStatus(java.util.function.Consumer<JobStatus> listener) {
        this.statusListener = listener;
    }

    private void status(JobStatus next) {
        status = next;
        try {
            statusListener.accept(next);
        } catch (RuntimeException e) {
            LOG.warn("A status listener of job {} failed", plan.name(), e);
        }
    }

    /** The tasks in the order of the execution graph: vertex by vertex, then by subtask. */
    private void refreshTasks() {
        List<TaskView> view = new ArrayList<>();
        states.forEach((task, state) -> view.add(new TaskView(
                attempt(task),
                state,
                task.slot() < slots.size() ? slots.get(task.slot()).workerId() : "")));
        taskView = List.copyOf(view);
    }

    private TaskExecutorGateway gateway(ExecutionGraph.Task task) {
        return slots.get(task.slot()).gateway();
    }

    private ExecutionAttemptId attempt(ExecutionGraph.Task task) {
        return new ExecutionAttemptId(id.value(), task.vertex(), task.subtask(), attempts.getOrDefault(task, 0));
    }

    private ExecutionGraph.Task readerTask(int subtask) {
        return new ExecutionGraph.Task(sourceVertex.id(), subtask, subtask);
    }

    /** The attempt of reader {@code subtask}: the task of the source vertex. */
    private ExecutionAttemptId reader(int subtask) {
        return attempt(readerTask(subtask));
    }

    /**
     * Gives the aggregator the splits in all (those the enumerator makes, once it says, else those
     * assigned so far) and the splits read: reported by their readers, or of readers that finished.
     */
    private void countSplits() {
        int assigned = 0;
        int finished = 0;
        for (Map.Entry<Integer, Set<String>> owned : owners.entrySet()) {
            assigned += owned.getValue().size();
            boolean readerDone = states.get(readerTask(owned.getKey())) == TaskState.FINISHED;
            for (String split : owned.getValue()) {
                if (readerDone || finishedSplits.contains(split)) {
                    finished++;
                }
            }
        }
        aggregator.splits(Math.max(assigned, totalSplits), finished);
    }

    /** Publishes the current metrics; runs once per metrics interval while the job runs. */
    private void publish() {
        countSplits();
        if (!status.isTerminal()) {
            int running = (int)
                    states.values().stream().filter(s -> s == TaskState.RUNNING).count();
            if (checkpoints != null) {
                checkpointStats = checkpoints.stats();
            }
            published = withCheckpoints(aggregator.sample(System.nanoTime(), running, MetricsAggregator.Phase.RUNNING));
            remember(published);
        }
    }

    private JobMetrics withCheckpoints(JobMetrics metrics) {
        var stats = checkpointStats;
        long expected = rowsExpected;
        String source = rowsExpectedSource;
        return metrics.withCheckpoints(
                        stats.lastCompletedId(), stats.lastDurationMs(), stats.lastSize(), stats.failures())
                .withExpected(
                        source != null ? expected : -1,
                        source != null ? source : totalSplits > 0 ? "SPLITS" : "UNKNOWN");
    }

    /**
     * Asks a source that knows its rows how many it will read (parallel batch design, section 6). A
     * source that cannot tell, or fails to, leaves the progress to the splits: the run goes on.
     */
    private void estimateRows(PlannedNode node, Source<?, ?> created) {
        if (!(created instanceof org.devlive.pipeforge.api.capability.SupportsRowCount counting)) {
            return;
        }
        try {
            long rows = call(node, counting::estimatedRowCount);
            if (rows >= 0) {
                rowsExpectedSource = call(node, counting::rowCountSource).name();
                rowsExpected = rows;
                LOG.info("Job {} ({}): {} expects {} rows ({})", plan.name(), id, node.id(), rows, rowsExpectedSource);
            }
        } catch (Exception e) {
            LOG.warn("Job {} ({}): {} could not tell its rows: {}", plan.name(), id, node.id(), e.toString());
        }
    }

    private void remember(JobMetrics sample) {
        synchronized (history) {
            history.addLast(sample);
            // keep the newest sample that is at least a window old, as the base of the window
            while (history.size() > 2) {
                JobMetrics second = history.stream().skip(1).findFirst().orElseThrow();
                if (second.elapsedMs() > sample.elapsedMs() - org.devlive.pipeforge.engine.api.RunAnalyzer.WINDOW_MS) {
                    break;
                }
                history.removeFirst();
            }
        }
    }

    /**
     * The run analysis: of the last {@link org.devlive.pipeforge.engine.api.RunAnalyzer#WINDOW_MS}
     * while the run is running, of the whole run once it ended.
     */
    public org.devlive.pipeforge.engine.api.RunAnalysis analysis() {
        JobStatus now = status;
        JobMetrics current = published;
        List<JobMetrics> samples;
        synchronized (history) {
            samples = new ArrayList<>(history);
        }
        if (samples.isEmpty() || samples.get(samples.size() - 1) != current) {
            samples.add(current);
        }
        return org.devlive.pipeforge.engine.api.RunAnalyzer.analyze(plan.name(), now, samples);
    }

    /** The metrics published last: at most one metrics interval old while running, final once ended. */
    private JobMetrics metrics() {
        return published;
    }

    private void post(Runnable action) {
        tryPost(action);
    }

    /** Runs {@code action} on the job master thread; {@code false} when the run has ended. */
    private boolean tryPost(Runnable action) {
        try {
            thread.execute(() -> run(action));
            return true;
        } catch (RejectedExecutionException e) {
            // the job has ended; late messages are dropped
            return false;
        }
    }

    /** Runs an event of the job master; an unexpected exception fails the job. */
    private void run(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            LOG.error("Job master of {} failed", plan.name(), e);
            fail(PipeForgeException.wrap(e));
        }
    }

    private record MasterSinkContext(
            JobContext job,
            String nodeName,
            ClassLoader classLoader,
            @Nullable String runId,
            org.devlive.pipeforge.api.capability.SupportsRollback.@Nullable Mode rollbackMode)
            implements org.devlive.pipeforge.api.sink.SinkContext {

        MasterSinkContext(JobContext job, String nodeName, ClassLoader classLoader) {
            this(job, nodeName, classLoader, null, null);
        }
    }

    private record MasterFactoryContext(
            String nodeName,
            ReadonlyConfig options,
            JobContext job,
            List<CatalogTable> inputTables,
            ClassLoader classLoader,
            ExpressionCompiler expressions)
            implements FactoryContext {}

    private final class Handle implements JobHandle {
        private final CompletableFuture<JobResult> result = new CompletableFuture<>();

        @Override
        public JobId id() {
            return id;
        }

        @Override
        public String name() {
            return plan.name();
        }

        @Override
        public JobStatus status() {
            return status;
        }

        @Override
        public JobMetrics metrics() {
            return JobMaster.this.metrics();
        }

        @Override
        public CompletableFuture<JobResult> result() {
            return result.copy();
        }

        @Override
        public void cancel() {
            JobMaster.this.cancel();
        }
    }
}
