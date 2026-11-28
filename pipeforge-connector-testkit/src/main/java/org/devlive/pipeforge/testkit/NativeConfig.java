/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.testkit;

import java.util.Map;
import java.util.Objects;

/**
 * Native configuration of a connector under test, for the {@code native-config} group.
 *
 * @param effective native options, keys with their namespace (e.g. {@code jdbc.properties.sslmode}),
 *     that the connector's client rejects, so that the job fails while planning or running; the
 *     error message must contain {@code evidence}, which proves the settings reached the client
 * @param evidence text the error of {@code effective} contains, e.g. part of the driver's message
 * @param controlled native options the plugin controls itself; planning must refuse each of them
 *     with {@code PF-CONF-0003}. Empty when the plugin controls none
 */
public record NativeConfig(Map<String, Object> effective, String evidence, Map<String, Object> controlled) {

    public NativeConfig {
        effective = Map.copyOf(effective);
        Objects.requireNonNull(evidence, "evidence");
        controlled = Map.copyOf(controlled);
        if (effective.isEmpty() || evidence.isBlank()) {
            throw new IllegalArgumentException("Give at least one effective native option and its evidence");
        }
    }
}
