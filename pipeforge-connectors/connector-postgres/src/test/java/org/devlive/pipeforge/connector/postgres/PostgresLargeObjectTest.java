/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.postgres;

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
 * Large objects on PostgreSQL: text and bytea values above the engine's inline threshold read as
 * streams, kept on disk while they travel, and written into another table; the copy is the same.
 */
@ExtendWith(TestkitExtension.class)
class PostgresLargeObjectTest {

    static final TableId FILES = TableId.of("lobs", "files");
    static final TableId COPY = TableId.of("lobs", "copy");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    static String digest(Postgres db, String table) throws Exception {
        try (Connection connection = db.connect();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT count(*) || ':' || sum(length(body)) || ':'"
                        + " || sum(length(data)) || ':' || md5(string_agg(md5(body) || md5(data), ',' ORDER BY id))"
                        + " FROM " + table)) {
            rs.next();
            return rs.getString(1);
        }
    }

    @ParameterizedTest(name = "PostgreSQL {0}")
    @ValueSource(strings = {"14", "16", "17"})
    void copiesLargeTextAndBytea(String version, TestkitEngine engine) throws Exception {
        Postgres db = new Postgres(version);
        db.drop(FILES);
        db.drop(COPY);
        db.execute(
                "CREATE TABLE lobs.files (id int PRIMARY KEY, body text, data bytea)",
                "CREATE TABLE lobs.copy (id int PRIMARY KEY, body text, data bytea)",
                "INSERT INTO lobs.files VALUES (1, '数据' || repeat('x', 2 * 1024 * 1024), '\\x0102'),"
                        + " (2, 'small', decode(repeat('ab', 3 * 1024 * 1024), 'hex'))");
        Map<String, Object> sink = new HashMap<>(db.options(COPY));
        sink.put("batch-bytes", 4 * 1024 * 1024);
        engine.run(TestJob.named("copy")
                        .source(new PostgresSourceFactory(), db.options(FILES))
                        .sink(new PostgresSinkFactory(), sink))
                .requireSuccess();
        assertThat(digest(db, "lobs.copy")).isEqualTo(digest(db, "lobs.files")).startsWith("2:");
    }
}
