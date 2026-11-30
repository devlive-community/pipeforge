/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.worker;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.engine.rpc.TableSnapshot;
import org.jspecify.annotations.Nullable;

/**
 * The rows, errors and skips of every table at one source or sink of a task. Counted on the hot
 * path with one map lookup and one {@link LongAdder#increment()} per row, read by the metrics
 * reporter from another thread.
 */
final class TableCounters {

    private static final class Counter {
        final LongAdder rows = new LongAdder();
        final LongAdder failedBatches = new LongAdder();
        volatile @Nullable String errorCode;
        volatile @Nullable String errorMessage;
        volatile boolean skipped;
        /** Changes since the last report; the reporter clears it. */
        volatile boolean changed = true;

        long reportedRows = -1;
    }

    private final String node;
    private final Map<TableId, Counter> tables = new ConcurrentHashMap<>();

    TableCounters(String node) {
        this.node = node;
    }

    private Counter of(TableId table) {
        Counter counter = tables.get(table);
        return counter != null ? counter : tables.computeIfAbsent(table, t -> new Counter());
    }

    /** A row of {@code table} was read or written. */
    void row(TableId table) {
        of(table).rows.increment();
    }

    /** A row of {@code table} counted before turned out not to be written. */
    void unrow(TableId table) {
        of(table).rows.decrement();
    }

    /** Writing {@code table} failed with {@code code}. */
    void failed(TableId table, String code, String message) {
        Counter counter = of(table);
        counter.failedBatches.increment();
        counter.errorCode = code;
        counter.errorMessage = message;
        counter.changed = true;
    }

    /** The plugin left {@code table} out ({@code table.failure-policy: skip}). */
    void skipped(TableId table, String reason) {
        Counter counter = of(table);
        counter.skipped = true;
        if (counter.errorMessage == null) {
            counter.errorMessage = reason;
        }
        counter.changed = true;
    }

    /**
     * The tables as the task reports them.
     *
     * @param changedOnly only those whose rows, errors or skip changed since the last such call
     */
    List<TableSnapshot> snapshot(boolean changedOnly) {
        List<TableSnapshot> snapshots = new ArrayList<>();
        for (Map.Entry<TableId, Counter> entry : tables.entrySet()) {
            Counter counter = entry.getValue();
            long rows = counter.rows.sum();
            boolean changed = counter.changed || rows != counter.reportedRows;
            if (changedOnly && !changed) {
                continue;
            }
            if (changedOnly) {
                counter.changed = false;
                counter.reportedRows = rows;
            }
            snapshots.add(new TableSnapshot(
                    node,
                    entry.getKey().toQualifiedName(),
                    rows,
                    counter.failedBatches.sum(),
                    counter.errorCode,
                    counter.errorMessage,
                    counter.skipped));
        }
        return snapshots;
    }
}
