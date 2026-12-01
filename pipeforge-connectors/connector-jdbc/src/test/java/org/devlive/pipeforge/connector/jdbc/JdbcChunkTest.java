/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.devlive.pipeforge.api.factory.JobContext;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.source.EnumeratorContext;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.TestkitExtension;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * {@code split.mode: primary-key-chunk} on H2: chunks of a composite key probed one at a time as
 * readers ask, a restored enumerator that probes on from its state, and a job that reads every row
 * once.
 */
@ExtendWith(TestkitExtension.class)
class JdbcChunkTest {

    static final TableId ORDERS = TableId.parse("chunked.orders");
    static final int ROWS = 250;
    static final int CHUNK = 40;

    private final H2 h2 = new H2("chunks");

    /** Records what the enumerator hands out. */
    static final class Recording implements EnumeratorContext<JdbcSplit> {
        final List<JdbcSplit> assigned = new ArrayList<>();
        boolean finished;

        @Override
        public @Nullable JobContext job() {
            return null;
        }

        @Override
        public int parallelism() {
            return 2;
        }

        @Override
        public Set<Integer> registeredReaders() {
            return Set.of(0);
        }

        @Override
        public void assignSplits(Map<Integer, List<JdbcSplit>> assignment) {
            assignment.values().forEach(assigned::addAll);
        }

        @Override
        public void signalNoMoreSplits(int readerId) {
            finished = true;
        }
    }

    @BeforeEach
    void table() throws Exception {
        h2.execute(
                "CREATE SCHEMA IF NOT EXISTS \"chunked\"",
                "DROP TABLE IF EXISTS \"chunked\".\"orders\"",
                // a key of a tenant and a code: chunks cut inside a tenant as well as between them
                "CREATE TABLE \"chunked\".\"orders\" (\"tenant\" INT, \"code\" VARCHAR(20), \"amount\" INT,"
                        + " PRIMARY KEY (\"tenant\", \"code\"))",
                "INSERT INTO \"chunked\".\"orders\" SELECT MOD(X, 3), 'c' || X, X FROM SYSTEM_RANGE(1, " + ROWS + ")");
    }

    Map<String, Object> options() {
        Map<String, Object> options = new HashMap<>(h2.options(ORDERS));
        options.put("split.mode", "primary-key-chunk");
        options.put("chunk-size", CHUNK);
        return options;
    }

    JdbcSplitEnumerator enumerator(Recording context, @Nullable List<JdbcSplit> restored) {
        JdbcSourceConfig config = JdbcSourceConfig.of(ReadonlyConfig.of(options()), H2.DIALECT, "src");
        return new JdbcSplitEnumerator(config, H2.DIALECT, context, getClass().getClassLoader(), restored);
    }

    /** The rows of a split, as the database counts them with its predicate. */
    long rowsOf(JdbcSplit split) throws Exception {
        String predicate = split.predicate(H2.DIALECT);
        String sql =
                "SELECT COUNT(*) FROM " + H2.DIALECT.quote(ORDERS) + (predicate == null ? "" : " WHERE " + predicate);
        try (Connection connection = h2.connect();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            List<Object> parameters = split.parameters();
            for (int i = 0; i < parameters.size(); i++) {
                statement.setObject(i + 1, parameters.get(i));
            }
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    @Test
    void probesAChunkEachTimeAReaderAsks() throws Exception {
        Recording context = new Recording();
        JdbcSplitEnumerator enumerator = enumerator(context, null);
        enumerator.start();
        assertThat(enumerator.totalSplits())
                .as("the chunks are not known in advance")
                .isEmpty();
        assertThat(enumerator.snapshotState(1)).singleElement().satisfies(open -> {
            assertThat(open.kind()).isEqualTo(JdbcSplit.Kind.CHUNK);
            assertThat(open.keys()).containsExactly("tenant", "code");
        });

        enumerator.handleSplitRequest(0);
        assertThat(context.assigned).singleElement().satisfies(first -> assertThat(first.upper())
                .isNotNull());
        assertThat(enumerator.snapshotState(2))
                .as("the rest, from the first chunk's end, waits to be probed")
                .singleElement()
                .satisfies(rest -> {
                    assertThat(rest.lower()).isEqualTo(context.assigned.get(0).upper());
                    assertThat(rest.upper()).isNull();
                });

        while (!context.finished) {
            enumerator.handleSplitRequest(0);
        }
        List<Long> rows = new ArrayList<>();
        for (JdbcSplit chunk : context.assigned) {
            rows.add(rowsOf(chunk));
        }
        assertThat(rows).containsExactly(40L, 40L, 40L, 40L, 40L, 40L, 10L);
        assertThat(context.assigned.stream().map(JdbcSplit::splitId))
                .doesNotHaveDuplicates()
                .first()
                .isEqualTo("chunked.orders/chunk-0");
    }

    @Test
    void aRestoredEnumeratorProbesOnFromItsState() throws Exception {
        Recording before = new Recording();
        JdbcSplitEnumerator first = enumerator(before, null);
        first.start();
        for (int i = 0; i < 3; i++) {
            first.handleSplitRequest(0);
        }
        var serializer = JdbcSplit.ListSerializer.INSTANCE;
        List<JdbcSplit> state = serializer.deserialize(5, serializer.serialize(first.snapshotState(3)));

        Recording after = new Recording();
        JdbcSplitEnumerator restored = enumerator(after, state);
        restored.start();
        while (!after.finished) {
            restored.handleSplitRequest(0);
        }
        long total = 0;
        for (JdbcSplit chunk : before.assigned) {
            total += rowsOf(chunk);
        }
        for (JdbcSplit chunk : after.assigned) {
            total += rowsOf(chunk);
        }
        assertThat(total).as("no row lost or read twice across the restore").isEqualTo(ROWS);
        assertThat(after.assigned.get(0).splitId()).isEqualTo("chunked.orders/chunk-3");
    }

    @Test
    void readsEveryRowOfACompositeKeyOnce(TestkitEngine engine) {
        String out = Datasets.output();
        try {
            engine.run(TestJob.named("chunks")
                            .source(new TestFactories.Source(), options())
                            .sink(TestkitConnectors.collect(), Map.of("dataset", out))
                            .parallelism(3))
                    .requireSuccess();
            List<Row> rows = Datasets.written(out);
            assertThat(rows).hasSize(ROWS);
            Set<String> keys = new HashSet<>();
            rows.forEach(r -> keys.add(r.get(0) + "/" + r.get(1)));
            assertThat(keys).hasSize(ROWS);
        } finally {
            Datasets.release(out);
        }
    }

    @Test
    void aTableWithoutAKeyIsOneSplitAndAKeyOfOtherTypesIsRefused() throws Exception {
        h2.execute(
                "DROP TABLE IF EXISTS \"chunked\".\"loose\"",
                "CREATE TABLE \"chunked\".\"loose\" (\"v\" INT)",
                "DROP TABLE IF EXISTS \"chunked\".\"dated\"",
                "CREATE TABLE \"chunked\".\"dated\" (\"at\" DATE PRIMARY KEY)");
        Map<String, Object> loose = new HashMap<>(options());
        loose.put("table", "chunked.loose");
        JdbcSourceConfig config = JdbcSourceConfig.of(ReadonlyConfig.of(loose), H2.DIALECT, "src");
        assertThat(new JdbcSplitEnumerator(
                                config, H2.DIALECT, new Recording(), getClass().getClassLoader(), null)
                        .splits())
                .singleElement()
                .satisfies(split -> assertThat(split.kind()).isEqualTo(JdbcSplit.Kind.ALL));
        Map<String, Object> dated = new HashMap<>(options());
        dated.put("table", "chunked.dated");
        JdbcSourceConfig refused = JdbcSourceConfig.of(ReadonlyConfig.of(dated), H2.DIALECT, "src");
        assertThatThrownBy(() -> new JdbcSplitEnumerator(
                                refused, H2.DIALECT, new Recording(), getClass().getClassLoader(), null)
                        .splits())
                .isInstanceOfSatisfying(
                        PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.OPTION_INVALID));
    }
}
