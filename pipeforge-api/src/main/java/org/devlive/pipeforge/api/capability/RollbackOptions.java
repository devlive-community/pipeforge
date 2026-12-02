/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.capability;

import java.time.Duration;
import java.util.List;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.option.Option;
import org.devlive.pipeforge.api.option.Options;

/**
 * What a sink does with what it wrote when its run fails (failure handling design, section 4). The
 * engine takes these options of every sink node; a plugin does not declare them.
 */
@Evolving
public final class RollbackOptions {

    /** What stays of the rows a failed run wrote. */
    public enum OnFailure {
        /** They stay: the target holds what was written up to the failure. */
        KEEP,
        /** They are taken back with the sink's {@link SupportsRollback rollback}: the target is as before the run. */
        ROLLBACK
    }

    public static final Option<OnFailure> ON_FAILURE = Options.key("on-failure")
            .enumType(OnFailure.class)
            .defaultValue(OnFailure.KEEP)
            .withDescription("What happens to the rows a run wrote when it fails for good, times out or is cancelled"
                    + " with rollback: keep them, or rollback (the target is as it was before the run); bounded jobs"
                    + " only");

    public static final Option<SupportsRollback.Mode> STRATEGY = Options.key("rollback.strategy")
            .enumType(SupportsRollback.Mode.class)
            .noDefault()
            .withDescription("How the sink takes the rows back: staging-swap, staging-append, delete-by-run,"
                    + " partition-overwrite or commit-on-finish, as the sink supports; by default the first it"
                    + " supports in this order");

    public static final Option<Duration> KEEP_STAGING = Options.key("rollback.keep-staging")
            .durationType()
            .defaultValue(Duration.ofHours(24))
            .withDescription("How long what a failed run staged (tables, files) is kept for a look before it is"
                    + " cleaned up");

    /** The options of every sink. */
    public static final List<Option<?>> ALL = List.of(ON_FAILURE, STRATEGY, KEEP_STAGING);

    private RollbackOptions() {}
}
