/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.testkit;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.devlive.pipeforge.api.factory.FactoryContext;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.api.factory.SourceFactory;
import org.devlive.pipeforge.api.option.Option;
import org.devlive.pipeforge.api.option.OptionRule;
import org.devlive.pipeforge.api.option.Options;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.serialization.VersionedSerializer;
import org.devlive.pipeforge.api.sink.Sink;
import org.devlive.pipeforge.api.sink.SinkCommitter;
import org.devlive.pipeforge.api.sink.SinkContext;
import org.devlive.pipeforge.api.sink.SinkWriter;
import org.devlive.pipeforge.api.sink.WriterContext;
import org.devlive.pipeforge.api.source.Source;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.ErrorScope;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;

/** Connectors for the testkit's own tests of the {@code dirty} and {@code native-config} groups. */
final class FixtureConnectors {

    private FixtureConnectors() {}

    static final Option<String> REFUSE_NULL =
            Options.key("refuse-null").stringType().noDefault();
    static final Option<Boolean> REPORT = Options.key("report").booleanType().defaultValue(true);

    /**
     * {@code testkit-collect} with a target that refuses the rows with NULL in the column {@code
     * refuse-null}: it reports them as bad rows, or with {@code report: false} silently writes them.
     */
    static final class RefusingSinkFactory implements SinkFactory {
        @Override
        public String identifier() {
            return "fixture-refusing";
        }

        @Override
        public OptionRule optionRule() {
            return OptionRule.builder()
                    .required(TestkitConnectors.DATASET)
                    .optional(REFUSE_NULL, REPORT)
                    .build();
        }

        @Override
        @SuppressWarnings("unchecked")
        public Sink<?, ?> createSink(FactoryContext context) throws Exception {
            Sink<Object, Object> collect =
                    (Sink<Object, Object>) TestkitConnectors.collect().createSink(context);
            String column = context.options().getOptional(REFUSE_NULL).orElse(null);
            boolean report = context.options().get(REPORT);
            int index = column == null ? -1 : context.inputTables().get(0).indexOf(column);
            return new Sink<Object, Object>() {
                @Override
                public void validate(List<CatalogTable> inputs, SinkContext sinkContext) {
                    collect.validate(inputs, sinkContext);
                }

                @Override
                public SinkWriter<Object, Object> createWriter(WriterContext writerContext, List<Object> restored)
                        throws Exception {
                    SinkWriter<Object, Object> writer = collect.createWriter(writerContext, restored);
                    return new SinkWriter<>() {
                        @Override
                        public void write(Row row) throws Exception {
                            if (index >= 0 && row.get(index) == null && report) {
                                writerContext.reportBadRow(row, "NULL in " + column);
                            } else {
                                writer.write(row);
                            }
                        }

                        @Override
                        public void flush() throws Exception {
                            writer.flush();
                        }

                        @Override
                        public Optional<Object> prepareCommit(long checkpointId) throws Exception {
                            return writer.prepareCommit(checkpointId);
                        }

                        @Override
                        public List<Object> snapshotState(long checkpointId) throws Exception {
                            return writer.snapshotState(checkpointId);
                        }

                        @Override
                        public void close() throws Exception {
                            writer.close();
                        }
                    };
                }

                @Override
                public Optional<SinkCommitter<Object>> createCommitter() {
                    return collect.createCommitter();
                }

                @Override
                public VersionedSerializer<Object> committableSerializer() {
                    return collect.committableSerializer();
                }

                @Override
                public VersionedSerializer<Object> writerStateSerializer() {
                    return collect.writerStateSerializer();
                }
            };
        }
    }

    static final Option<String> PASSWORD =
            Options.key("password").stringType().noDefault().withSensitive(true);
    static final String NATIVE = "fixture.native";
    static final Set<String> MODES = Set.of("fast", "safe");

    /**
     * {@code testkit-rows} with native options under {@code fixture.native}: its "client" accepts
     * {@code mode} fast or safe and rejects other values; {@code controlled} is a key the plugin
     * controls itself. With {@code ignoring}, the native options never reach the client.
     */
    static final class NativeSourceFactory implements SourceFactory {
        private final boolean ignoring;

        NativeSourceFactory(boolean ignoring) {
            this.ignoring = ignoring;
        }

        NativeSourceFactory() {
            this(false);
        }

        @Override
        public String identifier() {
            return "fixture-native";
        }

        @Override
        public OptionRule optionRule() {
            return OptionRule.builder()
                    .required(TestkitConnectors.DATASET)
                    .optional(TestkitConnectors.SPLITS, PASSWORD)
                    .nativeNamespaces(NATIVE)
                    .build();
        }

        @Override
        public Source<?, ?> createSource(FactoryContext context) throws Exception {
            Map<String, String> settings = context.options().nativeConfig(NATIVE);
            if (settings.containsKey("controlled")) {
                throw PipeForgeException.of(ErrorCode.NATIVE_KEY_CONTROLLED)
                        .param("key", NATIVE + ".controlled")
                        .param("node", context.nodeName())
                        .param("reason", "the plugin sets it itself")
                        .scope(ErrorScope.node(context.nodeName()))
                        .build();
            }
            String mode = settings.get("mode");
            if (!ignoring && mode != null && !MODES.contains(mode)) {
                throw PipeForgeException.of(ErrorCode.OPTION_INVALID)
                        .param("option", NATIVE + ".mode")
                        .param("node", context.nodeName())
                        .param("value", mode)
                        .param("reason", "the fixture client rejects mode '" + mode + "'")
                        .scope(ErrorScope.node(context.nodeName()))
                        .build();
            }
            return TestkitConnectors.rows().createSource(context);
        }
    }

    /** The native configuration the fixture's client rejects, and its controlled key. */
    static NativeConfig nativeConfig() {
        return new NativeConfig(
                Map.of(NATIVE + ".mode", "broken"), "rejects mode 'broken'", Map.of(NATIVE + ".controlled", "on"));
    }
}
