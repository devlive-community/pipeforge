/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.common.plugin;

import java.util.Optional;

/** What a plugin does with large values ({@code lob} in {@code plugin.yaml}). */
public enum LobSupport {
    /**
     * Its readers may return large values as {@code LobRef}s, and its transforms and writers read
     * them as streams.
     */
    STREAMING("streaming"),
    /**
     * It needs every value in memory: the engine turns large values into plain ones before rows
     * reach it. The default.
     */
    INLINE_ONLY("inline-only");

    private final String id;

    LobSupport(String id) {
        this.id = id;
    }

    /** As written in {@code plugin.yaml}. */
    public String id() {
        return id;
    }

    public static Optional<LobSupport> parse(String text) {
        for (LobSupport value : values()) {
            if (value.id.equals(text)) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }
}
