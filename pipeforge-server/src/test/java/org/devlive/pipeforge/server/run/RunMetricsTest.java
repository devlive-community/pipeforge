/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Samples the server kept stay readable when the metrics gain fields. */
class RunMetricsTest {

    @Test
    void readsASampleKeptBeforeTableMetrics() {
        JsonMapper json = JsonMapper.builder().build();
        ObjectNode sample = (ObjectNode) json.valueToTree(RunMetrics.none(Instant.parse("2026-11-29T08:00:00Z")));
        sample.remove("tables");
        sample.remove("tablesTruncated");
        sample.remove("subtasks");
        sample.remove("edges");
        sample.remove("rowsExpected");
        sample.remove("rowsExpectedSource");

        RunMetrics read = json.treeToValue(sample, RunMetrics.class);

        assertThat(read.tables()).isEmpty();
        assertThat(read.tablesTruncated()).isFalse();
        assertThat(read.subtasks()).isEmpty();
        assertThat(read.rowsExpected()).isEqualTo(-1L);
        assertThat(read.rowsExpectedSource()).isNull();
    }

    @Test
    void readsANodeKeptBeforePluginCounters() {
        JsonMapper json = JsonMapper.builder().build();
        ObjectNode node = (ObjectNode) json.valueToTree(new RunMetrics.NodeMetrics("src", 1, 1, 0, 0, 0, 0, 0));
        node.remove("counters");

        RunMetrics.NodeMetrics read = json.treeToValue(node, RunMetrics.NodeMetrics.class);

        assertThat(read.counters()).isEmpty();
        assertThat(new RunMetrics.NodeMetrics("src", 1, 1, 0, 0, 0, 0, 0, java.util.Map.of("b", 2L, "a", 1L))
                        .counters())
                .containsExactly(java.util.Map.entry("a", 1L), java.util.Map.entry("b", 2L));
    }
}
