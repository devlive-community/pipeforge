/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.run;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/** What the server asks the master's dispatcher. */
public interface MasterClient extends AutoCloseable {

    /**
     * A run to start.
     *
     * @param plugins plugin ID to the version the server planned with
     * @param attempt the attempt of the run, counted from 1
     * @param restorePath the checkpoint the attempt starts from; {@code null} from the beginning
     * @param timeout how long the attempt may be running; {@code null} for the job's {@code
     *     env.timeout.run}
     */
    record Submission(
            String jobId,
            String runId,
            String definition,
            Map<String, String> variables,
            Instant scheduledTime,
            Map<String, String> plugins,
            int attempt,
            @Nullable String restorePath,
            java.time.@Nullable Duration timeout) {

        /** An attempt with the job's run timeout. */
        public Submission(
                String jobId,
                String runId,
                String definition,
                Map<String, String> variables,
                Instant scheduledTime,
                Map<String, String> plugins,
                int attempt,
                @Nullable String restorePath) {
            this(jobId, runId, definition, variables, scheduledTime, plugins, attempt, restorePath, null);
        }

        /** The first attempt of a run, from the beginning. */
        Submission(
                String jobId,
                String runId,
                String definition,
                Map<String, String> variables,
                Instant scheduledTime,
                Map<String, String> plugins) {
            this(jobId, runId, definition, variables, scheduledTime, plugins, 1, null, null);
        }
    }

    /**
     * Where a run is on the master.
     *
     * @param started when it started; {@code null} before
     * @param error why it failed
     */
    /**
     * @param rollback where the rollback of the run stands ({@code IN_PROGRESS}, {@code SUCCEEDED}
     *     or {@code FAILED}), or {@code null} when it was not rolled back
     * @param rollbackError why it failed, or {@code null}
     */
    record Status(
            RunState state,
            @Nullable Instant started,
            Runs.@Nullable RunError error,
            java.util.List<RunMetrics.Task> tasks,
            int attempt,
            @Nullable String rollback,
            Runs.@Nullable RunError rollbackError) {

        public Status(
                RunState state,
                @Nullable Instant started,
                Runs.@Nullable RunError error,
                java.util.List<RunMetrics.Task> tasks,
                int attempt) {
            this(state, started, error, tasks, attempt, null, null);
        }

        public Status(RunState state, @Nullable Instant started, Runs.@Nullable RunError error) {
            this(state, started, error, java.util.List.of(), 1);
        }

        public Status(
                RunState state,
                @Nullable Instant started,
                Runs.@Nullable RunError error,
                java.util.List<RunMetrics.Task> tasks) {
            this(state, started, error, tasks, 1);
        }
    }

    /**
     * A part of a task's log to read.
     *
     * @param offset where to start; negative counts from the end
     * @param maxBytes the most bytes; 0 for 64KB
     * @param contains only entries with this text; empty for all
     * @param minLevel only entries of this level or above; {@code null} for all
     */
    record LogQuery(long offset, long maxBytes, String contains, @Nullable String minLevel) {}

    /** Where the master is, for messages. */
    String address();

    /** Starts a run; submitting the same run ID again does nothing. */
    void submit(Submission submission);

    /**
     * Asks the master to roll back a run whose tasks run nowhere (protocol specification, section
     * 2.9): it registers a run that only rolls back and answers at once.
     *
     * @param end the state the run ends in: FAILED, TIMEOUT or CANCELLED
     */
    default void rollback(Submission submission, RunState end, Runs.@Nullable RunError error) {
        throw new UnsupportedOperationException("this master client does not roll back runs");
    }

    /** Asks the master to cancel a run. */
    void cancel(String runId, String reason);

    /**
     * The run on the master; empty when the master does not know it.
     *
     * @throws PipeForgeException {@code PF-CLUS-0008} when the master cannot be reached
     */
    Optional<Status> status(String runId);

    /** The metrics of a run now; empty when the master does not know it. */
    Optional<RunMetrics> metrics(String runId);

    /**
     * The master and its workers.
     *
     * @throws PipeForgeException {@code PF-CLUS-0008} when the master cannot be reached
     */
    ClusterView cluster();

    /**
     * A savepoint the master took.
     *
     * @param path its directory in the checkpoint storage
     */
    record Savepoint(long checkpointId, String path) {}

    /**
     * Takes a savepoint of a running run and returns once it completed; the run goes on.
     *
     * @param name the savepoint's name, {@code null} for a time stamp
     * @throws PipeForgeException {@code PF-CONF-0010} for a run the master does not know
     */
    default Savepoint savepoint(String runId, @Nullable String name) {
        throw PipeForgeException.of(org.devlive.pipeforge.common.error.ErrorCode.MASTER_NOT_CONFIGURED)
                .build();
    }

    /**
     * Stops a running run with a savepoint and returns once it is paused, holding no slots; it goes on
     * when it is submitted again from the savepoint.
     *
     * @throws PipeForgeException {@code PF-CONF-0010} for a run the master does not know
     */
    default Savepoint pause(String runId, @Nullable String name) {
        throw PipeForgeException.of(org.devlive.pipeforge.common.error.ErrorCode.MASTER_NOT_CONFIGURED)
                .build();
    }

    /**
     * Gives a worker no new tasks; its running tasks finish where they are.
     *
     * @throws PipeForgeException {@code PF-CLUS-0020} for a worker the master does not know
     */
    default void drain(String workerId) {
        throw PipeForgeException.of(org.devlive.pipeforge.common.error.ErrorCode.MASTER_NOT_CONFIGURED)
                .build();
    }

    /**
     * Gives a drained worker new tasks again.
     *
     * @throws PipeForgeException {@code PF-CLUS-0020} for a worker the master does not know
     */
    default void uncordon(String workerId) {
        drain(workerId);
    }

    /**
     * Asks the leading master to give its lease up, so that a standby takes over; returns the
     * address of the master that gave it up.
     *
     * @throws PipeForgeException {@code PF-CLUS-0019} when the master elects no leader
     */
    default String failover() {
        throw PipeForgeException.of(org.devlive.pipeforge.common.error.ErrorCode.MASTER_NOT_CONFIGURED)
                .build();
    }

    /** The run analysis as JSON (design 29); empty when the master does not know the run. */
    Optional<String> analysis(String runId);

    /** The splits of a run with their readers; empty when the master does not know the run. */
    Optional<java.util.List<RunMetrics.Split>> splits(String runId);

    /**
     * Reads a part of a task's log, through the master from the task's worker.
     *
     * @throws PipeForgeException {@code PF-CLUS-0012} when there is no such log
     */
    RunMetrics.LogChunk readLog(String runId, RunMetrics.Task task, LogQuery query);

    @Override
    void close();

    /** The client of a server without a master: every call fails with {@code PF-CLUS-0015}. */
    static MasterClient none() {
        return new MasterClient() {
            @Override
            public String address() {
                return "-";
            }

            @Override
            public void submit(Submission submission) {
                throw missing();
            }

            @Override
            public void cancel(String runId, String reason) {
                throw missing();
            }

            @Override
            public Optional<Status> status(String runId) {
                throw missing();
            }

            @Override
            public Optional<RunMetrics> metrics(String runId) {
                throw missing();
            }

            @Override
            public ClusterView cluster() {
                throw missing();
            }

            @Override
            public Optional<String> analysis(String runId) {
                throw missing();
            }

            @Override
            public Optional<java.util.List<RunMetrics.Split>> splits(String runId) {
                throw missing();
            }

            @Override
            public RunMetrics.LogChunk readLog(String runId, RunMetrics.Task task, LogQuery query) {
                throw missing();
            }

            @Override
            public void close() {}

            private PipeForgeException missing() {
                return PipeForgeException.of(org.devlive.pipeforge.common.error.ErrorCode.MASTER_NOT_CONFIGURED)
                        .build();
            }
        };
    }
}
