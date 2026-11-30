/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.sink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.devlive.pipeforge.api.row.BadRowException;
import org.devlive.pipeforge.api.row.GenericRow;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.serialization.VersionedSerializer;
import org.junit.jupiter.api.Test;

/** The pool of table writers: opening, closing, checkpoints and tables that fail. */
class MultiTableSinkWriterTest {

    static final TableId A = TableId.of("db", "a");
    static final TableId B = TableId.of("db", "b");
    static final TableId C = TableId.of("db", "c");

    /** What the table writers did, in order: "open a [states]", "write a 1", "flush a", ... */
    final List<String> events = new ArrayList<>();

    final AtomicLong now = new AtomicLong();
    /** A table whose writer fails on write with this error. */
    final Map<TableId, Exception> failing = new java.util.HashMap<>();

    /** Writes nothing; prepares "table@checkpoint:rows" and keeps "table:rows" as its state. */
    final class Recording implements TableWriter<String, String> {
        final TableId table;
        int rows;

        Recording(TableId table, List<String> restored) {
            this.table = table;
            this.rows =
                    restored.isEmpty() ? 0 : Integer.parseInt(restored.get(0).split(":")[1]);
            events.add("open " + table.table() + " " + restored);
        }

        @Override
        public void write(org.devlive.pipeforge.api.row.Row row) throws Exception {
            Exception error = failing.get(table);
            if (error != null) {
                throw error;
            }
            rows++;
            events.add("write " + table.table() + " " + row.get(0));
        }

        @Override
        public void flush() {
            events.add("flush " + table.table());
        }

        @Override
        public Optional<String> prepareCommit(long checkpointId) {
            flush();
            return Optional.of(table.table() + "@" + checkpointId + ":" + rows);
        }

        @Override
        public List<String> snapshotState(long checkpointId) {
            return List.of(table.table() + ":" + rows);
        }

        @Override
        public void close() {
            events.add("close " + table.table());
        }
    }

    MultiTableSinkWriter<String, String> writer(int max, Duration idle, MultiTableOptions.TableFailurePolicy policy) {
        return writer(max, idle, policy, List.of(), e -> !(e instanceof IOException));
    }

    final List<TableId> skips = new ArrayList<>();

    MultiTableSinkWriter<String, String> writer(
            int max,
            Duration idle,
            MultiTableOptions.TableFailurePolicy policy,
            List<TableState<String>> restored,
            java.util.function.Predicate<Exception> aboutTheTable) {
        return new MultiTableSinkWriter<>(
                Recording::new,
                new MultiTableOptions.Settings(max, idle, policy),
                restored,
                aboutTheTable,
                (table, error) -> skips.add(table),
                now::get);
    }

    static GenericRow row(TableId table, int value) {
        return GenericRow.of(table, value);
    }

    @Test
    void opensAWriterPerTableAndClosesTheOneUsedLongestAgoWhenThePoolIsFull() throws Exception {
        var writer = writer(2, Duration.ofHours(1), MultiTableOptions.TableFailurePolicy.FAIL);
        writer.write(row(A, 1));
        writer.write(row(B, 1));
        writer.write(row(A, 2));
        writer.write(row(C, 1));
        assertThat(writer.openTables()).as("b was used longest ago").containsExactly(A, C);
        assertThat(events).containsSubsequence("flush b", "close b", "open c []");

        writer.write(row(B, 2));
        assertThat(events).as("b opens again with the state it was closed with").contains("open b [b:1]");
        assertThat(writer.openTables()).containsExactly(C, B);
        writer.close();
        assertThat(events).contains("close c").endsWith("close b");
    }

    @Test
    void closesWritersThatWereIdleForTooLong() throws Exception {
        var writer = writer(10, Duration.ofSeconds(30), MultiTableOptions.TableFailurePolicy.FAIL);
        writer.write(row(A, 1));
        now.set(20_000);
        writer.write(row(B, 1));
        now.set(40_000);
        writer.flush();
        assertThat(writer.openTables()).as("a idle for 40 s, b for 20 s").containsExactly(B);
        assertThat(events).contains("close a");
    }

    @Test
    void aCheckpointPreparesEveryTableAndKeepsTheStateOfEveryTable() throws Exception {
        var writer = writer(
                2,
                Duration.ofHours(1),
                MultiTableOptions.TableFailurePolicy.FAIL,
                List.of(new TableState<>(C, "c:7")),
                e -> true);
        writer.write(row(A, 1));
        writer.write(row(B, 1));
        writer.write(row(A, 2));
        assertThat(writer.prepareCommit(1).orElseThrow().byTable())
                .as("in the order of the pool, the table used longest ago first")
                .containsExactly(Map.entry(B, List.of("b@1:1")), Map.entry(A, List.of("a@1:2")));
        assertThat(writer.snapshotState(1))
                .as("the open tables, and the restored table not opened yet")
                .containsExactlyInAnyOrder(
                        new TableState<>(A, "a:2"), new TableState<>(B, "b:1"), new TableState<>(C, "c:7"));

        // between two checkpoints c pushes b out, b pushes a out, and a pushes c out
        writer.write(row(C, 1));
        assertThat(events).contains("open c [c:7]");
        writer.write(row(B, 2));
        writer.write(row(A, 3));
        assertThat(events).contains("open b [b:1]", "open a [a:2]");
        var second = writer.prepareCommit(2).orElseThrow().byTable();
        assertThat(second.get(A))
                .as("what a prepared when it was closed, and its new writer")
                .containsExactly("a@2:2", "a@2:3");
        assertThat(second.get(B)).containsExactly("b@2:1", "b@2:2");
        assertThat(second.get(C)).containsExactly("c@2:8");
        assertThat(writer.prepareCommit(3).orElseThrow().byTable())
                .as("only the open writers")
                .containsOnlyKeys(B, A);
    }

    @Test
    void underSkipATableThatFailsIsLeftOutAndTheOthersGoOn() throws Exception {
        var writer = writer(10, Duration.ofHours(1), MultiTableOptions.TableFailurePolicy.SKIP);
        writer.write(row(A, 1));
        failing.put(B, new IllegalStateException("table b is read-only"));
        writer.write(row(B, 1));
        writer.write(row(B, 2));
        writer.write(row(A, 2));
        assertThat(writer.skippedTables()).containsExactly(B);
        assertThat(skips).containsExactly(B);
        assertThat(writer.droppedRows(B)).isEqualTo(2);
        assertThat(writer.openTables()).containsExactly(A);
        assertThat(events).contains("write a 2", "close b");

        failing.put(C, new IOException("connection reset"));
        assertThatThrownBy(() -> writer.write(row(C, 1)))
                .as("an error the sink says is not about the table fails the writer")
                .isInstanceOf(IOException.class);
        failing.put(C, new BadRowException("too long"));
        assertThatThrownBy(() -> writer.write(row(C, 1)))
                .as("bad rows go to the dirty data policy")
                .isInstanceOf(BadRowException.class);
    }

    @Test
    void underFailATableThatFailsFailsTheWriter() throws Exception {
        var writer = writer(10, Duration.ofHours(1), MultiTableOptions.TableFailurePolicy.FAIL);
        failing.put(A, new IllegalStateException("table a is read-only"));
        assertThatThrownBy(() -> writer.write(row(A, 1))).hasMessage("table a is read-only");
        assertThat(writer.skippedTables()).isEmpty();
    }

    static final VersionedSerializer<String> TEXT = new VersionedSerializer<>() {
        @Override
        public int version() {
            return 3;
        }

        @Override
        public byte[] serialize(String value) {
            return value.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public String deserialize(int version, byte[] bytes) {
            return version + ":" + new String(bytes, StandardCharsets.UTF_8);
        }
    };

    @Test
    void statesAndCommittablesRoundTripWithTheirTables() throws Exception {
        TableId full = new TableId("cat", "db", "s", "t");
        var states = TableState.serializer(TEXT);
        assertThat(states.deserialize(1, states.serialize(new TableState<>(full, "x"))))
                .as("the inner serializer reads its own version")
                .isEqualTo(new TableState<>(full, "3:x"));
        var committables = TableCommittables.serializer(TEXT);
        var prepared = new TableCommittables<>(Map.of(A, List.of("1", "2"), TableId.of("t"), List.of("3")));
        assertThat(committables.deserialize(1, committables.serialize(prepared)).byTable())
                .containsEntry(A, List.of("3:1", "3:2"))
                .containsEntry(TableId.of("t"), List.of("3:3"));
    }

    @Test
    void theCommitterCommitsEveryTableAndReturnsWhatToRetryByTable() throws Exception {
        List<String> committed = new ArrayList<>();
        var committer = new MultiTableSinkCommitter<>(new SinkCommitter<String>() {
            @Override
            public List<String> commit(List<String> committables) {
                committed.addAll(committables);
                return committables.stream().filter(c -> c.startsWith("b")).toList();
            }

            @Override
            public void abort(List<String> committables) {
                committed.add("abort " + committables);
            }
        });
        var first = new TableCommittables<>(Map.of(A, List.of("a1"), B, List.of("b1")));
        List<TableCommittables<String>> retry = committer.commit(List.of(first));
        assertThat(committed).containsExactlyInAnyOrder("a1", "b1");
        assertThat(retry).singleElement().satisfies(r -> assertThat(r.byTable()).containsOnlyKeys(B));
        committer.abort(retry);
        assertThat(committed).contains("abort [b1]");
    }
}
