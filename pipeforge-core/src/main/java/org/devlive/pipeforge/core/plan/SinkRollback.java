/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.plan;

import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import org.devlive.pipeforge.api.capability.SupportsRollback;

/**
 * How a sink takes back what a failed run wrote ({@code on-failure: rollback}).
 *
 * @param mode the rollback strategy, one the sink supports
 * @param keepStaging how long what a failed run staged is kept before it is cleaned up
 */
public record SinkRollback(SupportsRollback.Mode mode, Duration keepStaging) {

    public SinkRollback {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(keepStaging, "keepStaging");
    }

    /** The mode as the job writes it, e.g. {@code staging-swap}. */
    public String modeId() {
        return id(mode);
    }

    /** A mode as the job writes it. */
    public static String id(SupportsRollback.Mode mode) {
        return mode.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /** The mode a job writes as {@code id}; {@code null} for an empty or unknown one. */
    public static SupportsRollback.@org.jspecify.annotations.Nullable Mode mode(String id) {
        for (SupportsRollback.Mode mode : SupportsRollback.Mode.values()) {
            if (id(mode).equals(id)) {
                return mode;
            }
        }
        return null;
    }
}
