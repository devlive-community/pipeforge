/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.run;

import java.util.List;
import java.util.Optional;
import org.devlive.pipeforge.api.factory.FactoryContext;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.api.option.OptionRule;
import org.devlive.pipeforge.api.serialization.VersionedSerializer;
import org.devlive.pipeforge.api.sink.Sink;
import org.devlive.pipeforge.api.sink.SinkCommitter;
import org.devlive.pipeforge.api.sink.SinkContext;
import org.devlive.pipeforge.api.sink.SinkWriter;
import org.devlive.pipeforge.api.sink.WriterContext;
import org.devlive.pipeforge.api.table.CatalogTable;

/** A sink whose target is down ({@code type: down}): its writers cannot start, so runs fail. */
public final class DownSinkFactory implements SinkFactory {

    @Override
    public String identifier() {
        return "down";
    }

    @Override
    public OptionRule optionRule() {
        return OptionRule.builder().build();
    }

    @Override
    public Sink<?, ?> createSink(FactoryContext context) {
        return new Down();
    }

    /** The calls of SupportsRollback, e.g. {@code rollback <run>}. */
    static final java.util.List<String> CALLS = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** The runs that prepared and were neither finalized nor rolled back, as a target would hold them. */
    static final java.util.Set<String> LEFT = java.util.concurrent.ConcurrentHashMap.newKeySet();

    static final class Down implements Sink<String, Void>, org.devlive.pipeforge.api.capability.SupportsRollback {
        private static final long serialVersionUID = 1L;

        @Override
        public java.util.Set<Mode> supportedRollbackModes() {
            return java.util.Set.of(Mode.DELETE_BY_RUN);
        }

        @Override
        public void prepare(Mode mode, String runId) {
            CALLS.add("prepare " + runId);
            LEFT.add(runId);
        }

        @Override
        public void finalizeSuccess(Mode mode, String runId) {
            CALLS.add("finalize " + runId);
            LEFT.remove(runId);
        }

        @Override
        public void rollback(Mode mode, String runId) {
            CALLS.add("rollback " + runId);
            LEFT.remove(runId);
        }

        @Override
        public java.util.List<Leftover> leftovers(Mode mode) {
            return LEFT.stream()
                    .sorted()
                    .map(run -> new Leftover(run, java.util.List.of("staging of " + run)))
                    .toList();
        }

        @Override
        public void validate(List<CatalogTable> inputs, SinkContext context) {}

        @Override
        public SinkWriter<String, Void> createWriter(WriterContext context, List<Void> restored) {
            throw new IllegalStateException("the target is down");
        }

        @Override
        public Optional<SinkCommitter<String>> createCommitter() {
            return Optional.empty();
        }

        @Override
        public VersionedSerializer<String> committableSerializer() {
            throw new UnsupportedOperationException();
        }

        @Override
        public VersionedSerializer<Void> writerStateSerializer() {
            throw new UnsupportedOperationException();
        }
    }
}
