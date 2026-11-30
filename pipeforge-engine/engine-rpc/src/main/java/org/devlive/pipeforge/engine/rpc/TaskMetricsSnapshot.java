/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.rpc;

import java.util.List;

/**
 * Cumulative metrics of one task since it started running. Snapshots replace each other, so a lost
 * or late report never makes a counter wrong, only stale.
 *
 * @param operators the operators of the chain, from the source to the sink
 * @param runningNanos time since the task started running, until it ended
 * @param idleNanos time the task thread waited because the source had nothing to read
 * @param readerWaitNanos time the task thread blocked on a full write queue (the target is slow)
 * @param writerWaitNanos time the write thread waited on an empty queue (the source is slow)
 * @param backpressuredNanos time the task waited for network buffers: the tasks it sends rows to
 *     were slower
 * @param bytesSent bytes of rows the task sent to other tasks
 * @param bytesReceived bytes of rows the task received from other tasks
 * @param queueDepth batches in the write queue of the sink now
 * @param queueCapacity the batches the write queue holds; 0 without one
 * @param memoryBytes the memory the task accounts now: write buffer, network buffers, queued splits
 * @param dirtySamples the first bad rows the task skipped, at most {@link
 *     org.devlive.pipeforge.core.dirty.DirtySample#MAX_SAMPLES}
 * @param throttleWaitNanos time the task thread waited for the rate limit of the job
 * @param outputs where the rows of every output went, by output index
 * @param tables what the task did with each table at its source and sink; a periodic report holds
 *     only the tables that changed since the last one, the final report all of them
 */
public record TaskMetricsSnapshot(
        List<OperatorSnapshot> operators,
        long runningNanos,
        long idleNanos,
        long readerWaitNanos,
        long writerWaitNanos,
        long backpressuredNanos,
        long bytesSent,
        long bytesReceived,
        int queueDepth,
        int queueCapacity,
        long memoryBytes,
        List<org.devlive.pipeforge.core.dirty.DirtySample> dirtySamples,
        long throttleWaitNanos,
        List<OutputSnapshot> outputs,
        List<TableSnapshot> tables) {

    public static final TaskMetricsSnapshot EMPTY = new TaskMetricsSnapshot(List.of(), 0, 0, 0, 0);

    public TaskMetricsSnapshot {
        operators = List.copyOf(operators);
        dirtySamples = List.copyOf(dirtySamples);
        outputs = List.copyOf(outputs);
        tables = List.copyOf(tables);
    }

    /** A snapshot without tables. */
    public TaskMetricsSnapshot(
            List<OperatorSnapshot> operators,
            long runningNanos,
            long idleNanos,
            long readerWaitNanos,
            long writerWaitNanos,
            long backpressuredNanos,
            long bytesSent,
            long bytesReceived,
            int queueDepth,
            int queueCapacity,
            long memoryBytes,
            List<org.devlive.pipeforge.core.dirty.DirtySample> dirtySamples,
            long throttleWaitNanos,
            List<OutputSnapshot> outputs) {
        this(
                operators,
                runningNanos,
                idleNanos,
                readerWaitNanos,
                writerWaitNanos,
                backpressuredNanos,
                bytesSent,
                bytesReceived,
                queueDepth,
                queueCapacity,
                memoryBytes,
                dirtySamples,
                throttleWaitNanos,
                outputs,
                List.of());
    }

    /** A snapshot of a task whose outputs are not broken down. */
    public TaskMetricsSnapshot(
            List<OperatorSnapshot> operators,
            long runningNanos,
            long idleNanos,
            long readerWaitNanos,
            long writerWaitNanos,
            long backpressuredNanos,
            long bytesSent,
            long bytesReceived,
            int queueDepth,
            int queueCapacity,
            long memoryBytes,
            List<org.devlive.pipeforge.core.dirty.DirtySample> dirtySamples,
            long throttleWaitNanos) {
        this(
                operators,
                runningNanos,
                idleNanos,
                readerWaitNanos,
                writerWaitNanos,
                backpressuredNanos,
                bytesSent,
                bytesReceived,
                queueDepth,
                queueCapacity,
                memoryBytes,
                dirtySamples,
                throttleWaitNanos,
                List.of());
    }

    /** A snapshot of a task that was not rate limited. */
    public TaskMetricsSnapshot(
            List<OperatorSnapshot> operators,
            long runningNanos,
            long idleNanos,
            long readerWaitNanos,
            long writerWaitNanos,
            long backpressuredNanos,
            long bytesSent,
            long bytesReceived,
            int queueDepth,
            int queueCapacity,
            long memoryBytes,
            List<org.devlive.pipeforge.core.dirty.DirtySample> dirtySamples) {
        this(
                operators,
                runningNanos,
                idleNanos,
                readerWaitNanos,
                writerWaitNanos,
                backpressuredNanos,
                bytesSent,
                bytesReceived,
                queueDepth,
                queueCapacity,
                memoryBytes,
                dirtySamples,
                0);
    }

    /** A snapshot without bad rows. */
    public TaskMetricsSnapshot(
            List<OperatorSnapshot> operators,
            long runningNanos,
            long idleNanos,
            long readerWaitNanos,
            long writerWaitNanos,
            long backpressuredNanos,
            long bytesSent,
            long bytesReceived,
            int queueDepth,
            int queueCapacity,
            long memoryBytes) {
        this(
                operators,
                runningNanos,
                idleNanos,
                readerWaitNanos,
                writerWaitNanos,
                backpressuredNanos,
                bytesSent,
                bytesReceived,
                queueDepth,
                queueCapacity,
                memoryBytes,
                List.of());
    }

    /** A snapshot of a task that exchanges no rows with other tasks and has no write queue. */
    public TaskMetricsSnapshot(
            List<OperatorSnapshot> operators,
            long runningNanos,
            long idleNanos,
            long readerWaitNanos,
            long writerWaitNanos) {
        this(operators, runningNanos, idleNanos, readerWaitNanos, writerWaitNanos, 0, 0, 0, 0, 0, 0);
    }

    /** A snapshot without accounted memory. */
    public TaskMetricsSnapshot(
            List<OperatorSnapshot> operators,
            long runningNanos,
            long idleNanos,
            long readerWaitNanos,
            long writerWaitNanos,
            long backpressuredNanos,
            long bytesSent,
            long bytesReceived,
            int queueDepth,
            int queueCapacity) {
        this(
                operators,
                runningNanos,
                idleNanos,
                readerWaitNanos,
                writerWaitNanos,
                backpressuredNanos,
                bytesSent,
                bytesReceived,
                queueDepth,
                queueCapacity,
                0);
    }
}
