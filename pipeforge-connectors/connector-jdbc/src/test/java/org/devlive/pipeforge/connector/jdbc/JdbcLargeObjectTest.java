/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.GenericRow;
import org.devlive.pipeforge.api.row.LobRef;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.TestkitExtension;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Large objects on H2: CLOB and BLOB columns read as streams into the engine's large values, a
 * reference bound as a stream when it is written, batches cut by bytes, and the options that H2
 * cannot honor refused.
 */
@ExtendWith(TestkitExtension.class)
class JdbcLargeObjectTest {

    static final TableId DOCS = TableId.parse("lobs.docs");
    /** Above the engine's 1MB inline threshold: kept on disk while it travels. */
    static final int LARGE = 1_500_000;

    private final H2 h2 = new H2("lobs");

    @TempDir
    Path dir;

    @BeforeEach
    void table() throws Exception {
        h2.execute(
                "CREATE SCHEMA IF NOT EXISTS \"lobs\"",
                "DROP TABLE IF EXISTS \"lobs\".\"docs\"",
                "CREATE TABLE \"lobs\".\"docs\" (\"id\" INT PRIMARY KEY, \"body\" CLOB, \"data\" BLOB)");
        try (Connection connection = h2.connect();
                PreparedStatement insert =
                        connection.prepareStatement("INSERT INTO \"lobs\".\"docs\" VALUES (?, ?, ?)")) {
            for (int id = 1; id <= 3; id++) {
                insert.setInt(1, id);
                insert.setString(2, id + "-" + "x".repeat(id == 2 ? LARGE : 10));
                byte[] data = new byte[id == 3 ? LARGE : 10];
                Arrays.fill(data, (byte) id);
                insert.setBytes(3, data);
                insert.executeUpdate();
            }
        }
    }

    @Test
    void readsLargeObjectColumnsAsStreamsAndHandsThemOnWhole(TestkitEngine engine) {
        String out = Datasets.output();
        try {
            engine.run(TestJob.named("lobs")
                            .source(new TestFactories.Source(), h2.options(DOCS))
                            .sink(TestkitConnectors.collect(), Map.of("dataset", out)))
                    .requireSuccess();
            Map<Integer, Row> rows = new HashMap<>();
            Datasets.written(out).forEach(r -> rows.put((Integer) r.get(0), r));
            assertThat(rows).hasSize(3);
            assertThat((String) rows.get(2).get(1)).hasSize(2 + LARGE).startsWith("2-xxx");
            assertThat((byte[]) rows.get(3).get(2)).hasSize(LARGE).containsOnly((byte) 3);
            assertThat(rows.get(1).get(1)).isEqualTo("1-" + "x".repeat(10));
        } finally {
            Datasets.release(out);
        }
    }

    @Test
    void bindsReferencesAsStreamsAndClosesThemAfterTheBatch() throws Exception {
        Path text = Files.writeString(dir.resolve("text.lob"), "y".repeat(LARGE));
        byte[] bytes = new byte[LARGE];
        Arrays.fill(bytes, (byte) 9);
        Path binary = Files.write(dir.resolve("binary.lob"), bytes);
        JdbcTypeConverter types =
                H2.DIALECT.types(JdbcTypeSettings.of(ReadonlyConfig.of(Map.of()), java.time.ZoneOffset.UTC));
        JdbcColumn clob = new JdbcColumn("body", java.sql.Types.CLOB, "CLOB", 0, 0, true);
        JdbcColumn blob = new JdbcColumn("data", java.sql.Types.BLOB, "BLOB", 0, 0, true);
        try (Connection connection = h2.connect();
                PreparedStatement insert =
                        connection.prepareStatement("INSERT INTO \"lobs\".\"docs\" VALUES (?, ?, ?)")) {
            try (JdbcStreams streams = JdbcStreams.open()) {
                insert.setInt(1, 9);
                types.valueWriter(Column.of("body", DataTypes.STRING()), clob)
                        .write(insert, 2, LobRef.ofFile(text, LARGE, true));
                types.valueWriter(Column.of("data", DataTypes.BYTES()), blob)
                        .write(insert, 3, LobRef.ofFile(binary, LARGE, false));
                insert.executeUpdate();
            }
            try (PreparedStatement select = connection.prepareStatement(
                            "SELECT LENGTH(\"body\"), OCTET_LENGTH(\"data\") FROM \"lobs\".\"docs\" WHERE \"id\" = 9");
                    ResultSet rs = select.executeQuery()) {
                rs.next();
                assertThat(rs.getLong(1)).isEqualTo(LARGE);
                assertThat(rs.getLong(2)).isEqualTo(LARGE);
            }
        }
        // closed with the batch: the files can go
        Files.delete(text);
        Files.delete(binary);
    }

    @Test
    void countsTheBytesOfABatchAndWritesLargeValuesThroughASink(TestkitEngine engine) throws Exception {
        assertThat(JdbcBatchWriter.bytes(GenericRow.of(DOCS, 1, "abc", LobRef.of(new byte[500], false))))
                .isEqualTo(8 + 3 + 500);
        h2.execute(
                "DROP TABLE IF EXISTS \"lobs\".\"copy\"",
                "CREATE TABLE \"lobs\".\"copy\" (\"id\" INT PRIMARY KEY, \"body\" CLOB, \"data\" BLOB)");
        Map<String, Object> sink = new HashMap<>(h2.options(TableId.parse("lobs.copy")));
        sink.put("batch-bytes", 1);
        engine.run(TestJob.named("copy")
                        .source(new TestFactories.Source(), h2.options(DOCS))
                        .sink(new TestFactories.Sink(), sink))
                .requireSuccess();
        try (Connection connection = h2.connect();
                PreparedStatement select = connection.prepareStatement(
                        "SELECT COUNT(*), SUM(LENGTH(\"body\")), SUM(OCTET_LENGTH(\"data\")) FROM \"lobs\".\"copy\"");
                ResultSet rs = select.executeQuery()) {
            rs.next();
            assertThat(rs.getLong(1)).isEqualTo(3);
            assertThat(rs.getLong(2)).isEqualTo(12 + 2 + LARGE + 12);
            assertThat(rs.getLong(3)).isEqualTo(10 + 10 + LARGE);
        }
    }

    @Test
    void refusesALargeObjectAsSplitColumnAndCharsetsH2CannotHonor() {
        Map<String, Object> split = new HashMap<>(h2.options(DOCS));
        split.put("split.column", "body");
        split.put("split.mode", "sampling");
        JdbcSourceConfig config = JdbcSourceConfig.of(ReadonlyConfig.of(split), H2.DIALECT, "src");
        assertThatThrownBy(() -> new JdbcSplitEnumerator(
                                config, H2.DIALECT, null, getClass().getClassLoader(), null)
                        .splits())
                .isInstanceOfSatisfying(PipeForgeException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.OPTION_INVALID);
                    assertThat(String.valueOf(e.params().get("reason"))).contains("a large object");
                });
        for (String option : List.of("charset", "charset.reinterpret")) {
            Map<String, Object> options = new HashMap<>(h2.options(DOCS));
            options.put(option, "GBK");
            assertThatThrownBy(() -> JdbcSourceConfig.of(ReadonlyConfig.of(options), H2.DIALECT, "src"))
                    .isInstanceOfSatisfying(PipeForgeException.class, e -> assertThat(e.params())
                            .containsEntry("option", option));
        }
        Map<String, Object> unknown = new HashMap<>(h2.options(DOCS));
        unknown.put("charset.reinterpret", "NO-SUCH-CHARSET");
        assertThatThrownBy(() -> JdbcSourceConfig.of(ReadonlyConfig.of(unknown), H2.DIALECT, "src"))
                .hasMessageContaining("Java knows no charset");
    }
}
