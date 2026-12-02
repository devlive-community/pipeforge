/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.master;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.engine.api.JobId;
import org.devlive.pipeforge.engine.api.JobMetrics;
import org.devlive.pipeforge.engine.api.JobResult;
import org.devlive.pipeforge.engine.api.JobStatus;
import org.devlive.pipeforge.engine.api.SubmitOptions;
import org.devlive.pipeforge.engine.master.RunStates.State;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The entry of the master for the server: it accepts runs, gives each one a {@link JobMaster},
 * follows its states and keeps the runs that ended for a while. Submitting the same run ID again
 * returns the run that exists, so a retried submission does not start a second run.
 */
public final class Dispatcher implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Dispatcher.class);

    /**
     * A run to start (protocol specification, section 2.1: the master plans the definition again
     * with the plugin versions the server chose).
     *
     * @param plugins plugin ID to the version the server planned with
     * @param timeout how long this attempt may be running, without waiting for slots or being
     *     paused; {@code null} for the job's {@code env.timeout.run}
     */
    public record Submission(
            String jobId,
            String runId,
            String definition,
            Map<String, String> variables,
            @Nullable Instant scheduledTime,
            Map<String, String> plugins,
            @Nullable Duration timeout,
            org.devlive.pipeforge.engine.master.checkpoint.RestorePoint.@Nullable Settings restore,
            int attempt,
            boolean rollbackByRequest) {

        /** An attempt whose failure the job master rolls back itself. */
        public Submission(
                String jobId,
                String runId,
                String definition,
                Map<String, String> variables,
                @Nullable Instant scheduledTime,
                Map<String, String> plugins,
                @Nullable Duration timeout,
                org.devlive.pipeforge.engine.master.checkpoint.RestorePoint.@Nullable Settings restore,
                int attempt) {
            this(jobId, runId, definition, variables, scheduledTime, plugins, timeout, restore, attempt, false);
        }

        /** The first attempt of a run that starts from {@code restore}. */
        public Submission(
                String jobId,
                String runId,
                String definition,
                Map<String, String> variables,
                @Nullable Instant scheduledTime,
                Map<String, String> plugins,
                @Nullable Duration timeout,
                org.devlive.pipeforge.engine.master.checkpoint.RestorePoint.@Nullable Settings restore) {
            this(jobId, runId, definition, variables, scheduledTime, plugins, timeout, restore, 1);
        }

        /** A submission that starts from the beginning. */
        public Submission(
                String jobId,
                String runId,
                String definition,
                Map<String, String> variables,
                @Nullable Instant scheduledTime,
                Map<String, String> plugins,
                @Nullable Duration timeout) {
            this(jobId, runId, definition, variables, scheduledTime, plugins, timeout, null, 1);
        }

        public Submission {
            Objects.requireNonNull(jobId, "jobId");
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(definition, "definition");
            variables = Map.copyOf(variables);
            plugins = Map.copyOf(plugins);
        }
    }

    /** Turns a submission into a plan whose components stay usable until it is closed. */
    @FunctionalInterface
    public interface Planning {
        Planned plan(Submission submission);
    }

    /**
     * A plan and what keeps its components loaded.
     *
     * @param options the engine settings of this run, or {@code null} for those of the dispatcher
     */
    public record Planned(JobPlan plan, AutoCloseable components, @Nullable SubmitOptions options) {
        public Planned(JobPlan plan, AutoCloseable components) {
            this(plan, components, null);
        }
    }

    /** Where the tasks of a run go. */
    @FunctionalInterface
    public interface Placements {
        Placement forRun(JobPlan plan);
    }

    /** A run as the server sees it. */
    public record RunStatus(
            String runId,
            String jobId,
            String jobName,
            State state,
            List<RunStates.Transition> transitions,
            @Nullable PipeForgeException error,
            List<JobMaster.TaskView> tasks,
            long lastCheckpointId,
            long lastCheckpointMs,
            int attempt,
            org.devlive.pipeforge.engine.api.@Nullable RollbackResult rollback) {

        /** A run that rolled nothing back. */
        public RunStatus(
                String runId,
                String jobId,
                String jobName,
                State state,
                List<RunStates.Transition> transitions,
                @Nullable PipeForgeException error,
                List<JobMaster.TaskView> tasks,
                long lastCheckpointId,
                long lastCheckpointMs,
                int attempt) {
            this(
                    runId,
                    jobId,
                    jobName,
                    state,
                    transitions,
                    error,
                    tasks,
                    lastCheckpointId,
                    lastCheckpointMs,
                    attempt,
                    null);
        }

        /** The first attempt of a run. */
        public RunStatus(
                String runId,
                String jobId,
                String jobName,
                State state,
                List<RunStates.Transition> transitions,
                @Nullable PipeForgeException error,
                List<JobMaster.TaskView> tasks,
                long lastCheckpointId,
                long lastCheckpointMs) {
            this(runId, jobId, jobName, state, transitions, error, tasks, lastCheckpointId, lastCheckpointMs, 1);
        }

        /** A run without checkpoints. */
        public RunStatus(
                String runId,
                String jobId,
                String jobName,
                State state,
                List<RunStates.Transition> transitions,
                @Nullable PipeForgeException error,
                List<JobMaster.TaskView> tasks) {
            this(runId, jobId, jobName, state, transitions, error, tasks, 0, 0);
        }

        public Instant started() {
            return transitions.get(0).at();
        }

        /** When the run ended, or {@code null} while it runs. */
        public @Nullable Instant ended() {
            return state.isTerminal() ? transitions.get(transitions.size() - 1).at() : null;
        }
    }

    private final class Run {
        /** The submission, the plan and the job master of the current attempt: a resumed run has a new one. */
        volatile Submission submission;

        volatile JobPlan plan;
        volatile JobMaster master;
        final RunStates states;

        @Nullable
        ScheduledFuture<?> timer;

        volatile boolean timedOut;
        /** How long the run has been running in this attempt before {@link #runningSince}. */
        long usedMs;
        /** Since when it runs, in clock milliseconds; {@code -1} while it does not. */
        long runningSince = -1;

        volatile @Nullable JobResult result;
        /** Taken when the run reaches its final state, on the job master thread. */
        volatile @Nullable PipeForgeException error;

        Run(Submission submission, JobPlan plan, JobMaster master) {
            this.submission = submission;
            this.plan = plan;
            this.master = master;
            this.states = new RunStates(clock.instant());
        }

        RunStatus status() {
            return new RunStatus(
                    submission.runId(),
                    submission.jobId(),
                    plan.name(),
                    states.state(),
                    states.transitions(),
                    error,
                    master.tasks(),
                    master.checkpointStats().lastCompletedId(),
                    master.checkpointStats().lastCompletedAtMs(),
                    submission.attempt(),
                    master.rollback());
        }
    }

    private final Planning planning;
    private final Placements placements;
    private final JobMasters jobs;
    private final SubmitOptions options;
    private final ScheduledExecutorService timers;
    private final Clock clock;
    private final int retained;
    private final Map<String, Run> runs = new LinkedHashMap<>();
    private volatile org.devlive.pipeforge.engine.master.checkpoint.@Nullable Checkpoints checkpoints;

    /**
     * @param timers runs the timeouts of runs
     * @param retained how many ended runs are kept
     */
    public Dispatcher(
            Planning planning,
            Placements placements,
            JobMasters jobs,
            SubmitOptions options,
            ScheduledExecutorService timers,
            Clock clock,
            int retained) {
        this.planning = planning;
        this.placements = placements;
        this.jobs = jobs;
        this.options = options;
        this.timers = timers;
        this.clock = clock;
        this.retained = retained;
    }

    /** Runs submitted from now on take checkpoints with these, as their jobs ask. */
    public Dispatcher withCheckpoints(org.devlive.pipeforge.engine.master.checkpoint.Checkpoints checkpoints) {
        this.checkpoints = checkpoints;
        return this;
    }

    /**
     * Accepts a run and starts it; the run of an ID that exists already is returned as it is.
     *
     * @throws PipeForgeException when the definition cannot be planned
     */
    @SuppressWarnings("FutureReturnValueIgnored") // the callback records the end of the run
    public RunStatus submit(Submission submission) {
        synchronized (this) {
            Run existing = runs.get(submission.runId());
            if (existing != null && !resumes(existing, submission) && !retries(existing, submission)) {
                return existing.status();
            }
        }
        Planned planned = planning.plan(submission);
        Run run;
        synchronized (this) {
            Run existing = runs.get(submission.runId());
            boolean resuming = existing != null && resumes(existing, submission);
            if (existing != null && !resuming && !retries(existing, submission)) {
                close(planned.components());
                return existing.status();
            }
            JobPlan plan = planned.plan();
            JobMaster master = new JobMaster(
                    new JobId(submission.runId()),
                    plan,
                    ChainTopology.graph(plan),
                    planned.options() != null ? planned.options() : options,
                    placements.forRun(plan),
                    () -> jobs.remove(submission.runId()),
                    checkpoints,
                    submission.restore());
            master.rollbackByRequest(submission.rollbackByRequest())
                    .startsOver(submission.attempt() > 1 && submission.restore() == null);
            if (resuming) {
                // a paused run goes on, in a new attempt from its savepoint
                run = existing;
                run.submission = submission;
                run.plan = plan;
                run.master = master;
                run.error = null;
                run.result = null;
                run.states.move(
                        State.QUEUE,
                        clock.instant(),
                        "resumed from "
                                + java.util.Objects.requireNonNull(submission.restore())
                                        .path());
            } else {
                run = new Run(submission, plan, master);
                runs.put(submission.runId(), run);
            }
            trim();
        }
        Run started = run;
        JobMaster attempt = started.master;
        attempt.onStatus(status -> {
            if (started.master == attempt) {
                moved(started, status);
            }
        });
        attempt.handle().result().whenComplete((result, error) -> ended(started, result, planned));
        jobs.add(started.master);
        started.master.start();
        LOG.info("Run {} of job {} accepted", submission.runId(), started.plan.name());
        return started.status();
    }

    /**
     * The handle of a run, to wait for its result and follow its metrics in the same process.
     *
     * @throws PipeForgeException {@link ErrorCode#RUN_NOT_FOUND} for an unknown run
     */
    /** Whether {@code submission} resumes the paused run {@code existing}. */
    private static boolean resumes(Run existing, Submission submission) {
        return existing.states.state() == State.PAUSED && submission.restore() != null;
    }

    /** Whether {@code submission} is a later attempt of the run {@code existing}, which ended. */
    private static boolean retries(Run existing, Submission submission) {
        return existing.states.state().isTerminal() && submission.attempt() > existing.submission.attempt();
    }

    /**
     * Pauses a run with a savepoint; it is resumed by submitting it again with the savepoint as its
     * restore point.
     *
     * @throws PipeForgeException {@link ErrorCode#RUN_NOT_FOUND} for an unknown run
     */
    public java.util.concurrent.CompletableFuture<
                    org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Completed>
            pause(String runId, @Nullable String name) {
        return find(runId).master.pause(name);
    }

    /**
     * Takes a savepoint of a run.
     *
     * @throws PipeForgeException {@link ErrorCode#RUN_NOT_FOUND} for an unknown run
     */
    public java.util.concurrent.CompletableFuture<
                    org.devlive.pipeforge.engine.master.checkpoint.CheckpointCoordinator.Completed>
            triggerSavepoint(String runId, @Nullable String name) {
        JobMaster master;
        synchronized (this) {
            Run run = runs.get(runId);
            if (run == null) {
                throw PipeForgeException.of(ErrorCode.RUN_NOT_FOUND)
                        .param("run", runId)
                        .build();
            }
            master = run.master;
        }
        return master.triggerSavepoint(name);
    }

    public synchronized org.devlive.pipeforge.engine.api.JobHandle handle(String runId) {
        Run run = runs.get(runId);
        if (run == null) {
            throw PipeForgeException.of(ErrorCode.RUN_NOT_FOUND)
                    .param("run", runId)
                    .build();
        }
        return run.master.handle();
    }

    /**
     * Cancels a run; a run that has ended is left as it is.
     *
     * @throws PipeForgeException {@link ErrorCode#RUN_NOT_FOUND} for an unknown run
     */
    public RunStatus cancel(String runId, String reason) {
        return cancel(runId, reason, false);
    }

    /**
     * Cancels a run; with {@code rollback} its sinks then take back what it wrote. A run that has
     * ended is left as it is.
     *
     * @throws PipeForgeException {@link ErrorCode#RUN_NOT_FOUND} for an unknown run
     */
    public RunStatus cancel(String runId, String reason, boolean rollback) {
        Run run = find(runId);
        if (run.states.state() == State.PAUSED) {
            // nothing runs: the run ends here, its savepoint stays
            run.states.move(State.CANCELLED, clock.instant(), reason);
            return run.status();
        }
        if (!run.states.state().isTerminal()) {
            LOG.info("Cancelling run {}{}: {}", runId, rollback ? " with rollback" : "", reason);
            run.master.cancel(rollback);
        }
        return run.status();
    }

    /**
     * The state of a run.
     *
     * @throws PipeForgeException {@link ErrorCode#RUN_NOT_FOUND} for an unknown run
     */
    public RunStatus status(String runId) {
        return find(runId).status();
    }

    /**
     * The current metrics of a run.
     *
     * @throws PipeForgeException {@link ErrorCode#RUN_NOT_FOUND} for an unknown run
     */
    public JobMetrics metrics(String runId) {
        return find(runId).master.handle().metrics();
    }

    /**
     * Changes the rate limit of a running run; a run that ended is left as it is. The interface the
     * server will offer to change a limit while a job runs.
     *
     * @throws PipeForgeException {@link ErrorCode#RUN_NOT_FOUND} for an unknown run
     */
    public RunStatus changeRateLimit(String runId, org.devlive.pipeforge.core.plan.RateLimit limit) {
        Run run = find(runId);
        if (!run.states.state().isTerminal()) {
            run.master.changeRateLimit(limit);
        }
        return run.status();
    }

    /**
     * The run analysis of a run.
     *
     * @throws PipeForgeException {@link ErrorCode#RUN_NOT_FOUND} for an unknown run
     */
    public org.devlive.pipeforge.engine.api.RunAnalysis analysis(String runId) {
        return find(runId).master.analysis();
    }

    /**
     * The splits of a run, with their readers.
     *
     * @throws PipeForgeException {@link ErrorCode#RUN_NOT_FOUND} for an unknown run
     */
    public List<JobMaster.SplitView> splits(String runId) {
        return find(runId).master.splits();
    }

    /**
     * Reads the log of a task of a run from its worker, also after the run ended.
     *
     * @throws PipeForgeException {@link ErrorCode#RUN_NOT_FOUND} for an unknown run, {@link
     *     ErrorCode#TASK_LOG_NOT_FOUND} for a task the run does not have
     */
    public java.util.concurrent.CompletableFuture<Void> readLog(
            String runId,
            org.devlive.pipeforge.engine.rpc.ExecutionAttemptId task,
            org.devlive.pipeforge.engine.rpc.LogQuery query,
            java.util.function.Consumer<org.devlive.pipeforge.engine.rpc.LogChunk> chunks) {
        return find(runId).master.readLog(task, query, chunks);
    }

    /** The runs in {@code states} (all when empty), newest first, at most {@code limit}. */
    public synchronized List<RunStatus> list(Set<State> states, int limit) {
        List<RunStatus> list = new ArrayList<>();
        for (Run run : runs.values()) {
            if (states.isEmpty() || states.contains(run.states.state())) {
                list.add(run.status());
            }
        }
        list.sort(Comparator.comparing(RunStatus::started).reversed());
        return list.size() > limit ? list.subList(0, limit) : list;
    }

    private synchronized Run find(String runId) {
        Run run = runs.get(runId);
        if (run == null) {
            throw PipeForgeException.of(ErrorCode.RUN_NOT_FOUND)
                    .param("run", runId)
                    .build();
        }
        return run;
    }

    private void moved(Run run, JobStatus status) {
        if (run.timedOut && status == JobStatus.RUNNING) {
            // the savepoint it stops with failed: it is cancelled instead (see timeout)
            return;
        }
        State next =
                switch (status) {
                    case CREATED -> State.QUEUE;
                    case RUNNING -> State.RUNNING;
                    case CANCELLING -> State.CANCELLING;
                    case SUCCESS -> State.SUCCESS;
                    case FAILED -> State.FAILED;
                    case CANCELLED -> run.timedOut ? State.TIMEOUT : State.CANCELLED;
                        // a run whose time is up and stops with a savepoint is cancelling, then timed out
                    case PAUSING -> run.timedOut ? State.CANCELLING : State.PAUSING;
                    case PAUSED -> run.timedOut ? State.TIMEOUT : State.PAUSED;
                    case ROLLING_BACK -> State.ROLLING_BACK;
                };
        String reason =
                switch (next) {
                    case RUNNING -> run.states.state() == State.PAUSING ? "the savepoint failed" : "tasks deployed";
                    case PAUSING -> "pause requested";
                    case PAUSED -> "paused with "
                            + java.util.Objects.requireNonNull(run.master.pausedWith())
                                    .directory();
                    case TIMEOUT -> run.master.pausedWith() != null
                            ? "timed out; savepoint " + run.master.pausedWith().directory()
                            : "timed out";
                    case CANCELLING -> run.timedOut
                            ? "timeout of " + budget(run) + (status == JobStatus.PAUSING ? ", with a savepoint" : "")
                            : "cancel requested";
                    default -> status.name().toLowerCase(java.util.Locale.ROOT);
                };
        if (next.isTerminal()) {
            run.error = run.master.failure();
        }
        run.states.move(next, clock.instant(), reason);
        clock(run, next == State.RUNNING || next == State.PAUSING);
    }

    /** How long the current attempt of {@code run} may be running; {@code null} for no limit. */
    private static @Nullable Duration budget(Run run) {
        return run.submission.timeout() != null
                ? run.submission.timeout()
                : run.plan.timeout().run();
    }

    /**
     * Starts or stops the run time of {@code run}: it counts while the run is running or taking the
     * savepoint it pauses with, not while it waits for slots or is paused.
     */
    @SuppressWarnings("FutureReturnValueIgnored") // the timer is kept to cancel it
    private void clock(Run run, boolean running) {
        synchronized (run) {
            long now = clock.millis();
            if (running && run.runningSince < 0) {
                run.runningSince = now;
                Duration budget = budget(run);
                if (budget != null && !run.timedOut) {
                    long left = Math.max(0, budget.toMillis() - run.usedMs);
                    run.timer = timers.schedule(() -> timeout(run), left, TimeUnit.MILLISECONDS);
                }
            } else if (!running && run.runningSince >= 0) {
                run.usedMs += now - run.runningSince;
                run.runningSince = -1;
                if (run.timer != null) {
                    run.timer.cancel(false);
                    run.timer = null;
                }
            }
        }
    }

    private void ended(Run run, @Nullable JobResult result, Planned planned) {
        run.result = result;
        if (run.states.state().isTerminal()) {
            // a paused run stopped its clock already, and a resumed one runs it for its next attempt
            clock(run, false);
        }
        close(planned.components());
        LOG.info("Run {} of job {} ended: {}", run.submission.runId(), run.plan.name(), run.states.state());
    }

    private void timeout(Run run) {
        if (run.states.state().isTerminal() || run.timedOut) {
            return;
        }
        LOG.info("Run {} of job {} timed out after {}", run.submission.runId(), run.plan.name(), budget(run));
        run.timedOut = true;
        JobMaster master = run.master;
        if (run.plan.timeout().action() == org.devlive.pipeforge.core.plan.TimeoutSettings.Action.SAVEPOINT
                && run.plan.checkpoint().enabled()) {
            master.pause(null).whenComplete((savepoint, error) -> {
                if (error != null) {
                    LOG.warn(
                            "Run {} of job {} did not stop with a savepoint at its timeout, it is cancelled: {}",
                            run.submission.runId(),
                            run.plan.name(),
                            error.getMessage());
                    master.cancel(true);
                }
            });
        } else {
            // the run's time is up for good: its sinks take back what it wrote
            master.cancel(true);
        }
    }

    /**
     * Rolls back a run whose tasks run nowhere (protocol specification, section 2.9): one the server
     * decided not to retry, or one still rolling back when the master failed over. Registers a run
     * under the same ID that only rolls back, then ends as {@code end}; a rollback of the run that
     * runs already is returned as it is.
     *
     * @param end {@code FAILED}, {@code TIMEOUT} or {@code CANCELLED}
     * @throws PipeForgeException {@link ErrorCode#RUN_NOT_FOUND} never; a run that still runs is
     *     refused with {@link ErrorCode.REQUEST_INVALID}
     */
    @SuppressWarnings("FutureReturnValueIgnored") // the callback records the end of the run
    public RunStatus rollback(Submission submission, State end, @Nullable PipeForgeException error) {
        synchronized (this) {
            Run existing = runs.get(submission.runId());
            if (existing != null && existing.states.state() == State.ROLLING_BACK) {
                return existing.status();
            }
            if (existing != null && !existing.states.state().isTerminal()) {
                throw PipeForgeException.of(ErrorCode.REQUEST_INVALID)
                        .param(
                                "reason",
                                "run " + submission.runId() + " is " + existing.states.state()
                                        + "; only a run that ended rolls back on request")
                        .build();
            }
        }
        Planned planned = planning.plan(submission);
        Run run;
        synchronized (this) {
            JobPlan plan = planned.plan();
            JobMaster master = new JobMaster(
                    new JobId(submission.runId()),
                    plan,
                    ChainTopology.graph(plan),
                    planned.options() != null ? planned.options() : options,
                    placements.forRun(plan),
                    () -> jobs.remove(submission.runId()),
                    checkpoints,
                    null);
            run = new Run(submission, plan, master);
            run.timedOut = end == State.TIMEOUT;
            runs.put(submission.runId(), run);
        }
        Run started = run;
        JobMaster attempt = started.master;
        attempt.onStatus(status -> moved(started, status));
        attempt.handle().result().whenComplete((result, failure) -> ended(started, result, planned));
        jobs.add(attempt);
        attempt.rollbackOnly(
                end == State.FAILED ? JobStatus.FAILED : JobStatus.CANCELLED, end == State.FAILED ? error : null);
        LOG.info("Run {} of job {} rolls back on request", submission.runId(), started.plan.name());
        return started.status();
    }

    /** Forgets the oldest runs that ended once more than {@code retained} are kept. */
    private void trim() {
        long ended = runs.values().stream()
                .filter(r -> r.states.state().isTerminal())
                .count();
        var iterator = runs.values().iterator();
        while (ended > retained && iterator.hasNext()) {
            if (iterator.next().states.state().isTerminal()) {
                iterator.remove();
                ended--;
            }
        }
    }

    private static void close(AutoCloseable components) {
        try {
            components.close();
        } catch (Exception e) {
            LOG.warn("Releasing the plugins of a run failed", e);
        }
    }

    /** Cancels the runs that have not ended. */
    @Override
    public synchronized void close() {
        runs.values().stream().filter(r -> !r.states.state().isTerminal()).forEach(r -> r.master.cancel());
    }

    /** {@code runId} of a run that has ended, if the dispatcher still knows it. */
    synchronized Optional<JobResult> result(String runId) {
        Run run = runs.get(runId);
        return run == null ? Optional.empty() : Optional.ofNullable(run.result);
    }
}
