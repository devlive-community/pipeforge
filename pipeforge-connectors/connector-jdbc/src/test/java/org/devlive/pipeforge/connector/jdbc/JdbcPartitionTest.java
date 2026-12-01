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
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * {@code split.mode: partition}, {@code custom} and {@code auto} on H2. H2 has no partitions, so a
 * dialect of the test makes two views of the table its partitions: a split per partition, and the
 * large one cut into ranges; a job that reads every row once.
 */
@ExtendWith(TestkitExtension.class)
class JdbcPartitionTest {

    static final TableId ORDERS = TableId.parse("parted.orders");
    static final int ROWS = 1000;

    private final H2 h2 = new H2("partitions");

    /** The ANSI dialect with two partitions of {@code parted.orders}: views of its ids up to 100 and above. */
    static final class Partitioned extends AbstractJdbcDialect {
        @Override
        public String name() {
            return "jdbc";
        }

        @Override
        public List<JdbcPartition> partitions(Connection connection, TableId table) {
            return table.table().equals("orders")
                    ? List.of(new JdbcPartition("p_low", 100), new JdbcPartition("p_high", 900))
                    : List.of();
        }

        @Override
        public String from(TableId table, @Nullable String partition) {
            return partition == null ? quote(table) : quote(TableId.of("parted", "orders_" + partition));
        }
    }

    static final Partitioned PARTITIONED = new Partitioned();

    @BeforeEach
    void table() throws Exception {
        h2.execute(
                "CREATE SCHEMA IF NOT EXISTS \"parted\"",
                "DROP VIEW IF EXISTS \"parted\".\"orders_p_low\"",
                "DROP VIEW IF EXISTS \"parted\".\"orders_p_high\"",
                "DROP TABLE IF EXISTS \"parted\".\"orders\"",
                "CREATE TABLE \"parted\".\"orders\" (\"id\" BIGINT PRIMARY KEY, \"region\" VARCHAR(8))",
                "INSERT INTO \"parted\".\"orders\" SELECT X, CASEWHEN(MOD(X, 4) = 0, 'EU', 'US') FROM SYSTEM_RANGE(1, "
                        + ROWS + ")",
                "CREATE VIEW \"parted\".\"orders_p_low\" AS SELECT * FROM \"parted\".\"orders\" WHERE \"id\" <= 100",
                "CREATE VIEW \"parted\".\"orders_p_high\" AS SELECT * FROM \"parted\".\"orders\" WHERE \"id\" > 100");
    }

    Map<String, Object> options(Map<String, Object> extra) {
        Map<String, Object> options = new HashMap<>(h2.options(ORDERS));
        options.putAll(extra);
        return options;
    }

    List<JdbcSplit> splits(JdbcDialect dialect, Map<String, Object> extra) {
        JdbcSourceConfig config = JdbcSourceConfig.of(ReadonlyConfig.of(options(extra)), dialect, "src");
        return new JdbcSplitEnumerator(config, dialect, null, getClass().getClassLoader(), null).splits();
    }

    /** The rows of every split, as the database counts them in its partition with its predicate. */
    List<Long> rowsOf(JdbcDialect dialect, List<JdbcSplit> splits) throws Exception {
        List<Long> rows = new ArrayList<>();
        try (Connection connection = h2.connect()) {
            for (JdbcSplit split : splits) {
                String predicate = split.predicate(dialect);
                String sql = "SELECT COUNT(*) FROM " + dialect.from(ORDERS, split.partition())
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
    void readsAPartitionPerSplitAndCutsLargeOnesIntoRanges() throws Exception {
        List<JdbcSplit> splits = splits(PARTITIONED, Map.of("split.mode", "partition", "partition.max-rows", 300));
        assertThat(splits.stream().map(JdbcSplit::partition)).containsExactly("p_low", "p_high", "p_high", "p_high");
        assertThat(splits.get(0).kind()).isEqualTo(JdbcSplit.Kind.ALL);
        assertThat(splits.get(0).splitId()).isEqualTo("parted.orders/partition-p_low/all");
        assertThat(splits.subList(1, 4)).allSatisfy(split -> {
            assertThat(split.kind()).isEqualTo(JdbcSplit.Kind.RANGE);
            assertThat(split.ordered()).isTrue();
        });
        assertThat(splits.get(1).splitId()).isEqualTo("parted.orders/partition-p_high/range-0");
        assertThat(rowsOf(PARTITIONED, splits)).containsExactly(100L, 300L, 300L, 300L);

        assertThat(splits(PARTITIONED, Map.of("split.mode", "partition")))
                .as("by default no partition is large enough to cut")
                .hasSize(2);
        assertThat(splits(H2.DIALECT, Map.of("split.mode", "partition", "split.count", 4)))
                .as("a table without partitions is split by range")
                .hasSize(4)
                .allSatisfy(split -> assertThat(split.partition()).isNull());
    }

    @Test
    void readsEveryRowOfThePartitionsOnce(TestkitEngine engine) {
        String out = Datasets.output();
        try {
            engine.run(TestJob.named("partitions")
                            .source(
                                    new TestFactories.Source(PARTITIONED),
                                    options(Map.of("split.mode", "partition", "partition.max-rows", 250)))
                            .sink(TestkitConnectors.collect(), Map.of("dataset", out))
                            .parallelism(3))
                    .requireSuccess();
            List<Row> rows = Datasets.written(out);
            assertThat(rows).hasSize(ROWS);
            assertThat(new HashSet<>(rows.stream().map(r -> r.get(0)).toList())).hasSize(ROWS);
        } finally {
            Datasets.release(out);
        }
    }

    @Test
    void readsASplitPerConditionOfCustom(TestkitEngine engine) throws Exception {
        Map<String, Object> custom =
                Map.of("split.mode", "custom", "split.conditions", List.of("\"region\" = 'EU'", "\"region\" <> 'EU'"));
        List<JdbcSplit> splits = splits(H2.DIALECT, custom);
        assertThat(splits).extracting(JdbcSplit::kind).containsOnly(JdbcSplit.Kind.CUSTOM);
        assertThat(splits)
                .extracting(JdbcSplit::splitId)
                .containsExactly("parted.orders/custom-0", "parted.orders/custom-1");
        assertThat(rowsOf(H2.DIALECT, splits)).containsExactly(250L, 750L);
        assertThat(splits.get(0).ordered())
                .as("a condition resumes from its start")
                .isFalse();

        String out = Datasets.output();
        try {
            engine.run(TestJob.named("custom")
                            .source(new TestFactories.Source(), options(custom))
                            .sink(TestkitConnectors.collect(), Map.of("dataset", out))
                            .parallelism(2))
                    .requireSuccess();
            assertThat(Datasets.written(out)).hasSize(ROWS);
        } finally {
            Datasets.release(out);
        }

        assertThatThrownBy(() -> splits(H2.DIALECT, Map.of("split.mode", "custom")))
                .isInstanceOfSatisfying(PipeForgeException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.OPTION_INVALID);
                    assertThat(e.params()).containsEntry("option", "split.conditions");
                });
    }

    @Test
    void autoPicksPartitionsThenRangesThenChunksThenOneSplit() throws Exception {
        h2.execute(
                "DROP TABLE IF EXISTS \"parted\".\"named\"",
                "CREATE TABLE \"parted\".\"named\" (\"name\" VARCHAR(20) PRIMARY KEY)",
                "INSERT INTO \"parted\".\"named\" VALUES ('a'), ('b')",
                "DROP TABLE IF EXISTS \"parted\".\"loose\"",
                "CREATE TABLE \"parted\".\"loose\" (\"v\" INT)");
        Map<String, Object> auto = Map.of("split.mode", "auto", "split.count", 2);
        assertThat(splits(PARTITIONED, auto)).extracting(JdbcSplit::partition).containsExactly("p_low", "p_high");
        assertThat(splits(H2.DIALECT, auto))
                .hasSize(2)
                .extracting(JdbcSplit::kind)
                .containsOnly(JdbcSplit.Kind.RANGE);
        assertThat(splits(H2.DIALECT, Map.of("split.mode", "auto", "table", "parted.named")))
                .singleElement()
                .satisfies(split -> {
                    assertThat(split.kind()).isEqualTo(JdbcSplit.Kind.CHUNK);
                    assertThat(split.keys()).containsExactly("name");
                });
        assertThat(splits(H2.DIALECT, Map.of("split.mode", "auto", "table", "parted.loose")))
                .singleElement()
                .satisfies(split -> assertThat(split.kind()).isEqualTo(JdbcSplit.Kind.ALL));
    }

    @Test
    void partitionsAndConditionsSurviveACheckpoint() throws Exception {
        JdbcSplit ranged = new JdbcSplit("parted.orders/range-1", ORDERS, JdbcSplit.Kind.RANGE, "id", 10L, 20L)
                .inPartition("p_high");
        JdbcSplit resumed = ranged.resumedAfter(15);
        assertThat(resumed.partition()).isEqualTo("p_high");
        assertThat(resumed.splitId()).isEqualTo("parted.orders/partition-p_high/range-1");
        JdbcSplit custom = JdbcSplit.custom(ORDERS, 0, "\"region\" = 'EU'");
        var serializer = JdbcSplit.ListSerializer.INSTANCE;
        assertThat(serializer.deserialize(6, serializer.serialize(List.of(resumed, custom))))
                .containsExactly(resumed, custom);
        assertThat(custom.predicate(H2.DIALECT)).isEqualTo("(\"region\" = 'EU')");
        assertThatThrownBy(() -> new JdbcSplit(
                        "x", ORDERS, JdbcSplit.Kind.CUSTOM, null, null, null, null, List.of(), null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
