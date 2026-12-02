/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.api;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/**
 * What the sinks of a run took back after it failed, timed out or was cancelled with rollback
 * (failure handling design, section 4.5).
 *
 * @param state where the rollback stands
 * @param started when it started
 * @param ended when it ended, or {@code null} while it runs
 * @param sinks each sink that rolls back, in the order of the plan
 */
public record RollbackResult(State state, Instant started, @Nullable Instant ended, List<Sink> sinks) {

    /** Where a rollback stands; {@link #FAILED} is {@code ROLLBACK_FAILED} ({@code PF-SINK-0004}). */
    public enum State {
        IN_PROGRESS,
        SUCCEEDED,
        FAILED
    }

    /**
     * One sink's rollback.
     *
     * @param node the sink node
     * @param mode its strategy, e.g. {@code staging-swap}
     * @param error why it failed, or {@code null}
     */
    public record Sink(String node, String mode, State state, @Nullable PipeForgeException error) {
        public Sink {
            Objects.requireNonNull(node, "node");
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(state, "state");
        }
    }

    public RollbackResult {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(started, "started");
        sinks = List.copyOf(sinks);
    }

    /** The first error of a sink, for the run's error. */
    public @Nullable PipeForgeException firstError() {
        return sinks.stream()
                .map(Sink::error)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
    }
}
