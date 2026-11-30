/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.testkit.connector;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.devlive.pipeforge.api.capability.SupportsMultiTable;
import org.devlive.pipeforge.api.factory.FactoryContext;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.api.option.Option;
import org.devlive.pipeforge.api.option.OptionRule;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.serialization.StringSerializer;
import org.devlive.pipeforge.api.serialization.VersionedSerializer;
import org.devlive.pipeforge.api.sink.MultiTableOptions;
import org.devlive.pipeforge.api.sink.MultiTableSinkCommitter;
import org.devlive.pipeforge.api.sink.MultiTableSinkWriter;
import org.devlive.pipeforge.api.sink.Sink;
import org.devlive.pipeforge.api.sink.SinkCommitter;
import org.devlive.pipeforge.api.sink.SinkContext;
import org.devlive.pipeforge.api.sink.SinkWriter;
import org.devlive.pipeforge.api.sink.TableCommittables;
import org.devlive.pipeforge.api.sink.TableState;
import org.devlive.pipeforge.api.sink.TableWriter;
import org.devlive.pipeforge.api.sink.WriterContext;
import org.devlive.pipeforge.api.table.CatalogTable;

/**
 * {@code testkit-collect-tables}: a sink of many tables built on {@link MultiTableSinkWriter}, which
 * the testkit uses to check that writer in jobs. Each table's writer stages its rows and prepares
 * them for the checkpoint; the committer adds them to the output data set, once.
 */
final class CollectTables {

    static final String IDENTIFIER = "testkit-collect-tables";

    /** Staged rows by the key a table writer prepared; committing moves them into their data set. */
    private static final Map<String, Staged> STAGED = new ConcurrentHashMap<>();

    private record Staged(String dataset, List<Row> rows) {}

    private CollectTables() {}

    static final class Factory implements SinkFactory {
        @Override
        public String identifier() {
            return IDENTIFIER;
        }

        @Override
        public OptionRule optionRule() {
            return OptionRule.builder()
                    .required(TestkitConnectors.DATASET)
                    .optional(MultiTableOptions.ALL.toArray(Option<?>[]::new))
                    .build();
        }

        @Override
        public Sink<?, ?> createSink(FactoryContext context) {
            return new TablesSink(
                    context.options().get(TestkitConnectors.DATASET), MultiTableOptions.Settings.of(context.options()));
        }
    }

    private static final class TablesSink
            implements Sink<TableCommittables<String>, TableState<String>>, SupportsMultiTable {
        private static final long serialVersionUID = 1L;

        private final String dataset;
        private final MultiTableOptions.Settings settings;

        TablesSink(String dataset, MultiTableOptions.Settings settings) {
            this.dataset = dataset;
            this.settings = settings;
        }

        @Override
        public void validate(List<CatalogTable> inputs, SinkContext context) {}

        @Override
        public SinkWriter<TableCommittables<String>, TableState<String>> createWriter(
                WriterContext context, List<TableState<String>> restored) {
            return new MultiTableSinkWriter<>((table, states) -> new StagingWriter(dataset, table), settings, restored);
        }

        @Override
        public Optional<SinkCommitter<TableCommittables<String>>> createCommitter() {
            return Optional.of(new MultiTableSinkCommitter<>(new SinkCommitter<String>() {
                @Override
                public List<String> commit(List<String> keys) {
                    for (String key : keys) {
                        Staged staged = STAGED.remove(key);
                        if (staged != null) {
                            Datasets.sink(staged.dataset()).addAll(staged.rows());
                        }
                    }
                    return List.of();
                }

                @Override
                public void abort(List<String> keys) {
                    keys.forEach(STAGED::remove);
                }
            }));
        }

        @Override
        public VersionedSerializer<TableCommittables<String>> committableSerializer() {
            return TableCommittables.serializer(StringSerializer.INSTANCE);
        }

        @Override
        public VersionedSerializer<TableState<String>> writerStateSerializer() {
            return TableState.serializer(StringSerializer.INSTANCE);
        }
    }

    /** Buffers the rows of one table and stages them when it is prepared for a checkpoint. */
    private static final class StagingWriter implements TableWriter<String, String> {
        private final String dataset;
        private final TableId table;
        private List<Row> buffer = new ArrayList<>();

        StagingWriter(String dataset, TableId table) {
            this.dataset = dataset;
            this.table = table;
        }

        @Override
        public void write(Row row) {
            buffer.add(row);
        }

        @Override
        public void flush() {
            // rows become visible when they are committed
        }

        @Override
        public Optional<String> prepareCommit(long checkpointId) {
            if (buffer.isEmpty()) {
                return Optional.empty();
            }
            String key = dataset + "/" + table.toQualifiedName() + "/" + checkpointId + "/" + UUID.randomUUID();
            STAGED.put(key, new Staged(dataset, buffer));
            buffer = new ArrayList<>();
            return Optional.of(key);
        }
    }
}
