/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.api;

/**
 * The metrics of one task: one parallel instance of a chain of nodes.
 *
 * @param vertex the chain, named by its first node
 * @param subtask the instance, from 0
 * @param worker the worker the task runs on, or {@code local}
 * @param rowsIn rows the first node of the chain received (for a source, the rows it read)
 * @param rowsOut rows the last node of the chain passed on (for a sink, the rows it accepted)
 * @param runningMs time since the task started running, until it ended
 * @param idleMs time the task waited because its source had nothing to read
 * @param backpressuredMs time the task waited for network buffers: the tasks it sends rows to
 *     were slower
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
