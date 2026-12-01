/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.junit.jupiter.api.Test;

class JobDefinitionsTest {

    static final String JOB =
            """
            version: 1
            name: orders
            description: copies orders
            env:
              parallelism: 2
              checkpoint.interval: 10s
            source:
              - { id: src, type: fake, parallelism: 1 }
            sink:
              - { id: out, type: blackhole }
            """;

    @Test
    void replacesTheParallelismOfEnvAndKeepsTheRest() {
        String changed = JobDefinitions.withParallelism(JOB, 4);
        assertThat(changed).contains("parallelism: 4").contains("checkpoint.interval: 10s");
        // a node that sets its own keeps it
        assertThat(changed).contains("parallelism: 1");
        assertThat(changed.indexOf("env:")).isGreaterThan(changed.indexOf("description:"));
        Map<String, Object> job = new org.yaml.snakeyaml.Yaml().load(changed);
        assertThat(((Map<?, ?>) job.get("env")).get("parallelism")).isEqualTo(4);
        assertThat(job.keySet()).containsExactly("version", "name", "description", "env", "source", "sink");
    }

    @Test
    void addsEnvWhenThereIsNone() {
        String json = "{\"version\": 1, \"name\": \"orders\", \"source\": {\"id\": \"src\", \"type\": \"fake\"},"
                + " \"sink\": {\"id\": \"out\", \"type\": \"blackhole\"}}";
        String changed = JobDefinitions.withParallelism(json, 3);
        assertThat(changed).startsWith("version: 1\nname: orders\nenv:\n  parallelism: 3\n");
    }

    @Test
    void refusesADefinitionThatIsNoMapping() {
        assertThatThrownBy(() -> JobDefinitions.withParallelism("- a\n- b\n", 2))
                .isInstanceOfSatisfying(
                        PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.REQUEST_INVALID));
    }
}
