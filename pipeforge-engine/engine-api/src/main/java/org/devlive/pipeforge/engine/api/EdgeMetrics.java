/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.api;

/**
 * The rows that went from one chain of nodes to another, summed over the tasks of the first.
 * {@code localBytes + remoteBytes} is the {@code bytesOut} of the last node of {@code source}
 * that went over this edge.
 *
 * @param source the chain the rows come from, named by its first node
 * @param target the chain they go to
 * @param localBytes bytes of rows for tasks on the same worker
 * @param remoteBytes bytes of rows for tasks on other workers, sent over the network
 * @param creditWaitMs time buffers ready to send waited for the credit of their consumers on other
 *     workers: the consumers were slower
 * @param queuedBuffers data buffers waiting for their consumers now
 */
public record EdgeMetrics(
        String source, String target, long localBytes, long remoteBytes, long creditWaitMs, int queuedBuffers) {}
