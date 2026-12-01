/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.worker;

/**
 * The memory limits of the tasks of a worker.
 *
 * @param maxRowBytes the largest row, estimated on the heap ({@code task.max-row-bytes}); a larger
 *     one fails with {@code PF-DATA-0007}
 * @param taskBytes the memory a task may hold in its write buffer before its reader waits ({@code
 *     worker.memory.task}); {@link Long#MAX_VALUE} for no limit
 * @param lobInlineThreshold the largest value a reader keeps in memory; a larger one is spilled to
 *     disk as a large object ({@code lob.inline-threshold})
 * @param lobMaxBytes the largest value; a larger one fails with {@code PF-DATA-0007} ({@code
 *     lob.max-bytes})
 */
public record MemoryLimits(long maxRowBytes, long taskBytes, long lobInlineThreshold, long lobMaxBytes) {

    /** 1MB: values up to it stay in memory. */
    public static final long LOB_INLINE_THRESHOLD = 1024L * 1024;

    /** 1GB: the largest value. */
    public static final long LOB_MAX_BYTES = 1024L * 1024 * 1024;

    /** 64MB rows, no task limit: for local runs. */
    public static final MemoryLimits DEFAULTS = new MemoryLimits(64L * 1024 * 1024, Long.MAX_VALUE);

    public MemoryLimits {
        if (maxRowBytes <= 0 || taskBytes <= 0) {
            throw new IllegalArgumentException("memory limits must be positive");
        }
        if (lobInlineThreshold < 0 || lobMaxBytes < lobInlineThreshold) {
            throw new IllegalArgumentException("lob.inline-threshold must be between 0 and lob.max-bytes");
        }
    }

    /** Limits with the default large object thresholds. */
    public MemoryLimits(long maxRowBytes, long taskBytes) {
        this(maxRowBytes, taskBytes, LOB_INLINE_THRESHOLD, LOB_MAX_BYTES);
    }
}
