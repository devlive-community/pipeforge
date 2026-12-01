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
import java.util.Map;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.TestkitExtension;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.DockerClientFactory;

/**
 * Large objects on MySQL: TEXT and LONGBLOB values read as streams, spilled by the engine, and
 * written as streams into another table, up to a BLOB of 100MB; the copy is the same as the
 * original.
 */
@ExtendWith(TestkitExtension.class)
class MySqlLargeObjectTest {

    static final TableId FILES = TableId.of("lobs", "files");
    static final TableId COPY = TableId.of("lobs", "copy");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    static String digest(MySql db, String sql) throws Exception {
        try (Connection connection = db.connect();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    void copies(String version, TestkitEngine engine, int blobMegabytes) throws Exception {
        MySql db = new MySql(version);
        db.drop(FILES);
        db.drop(COPY);
        // statements as large as the values; new connections take it
        db.execute("SET GLOBAL max_allowed_packet = 268435456");
        db.execute(
                "CREATE TABLE lobs.files (id INT PRIMARY KEY, body LONGTEXT CHARACTER SET utf8mb4, data LONGBLOB)",
                "CREATE TABLE lobs.copy (id INT PRIMARY KEY, body LONGTEXT CHARACTER SET utf8mb4, data LONGBLOB)",
                "INSERT INTO lobs.files VALUES (1, CONCAT('数据', REPEAT('x', 2 * 1024 * 1024)), X'0102'),"
                        + " (2, 'small', REPEAT(X'AB', " + blobMegabytes + " * 1024 * 1024))");
        Map<String, Object> sink = new HashMap<>(db.options(COPY));
        sink.put("batch-bytes", 4 * 1024 * 1024);
        engine.run(TestJob.named("copy")
                        .source(new MySqlSourceFactory(), db.options(FILES))
                        .sink(new MySqlSinkFactory(), sink))
                .requireSuccess();
        String sums = "SELECT CONCAT(COUNT(*), ':', SUM(LENGTH(body)), ':', SUM(LENGTH(data)), ':',"
                + " MD5(GROUP_CONCAT(MD5(body), MD5(data) ORDER BY id))) FROM ";
        assertThat(digest(db, sums + "lobs.copy"))
                .as("the copy has the same values")
                .isEqualTo(digest(db, sums + "lobs.files"))
                .startsWith("2:");
        db.drop(FILES);
        db.drop(COPY);
    }

    @ParameterizedTest(name = "MySQL {0}")
    @ValueSource(strings = {"8.0", "8.4"})
    void copiesLargeTextAndBlobs(String version, TestkitEngine engine) throws Exception {
        copies(version, engine, 3);
    }

    @ParameterizedTest(name = "MySQL {0}")
    @ValueSource(strings = {"8.4"})
    void copiesABlobOf100Megabytes(String version, TestkitEngine engine) throws Exception {
        copies(version, engine, 100);
    }
}
