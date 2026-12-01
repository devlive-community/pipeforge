/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.metrics;

import org.devlive.pipeforge.api.annotation.Evolving;

/** A count a plugin keeps of something it did; cheap enough to call once per row. */
@Evolving
public interface Counter {

    /** Adds one. */
    default void inc() {
        inc(1);
    }

    /** Adds {@code n}, which is not negative. */
    void inc(long n);

    /** The count so far in this instance of the plugin. */
    long count();
}
