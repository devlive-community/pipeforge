/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.client;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * An attempt of a run.
 *
 * @param attempt its number, from 1
 * @param status its state
 * @param startedAt when it started
 * @param endedAt when it ended
 * @param error why it failed
 * @param restorePath the checkpoint it started from
 * @param retryAt when the next attempt starts, while the run waits to be retried
 * @param rowsRead rows it read, as of its last metrics sample
 * @param rowsWritten rows it wrote, as of its last metrics sample
 * @param rowsDirty bad rows it skipped, as of its last metrics sample
 * @param elapsedMs how long it has been running, as of its last metrics sample
 * @param rollbacks the rollbacks of what it wrote, oldest first; {@code null} from older servers
 * @param rollbackDurationMs how long its rollbacks took together
 */
public record RunAttempt(
        int attempt,
        String status,
        Instant startedAt,
        @Nullable Instant endedAt,
        @Nullable RunError error,
        @Nullable String restorePath,
        @Nullable Instant retryAt,
        @Nullable Long rowsRead,
        @Nullable Long rowsWritten,
        @Nullable Long rowsDirty,
        @Nullable Long elapsedMs,
        java.util.@Nullable List<Rollback> rollbacks,
        @Nullable Long rollbackDurationMs) {

    /**
     * A rollback of what an attempt wrote.
     *
     * @param result {@code IN_PROGRESS}, {@code SUCCEEDED} or {@code FAILED}
     * @param byHand whether it was asked for by hand
     * @param error why it failed
     */
    public record Rollback(
            Instant startedAt, @Nullable Instant endedAt, String result, boolean byHand, @Nullable String error) {}
}
