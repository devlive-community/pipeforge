/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.run;

import java.util.LinkedHashMap;
import java.util.Map;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;

/** Changes to the definition of a run that the server makes itself. */
final class JobDefinitions {

    private JobDefinitions() {}

    /**
     * {@code definition} (YAML or JSON) with {@code env.parallelism} set to {@code parallelism},
     * written as YAML; nodes that set their own parallelism keep it.
     *
     * @throws PipeForgeException {@code PF-CONF-0007} when the definition is not a mapping
     */
    @SuppressWarnings("unchecked")
    static String withParallelism(String definition, int parallelism) {
        LoaderOptions loading = new LoaderOptions();
        Object root = new Yaml(new SafeConstructor(loading)).load(definition);
        if (!(root instanceof Map<?, ?> map)) {
            throw PipeForgeException.of(ErrorCode.REQUEST_INVALID)
                    .param("reason", "the definition of the run is not a mapping")
                    .build();
        }
        Map<String, Object> job = new LinkedHashMap<>((Map<String, Object>) map);
        Map<String, Object> env = job.get("env") instanceof Map<?, ?> given
                ? new LinkedHashMap<>((Map<String, Object>) given)
                : new LinkedHashMap<>();
        env.put("parallelism", parallelism);
        // env comes right after the name and description, as people write it
        Map<String, Object> ordered = new LinkedHashMap<>();
        job.forEach((key, value) -> {
            if (!key.equals("env")) {
                ordered.put(key, value);
            }
            if ((key.equals("description") || (key.equals("name") && !job.containsKey("description")))
                    && !ordered.containsKey("env")) {
                ordered.put("env", env);
            }
        });
        ordered.putIfAbsent("env", env);
        DumperOptions dumping = new DumperOptions();
        dumping.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        dumping.setIndent(2);
        dumping.setIndicatorIndent(0);
        dumping.setWidth(120);
        return new Yaml(new SafeConstructor(loading), new Representer(dumping), dumping).dump(ordered);
    }
}
