/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.mysql;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.devlive.pipeforge.api.row.Row;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestRun;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.TestkitExtension;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.DockerClientFactory;

/**
 * Charsets on MySQL: GBK bytes kept in a latin1 column read back with {@code charset.reinterpret},
 * GBK and utf8mb4 tables read as they are, and 4-byte characters written into a {@code utf8}
 * ({@code utf8mb3}) column under each {@code charset.on-error}.
 */
@ExtendWith(TestkitExtension.class)
class MySqlCharsetTest {

    static final TableId LEGACY = TableId.of("charsets", "legacy");
    static final TableId CHINESE = TableId.of("charsets", "chinese");
    static final TableId EMOJI = TableId.of("charsets", "emoji");
    static final TableId NARROW = TableId.of("charsets", "narrow");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    /** The names read from {@code table} by id, and the run. */
    static Map<Integer, String> read(
            TestkitEngine engine, MySql db, TableId table, Map<String, Object> extra, TestRun[] run) {
        Map<String, Object> options = new HashMap<>(db.options(table));
        options.putAll(extra);
        String out = Datasets.output();
        try {
            run[0] = engine.run(TestJob.named("read")
                            .source(new MySqlSourceFactory(), options)
                            .sink(TestkitConnectors.collect(), Map.of("dataset", out)))
                    .requireSuccess();
            Map<Integer, String> names = new TreeMap<>();
            for (Row row : Datasets.written(out)) {
                names.put((Integer) row.get(0), (String) row.get(1));
            }
            return names;
        } finally {
            Datasets.release(out);
        }
    }

    @ParameterizedTest(name = "MySQL {0}")
    @ValueSource(strings = {"8.0", "8.4"})
    void readsTextKeptInTheWrongCharsetAndTablesOfOtherCharsets(String version, TestkitEngine engine) throws Exception {
        MySql db = new MySql(version);
        db.drop(LEGACY);
        db.drop(CHINESE);
        db.drop(EMOJI);
        db.execute(
                "CREATE TABLE charsets.legacy (id INT PRIMARY KEY, name VARCHAR(20) CHARACTER SET latin1)",
                // 你好 in GBK, kept as latin1 bytes as old systems did; then a GBK lead byte alone
                "INSERT INTO charsets.legacy VALUES (1, X'C4E3BAC3'), (2, X'C4E3BA')",
                "CREATE TABLE charsets.chinese (id INT PRIMARY KEY, name VARCHAR(20)) CHARACTER SET gbk",
                "INSERT INTO charsets.chinese VALUES (1, '你好')",
                "CREATE TABLE charsets.emoji (id INT PRIMARY KEY, name VARCHAR(20)) CHARACTER SET utf8mb4",
                "INSERT INTO charsets.emoji VALUES (1, 'ok 😀')");

        TestRun[] run = new TestRun[1];
        assertThat(read(engine, db, LEGACY, Map.of(), run).get(1))
                .as("without reinterpret: latin1 characters")
                .isEqualTo("ÄãºÃ");
        Map<Integer, String> reinterpreted = read(engine, db, LEGACY, Map.of("charset.reinterpret", "GBK"), run);
        assertThat(reinterpreted).containsEntry(1, "你好").containsEntry(2, "你�");
        assertThat(run[0].metrics().node("src"))
                .hasValueSatisfying(n -> assertThat(n.counters()).containsEntry("charsetReplacements", 1L));

        Map<Integer, String> skipped =
                read(engine, db, LEGACY, Map.of("charset.reinterpret", "GBK", "charset.on-error", "skip"), run);
        assertThat(skipped).containsEntry(2, "你");
        Map<String, Object> failing = Map.of("charset.reinterpret", "GBK", "charset.on-error", "fail");
        Map<String, Object> options = new HashMap<>(db.options(LEGACY));
        options.putAll(failing);
        String out = Datasets.output();
        try {
            TestRun bad = engine.run(TestJob.named("strict")
                            .source(new MySqlSourceFactory(), options)
                            .sink(TestkitConnectors.collect(), Map.of("dataset", out))
                            .env("dirty", Map.of("policy", "skip")))
                    .requireSuccess();
            assertThat(bad.metrics().rowsDirty()).isEqualTo(1);
            assertThat(bad.metrics().dirtySamples()).singleElement().satisfies(s -> assertThat(s.code())
                    .isEqualTo("PF-DATA-0008"));
        } finally {
            Datasets.release(out);
        }

        assertThat(read(engine, db, CHINESE, Map.of(), run)).containsEntry(1, "你好");
        assertThat(read(engine, db, EMOJI, Map.of(), run)).containsEntry(1, "ok 😀");
    }

    @ParameterizedTest(name = "MySQL {0}")
    @ValueSource(strings = {"8.0", "8.4"})
    void fitsFourByteCharactersIntoAUtf8Column(String version, TestkitEngine engine) throws Exception {
        MySql db = new MySql(version);
        db.drop(EMOJI);
        db.execute(
                "CREATE TABLE charsets.emoji (id INT PRIMARY KEY, name VARCHAR(20)) CHARACTER SET utf8mb4",
                "INSERT INTO charsets.emoji VALUES (1, 'ok 😀'), (2, 'plain')");
        for (String policy : List.of("replace", "skip", "fail")) {
            db.drop(NARROW);
            db.execute("CREATE TABLE charsets.narrow (id INT PRIMARY KEY, name VARCHAR(20)) CHARACTER SET utf8mb3");
            Map<String, Object> sink = new HashMap<>(db.options(NARROW));
            sink.put("charset.on-error", policy);
            TestJob job = TestJob.named("narrow")
                    .source(new MySqlSourceFactory(), db.options(EMOJI))
                    .sink(new MySqlSinkFactory(), sink)
                    .env("dirty", Map.of("policy", "skip"));
            assertThat(job.plan().warnings())
                    .anyMatch(w -> w.contains("column name is utf8mb3") && w.contains("charset.on-error (" + policy));
            TestRun run = engine.run(job).requireSuccess();
            Map<Integer, String> written = new TreeMap<>();
            try (Connection connection = db.connect();
                    Statement statement = connection.createStatement();
                    ResultSet rs = statement.executeQuery("SELECT id, name FROM charsets.narrow")) {
                while (rs.next()) {
                    written.put(rs.getInt(1), rs.getString(2));
                }
            }
            switch (policy) {
                case "replace" -> {
                    assertThat(written).containsEntry(1, "ok ?").containsEntry(2, "plain");
                    assertThat(run.metrics().node("out"))
                            .hasValueSatisfying(n -> assertThat(n.counters()).containsEntry("charsetReplacements", 1L));
                }
                case "skip" -> assertThat(written).containsEntry(1, "ok ");
                default -> {
                    assertThat(written).doesNotContainKey(1).containsEntry(2, "plain");
                    assertThat(run.metrics().rowsDirty()).isEqualTo(1);
                }
            }
        }
    }
}
