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
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.TestkitExtension;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * {@code split.mode: sampling} on H2: ranges of about the same rows for a skewed integer column,
 * where ranges between MIN and MAX leave almost every row in one, and ranges of a string key in a
 * case-insensitive collation, compared by the database, that hold every row exactly once.
 */
@ExtendWith(TestkitExtension.class)
class JdbcSamplingTest {

    static final TableId SKEWED = TableId.parse("sampled.skewed");
    static final TableId NAMES = TableId.parse("sampled.names");

    /** The splits {@code options} make of a table. */
    static List<JdbcSplit> splits(H2 h2, TableId table, Map<String, Object> extra) {
        Map<String, Object> options = new HashMap<>(h2.options(table));
        options.putAll(extra);
        JdbcSourceConfig config = JdbcSourceConfig.of(ReadonlyConfig.of(options), H2.DIALECT, "src");
        return new JdbcSplitEnumerator(config, H2.DIALECT, null, JdbcSamplingTest.class.getClassLoader(), null)
                .splits();
    }

    /** The rows of every split, as the database counts them with the split's predicate. */
    static List<Long> rowsOf(H2 h2, TableId table, List<JdbcSplit> splits) throws Exception {
        List<Long> rows = new ArrayList<>();
        try (Connection connection = h2.connect()) {
            for (JdbcSplit split : splits) {
                String predicate = split.predicate(H2.DIALECT);
                String sql = "SELECT COUNT(*) FROM " + H2.DIALECT.quote(table)
                        + (predicate == null ? "" : " WHERE " + predicate);
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    List<Object> parameters = split.parameters();
                    for (int i = 0; i < parameters.size(); i++) {
                        statement.setObject(i + 1, parameters.get(i));
                    }
                    try (ResultSet rs = statement.executeQuery()) {
                        rs.next();
                        rows.add(rs.getLong(1));
                    }
                }
            }
        }
        return rows;
    }

    @Test
    void cutsASkewedColumnIntoRangesOfAboutTheSameRows() throws Exception {
        H2 h2 = new H2("sampling-skewed");
        h2.execute(
                "CREATE SCHEMA IF NOT EXISTS \"sampled\"",
                "DROP TABLE IF EXISTS \"sampled\".\"skewed\"",
                "CREATE TABLE \"sampled\".\"skewed\" (\"id\" BIGINT PRIMARY KEY, \"name\" VARCHAR(20))",
                // 2,000 dense ids and 10 far away: MIN to MAX is almost all empty
                "INSERT INTO \"sampled\".\"skewed\" SELECT X, 'n' || X FROM SYSTEM_RANGE(1, 2000)",
                "INSERT INTO \"sampled\".\"skewed\" SELECT 1000000000000 + X, 'far' FROM SYSTEM_RANGE(1, 10)");

        List<Long> byRange = rowsOf(h2, SKEWED, splits(h2, SKEWED, Map.of("split.count", 4)));
        assertThat(byRange.get(0))
                .as("MIN to MAX in equal ranges: the first holds them all")
                .isEqualTo(2010 - 10);

        List<JdbcSplit> sampled = splits(h2, SKEWED, Map.of("split.count", 4, "split.mode", "sampling"));
        assertThat(sampled).hasSize(4).allSatisfy(split -> {
            assertThat(split.kind()).isEqualTo(JdbcSplit.Kind.RANGE);
            assertThat(split.ordered()).as("integer ranges resume in order").isTrue();
        });
        List<Long> rows = rowsOf(h2, SKEWED, sampled);
        assertThat(rows.stream().mapToLong(Long::longValue).sum()).isEqualTo(2010);
        assertThat(rows).allSatisfy(count -> assertThat(count).isBetween(450L, 560L));
    }

    @Test
    void cutsAStringKeyInTheCollationOfTheDatabase(TestkitEngine engine) throws Exception {
        H2 h2 = new H2("sampling-collation");
        // a case-insensitive collation orders "apple" before "Banana"; Java's order is the other way
        h2.execute("SET COLLATION ENGLISH STRENGTH SECONDARY");
        h2.execute(
                "CREATE SCHEMA IF NOT EXISTS \"sampled\"",
                "DROP TABLE IF EXISTS \"sampled\".\"names\"",
                "CREATE TABLE \"sampled\".\"names\" (\"name\" VARCHAR(40) PRIMARY KEY, \"n\" INT)");
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            String word = (char) ('a' + i % 26) + "word" + i;
            names.add(i % 3 == 0 ? word.toUpperCase(java.util.Locale.ROOT) : word);
        }
        try (Connection connection = h2.connect();
                PreparedStatement insert =
                        connection.prepareStatement("INSERT INTO \"sampled\".\"names\" VALUES (?, ?)")) {
            for (int i = 0; i < names.size(); i++) {
                insert.setString(1, names.get(i));
                insert.setInt(2, i);
                insert.addBatch();
            }
            insert.executeBatch();
        }

        Map<String, Object> options = Map.of("split.count", 5, "split.mode", "sampling");
        List<JdbcSplit> splits = splits(h2, NAMES, options);
        assertThat(splits).hasSize(5).allSatisfy(split -> {
            assertThat(split.kind()).isEqualTo(JdbcSplit.Kind.TEXT_RANGE);
            assertThat(split.ordered())
                    .as("a text range resumes from its start")
                    .isFalse();
        });
        List<Long> rows = rowsOf(h2, NAMES, splits);
        assertThat(rows.stream().mapToLong(Long::longValue).sum())
                .as("every row in one range")
                .isEqualTo(600);
        assertThat(rows).allSatisfy(count -> assertThat(count).isBetween(100L, 140L));

        String out = Datasets.output();
        try {
            Map<String, Object> job = new HashMap<>(h2.options(NAMES));
            job.putAll(options);
            engine.run(TestJob.named("names")
                            .source(new TestFactories.Source(), job)
                            .sink(TestkitConnectors.collect(), Map.of("dataset", out))
                            .parallelism(2))
                    .requireSuccess();
            List<Row> read = Datasets.written(out);
            assertThat(read).hasSize(600);
            assertThat(new HashSet<>(read.stream().map(r -> r.get(0)).toList())).hasSize(600);
        } finally {
            Datasets.release(out);
        }
    }

    @Test
    void splitsOnlyIntegerAndStringColumns() throws Exception {
        H2 h2 = new H2("sampling-types");
        h2.execute(
                "CREATE SCHEMA IF NOT EXISTS \"sampled\"",
                "DROP TABLE IF EXISTS \"sampled\".\"times\"",
                "CREATE TABLE \"sampled\".\"times\" (\"at\" TIMESTAMP PRIMARY KEY)");
        TableId times = TableId.parse("sampled.times");
        assertThat(splits(h2, times, Map.of("split.mode", "sampling", "split.count", 3)))
                .as("no key to sample: the table in one split")
                .singleElement()
                .satisfies(split -> assertThat(split.kind()).isEqualTo(JdbcSplit.Kind.ALL));
        assertThatThrownBy(() -> splits(h2, times, Map.of("split.mode", "sampling", "split.column", "at")))
                .isInstanceOfSatisfying(PipeForgeException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.OPTION_INVALID);
                    assertThat(String.valueOf(e.params().get("reason"))).endsWith("not an integer or a string");
                });
    }

    @Test
    void textBoundsSurviveACheckpoint() throws Exception {
        JdbcSplit split = new JdbcSplit("t/range-1", NAMES, JdbcSplit.Kind.TEXT_RANGE, "name", "apple", "Banana");
        var serializer = JdbcSplit.Serializer.INSTANCE;
        assertThat(serializer.deserialize(4, serializer.serialize(split))).isEqualTo(split);
        assertThatThrownBy(() -> new JdbcSplit("t/x", NAMES, JdbcSplit.Kind.RANGE, "id", "a", null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
