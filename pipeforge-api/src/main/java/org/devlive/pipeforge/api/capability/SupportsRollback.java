/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.capability;

import org.devlive.pipeforge.api.annotation.Evolving;

/**
 * Sink capability: takes back what a failed run wrote, so that the target is as it was before the
 * run (failure handling design, section 4). The engine calls it on the job master, with the
 * plugin's class loader, on a sink created for the purpose; a job chooses the mode with {@code
 * rollback.strategy} and writers learn it from {@code WriterContext.rollbackMode()}.
 *
 * <ul>
 *   <li>{@link #prepare} before the run's tasks start, and again when a run goes on from a
 *       checkpoint;
 *   <li>{@link #finalizeSuccess} after the last checkpoint completed, before the run succeeds;
 *   <li>{@link #rollback} when the run failed for good, timed out or was cancelled with rollback,
 *       also for a run whose tasks never started.
 * </ul>
 *
 * <p>All three must be idempotent: a new job master after a failover calls them again, and a
 * rollback that failed is run again.
 */
@Evolving
public interface SupportsRollback {
    /** Rollback modes. */
    enum Mode {
        STAGING_SWAP,
        STAGING_APPEND,
        DELETE_BY_RUN,
        PARTITION_OVERWRITE,
        COMMIT_ON_FINISH
    }

    /** The modes the sink supports; the planner refuses others. */
    java.util.Set<Mode> supportedRollbackModes();

    /** Gets ready for run {@code runId} to write, such as creating its staging tables. */
    void prepare(Mode mode, String runId) throws Exception;

    /** Makes what run {@code runId} wrote the target's, such as swapping its staging tables in. */
    void finalizeSuccess(Mode mode, String runId) throws Exception;

    /** Takes back what run {@code runId} wrote, such as dropping its staging tables. */
    void rollback(Mode mode, String runId) throws Exception;

    /**
     * What a run left on the sink's targets: the run prepared and was neither finalized nor rolled
     * back yet, such as a run that still writes, or one whose master went away.
     *
     * @param runId the run, as {@link #prepare} was given it
     * @param objects what the run left, for messages and counts, such as the names of its staging
     *     tables
     */
    record Leftover(String runId, java.util.List<String> objects) {
        public Leftover {
            java.util.Objects.requireNonNull(runId, "runId");
            objects = java.util.List.copyOf(objects);
        }
    }

    /**
     * The runs that left something on the sink's targets (failure handling design, section 4.5).
     * The server cleans up those of a run that ended once {@code rollback.keep-staging} has passed:
     * with {@link #rollback} for a run that did not succeed, with {@link #finalizeSuccess} for one
     * that did; each must then forget the run. Sinks that keep no record list none.
     */
    default java.util.List<Leftover> leftovers(Mode mode) throws Exception {
        return java.util.List.of();
    }
}
