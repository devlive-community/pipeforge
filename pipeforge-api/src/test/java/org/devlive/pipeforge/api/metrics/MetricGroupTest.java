/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

class MetricGroupTest {

    @Test
    void countsByNameAndRefusesOtherNames() {
        MetricGroup.Local group = new MetricGroup.Local();
        Counter replaced = group.counter("charsetReplacements");
        replaced.inc();
        replaced.inc(4);
        assertThat(group.counter("charsetReplacements"))
                .as("one counter per name")
                .isSameAs(replaced);
        assertThat(replaced.count()).isEqualTo(5);
        assertThat(group.counts()).isEqualTo(Map.of("charsetReplacements", 5L));
        assertThatThrownBy(() -> group.counter("Bad name")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> group.counter("api_calls")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> replaced.inc(-1)).isInstanceOf(IllegalArgumentException.class);
    }
}
