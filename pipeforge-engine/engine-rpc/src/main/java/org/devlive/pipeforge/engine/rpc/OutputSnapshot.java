/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.rpc;

/**
 * Where the rows of one output of a task went, since the task started running.
 *
 * @param index the output: the position of its edge among the edges that leave the vertex
 * @param localBytes bytes of rows for consumers on the same worker
 * @param remoteBytes bytes of rows for consumers on other workers; with {@code localBytes}, the
 *     bytes the task wrote to the output
 * @param creditWaitNanos time buffers ready to send waited for the credit of consumers on other
 *     workers, summed over the consumers
 * @param queuedBuffers data buffers waiting for their consumers now
 */
public record OutputSnapshot(int index, long localBytes, long remoteBytes, long creditWaitNanos, int queuedBuffers) {}
