/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.capability;

import org.devlive.pipeforge.api.annotation.Evolving;

/**
 * Sink capability: says whether the writers of the sink keep progress ({@link SupportsProgress}),
 * so that planning can tell whether a restart after a failure writes the rows since the last
 * checkpoint again (design 06 section 5.4). Planning warns when a sink that neither commits in two
 * phases nor writes idempotently declares that it keeps no progress, or keeps it where the source
 * cannot use it; a sink that does not declare this gets no warning, as its delivery is at least
 * once anyway.
 */
@Evolving
public interface DeclaresProgress {

    /** Whether the writers keep progress. */
    enum Mode {
        /** Always; a writer that cannot fails its task. */
        ALWAYS,
        /** When the target allows it, for example with the permission to create a table; else not. */
        IF_POSSIBLE,
        /** Never. */
        NEVER
    }

    /** Whether the writers of this sink, with its options, keep progress. */
    Mode progressMode();
}
