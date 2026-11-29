/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.run;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The metrics of a run at one moment, as the master aggregates them (metric catalog, design 15).
 *
 * @param at when they were taken
 * @param readRowsPerSecond the read rate now
 * @param readerWaitMs time readers waited for a full write queue: the target is slow
 * @param writerWaitMs time writers waited for rows: the source is slow
 * @param backpressuredMs time tasks waited for network buffers
 * @param throttleWaitMs time tasks waited for the job's rate limit
 * @param splitsTotal splits the enumerator assigned
 * @param lastCompletedCheckpointId the last completed checkpoint, 0 before the first
 * @param lastCheckpointDurationMs how long it took
 * @param lastCheckpointSize the size of its state
 * @param checkpointFailures checkpoints that failed in a row
 * @param subtasks the metrics of every task, by chain and subtask; empty in samples taken before
 *     they were reported
 * @param edges the metrics of every edge between chains
 */
public record RunMetrics(
        Instant at,
        long elapsedMs,
        long rowsRead,
        long rowsWritten,
        long rowsFiltered,
        long rowsExpanded,
        long rowsDirty,
        long rowsFailed,
        long rowsInFlight,
        double readRowsPerSecond,
        double writeRowsPerSecond,
        long readerWaitMs,
        long writerWaitMs,
        long backpressuredMs,
        long throttleWaitMs,
        long exchangedBytes,
        long memoryBytes,
        int queueDepth,
        int queueCapacity,
        int tasksRunning,
        int parallelism,
        int splitsTotal,
        int splitsFinished,
        List<NodeMetrics> nodes,
        List<DirtySample> dirtySamples,
        long lastCompletedCheckpointId,
        long lastCheckpointDurationMs,
        long lastCheckpointSize,
        long checkpointFailures,
        @Nullable List<SubtaskMetrics> subtasks,
        @Nullable List<EdgeMetrics> edges) {

    /** Metrics of a run without the breakdown by task and edge. */
    public RunMetrics(
            Instant at,
            long elapsedMs,
            long rowsRead,
            long rowsWritten,
            long rowsFiltered,
            long rowsExpanded,
            long rowsDirty,
            long rowsFailed,
            long rowsInFlight,
            double readRowsPerSecond,
            double writeRowsPerSecond,
            long readerWaitMs,
            long writerWaitMs,
            long backpressuredMs,
            long throttleWaitMs,
            long exchangedBytes,
            long memoryBytes,
            int queueDepth,
            int queueCapacity,
            int tasksRunning,
            int parallelism,
            int splitsTotal,
            int splitsFinished,
            List<NodeMetrics> nodes,
            List<DirtySample> dirtySamples,
            long lastCompletedCheckpointId,
            long lastCheckpointDurationMs,
            long lastCheckpointSize,
            long checkpointFailures) {
        this(
                at,
                elapsedMs,
                rowsRead,
                rowsWritten,
                rowsFiltered,
                rowsExpanded,
                rowsDirty,
                rowsFailed,
                rowsInFlight,
                readRowsPerSecond,
                writeRowsPerSecond,
                readerWaitMs,
                writerWaitMs,
                backpressuredMs,
                throttleWaitMs,
                exchangedBytes,
                memoryBytes,
                queueDepth,
                queueCapacity,
                tasksRunning,
                parallelism,
                splitsTotal,
                splitsFinished,
                nodes,
                dirtySamples,
                lastCompletedCheckpointId,
                lastCheckpointDurationMs,
                lastCheckpointSize,
                checkpointFailures,
                List.of(),
                List.of());
    }

    /** Metrics of a run without checkpoints. */
    public RunMetrics(
            Instant at,
            long elapsedMs,
            long rowsRead,
            long rowsWritten,
            long rowsFiltered,
            long rowsExpanded,
            long rowsDirty,
            long rowsFailed,
            long rowsInFlight,
            double readRowsPerSecond,
            double writeRowsPerSecond,
            long readerWaitMs,
            long writerWaitMs,
            long backpressuredMs,
            long throttleWaitMs,
            long exchangedBytes,
            long memoryBytes,
            int queueDepth,
            int queueCapacity,
            int tasksRunning,
            int parallelism,
            int splitsTotal,
            int splitsFinished,
            List<NodeMetrics> nodes,
            List<DirtySample> dirtySamples) {
        this(
                at,
                elapsedMs,
                rowsRead,
                rowsWritten,
                rowsFiltered,
                rowsExpanded,
                rowsDirty,
                rowsFailed,
                rowsInFlight,
                readRowsPerSecond,
                writeRowsPerSecond,
                readerWaitMs,
                writerWaitMs,
                backpressuredMs,
                throttleWaitMs,
                exchangedBytes,
                memoryBytes,
                queueDepth,
                queueCapacity,
                tasksRunning,
                parallelism,
                splitsTotal,
                splitsFinished,
                nodes,
                dirtySamples,
                0,
                0,
                0,
                0);
    }

    public RunMetrics {
        nodes = List.copyOf(nodes);
        dirtySamples = List.copyOf(dirtySamples);
        subtasks = subtasks == null ? List.of() : List.copyOf(subtasks);
        edges = edges == null ? List.of() : List.copyOf(edges);
    }

    /**
     * The metrics of one task: one parallel instance of a chain of nodes.
     *
     * @param vertex the chain, named by its first node
     * @param worker the worker it runs on, or {@code local}
     * @param rowsIn rows the first node of the chain received (for a source, the rows it read)
     * @param rowsOut rows the last node of the chain passed on
     * @param idleMs time it waited because its source had nothing to read
     * @param backpressuredMs time it waited for network buffers: the tasks it sends to were slower
     */
    public record SubtaskMetrics(
            String vertex,
            int subtask,
            String worker,
            long rowsIn,
            long rowsOut,
            long runningMs,
            long idleMs,
            long backpressuredMs) {}

    /**
     * The rows from one chain to the next, summed over the tasks of the first.
     *
     * @param localBytes bytes of rows for tasks on the same worker
     * @param remoteBytes bytes of rows sent over the network to tasks on other workers
     * @param creditWaitMs time ready buffers waited for the credit of consumers on other workers
     * @param queuedBuffers data buffers waiting for their consumers now
     */
    public record EdgeMetrics(
            String source, String target, long localBytes, long remoteBytes, long creditWaitMs, int queuedBuffers) {}

    /** The counters of one node of the plan. */
    public record NodeMetrics(
            String node,
            long rowsIn,
            long rowsOut,
            long rowsFiltered,
            long rowsExpanded,
            long rowsDirty,
            long bytesIn,
            long bytesOut) {}

    /** A bad row the run skipped: where, why and the row as text. */
    public record DirtySample(
            String node, @Nullable String table, String code, String message, String row, Instant at) {}

    /** A sample of the main counters, for charts of a run over time; rates follow from two samples. */
    public record Sample(
            Instant at, long elapsedMs, long rowsRead, long rowsWritten, long rowsDirty, long rowsFailed) {}

    /**
     * These metrics of one attempt, with the counters of the attempts before added: the time spent
     * and the rows read, written, skipped as bad and failed.
     */
    public RunMetrics after(@Nullable Sample before) {
        if (before == null) {
            return this;
        }
        return new RunMetrics(
                at,
                elapsedMs + before.elapsedMs(),
                rowsRead + before.rowsRead(),
                rowsWritten + before.rowsWritten(),
                rowsFiltered,
                rowsExpanded,
                rowsDirty + before.rowsDirty(),
                rowsFailed + before.rowsFailed(),
                rowsInFlight,
                readRowsPerSecond,
                writeRowsPerSecond,
                readerWaitMs,
                writerWaitMs,
                backpressuredMs,
                throttleWaitMs,
                exchangedBytes,
                memoryBytes,
                queueDepth,
                queueCapacity,
                tasksRunning,
                parallelism,
                splitsTotal,
                splitsFinished,
                nodes,
                dirtySamples,
                lastCompletedCheckpointId,
                lastCheckpointDurationMs,
                lastCheckpointSize,
                checkpointFailures,
                subtasks,
                edges);
    }

    /** No metrics: a run that ended before any were taken. */
    public static RunMetrics none(Instant at) {
        return new RunMetrics(
                at, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, List.of(), List.of());
    }

    /** A task of a run, where it runs and how far it got. */
    public record Task(String vertex, int subtask, int attempt, String state, String worker) {}

    /**
     * A split and its reader.
     *
     * @param state {@code ASSIGNED} while its reader reads, {@code FINISHED} once the reader finished
     */
    public record Split(String node, String split, int subtask, String state) {}

    /**
     * A part of a task's log.
     *
     * @param offset where the next read continues
     * @param eof whether the log was read to its end and the task has ended
     */
    public record LogChunk(long offset, String text, boolean eof) {}
}
