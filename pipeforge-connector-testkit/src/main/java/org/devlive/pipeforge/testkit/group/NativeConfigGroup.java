/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.testkit.group;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.devlive.pipeforge.api.factory.Factory;
import org.devlive.pipeforge.api.option.Option;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.explain.PlanExplainer;
import org.devlive.pipeforge.engine.api.JobStatus;
import org.devlive.pipeforge.testkit.ContractGroup;
import org.devlive.pipeforge.testkit.NativeConfig;
import org.devlive.pipeforge.testkit.SinkUnderTest;
import org.devlive.pipeforge.testkit.SourceUnderTest;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestRun;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.devlive.pipeforge.testkit.data.TestData;
import org.devlive.pipeforge.testkit.data.TestTable;
import org.junit.jupiter.api.DynamicNode;
import org.opentest4j.AssertionFailedError;

/**
 * The {@code native-config} group: native options reach the connector's client, the keys the
 * plugin controls are refused while planning, and sensitive option values do not show in the
 * plan or in errors. It runs for connectors whose option rule has native namespaces; they must
 * give the settings to try ({@code nativeConfig}).
 */
public final class NativeConfigGroup {

    /** Values shorter than this are not looked for: they would be found by chance. */
    static final int MIN_SECRET_LENGTH = 4;

    private NativeConfigGroup() {}

    /** Builds the job of a case from the node's options and what was prepared for it. */
    private interface Jobs {
        TestJob job(Map<String, Object> options, Prepared prepared);
    }

    public static ContractGroup source(SourceUnderTest source) {
        return new ContractGroup("native-config", engine -> {
            TestTable table =
                    TestData.rows("native", TestData.wideTable(), 3, 1).keeping(source::holds);
            Optional<NativeConfig> config = SourceGroups.call(() -> source.nativeConfig(table));
            Jobs jobs = (options, prepared) -> TestJob.named("native-config")
                    .source(source.factory(), options)
                    .sink(TestkitConnectors.collect(), Map.of("dataset", prepared.dataset()));
            return cases(engine, source.factory(), "source", config, "SourceUnderTest.nativeConfig", jobs, () -> {
                String out = Datasets.output();
                Map<String, Object> options = source.options(table);
                return new Prepared(options, out, () -> {
                    Datasets.release(out);
                    source.cleanup(table);
                });
            });
        });
    }

    public static ContractGroup sink(SinkUnderTest sink) {
        return new ContractGroup("native-config", engine -> {
            TestTable table =
                    TestData.rows("native", TestData.wideTable(), 3, 1).keeping(sink::holds);
            Optional<NativeConfig> config = SourceGroups.call(() -> sink.nativeConfig(table));
            Jobs jobs = (options, prepared) -> TestJob.named("native-config")
                    .source(TestkitConnectors.rows(), Map.of("dataset", prepared.dataset()))
                    .sink(sink.factory(), options);
            return cases(engine, sink.factory(), "sink", config, "SinkUnderTest.nativeConfig", jobs, () -> {
                String in = Datasets.input(table);
                Map<String, Object> options = sink.options(table);
                return new Prepared(options, in, () -> {
                    Datasets.release(in);
                    sink.cleanup(table, options);
                });
            });
        });
    }

    /**
     * The options of a prepared node, the testkit data set of its job (the input of a sink, the
     * output of a source), and how to remove what was prepared.
     */
    private record Prepared(Map<String, Object> options, String dataset, Cleanup cleanup) {}

    private interface Cleanup {
        void run() throws Exception;
    }

    private interface Prepare {
        Prepared prepare() throws Exception;
    }

    private static List<DynamicNode> cases(
            TestkitEngine engine,
            Factory factory,
            String kind,
            Optional<NativeConfig> config,
            String hook,
            Jobs jobs,
            Prepare prepare) {
        List<String> namespaces = factory.optionRule().nativeNamespaces();
        if (config.isEmpty()) {
            if (namespaces.isEmpty()) {
                return List.of(Cases.skipped("native options", "the " + kind + " has no native configuration"));
            }
            return List.of(Cases.test("native options", () -> {
                throw new AssertionFailedError("The " + kind + " passes native options through " + namespaces
                        + ", but the test gives no " + hook + " to try");
            }));
        }
        NativeConfig settings = config.get();
        List<DynamicNode> cases = new ArrayList<>();
        cases.add(Cases.test("native options reach the client", () -> {
            for (String key : settings.effective().keySet()) {
                assertTrue(
                        namespaces.stream().anyMatch(ns -> key.startsWith(ns + ".")),
                        key + " is not in a native namespace of the " + kind + ": " + namespaces);
            }
            String message = failure(engine, jobs, prepare, settings.effective(), kind);
            assertTrue(
                    message.contains(settings.evidence()),
                    "The error should show that the native options reached the client ('" + settings.evidence() + "'): "
                            + message);
        }));
        if (settings.controlled().isEmpty()) {
            cases.add(Cases.skipped("controlled keys are refused", "the plugin controls no native keys"));
        } else {
            cases.add(Cases.test("controlled keys are refused while planning", () -> {
                for (Map.Entry<String, Object> entry : settings.controlled().entrySet()) {
                    Prepared prepared = prepare.prepare();
                    try {
                        Map<String, Object> options = new LinkedHashMap<>(prepared.options());
                        options.put(entry.getKey(), entry.getValue());
                        TestJob job = jobs.job(options, prepared);
                        try {
                            job.plan();
                            throw new AssertionFailedError(entry.getKey() + " was not refused while planning");
                        } catch (PipeForgeException e) {
                            assertEquals(
                                    ErrorCode.NATIVE_KEY_CONTROLLED,
                                    e.code(),
                                    entry.getKey() + " was refused with another error: " + e.getMessage());
                        }
                    } finally {
                        prepared.cleanup().run();
                    }
                }
            }));
        }
        cases.add(sensitive(engine, factory, kind, settings, jobs, prepare));
        return cases;
    }

    /** Sensitive option values the prepared options set do not show in the plan or in the error of a failure. */
    private static DynamicNode sensitive(
            TestkitEngine engine, Factory factory, String kind, NativeConfig settings, Jobs jobs, Prepare prepare) {
        return Cases.test("sensitive options do not show", () -> {
            Prepared prepared = prepare.prepare();
            Map<String, String> secrets = new LinkedHashMap<>();
            try {
                for (Option<?> option : factory.optionRule().options()) {
                    Object value = prepared.options().get(option.key());
                    if (option.isSensitive()
                            && value != null
                            && String.valueOf(value).length() >= MIN_SECRET_LENGTH) {
                        secrets.put(option.key(), String.valueOf(value));
                    }
                }
                if (secrets.isEmpty()) {
                    return;
                }
                var plan = jobs.job(prepared.options(), prepared).plan();
                String text = PlanExplainer.text(plan) + PlanExplainer.json(plan);
                secrets.forEach((key, value) -> assertFalse(text.contains(value), key + " shows in the plan"));
            } finally {
                prepared.cleanup().run();
            }
            String message = failure(engine, jobs, prepare, settings.effective(), kind);
            secrets.forEach(
                    (key, value) -> assertFalse(message.contains(value), key + " shows in the error: " + message));
        });
    }

    /** The message of the failure, while planning or running, of a job whose node also has {@code extra}. */
    private static String failure(
            TestkitEngine engine, Jobs jobs, Prepare prepare, Map<String, Object> extra, String kind) throws Exception {
        Prepared prepared = prepare.prepare();
        try {
            Map<String, Object> options = new LinkedHashMap<>(prepared.options());
            options.putAll(extra);
            TestJob job = jobs.job(options, prepared);
            try {
                job.plan();
            } catch (PipeForgeException e) {
                return messages(e);
            }
            TestRun run = engine.run(job);
            if (run.status() == JobStatus.SUCCESS) {
                throw new AssertionFailedError("The " + kind + " worked with " + extra
                        + ": the native options did not reach its client, or the client accepts them");
            }
            return run.result().error() == null ? "" : messages(run.result().error());
        } finally {
            prepared.cleanup().run();
        }
    }

    /** The message of an error and of its causes. */
    static String messages(Throwable error) {
        StringBuilder out = new StringBuilder();
        Function<Throwable, String> text = t -> t.getMessage() == null ? "" : t.getMessage();
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            out.append(text.apply(t)).append('\n');
        }
        return out.toString();
    }
}
