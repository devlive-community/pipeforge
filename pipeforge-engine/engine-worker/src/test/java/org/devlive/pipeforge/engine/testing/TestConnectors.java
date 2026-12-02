/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.testing;

import static org.devlive.pipeforge.api.type.DataTypes.INT64;
import static org.devlive.pipeforge.api.type.DataTypes.STRING;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.devlive.pipeforge.api.expression.OnError;
import org.devlive.pipeforge.api.expression.RowEvaluator;
import org.devlive.pipeforge.api.factory.FactoryContext;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.api.factory.SourceFactory;
import org.devlive.pipeforge.api.factory.TransformFactory;
import org.devlive.pipeforge.api.option.Option;
import org.devlive.pipeforge.api.option.OptionRule;
import org.devlive.pipeforge.api.option.Options;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.GenericRow;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.serialization.StringSerializer;
import org.devlive.pipeforge.api.serialization.VersionedSerializer;
import org.devlive.pipeforge.api.sink.GlobalCommitter;
import org.devlive.pipeforge.api.sink.Sink;
import org.devlive.pipeforge.api.sink.SinkCommitter;
import org.devlive.pipeforge.api.sink.SinkContext;
import org.devlive.pipeforge.api.sink.SinkWriter;
import org.devlive.pipeforge.api.sink.WriterContext;
import org.devlive.pipeforge.api.source.Boundedness;
import org.devlive.pipeforge.api.source.EnumeratorContext;
import org.devlive.pipeforge.api.source.PollStatus;
import org.devlive.pipeforge.api.source.ReaderContext;
import org.devlive.pipeforge.api.source.ReaderOutput;
import org.devlive.pipeforge.api.source.Source;
import org.devlive.pipeforge.api.source.SourceContext;
import org.devlive.pipeforge.api.source.SourceReader;
import org.devlive.pipeforge.api.source.SourceSplit;
import org.devlive.pipeforge.api.source.SplitEnumerator;
import org.devlive.pipeforge.api.table.AddColumn;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.table.SchemaChangeEvent;
import org.devlive.pipeforge.api.transform.Collector;
import org.devlive.pipeforge.api.transform.Transform;
import org.devlive.pipeforge.api.transform.TransformContext;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.core.job.JobParser;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.core.plan.Planner;
import org.devlive.pipeforge.core.plan.StaticComponents;
import org.devlive.pipeforge.core.variable.VariableContext;
import org.jspecify.annotations.Nullable;

/**
 * Connectors for engine tests.
 *
 * <ul>
 *   <li>source {@code numbers}: {@code rows} rows {@code (id, name)} in {@code splits} splits that
 *       readers pull one at a time; can fail, block or emit a schema change;
 *   <li>transform {@code upper}: upper-cases {@code name}; can drop odd ids, duplicate rows or fail;
 *   <li>sink {@code collect}: records rows in the {@link Probe}; can be slow, fail, block, and
 *       commit in two phases.
 * </ul>
 */
public final class TestConnectors {

    public static final TableId NUMBERS = TableId.of("demo", "numbers");

    static final Option<String> PROBE = Options.key("probe").stringType().noDefault();
    static final Option<Integer> ROWS = Options.key("rows").intType().defaultValue(10);
    static final Option<Integer> SPLITS = Options.key("splits").intType().defaultValue(2);
    /** The rows the numbers source says it will read: -1 does not know, -2 fails to tell. */
    static final Option<Integer> EXPECTED_ROWS =
            Options.key("expected-rows").intType().defaultValue(-1);

    static final Option<Integer> FAIL_AT = Options.key("fail-at").intType().defaultValue(-1);
    static final Option<String> FAIL_WITH =
            Options.key("fail-with").stringType().defaultValue("runtime");
    /** The reader waits for the probe's release once it has read this many splits; 0 never. */
    static final Option<Integer> PAUSE_AFTER_SPLITS =
            Options.key("pause-after-splits").intType().defaultValue(0);

    static final Option<String> BLOCK = Options.key("block").stringType().defaultValue("none");
    /** The reader never ends: once its splits are read it has nothing available, without blocking. */
    static final Option<Boolean> ENDLESS = Options.key("endless").booleanType().defaultValue(false);

    static final Option<Boolean> SCHEMA_CHANGE =
            Options.key("schema-change").booleanType().defaultValue(false);
    /** {@code start} blocks the enumerator in start() until it is interrupted. */
    static final Option<String> BLOCK_ENUMERATOR =
            Options.key("block-enumerator").stringType().defaultValue("");

    static final Option<Boolean> FAIL_ENUMERATOR =
            Options.key("fail-enumerator").booleanType().defaultValue(false);
    static final Option<Boolean> DROP_ODD =
            Options.key("drop-odd").booleanType().defaultValue(false);
    static final Option<Boolean> DUPLICATE =
            Options.key("duplicate").booleanType().defaultValue(false);
    /** An expression that replaces the name, evaluated with the expression language of the engine. */
    static final Option<String> EXPR = Options.key("expr").stringType().noDefault();

    /**
     * Starts a plugin thread through the reader context: {@code ok} sleeps until interrupted,
     * {@code leak} ignores interrupts until the probe is released, {@code fail} throws.
     */
    static final Option<String> THREAD = Options.key("thread").stringType().defaultValue("");

    /** The source cannot read the record with this id: it throws a bad row and goes on after it. */
    static final Option<Integer> BAD_RECORD_AT =
            Options.key("bad-record-at").intType().defaultValue(-1);

    /** Ids a transform or a sink refuses with a bad row, e.g. {@code "3;7"}. */
    static final Option<String> BAD_IDS = Options.key("bad-ids").stringType().defaultValue("");

    /** Ids the sink accepts in write and reports as bad rows when it flushes, e.g. {@code "4"}. */
    static final Option<String> REPORT_IDS =
            Options.key("report-ids").stringType().defaultValue("");

    static boolean listed(String ids, long id) {
        for (String part : ids.split(";")) {
            if (!part.isBlank() && Long.parseLong(part.trim()) == id) {
                return true;
            }
        }
        return false;
    }

    /** The source limits its own rate: it records the quotas it gets in the probe and reads freely. */
    static final Option<Boolean> OWN_LIMIT =
            Options.key("own-limit").booleanType().defaultValue(false);

    /** Pads the name of every row to this many characters. */
    static final Option<Integer> PAD = Options.key("pad").intType().defaultValue(0);
    /** Names of this many characters, read through {@code ReaderContext.largeObject}; 0 for plain names. */
    static final Option<Integer> LARGE = Options.key("large").intType().defaultValue(0);

    static final Option<Integer> SLOW_MS = Options.key("slow-ms").intType().defaultValue(0);
    /** The collect writer writes this many bytes into its work directory before its first row. */
    static final Option<Integer> DISK_BYTES =
            Options.key("disk-bytes").intType().defaultValue(0);
    /** Whether the collect sink prepares its target with save modes, recording what it applies. */
    static final Option<Boolean> PREPARE = Options.key("prepare").booleanType().defaultValue(false);

    static final Option<String> COMMIT = Options.key("commit").stringType().defaultValue("none");
    /** The collect sink fails only in this subtask; -1 in every one. */
    static final Option<Integer> FAIL_SUBTASK =
            Options.key("fail-subtask").intType().defaultValue(-1);
    /** The collect writer keeps the progress of the source's splits, in the probe. */
    static final Option<Boolean> PROGRESS =
            Options.key("progress").booleanType().defaultValue(false);

    /** The collect sink fails at most this often in all, across attempts. */
    static final Option<Integer> FAIL_TIMES =
            Options.key("fail-times").intType().defaultValue(Integer.MAX_VALUE);
    /** Declares the source unbounded, as a stream would be; it still ends after its rows. */
    static final Option<Boolean> UNBOUNDED =
            Options.key("unbounded").booleanType().defaultValue(false);

    private TestConnectors() {}

    public static StaticComponents components() {
        return StaticComponents.builder()
                .source(new NumbersFactory())
                .transform(new UpperFactory())
                .sink(new CollectFactory())
                .build();
    }

    /** Plans a job written in YAML with the test connectors. */
    public static JobPlan plan(String yaml) {
        VariableContext context = VariableContext.builder()
                .scheduledTime(Instant.parse("2026-11-07T00:30:00Z"))
                .defaultTimeZone(ZoneId.of("UTC"))
                .environment(Map.of())
                .build();
        return new Planner(components()).plan(JobParser.parse(yaml, context));
    }

    /**
     * A job {@code numbers → [upper] → collect}.
     *
     * @param probe the probe name
     * @param source extra options of the source, e.g. {@code "rows: 5, fail-at: 3"}
     * @param transform options of the transform, or {@code null} for no transform
     * @param sink extra options of the sink
     * @param parallelism the job parallelism
     */
    public static JobPlan job(String probe, String source, @Nullable String transform, String sink, int parallelism) {
        return job(probe, source, transform, sink, parallelism, "");
    }

    /** The same job with more {@code env} settings, e.g. {@code "dirty: { policy: skip }"}. */
    public static JobPlan job(
            String probe, String source, @Nullable String transform, String sink, int parallelism, String env) {
        StringBuilder yaml =
                new StringBuilder("version: 1\nname: test-job\nenv:\n  parallelism: " + parallelism + "\n");
        if (!env.isEmpty()) {
            yaml.append("  ").append(env).append('\n');
        }
        yaml.append("source:\n  - { id: src, type: numbers, probe: ")
                .append(probe)
                .append(source.isEmpty() ? "" : ", " + source)
                .append(" }\n");
        if (transform != null) {
            yaml.append("transform:\n  - { id: up, type: upper, probe: ")
                    .append(probe)
                    .append(transform.isEmpty() ? "" : ", " + transform)
                    .append(" }\n");
        }
        yaml.append("sink:\n  - { id: out, type: collect, probe: ")
                .append(probe)
                .append(sink.isEmpty() ? "" : ", " + sink)
                .append(" }\n");
        return plan(yaml.toString());
    }

    static Exception failure(ReadonlyConfig config, String what) {
        return switch (config.get(FAIL_WITH)) {
            case "coded" -> PipeForgeException.of(ErrorCode.EXPRESSION_ERROR)
                    .param("expression", what)
                    .param("reason", "boom")
                    .build();
            case "io" -> new IOException(what + " broke");
                // classified by the collect sink as transient
            case "deadlock" -> new IOException(what + " deadlocked");
                // classified by the numbers factory as an authentication failure
            case "denied" -> new SecurityException(what + " denied");
            default -> new IllegalStateException(what + " broke");
        };
    }

    static CatalogTable table() {
        return CatalogTable.of(NUMBERS, List.of(Column.of("id", INT64().notNull()), Column.of("name", STRING())))
                .withPrimaryKey("id");
    }

    /** Blocks the calling thread the way {@code mode} says; returns when cancelled or released. */
    static void block(String mode, Probe probe, java.util.concurrent.CountDownLatch cancelled) throws Exception {
        probe.blocking.countDown();
        switch (mode) {
            case "cancel" -> cancelled.await();
            case "interrupt" -> {
                // ignores cancel(); only an interrupt ends the wait
                probe.release.await();
            }
            case "forever" -> {
                while (probe.release.getCount() > 0) {
                    try {
                        probe.release.await();
                    } catch (InterruptedException e) {
                        // ignored on purpose: the task must be given up
                    }
                }
            }
            default -> {
                // not blocking
            }
        }
    }

    // ------------------------------------------------------------------ source

    /** A split of the {@code numbers} source, serialized as the job master sends it. */
    public static org.devlive.pipeforge.engine.rpc.SerializedValue split(String id, long from, long to) {
        try {
            return org.devlive.pipeforge.engine.rpc.SerializedValue.of(
                    new SplitSerializer(), new NumberSplit(id, from, to));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** A range of ids {@code [from, to)}. */
    record NumberSplit(String splitId, long from, long to) implements SourceSplit {}

    static final class SplitSerializer implements VersionedSerializer<NumberSplit> {
        @Override
        public int version() {
            return 1;
        }

        @Override
        public byte[] serialize(NumberSplit value) {
            return (value.splitId() + ":" + value.from() + ":" + value.to()).getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public NumberSplit deserialize(int version, byte[] bytes) throws IOException {
            String[] parts = new String(bytes, StandardCharsets.UTF_8).split(":");
            if (version != 1 || parts.length != 3) {
                throw new IOException("bad split");
            }
            return new NumberSplit(parts[0], Long.parseLong(parts[1]), Long.parseLong(parts[2]));
        }
    }

    static final class NumbersFactory implements SourceFactory, org.devlive.pipeforge.api.capability.ErrorClassifier {
        @Override
        public PipeForgeException classify(Throwable error) {
            return error instanceof SecurityException
                    ? PipeForgeException.of(ErrorCode.AUTH_FAILED)
                            .param("target", "numbers")
                            .param("user", "test")
                            .param("reason", error.getMessage())
                            .build()
                    : null;
        }

        @Override
        public String identifier() {
            return "numbers";
        }

        @Override
        public OptionRule optionRule() {
            return OptionRule.builder()
                    .required(PROBE)
                    .optional(
                            ROWS,
                            EXPECTED_ROWS,
                            SPLITS,
                            LARGE,
                            FAIL_AT,
                            FAIL_WITH,
                            BLOCK,
                            PAUSE_AFTER_SPLITS,
                            SCHEMA_CHANGE,
                            FAIL_ENUMERATOR,
                            BLOCK_ENUMERATOR,
                            UNBOUNDED,
                            PAD,
                            THREAD,
                            BAD_RECORD_AT,
                            OWN_LIMIT,
                            ENDLESS)
                    .build();
        }

        @Override
        public Source<?, ?> createSource(FactoryContext context) {
            return context.options().get(OWN_LIMIT)
                    ? new SelfLimitingNumbers(context.options())
                    : new NumbersSource(context.options());
        }
    }

    /** A source that takes its quota itself, as a connector with a rate limit of its own does. */
    static final class SelfLimitingNumbers extends NumbersSource
            implements org.devlive.pipeforge.api.capability.SupportsRateLimit {
        private static final long serialVersionUID = 1L;
        private final transient Probe probe;

        SelfLimitingNumbers(ReadonlyConfig config) {
            super(config);
            this.probe = Probe.get(config.get(PROBE));
        }

        @Override
        public void applyRateLimit(double rowsPerSecond) {
            probe.events.add("own limit " + Math.round(rowsPerSecond));
        }
    }

    static class NumbersSource
            implements Source<NumberSplit, String>,
                    org.devlive.pipeforge.api.capability.SupportsResume<NumberSplit>,
                    org.devlive.pipeforge.api.capability.SupportsRowCount {

        @Override
        public long estimatedRowCount() {
            int expected = config.get(EXPECTED_ROWS);
            if (expected == -2) {
                throw new IllegalStateException("no statistics");
            }
            return expected;
        }

        /** A split continues after the id a sink recorded. */
        @Override
        public NumberSplit resume(NumberSplit split, String position) {
            long next = Long.parseLong(position) + 1;
            return next <= split.from() ? split : new NumberSplit(split.splitId(), next, Math.max(next, split.to()));
        }

        private static final long serialVersionUID = 1L;
        private final transient ReadonlyConfig config;

        NumbersSource(ReadonlyConfig config) {
            this.config = config;
        }

        @Override
        public Boundedness boundedness() {
            return config.get(UNBOUNDED) ? Boundedness.UNBOUNDED : Boundedness.BOUNDED;
        }

        @Override
        public List<CatalogTable> producedTables(SourceContext context) {
            return List.of(table());
        }

        @Override
        public SplitEnumerator<NumberSplit, String> createEnumerator(EnumeratorContext<NumberSplit> context) {
            return new NumbersEnumerator(config, context);
        }

        @Override
        public SplitEnumerator<NumberSplit, String> restoreEnumerator(
                EnumeratorContext<NumberSplit> context, String state) {
            NumbersEnumerator restored = new NumbersEnumerator(config, context);
            restored.restored = state;
            return restored;
        }

        @Override
        public SourceReader<NumberSplit> createReader(ReaderContext context) {
            return new NumbersReader(config, context);
        }

        @Override
        public VersionedSerializer<NumberSplit> splitSerializer() {
            return new SplitSerializer();
        }

        @Override
        public VersionedSerializer<String> enumeratorStateSerializer() {
            return StringSerializer.INSTANCE;
        }
    }

    static final class NumbersEnumerator implements SplitEnumerator<NumberSplit, String> {
        private final ReadonlyConfig config;
        private final EnumeratorContext<NumberSplit> context;
        private final Deque<NumberSplit> pending = new ArrayDeque<>();
        private final Probe probe;
        private int made = -1;
        /** The splits it had not handed out, as {@link #snapshotState} wrote them; {@code null} when new. */
        @Nullable
        String restored;

        NumbersEnumerator(ReadonlyConfig config, EnumeratorContext<NumberSplit> context) {
            this.config = config;
            this.context = context;
            this.probe = Probe.get(config.get(PROBE));
        }

        @Override
        public void start() {
            probe.enumeratorThreads.add(Thread.currentThread().getName());
            if (config.get(FAIL_ENUMERATOR)) {
                throw new IllegalStateException("cannot list the splits");
            }
            if ("start".equals(config.get(BLOCK_ENUMERATOR))) {
                try {
                    Thread.sleep(Long.MAX_VALUE);
                } catch (InterruptedException e) {
                    probe.events.add("enumerator interrupted");
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            String state = restored;
            if (state != null) {
                for (String split : state.split(";", -1)) {
                    if (!split.isEmpty()) {
                        String[] parts = split.split(",", -1);
                        pending.add(new NumberSplit(parts[0], Long.parseLong(parts[1]), Long.parseLong(parts[2])));
                    }
                }
                probe.events.add("enumerator restored with " + pending.size() + " split(s)");
                return;
            }
            int rows = config.get(ROWS);
            int splits = config.get(SPLITS);
            long size = (rows + splits - 1L) / Math.max(1, splits);
            for (int i = 0; i < splits; i++) {
                long from = i * size;
                long to = Math.min(rows, from + size);
                if (from < to) {
                    pending.add(new NumberSplit("split-" + i, from, to));
                }
            }
            made = pending.size();
        }

        @Override
        public java.util.OptionalInt totalSplits() {
            return made < 0 ? java.util.OptionalInt.empty() : java.util.OptionalInt.of(made);
        }

        @Override
        public void handleSplitRequest(int readerId) {
            probe.enumeratorThreads.add(Thread.currentThread().getName());
            NumberSplit next = pending.poll();
            if (next == null) {
                context.signalNoMoreSplits(readerId);
            } else {
                probe.splitsPerReader.add(readerId);
                context.assignSplit(next, readerId);
            }
        }

        @Override
        public void addSplitsBack(List<NumberSplit> splits, int readerId) {
            pending.addAll(splits);
        }

        @Override
        public void addReader(int readerId) {
            probe.events.add("reader " + readerId + " registered "
                    + context.registeredReaders().contains(readerId));
        }

        @Override
        public String snapshotState(long checkpointId) {
            StringBuilder state = new StringBuilder();
            for (NumberSplit split : pending) {
                state.append(split.splitId())
                        .append(',')
                        .append(split.from())
                        .append(',')
                        .append(split.to())
                        .append(';');
            }
            return state.toString();
        }

        @Override
        public void close() {
            probe.events.add("enumerator closed");
        }
    }

    static final class NumbersReader implements SourceReader<NumberSplit> {
        private final ReadonlyConfig config;
        private final ReaderContext context;
        private final Probe probe;
        private final Deque<NumberSplit> splits = new ArrayDeque<>();
        private final java.util.concurrent.CountDownLatch cancelled = new java.util.concurrent.CountDownLatch(1);
        private @Nullable NumberSplit current;
        private long next;
        private boolean noMore;
        private boolean schemaChangeSent;
        private int emitted;
        private int finishedSplits;

        NumbersReader(ReadonlyConfig config, ReaderContext context) {
            this.config = config;
            this.context = context;
            this.probe = Probe.get(config.get(PROBE));
        }

        @Override
        public void start() {
            String mode = config.get(THREAD);
            if (!mode.isEmpty()) {
                Thread thread = context.threadFactory().newThread(() -> {
                    Thread self = Thread.currentThread();
                    probe.events.add("thread " + self.getName() + " loader "
                            + (self.getContextClassLoader() == context.classLoader()));
                    switch (mode) {
                        case "fail" -> throw new IllegalStateException("boom in a reader thread");
                        case "leak" -> {
                            while (probe.release.getCount() > 0) {
                                try {
                                    probe.release.await();
                                } catch (InterruptedException e) {
                                    // ignored on purpose: the thread must be reported
                                }
                            }
                        }
                        default -> {
                            try {
                                Thread.sleep(Long.MAX_VALUE);
                            } catch (InterruptedException e) {
                                probe.events.add("thread interrupted");
                            }
                        }
                    }
                });
                thread.start();
            }
            context.sendSplitRequest();
        }

        @Override
        public void addSplits(List<NumberSplit> added) {
            splits.addAll(added);
        }

        @Override
        public void notifyNoMoreSplits() {
            noMore = true;
        }

        @Override
        public PollStatus pollNext(ReaderOutput output) throws Exception {
            probe.readerThreads.add(Thread.currentThread().getName());
            if (!"none".equals(config.get(BLOCK))) {
                block(config.get(BLOCK), probe, cancelled);
            }
            if (current == null) {
                current = splits.poll();
                if (current == null) {
                    return noMore && !config.get(ENDLESS) ? PollStatus.END_OF_INPUT : PollStatus.NOTHING_AVAILABLE;
                }
                next = current.from();
            }
            if (config.get(SCHEMA_CHANGE) && !schemaChangeSent) {
                schemaChangeSent = true;
                output.collect((SchemaChangeEvent) new AddColumn(NUMBERS, Column.of("extra", STRING()), null));
            }
            if (emitted == config.get(FAIL_AT)) {
                throw failure(config, "reading row " + emitted);
            }
            if (next == config.get(BAD_RECORD_AT)) {
                // the record is skipped by moving past it before refusing it
                long bad = next++;
                if (next >= current.to()) {
                    finishSplit(output);
                }
                throw new org.devlive.pipeforge.api.row.BadRowException("record " + bad + " is not readable");
            }
            String name = "name-" + next;
            int pad = config.get(PAD);
            int large = config.get(LARGE);
            if (large > 0) {
                String text = name + "x".repeat(Math.max(0, large - name.length()));
                try (java.io.Reader in = new java.io.StringReader(text)) {
                    output.collect(GenericRow.of(NUMBERS, next, context.largeObject(in)));
                }
            } else {
                output.collect(GenericRow.of(
                        NUMBERS, next, pad > name.length() ? name + "x".repeat(pad - name.length()) : name));
            }
            emitted++;
            next++;
            if (next >= current.to()) {
                finishSplit(output);
            }
            return PollStatus.MORE_AVAILABLE;
        }

        /** The current split was read: tells the engine, pauses if asked, then asks for the next. */
        private void finishSplit(ReaderOutput output) throws InterruptedException {
            NumberSplit done = java.util.Objects.requireNonNull(current);
            current = null;
            // every row of the split was emitted: up to its last id
            output.progress(done.splitId(), String.valueOf(done.to() - 1));
            context.splitFinished(done.splitId());
            // a metric of the plugin's own, summed over the readers
            context.metricGroup().counter("splitsRead").inc();
            finishedSplits++;
            if (finishedSplits == config.get(PAUSE_AFTER_SPLITS)) {
                probe.blocking.countDown();
                probe.release.await();
            }
            context.sendSplitRequest();
        }

        @Override
        public List<NumberSplit> snapshotState(long checkpointId) {
            // the split being read continues at the next row not emitted yet
            List<NumberSplit> state = new ArrayList<>();
            if (current != null) {
                state.add(new NumberSplit(current.splitId(), next, current.to()));
            }
            state.addAll(splits);
            probe.events.add("snapshot " + checkpointId + " after " + emitted + " rows");
            return state;
        }

        @Override
        public void cancel() {
            if ("cancel".equals(config.get(BLOCK))) {
                cancelled.countDown();
            }
        }

        @Override
        public void close() {
            probe.events.add("reader " + context.subtaskIndex() + " closed");
        }
    }

    // ------------------------------------------------------------------ transform

    static final class UpperFactory implements TransformFactory {
        @Override
        public String identifier() {
            return "upper";
        }

        @Override
        public OptionRule optionRule() {
            return OptionRule.builder()
                    .required(PROBE)
                    .optional(FAIL_AT, FAIL_WITH, DROP_ODD, DUPLICATE, EXPR, BAD_IDS)
                    .build();
        }

        @Override
        public Transform createTransform(FactoryContext context) {
            ReadonlyConfig config = context.options();
            if (config.contains(EXPR)) {
                // type-checked while planning and again when the task creates the transform
                context.expressions().analyze(List.of(config.get(EXPR)), table().columns());
            }
            return new UpperTransform(config);
        }
    }

    static final class UpperTransform implements Transform {
        private static final long serialVersionUID = 1L;
        private final transient ReadonlyConfig config;
        private transient int seen;
        private transient @Nullable RowEvaluator expression;

        UpperTransform(ReadonlyConfig config) {
            this.config = config;
        }

        @Override
        public List<CatalogTable> transformSchema(List<CatalogTable> inputs) {
            return inputs;
        }

        @Override
        public void open(TransformContext context) {
            if (config.contains(EXPR)) {
                expression = context.expressions()
                        .compile(
                                List.of(config.get(EXPR)),
                                context.inputTables().get(0).columns(),
                                OnError.FAIL);
            }
            Probe.get(config.get(PROBE))
                    .events
                    .add("transform opened " + context.subtaskIndex() + "/" + context.parallelism() + " "
                            + context.inputTables().size());
        }

        @Override
        public void process(Row row, Collector<Row> out) throws Exception {
            if (seen++ == config.get(FAIL_AT)) {
                throw failure(config, "transforming row " + (seen - 1));
            }
            long id = (Long) row.get(0);
            if (listed(config.get(BAD_IDS), id)) {
                throw new org.devlive.pipeforge.api.row.BadRowException("id " + id + " cannot be transformed");
            }
            if (config.get(DROP_ODD) && id % 2 == 1) {
                return;
            }
            RowEvaluator evaluator = expression;
            Object name;
            if (evaluator == null) {
                name = String.valueOf(row.get(1)).toUpperCase(Locale.ROOT);
            } else {
                Object[] value = new Object[1];
                evaluator.evaluate(row, value);
                name = String.valueOf(value[0]);
            }
            Row upper = GenericRow.of(row.table(), id, name);
            out.collect(upper);
            if (config.get(DUPLICATE)) {
                out.collect(upper);
            }
        }

        @Override
        public SchemaChangeEvent transformSchemaChange(SchemaChangeEvent event) {
            Probe.get(config.get(PROBE))
                    .events
                    .add("transform saw " + event.getClass().getSimpleName());
            return event;
        }
    }

    // ------------------------------------------------------------------ sink

    static final class CollectFactory implements SinkFactory {
        @Override
        public String identifier() {
            return "collect";
        }

        @Override
        public OptionRule optionRule() {
            return OptionRule.builder()
                    .required(PROBE)
                    .optional(FAIL_AT, FAIL_WITH, SLOW_MS, BLOCK, COMMIT, BAD_IDS, REPORT_IDS, FAIL_SUBTASK, FAIL_TIMES)
                    .optional(PROGRESS, DISK_BYTES, PREPARE)
                    .optional(org.devlive.pipeforge.api.capability.SaveModeOptions.ALL.toArray(Option<?>[]::new))
                    .build();
        }

        @Override
        public Sink<?, ?> createSink(FactoryContext context) {
            return context.options().get(PREPARE)
                    ? new PreparingCollectSink(context.options())
                    : new CollectSink(context.options());
        }
    }

    /**
     * The collect sink with save modes: its target {@code demo.copy} never exists while planning,
     * and every statement it applies is an event of the probe, {@code save mode: <action>}.
     */
    static final class PreparingCollectSink extends CollectSink
            implements org.devlive.pipeforge.api.capability.SupportsSaveMode {
        private static final long serialVersionUID = 1L;

        private final transient ReadonlyConfig options;

        PreparingCollectSink(ReadonlyConfig config) {
            super(config);
            this.options = config;
        }

        @Override
        public List<Plan> planSaveMode(
                SchemaSaveMode schemaSaveMode,
                DataSaveMode dataSaveMode,
                List<CatalogTable> inputs,
                SinkContext context) {
            List<Statement> statements = new ArrayList<>();
            statements.add(new Statement(Action.CREATE, "CREATE TABLE demo.copy"));
            if (dataSaveMode == DataSaveMode.TRUNCATE) {
                statements.add(new Statement(Action.TRUNCATE, "TRUNCATE TABLE demo.copy"));
            }
            return List.of(new Plan(TableId.of("demo", "copy"), false, statements, List.of()));
        }

        @Override
        public void applySaveMode(List<Plan> plans, SinkContext context) {
            Probe probe = Probe.get(options.get(PROBE));
            for (Plan plan : plans) {
                for (Statement statement : plan.statements()) {
                    probe.events.add("save mode: " + statement.action().name().toLowerCase(java.util.Locale.ROOT));
                }
            }
        }
    }

    static class CollectSink
            implements Sink<String, String>,
                    org.devlive.pipeforge.api.capability.ErrorClassifier,
                    org.devlive.pipeforge.api.capability.SupportsRollback {
        private static final long serialVersionUID = 1L;

        @Override
        public java.util.Set<Mode> supportedRollbackModes() {
            return java.util.Set.of(Mode.STAGING_SWAP, Mode.DELETE_BY_RUN);
        }

        @Override
        public void prepare(Mode mode, String runId) {
            Probe.get(config.get(PROBE)).rollbackCalls.add("prepare " + runId);
        }

        @Override
        public void finalizeSuccess(Mode mode, String runId) {
            Probe.get(config.get(PROBE)).rollbackCalls.add("finalize " + runId);
        }

        @Override
        public void rollback(Mode mode, String runId) {
            Probe probe = Probe.get(config.get(PROBE));
            if (probe.rollbackFailures.getAndDecrement() > 0) {
                probe.rollbackCalls.add("rollback failed " + runId);
                throw new IllegalStateException("the target is not reachable");
            }
            probe.rollbackCalls.add("rollback " + runId);
        }

        @Override
        public PipeForgeException classify(Throwable error) {
            if (error instanceof IOException
                    && String.valueOf(error.getMessage()).endsWith("deadlocked")) {
                return PipeForgeException.of(ErrorCode.SINK_FAILED)
                        .param("node", "collect")
                        .param("reason", error.getMessage())
                        .kind(org.devlive.pipeforge.common.error.ErrorKind.TRANSIENT)
                        .build();
            }
            if (error instanceof SecurityException) {
                throw new IllegalStateException("the classifier broke");
            }
            return null;
        }

        private final transient ReadonlyConfig config;

        CollectSink(ReadonlyConfig config) {
            this.config = config;
        }

        @Override
        public void validate(List<CatalogTable> inputs, SinkContext context) {}

        @Override
        public SinkWriter<String, String> createWriter(WriterContext context, List<String> restored) {
            if (!restored.isEmpty()) {
                Probe.get(config.get(PROBE)).restoredStates.put(context.subtaskIndex(), List.copyOf(restored));
            }
            if (context.rollbackMode() != null) {
                Probe.get(config.get(PROBE)).writerRollbackModes.add(context.rollbackMode() + " " + context.runId());
            }
            return new CollectWriter(config, context);
        }

        @Override
        public Optional<SinkCommitter<String>> createCommitter() {
            Probe probe = Probe.get(config.get(PROBE));
            return switch (config.get(COMMIT)) {
                    // a transaction per checkpoint: its rows become visible when it is committed
                case "transactional" -> Optional.of(new SinkCommitter<>() {
                    @Override
                    public List<String> commit(List<String> committables) {
                        probe.commitAttempts++;
                        for (String transaction : committables) {
                            List<Row> rows = probe.staged.remove(transaction);
                            if (rows != null) {
                                probe.rows.addAll(rows);
                                probe.committed.add(transaction);
                                probe.events.add("committed " + transaction);
                            }
                        }
                        return List.of();
                    }

                    @Override
                    public void abort(List<String> committables) {
                        committables.forEach(probe.staged::remove);
                    }
                });
                case "two-phase", "global" -> Optional.of(new SinkCommitter<>() {
                    @Override
                    public List<String> commit(List<String> committables) {
                        probe.commitAttempts++;
                        // committing again what was committed is a success, as a target would see it
                        committables.stream()
                                .filter(c -> !probe.committed.contains(c))
                                .forEach(probe.committed::add);
                        return List.of();
                    }

                    @Override
                    public void abort(List<String> committables) {}
                });
                case "retry-forever" -> Optional.of(new SinkCommitter<>() {
                    @Override
                    public List<String> commit(List<String> committables) {
                        probe.commitAttempts++;
                        return committables;
                    }

                    @Override
                    public void abort(List<String> committables) {}
                });
                case "fail" -> Optional.of(new SinkCommitter<>() {
                    @Override
                    public List<String> commit(List<String> committables) throws IOException {
                        throw new IOException("target unavailable");
                    }

                    @Override
                    public void abort(List<String> committables) {}
                });
                default -> Optional.empty();
            };
        }

        @Override
        public Optional<GlobalCommitter<String, ?>> createGlobalCommitter() {
            if (!"global".equals(config.get(COMMIT))) {
                return Optional.empty();
            }
            Probe probe = Probe.get(config.get(PROBE));
            return Optional.of(new GlobalCommitter<String, String>() {
                @Override
                public String combine(List<String> committables) {
                    return String.join("+", committables.stream().sorted().toList());
                }

                @Override
                public void commit(List<String> globals) {
                    probe.globallyCommitted.addAll(globals);
                }
            });
        }

        @Override
        public VersionedSerializer<String> committableSerializer() {
            return StringSerializer.INSTANCE;
        }

        @Override
        public VersionedSerializer<String> writerStateSerializer() {
            return StringSerializer.INSTANCE;
        }
    }

    static final class CollectWriter
            implements SinkWriter<String, String>, org.devlive.pipeforge.api.capability.SupportsProgress {

        @Override
        public boolean startProgress(String runId, String nodeId) {
            probe.events.add("progress of " + runId + "/" + nodeId);
            return config.get(PROGRESS);
        }

        @Override
        public void progress(String splitId, String position) {
            probe.events.add("progress " + splitId + " " + position + " after " + written + " rows");
            probe.recorded.put(splitId, position);
        }

        @Override
        public java.util.Map<String, String> recordedProgress(java.util.Collection<String> splitIds) {
            java.util.Map<String, String> found = new java.util.HashMap<>(probe.recorded);
            found.keySet().retainAll(splitIds);
            return found;
        }

        @Override
        public void forgetProgress() {
            probe.events.add("forgot the progress");
        }

        private final ReadonlyConfig config;
        private final WriterContext context;
        private final Probe probe;
        private final List<Row> buffered = new ArrayList<>();
        /** Flushed rows of the open transaction, in transactional mode. */
        private final List<Row> transaction = new ArrayList<>();

        private final java.util.concurrent.CountDownLatch cancelled = new java.util.concurrent.CountDownLatch(1);
        private int written;

        CollectWriter(ReadonlyConfig config, WriterContext context) {
            this.config = config;
            this.context = context;
            this.probe = Probe.get(config.get(PROBE));
        }

        @Override
        public void write(Row row) throws Exception {
            probe.writerThreads.add(Thread.currentThread().getName());
            if (written == 0) {
                org.slf4j.LoggerFactory.getLogger(CollectWriter.class).info("collect writes its first row");
            }
            if (written == config.get(FAIL_AT)
                    && (config.get(FAIL_SUBTASK) < 0 || config.get(FAIL_SUBTASK) == context.subtaskIndex())
                    && probe.sinkFailures.getAndIncrement() < config.get(FAIL_TIMES)) {
                throw failure(config, "writing row " + written);
            }
            if (written == 0 && config.get(DISK_BYTES) > 0) {
                java.nio.file.Path file = context.workDirectory().resolve("spill.bin");
                java.nio.file.Files.write(file, new byte[config.get(DISK_BYTES)]);
                probe.workFiles.add(file);
            }
            if (!"none".equals(config.get(BLOCK))) {
                block(config.get(BLOCK), probe, cancelled);
            }
            int slow = config.get(SLOW_MS);
            if (slow > 0) {
                Thread.sleep(slow);
            }
            if (listed(config.get(BAD_IDS), (Long) row.get(0))) {
                throw new org.devlive.pipeforge.api.row.BadRowException("id " + row.get(0) + " violates a constraint");
            }
            buffered.add(row);
            written++;
        }

        @Override
        public void applySchemaChange(SchemaChangeEvent event) {
            probe.schemaChanges.add(event);
        }

        @Override
        public void flush() {
            // rows the target refuses only when the batch arrives
            buffered.removeIf(row -> {
                if (listed(config.get(REPORT_IDS), (Long) row.get(0))) {
                    context.reportBadRow(row, "id " + row.get(0) + " was refused by the target");
                    return true;
                }
                return false;
            });
            if ("transactional".equals(config.get(COMMIT))) {
                transaction.addAll(buffered);
                buffered.clear();
                return;
            }
            probe.rows.addAll(buffered);
            probe.rowsBySubtask
                    .computeIfAbsent(context.subtaskIndex(), s -> Collections.synchronizedList(new ArrayList<>()))
                    .addAll(buffered);
            buffered.clear();
        }

        @Override
        public List<String> snapshotState(long checkpointId) {
            return "transactional".equals(config.get(COMMIT))
                    ? List.of(context.subtaskIndex() + "@" + checkpointId)
                    : List.of();
        }

        @Override
        public Optional<String> prepareCommit(long checkpointId) {
            flush();
            if ("none".equals(config.get(COMMIT))) {
                return Optional.empty();
            }
            if ("transactional".equals(config.get(COMMIT))) {
                String id = context.transactionId(checkpointId);
                probe.events.add("prepared " + id);
                probe.staged.put(id, new ArrayList<>(transaction));
                transaction.clear();
                return Optional.of(id);
            }
            return Optional.of(context.subtaskIndex() + ":" + written + "@" + checkpointId);
        }
    }
}
