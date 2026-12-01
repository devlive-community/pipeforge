/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.api;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.devlive.pipeforge.core.dirty.DirtySample;

/**
 * Job-level metrics, summed over all tasks, with the metrics of every node. Every metric is listed
 * with its type, unit and meaning in the metric catalog ({@link MetricCatalog}).
 *
 * <p>The counters reconcile: {@code rowsRead + rowsExpanded = rowsWritten + rowsFiltered +
 * rowsFailed + rowsInFlight}. While the job runs, the right side includes the rows on their way to
 * the target; when it ends, {@code rowsInFlight} is 0 and rows that never reached the target are
 * {@code rowsFailed}.
 *
 * @param elapsedMs time since the job was submitted, until it ended
 * @param rowsRead rows emitted by the sources
 * @param rowsWritten rows written by the sinks; for sinks that commit in two phases, the rows
 *     committed
 * @param rowsFiltered rows that transforms dropped
 * @param rowsExpanded extra rows that transforms emitted when one row became several
 * @param rowsFailed rows read but not written when the job failed or was cancelled
 * @param rowsInFlight rows read but not yet written, e.g. in the write queue
 * @param readRowsPerSecond the read rate
 * @param writeRowsPerSecond the write rate
 * @param readerWaitMs time tasks blocked on a full write queue, summed over tasks: the target is slow
 * @param writerWaitMs time write threads waited for rows, summed over tasks: the source is slow
 * @param parallelism the number of tasks
 * @param tasksRunning the tasks that are running now
 * @param nodes the metrics of every node, in the order of the plan
 * @param exchangedBytes bytes of rows tasks sent to other tasks
 * @param backpressuredMs time tasks waited for network buffers, summed over tasks: something
 *     downstream is slower
 * @param backpressuredRatio {@code backpressuredMs} as a share of the running time of the tasks,
 *     from 0 to 1; -1 before any task ran
 * @param queueDepth batches in the write queues of the sinks now
 * @param queueCapacity the batches the write queues of the sinks hold
 * @param splitsAssigned splits in all: those the enumerator makes, once it says how many, else those
 *     it gave to readers so far
 * @param splitsFinished splits read: those their readers reported as read, and those of readers
 *     that have finished
 * @param runningMs time tasks ran, summed over tasks: the base of the wait shares
 * @param memoryBytes the memory the tasks account now, summed over tasks
 * @param rowsDirty bad rows the job skipped ({@code env.dirty.policy: skip})
 * @param dirtySamples the first bad rows the job skipped, at most {@link DirtySample#MAX_SAMPLES},
 *     oldest first
 * @param throttleWaitMs time tasks waited for the rate limit of the job, summed over tasks
 * @param subtasks the metrics of every task, by chain in the order of the plan, then by subtask
 * @param edges the metrics of every edge between chains, in the order of the plan
 * @param tables the metrics of every table of every source and sink, by node in the order of the
 *     plan and by table; at most {@link #MAX_TABLES}, those with the most rows
 * @param tablesTruncated whether the job has more tables than {@code tables} holds
 * @param rowsExpected the rows the sources will read in all, as {@code rowsExpectedSource} knows
 *     them; -1 when not known
 * @param rowsExpectedSource where {@code rowsExpected} comes from: {@code PRECOUNT} (the sources
 *     counted), {@code STATISTICS} (the database's estimate), {@code COMPLETED} (the rows read by a
 *     job that succeeded); {@code SPLITS} when only the splits tell the progress, {@code UNKNOWN}
 *     when nothing does, and null in metrics taken before expected rows
 */
public record JobMetrics(
        long elapsedMs,
        long rowsRead,
        long rowsWritten,
        long rowsFiltered,
        long rowsExpanded,
        long rowsFailed,
        long rowsInFlight,
        Rate readRowsPerSecond,
        Rate writeRowsPerSecond,
        long readerWaitMs,
        long writerWaitMs,
        int parallelism,
        int tasksRunning,
        List<NodeMetrics> nodes,
        long exchangedBytes,
        long backpressuredMs,
        double backpressuredRatio,
        int queueDepth,
        int queueCapacity,
        int splitsAssigned,
        int splitsFinished,
        long runningMs,
        long memoryBytes,
        long rowsDirty,
        List<DirtySample> dirtySamples,
        long throttleWaitMs,
        long lastCompletedCheckpointId,
        long lastCheckpointDurationMs,
        long lastCheckpointSize,
        long checkpointFailures,
        @org.jspecify.annotations.Nullable List<SubtaskMetrics> subtasks,
        @org.jspecify.annotations.Nullable List<EdgeMetrics> edges,
        @org.jspecify.annotations.Nullable List<TableMetrics> tables,
        boolean tablesTruncated,
        long rowsExpected,
        @org.jspecify.annotations.Nullable String rowsExpectedSource) {

    /** The most tables {@link #tables} holds ({@code metrics.max-tables}). */
    public static final int MAX_TABLES = 10_000;

    /** No data yet. */
    public static final JobMetrics EMPTY = new JobMetrics(
            0, 0, 0, 0, 0, 0, 0, Rate.ZERO, Rate.ZERO, 0, 0, 0, 0, List.of(), 0, 0, -1, 0, 0, 0, 0, 0, 0);

    public JobMetrics {
        Objects.requireNonNull(readRowsPerSecond, "readRowsPerSecond");
        Objects.requireNonNull(writeRowsPerSecond, "writeRowsPerSecond");
        nodes = List.copyOf(nodes);
        dirtySamples = List.copyOf(dirtySamples);
        // analyses written before tasks and edges were reported have neither
        subtasks = subtasks == null ? List.of() : List.copyOf(subtasks);
        edges = edges == null ? List.of() : List.copyOf(edges);
        // metrics written before tables were reported have none
        tables = tables == null ? List.of() : List.copyOf(tables);
    }

    /** Metrics without the breakdown by table. */
    public JobMetrics(
            long elapsedMs,
            long rowsRead,
            long rowsWritten,
            long rowsFiltered,
            long rowsExpanded,
            long rowsFailed,
            long rowsInFlight,
            Rate readRowsPerSecond,
            Rate writeRowsPerSecond,
            long readerWaitMs,
            long writerWaitMs,
            int parallelism,
            int tasksRunning,
            List<NodeMetrics> nodes,
            long exchangedBytes,
            long backpressuredMs,
            double backpressuredRatio,
            int queueDepth,
            int queueCapacity,
            int splitsAssigned,
            int splitsFinished,
            long runningMs,
            long memoryBytes,
            long rowsDirty,
            List<DirtySample> dirtySamples,
            long throttleWaitMs,
            long lastCompletedCheckpointId,
            long lastCheckpointDurationMs,
            long lastCheckpointSize,
            long checkpointFailures,
            @org.jspecify.annotations.Nullable List<SubtaskMetrics> subtasks,
            @org.jspecify.annotations.Nullable List<EdgeMetrics> edges) {
        this(
                elapsedMs,
                rowsRead,
                rowsWritten,
                rowsFiltered,
                rowsExpanded,
                rowsFailed,
                rowsInFlight,
                readRowsPerSecond,
                writeRowsPerSecond,
                readerWaitMs,
                writerWaitMs,
                parallelism,
                tasksRunning,
                nodes,
                exchangedBytes,
                backpressuredMs,
                backpressuredRatio,
                queueDepth,
                queueCapacity,
                splitsAssigned,
                splitsFinished,
                runningMs,
                memoryBytes,
                rowsDirty,
                dirtySamples,
                throttleWaitMs,
                lastCompletedCheckpointId,
                lastCheckpointDurationMs,
                lastCheckpointSize,
                checkpointFailures,
                subtasks,
                edges,
                null,
                false,
                -1,
                null);
    }

    /** These metrics with the metrics of the tables. */
    public JobMetrics withTables(List<TableMetrics> value, boolean truncated) {
        return new JobMetrics(
                elapsedMs,
                rowsRead,
                rowsWritten,
                rowsFiltered,
                rowsExpanded,
                rowsFailed,
                rowsInFlight,
                readRowsPerSecond,
                writeRowsPerSecond,
                readerWaitMs,
                writerWaitMs,
                parallelism,
                tasksRunning,
                nodes,
                exchangedBytes,
                backpressuredMs,
                backpressuredRatio,
                queueDepth,
                queueCapacity,
                splitsAssigned,
                splitsFinished,
                runningMs,
                memoryBytes,
                rowsDirty,
                dirtySamples,
                throttleWaitMs,
                lastCompletedCheckpointId,
                lastCheckpointDurationMs,
                lastCheckpointSize,
                checkpointFailures,
                subtasks,
                edges,
                value,
                truncated,
                rowsExpected,
                rowsExpectedSource);
    }

    /** These metrics with the rows the sources will read in all, and where that number comes from. */
    public JobMetrics withExpected(long rows, @org.jspecify.annotations.Nullable String source) {
        return new JobMetrics(
                elapsedMs,
                rowsRead,
                rowsWritten,
                rowsFiltered,
                rowsExpanded,
                rowsFailed,
                rowsInFlight,
                readRowsPerSecond,
                writeRowsPerSecond,
                readerWaitMs,
                writerWaitMs,
                parallelism,
                tasksRunning,
                nodes,
                exchangedBytes,
                backpressuredMs,
                backpressuredRatio,
                queueDepth,
                queueCapacity,
                splitsAssigned,
                splitsFinished,
                runningMs,
                memoryBytes,
                rowsDirty,
                dirtySamples,
                throttleWaitMs,
                lastCompletedCheckpointId,
                lastCheckpointDurationMs,
                lastCheckpointSize,
                checkpointFailures,
                subtasks,
                edges,
                tables,
                tablesTruncated,
                rows,
                source);
    }

    /** The metrics of {@code table} at node {@code node}. */
    public Optional<TableMetrics> table(String node, String table) {
        return tables.stream()
                .filter(t -> t.node().equals(node) && t.table().equals(table))
                .findFirst();
    }

    /** Metrics without the breakdown by task and edge. */
    public JobMetrics(
            long elapsedMs,
            long rowsRead,
            long rowsWritten,
            long rowsFiltered,
            long rowsExpanded,
            long rowsFailed,
            long rowsInFlight,
            Rate readRowsPerSecond,
            Rate writeRowsPerSecond,
            long readerWaitMs,
            long writerWaitMs,
            int parallelism,
            int tasksRunning,
            List<NodeMetrics> nodes,
            long exchangedBytes,
            long backpressuredMs,
            double backpressuredRatio,
            int queueDepth,
            int queueCapacity,
            int splitsAssigned,
            int splitsFinished,
            long runningMs,
            long memoryBytes,
            long rowsDirty,
            List<DirtySample> dirtySamples,
            long throttleWaitMs,
            long lastCompletedCheckpointId,
            long lastCheckpointDurationMs,
            long lastCheckpointSize,
            long checkpointFailures) {
        this(
                elapsedMs,
                rowsRead,
                rowsWritten,
                rowsFiltered,
                rowsExpanded,
                rowsFailed,
                rowsInFlight,
                readRowsPerSecond,
                writeRowsPerSecond,
                readerWaitMs,
                writerWaitMs,
                parallelism,
                tasksRunning,
                nodes,
                exchangedBytes,
                backpressuredMs,
                backpressuredRatio,
                queueDepth,
                queueCapacity,
                splitsAssigned,
                splitsFinished,
                runningMs,
                memoryBytes,
                rowsDirty,
                dirtySamples,
                throttleWaitMs,
                lastCompletedCheckpointId,
                lastCheckpointDurationMs,
                lastCheckpointSize,
                checkpointFailures,
                List.of(),
                List.of());
    }

    /** These metrics with the breakdown by task and edge. */
    public JobMetrics withTasks(List<SubtaskMetrics> subtasks, List<EdgeMetrics> edges) {
        return new JobMetrics(
                elapsedMs,
                rowsRead,
                rowsWritten,
                rowsFiltered,
                rowsExpanded,
                rowsFailed,
                rowsInFlight,
                readRowsPerSecond,
                writeRowsPerSecond,
                readerWaitMs,
                writerWaitMs,
                parallelism,
                tasksRunning,
                nodes,
                exchangedBytes,
                backpressuredMs,
                backpressuredRatio,
                queueDepth,
                queueCapacity,
                splitsAssigned,
                splitsFinished,
                runningMs,
                memoryBytes,
                rowsDirty,
                dirtySamples,
                throttleWaitMs,
                lastCompletedCheckpointId,
                lastCheckpointDurationMs,
                lastCheckpointSize,
                checkpointFailures,
                subtasks,
                edges,
                tables,
                tablesTruncated,
                rowsExpected,
                rowsExpectedSource);
    }

    /** Metrics of a job without checkpoints. */
    public JobMetrics(
            long elapsedMs,
            long rowsRead,
            long rowsWritten,
            long rowsFiltered,
            long rowsExpanded,
            long rowsFailed,
            long rowsInFlight,
            Rate readRowsPerSecond,
            Rate writeRowsPerSecond,
            long readerWaitMs,
            long writerWaitMs,
            int parallelism,
            int tasksRunning,
            List<NodeMetrics> nodes,
            long exchangedBytes,
            long backpressuredMs,
            double backpressuredRatio,
            int queueDepth,
            int queueCapacity,
            int splitsAssigned,
            int splitsFinished,
            long runningMs,
            long memoryBytes,
            long rowsDirty,
            List<DirtySample> dirtySamples,
            long throttleWaitMs) {
        this(
                elapsedMs,
                rowsRead,
                rowsWritten,
                rowsFiltered,
                rowsExpanded,
                rowsFailed,
                rowsInFlight,
                readRowsPerSecond,
                writeRowsPerSecond,
                readerWaitMs,
                writerWaitMs,
                parallelism,
                tasksRunning,
                nodes,
                exchangedBytes,
                backpressuredMs,
                backpressuredRatio,
                queueDepth,
                queueCapacity,
                splitsAssigned,
                splitsFinished,
                runningMs,
                memoryBytes,
                rowsDirty,
                dirtySamples,
                throttleWaitMs,
                0,
                0,
                0,
                0);
    }

    /** These metrics with the checkpoint metrics of the run. */
    public JobMetrics withCheckpoints(
            long lastCompletedCheckpointId,
            long lastCheckpointDurationMs,
            long lastCheckpointSize,
            long checkpointFailures) {
        return new JobMetrics(
                elapsedMs,
                rowsRead,
                rowsWritten,
                rowsFiltered,
                rowsExpanded,
                rowsFailed,
                rowsInFlight,
                readRowsPerSecond,
                writeRowsPerSecond,
                readerWaitMs,
                writerWaitMs,
                parallelism,
                tasksRunning,
                nodes,
                exchangedBytes,
                backpressuredMs,
                backpressuredRatio,
                queueDepth,
                queueCapacity,
                splitsAssigned,
                splitsFinished,
                runningMs,
                memoryBytes,
                rowsDirty,
                dirtySamples,
                throttleWaitMs,
                lastCompletedCheckpointId,
                lastCheckpointDurationMs,
                lastCheckpointSize,
                checkpointFailures,
                subtasks,
                edges,
                tables,
                tablesTruncated,
                rowsExpected,
                rowsExpectedSource);
    }

    /** Metrics of a job without a rate limit. */
    public JobMetrics(
            long elapsedMs,
            long rowsRead,
            long rowsWritten,
            long rowsFiltered,
            long rowsExpanded,
            long rowsFailed,
            long rowsInFlight,
            Rate readRowsPerSecond,
            Rate writeRowsPerSecond,
            long readerWaitMs,
            long writerWaitMs,
            int parallelism,
            int tasksRunning,
            List<NodeMetrics> nodes,
            long exchangedBytes,
            long backpressuredMs,
            double backpressuredRatio,
            int queueDepth,
            int queueCapacity,
            int splitsAssigned,
            int splitsFinished,
            long runningMs,
            long memoryBytes,
            long rowsDirty,
            List<DirtySample> dirtySamples) {
        this(
                elapsedMs,
                rowsRead,
                rowsWritten,
                rowsFiltered,
                rowsExpanded,
                rowsFailed,
                rowsInFlight,
                readRowsPerSecond,
                writeRowsPerSecond,
                readerWaitMs,
                writerWaitMs,
                parallelism,
                tasksRunning,
                nodes,
                exchangedBytes,
                backpressuredMs,
                backpressuredRatio,
                queueDepth,
                queueCapacity,
                splitsAssigned,
                splitsFinished,
                runningMs,
                memoryBytes,
                rowsDirty,
                dirtySamples,
                0);
    }

    /** Metrics without bad rows. */
    public JobMetrics(
            long elapsedMs,
            long rowsRead,
            long rowsWritten,
            long rowsFiltered,
            long rowsExpanded,
            long rowsFailed,
            long rowsInFlight,
            Rate readRowsPerSecond,
            Rate writeRowsPerSecond,
            long readerWaitMs,
            long writerWaitMs,
            int parallelism,
            int tasksRunning,
            List<NodeMetrics> nodes,
            long exchangedBytes,
            long backpressuredMs,
            double backpressuredRatio,
            int queueDepth,
            int queueCapacity,
            int splitsAssigned,
            int splitsFinished,
            long runningMs,
            long memoryBytes) {
        this(
                elapsedMs,
                rowsRead,
                rowsWritten,
                rowsFiltered,
                rowsExpanded,
                rowsFailed,
                rowsInFlight,
                readRowsPerSecond,
                writeRowsPerSecond,
                readerWaitMs,
                writerWaitMs,
                parallelism,
                tasksRunning,
                nodes,
                exchangedBytes,
                backpressuredMs,
                backpressuredRatio,
                queueDepth,
                queueCapacity,
                splitsAssigned,
                splitsFinished,
                runningMs,
                memoryBytes,
                0,
                List.of());
    }

    /**
     * Whether the row counters satisfy the reconciliation identity: {@code rowsRead + rowsExpanded =
     * rowsWritten + rowsFiltered + rowsDirty + rowsFailed + rowsInFlight}.
     */
    public boolean reconciled() {
        return rowsRead + rowsExpanded == rowsWritten + rowsFiltered + rowsDirty + rowsFailed + rowsInFlight;
    }

    public Optional<NodeMetrics> node(String id) {
        return nodes.stream().filter(n -> n.node().equals(id)).findFirst();
    }
}
