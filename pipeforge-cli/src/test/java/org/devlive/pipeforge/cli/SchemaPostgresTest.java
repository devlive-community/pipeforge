/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * {@code schema mapping} and {@code schema ddl} with a sink that has save modes: the PostgreSQL
 * plugin, a table that exists and one that does not, a type hint and the mapping table.
 */
class SchemaPostgresTest {

    static final Path POSTGRES_PLUGINS = Path.of("target/test-plugins-postgres");

    static PostgreSQLContainer server;

    @TempDir
    Path dir;

    @BeforeAll
    static void start() throws Exception {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
        server = new PostgreSQLContainer(DockerImageName.parse("postgres:16"))
                .withDatabaseName("dw")
                .withUsername("ann")
                .withPassword("s3cret");
        server.start();
        try (Connection connection = DriverManager.getConnection(server.getJdbcUrl(), "ann", server.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA dw");
            statement.execute("CREATE TABLE dw.kept (\"USER_ID\" bigint PRIMARY KEY, email varchar(100), note text)");
        }
    }

    @AfterAll
    static void stop() {
        if (server != null) {
            server.stop();
        }
    }

    static String job(String url) {
        return """
                version: 1
                name: users-to-postgres
                source:
                  - { id: src, type: fake, table: crm.users, columns: [id INT64 NOT NULL, email STRING(24), note STRING], primary-key: [id], rows: 3 }
                transform:
                  - id: tidy
                    type: field-mapper
                    mapping:
                      - { from: id, to: user_id }
                      - { from: email, expr: "LOWER(email)" }
                      - { from: note }
                sink:
                  - id: created
                    type: jdbc-postgres
                    url: %1$s
                    username: ann
                    password: s3cret
                    table: dw.users
                    type-hints.columns: { dw.users.note: varchar(500) }
                    type.lossy: warn
                  - id: kept
                    type: jdbc-postgres
                    inputs: [tidy]
                    url: %1$s
                    username: ann
                    password: s3cret
                    table: dw.kept
                    data-save-mode: TRUNCATE
                """
                .formatted(url);
    }

    @Test
    void showsTheMappingsAndStatementsOfTheSinks() throws Exception {
        Shell shell = new Shell(dir.resolve("work"));
        shell.variables.put(
                "PIPEFORGE_PLUGIN_PATH",
                Shell.PLUGINS.toAbsolutePath() + File.pathSeparator + POSTGRES_PLUGINS.toAbsolutePath());
        String url = server.getJdbcUrl();
        shell.file("jobs/users.yaml", job(url));

        Shell.Result mapping = shell.run("schema", "mapping", "-f", "jobs/users.yaml");
        assertThat(mapping.exit()).as(mapping.err()).isZero();
        shell.assertGolden("schema-mapping-postgres.txt", mapping.out());

        Shell.Result ddl = shell.run("schema", "ddl", "-f", "jobs/users.yaml", "--table", "dw.users");
        assertThat(ddl.exit()).as(ddl.err()).isZero();
        shell.assertGolden("schema-ddl-postgres.txt", ddl.out());
    }
}
