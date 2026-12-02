/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.sink;

import org.devlive.pipeforge.api.annotation.Stable;
import org.devlive.pipeforge.api.factory.JobContext;

/** Planning-time context of a sink. */
@Stable
public interface SinkContext {

    JobContext job();

    /** The name of the sink node, for error messages. */
    String nodeName();

    ClassLoader classLoader();

    /**
     * The run the save modes are applied for, when they are ({@code applySaveMode}); {@code null}
     * while planning.
     */
    @org.devlive.pipeforge.api.annotation.Evolving
    default @org.jspecify.annotations.Nullable String runId() {
        return null;
    }

    /**
     * How the sink takes back what the run writes ({@code rollback.strategy}), or {@code null} when
     * it keeps it: a sink that rolls back records the tables the run creates, to drop them again, and
     * may build a table it recreates as staging.
     */
    @org.devlive.pipeforge.api.annotation.Evolving
    default org.devlive.pipeforge.api.capability.SupportsRollback.@org.jspecify.annotations.Nullable Mode
            rollbackMode() {
        return null;
    }
}
