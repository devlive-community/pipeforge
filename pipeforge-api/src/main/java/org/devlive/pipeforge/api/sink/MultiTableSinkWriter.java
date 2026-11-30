/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.sink;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.row.BadRowException;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.SchemaChangeEvent;
import org.jspecify.annotations.Nullable;

/**
 * The writer of a sink that writes many tables (multi-table routing design, section 5): it hands
 * every row to the {@link TableWriter} of its table, which it opens on the first row of the table.
 *
 * <ul>
 *   <li><b>A pool of writers.</b> At most {@code max-open-tables} stay open; opening one more first
 *       flushes, prepares and closes the one used longest ago, and a writer idle for {@code
 *       table-writer-idle} is closed the same way. A table closed this way is opened again on its
 *       next row, with the state it was closed with.
 *   <li><b>Checkpoints.</b> {@link #prepareCommit} prepares every open writer and returns, with
 *       what writers closed since the last checkpoint prepared, the committables of each table;
 *       {@link #snapshotState} keeps the state of every table: of the open writers, of those closed
 *       since, and the restored states of tables not opened again.
 *   <li><b>A table that fails.</b> Under {@code table.failure-policy: skip} an error of one table's
 *       writer that the sink says is about the table closes that writer and drops the later rows of
 *       the table; the other tables go on. What the table's writer prepared before is still
 *       committed. Bad rows always go to the job's dirty data policy.
 * </ul>
 *
 * <p>Not thread-safe, as a {@link SinkWriter}: the engine calls it from one thread.
 */
@Evolving
public class MultiTableSinkWriter<CommT, StateT> implements SinkWriter<TableCommittables<CommT>, TableState<StateT>> {

    private final TableWriterFactory<CommT, StateT> factory;
    private final MultiTableOptions.Settings settings;
    private final Predicate<Exception> aboutTheTable;
    private final BiConsumer<TableId, Exception> onSkip;
    private final LongSupplier clock;

    /** The open writers, the one used longest ago first. */
    private final LinkedHashMap<TableId, Open<CommT, StateT>> open = new LinkedHashMap<>(16, 0.75f, true);
    /** The states of tables whose writers are not open: restored, or kept when they were closed. */
    private final Map<TableId, List<StateT>> parked = new LinkedHashMap<>();
    /** What writers closed since the last checkpoint prepared. */
    private final Map<TableId, List<CommT>> pending = new LinkedHashMap<>();

    private final Set<TableId> skipped = new LinkedHashSet<>();
    private final Map<TableId, Long> dropped = new LinkedHashMap<>();
    private long lastCheckpointId;

    private static final class Open<CommT, StateT> {
        final TableWriter<CommT, StateT> writer;
        long usedAt;

        Open(TableWriter<CommT, StateT> writer, long usedAt) {
            this.writer = writer;
            this.usedAt = usedAt;
        }
    }

    /**
     * @param restored the states of the restored checkpoint, of every table
     * @param aboutTheTable which errors of a table's writer are about the table, so that {@code
     *     skip} leaves the table out; others, such as a lost connection, fail the writer
     * @param onSkip told of every table left out, e.g. to log it
     * @param clock the time in milliseconds, for idle writers
     */
    public MultiTableSinkWriter(
            TableWriterFactory<CommT, StateT> factory,
            MultiTableOptions.Settings settings,
            List<TableState<StateT>> restored,
            Predicate<Exception> aboutTheTable,
            BiConsumer<TableId, Exception> onSkip,
            LongSupplier clock) {
        this.factory = factory;
        this.settings = settings;
        this.aboutTheTable = aboutTheTable;
        this.onSkip = onSkip;
        this.clock = clock;
        for (TableState<StateT> state : restored) {
            parked.computeIfAbsent(state.table(), t -> new ArrayList<>()).add(state.state());
        }
    }

    /** A writer that skips on every error but bad rows, reports nothing and uses the system clock. */
    public MultiTableSinkWriter(
            TableWriterFactory<CommT, StateT> factory,
            MultiTableOptions.Settings settings,
            List<TableState<StateT>> restored) {
        this(factory, settings, restored, e -> true, (t, e) -> {}, System::currentTimeMillis);
    }

    @Override
    public void write(Row row) throws Exception {
        TableId table = row.table();
        if (skipped.contains(table)) {
            dropped.merge(table, 1L, Long::sum);
            return;
        }
        long now = clock.getAsLong();
        Open<CommT, StateT> writer = writerOf(table, now);
        if (writer == null) {
            dropped.merge(table, 1L, Long::sum);
            return;
        }
        writer.usedAt = now;
        try {
            writer.writer.write(row);
        } catch (Exception e) {
            fail(table, e);
            dropped.merge(table, 1L, Long::sum);
        }
        closeIdle(now);
    }

    @Override
    public void applySchemaChange(SchemaChangeEvent event) throws Exception {
        TableId table = event.table();
        if (skipped.contains(table)) {
            return;
        }
        Open<CommT, StateT> writer = writerOf(table, clock.getAsLong());
        if (writer != null) {
            try {
                writer.writer.applySchemaChange(event);
            } catch (Exception e) {
                fail(table, e);
            }
        }
    }

    @Override
    public void flush() throws Exception {
        for (Map.Entry<TableId, Open<CommT, StateT>> entry : List.copyOf(open.entrySet())) {
            try {
                entry.getValue().writer.flush();
            } catch (Exception e) {
                fail(entry.getKey(), e);
            }
        }
        closeIdle(clock.getAsLong());
    }

    /** Prepares every open writer; with what closed writers prepared, the committables of each table. */
    @Override
    public Optional<TableCommittables<CommT>> prepareCommit(long checkpointId) throws Exception {
        lastCheckpointId = checkpointId;
        Map<TableId, List<CommT>> byTable = new LinkedHashMap<>(pending);
        pending.clear();
        for (Map.Entry<TableId, Open<CommT, StateT>> entry : List.copyOf(open.entrySet())) {
            try {
                entry.getValue().writer.prepareCommit(checkpointId).ifPresent(c -> byTable.computeIfAbsent(
                                entry.getKey(), t -> new ArrayList<>())
                        .add(c));
            } catch (Exception e) {
                fail(entry.getKey(), e);
            }
        }
        return byTable.isEmpty() ? Optional.empty() : Optional.of(new TableCommittables<>(byTable));
    }

    /** The states of every table: of the open writers, and those kept for the others. */
    @Override
    public List<TableState<StateT>> snapshotState(long checkpointId) throws Exception {
        List<TableState<StateT>> states = new ArrayList<>();
        for (Map.Entry<TableId, Open<CommT, StateT>> entry : List.copyOf(open.entrySet())) {
            try {
                for (StateT state : entry.getValue().writer.snapshotState(checkpointId)) {
                    states.add(new TableState<>(entry.getKey(), state));
                }
            } catch (Exception e) {
                fail(entry.getKey(), e);
            }
        }
        parked.forEach((table, kept) -> kept.forEach(state -> states.add(new TableState<>(table, state))));
        return states;
    }

    /** A failed batch leaves no rows behind only if it does so for every table that is open. */
    @Override
    public boolean failedWritesLeaveNoRows() {
        return !open.isEmpty() && open.values().stream().allMatch(o -> o.writer.failedWritesLeaveNoRows());
    }

    @Override
    public void close() throws Exception {
        Exception first = null;
        for (Open<CommT, StateT> writer : open.values()) {
            try {
                writer.writer.close();
            } catch (Exception e) {
                if (first == null) {
                    first = e;
                } else {
                    first.addSuppressed(e);
                }
            }
        }
        open.clear();
        if (first != null) {
            throw first;
        }
    }

    /** The tables open now, the one used longest ago first. */
    public List<TableId> openTables() {
        return List.copyOf(open.keySet());
    }

    /** The tables left out under {@code table.failure-policy: skip}, in the order they failed. */
    public Set<TableId> skippedTables() {
        return Collections.unmodifiableSet(skipped);
    }

    /** The rows of a skipped table that were not written after it failed. */
    public long droppedRows(TableId table) {
        return dropped.getOrDefault(table, 0L);
    }

    /** The open writer of {@code table}; it opens it, closing the one used longest ago when the pool is full. */
    private @Nullable Open<CommT, StateT> writerOf(TableId table, long now) throws Exception {
        Open<CommT, StateT> writer = open.get(table);
        if (writer != null) {
            return writer;
        }
        while (open.size() >= settings.maxOpenTables()) {
            Map.Entry<TableId, Open<CommT, StateT>> eldest =
                    open.entrySet().iterator().next();
            closeWriter(eldest.getKey());
        }
        List<StateT> states = parked.remove(table);
        try {
            writer = new Open<>(factory.open(table, states == null ? List.of() : states), now);
        } catch (Exception e) {
            if (states != null) {
                parked.put(table, states);
            }
            fail(table, e);
            return null;
        }
        open.put(table, writer);
        return writer;
    }

    /** Closes the writers idle for longer than {@code table-writer-idle}. */
    private void closeIdle(long now) throws Exception {
        long idle = settings.idle().toMillis();
        List<TableId> expired = new ArrayList<>();
        for (Iterator<Map.Entry<TableId, Open<CommT, StateT>>> it =
                        open.entrySet().iterator();
                it.hasNext(); ) {
            Map.Entry<TableId, Open<CommT, StateT>> entry = it.next();
            if (now - entry.getValue().usedAt >= idle) {
                expired.add(entry.getKey());
            }
        }
        for (TableId table : expired) {
            closeWriter(table);
        }
    }

    /**
     * Flushes, prepares and closes the writer of {@code table}, keeping what it prepared for the next
     * checkpoint and its state for when the table is opened again.
     */
    private void closeWriter(TableId table) throws Exception {
        Open<CommT, StateT> writer = open.remove(table);
        if (writer == null) {
            return;
        }
        try {
            Optional<CommT> committable = writer.writer.prepareCommit(lastCheckpointId + 1);
            List<StateT> states = writer.writer.snapshotState(lastCheckpointId + 1);
            committable.ifPresent(
                    c -> pending.computeIfAbsent(table, t -> new ArrayList<>()).add(c));
            if (!states.isEmpty()) {
                parked.put(table, new ArrayList<>(states));
            }
            writer.writer.close();
        } catch (Exception e) {
            closeQuietly(writer.writer, e);
            fail(table, e);
        }
    }

    /**
     * Fails the job with {@code error}, or under {@code skip} leaves {@code table} out when the error
     * is about it: its writer is closed and its later rows are dropped.
     */
    private void fail(TableId table, Exception error) throws Exception {
        if (error instanceof BadRowException
                || error instanceof InterruptedException
                || settings.failurePolicy() != MultiTableOptions.TableFailurePolicy.SKIP
                || !aboutTheTable.test(error)) {
            throw error;
        }
        Open<CommT, StateT> writer = open.remove(table);
        if (writer != null) {
            closeQuietly(writer.writer, error);
        }
        // what it prepared before stays to be committed, and its state stays for a later run
        skipped.add(table);
        onSkip.accept(table, error);
    }

    private static void closeQuietly(TableWriter<?, ?> writer, Exception cause) {
        try {
            writer.close();
        } catch (Exception e) {
            cause.addSuppressed(e);
        }
    }
}
