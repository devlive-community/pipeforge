/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.capability.SupportsRowCount.RowCountSource;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.connector.jdbc.JdbcSource;
import org.devlive.pipeforge.connector.jdbc.JdbcSourceConfig;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.DockerClientFactory;

/**
 * The rows of PostgreSQL tables: {@code pg_class.reltuples} once analyzed, unknown before, or
 * counted with pre-count.
 */
class PostgresRowCountTest {

    static final TableId A = TableId.of("counted", "a");
    static final TableId B = TableId.of("counted", "b");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    static JdbcSource source(Postgres postgres, Map<String, Object> extra) {
        Map<String, Object> options = new HashMap<>(postgres.options(A));
        options.remove("table");
        options.put("tables.include", List.of("counted\\..*"));
        options.putAll(extra);
        PostgresDialect dialect = PostgresSourceFactory.DIALECT;
        return new JdbcSource(JdbcSourceConfig.of(ReadonlyConfig.of(options), dialect, "src"), dialect);
    }

    @ParameterizedTest(name = "PostgreSQL {0}")
    @ValueSource(strings = {"14", "16", "17"})
    void estimatesOnceAnalyzedAndCountsWithPreCount(String version) throws Exception {
        Postgres postgres = new Postgres(version);
        postgres.drop(A);
        postgres.drop(B);
        postgres.execute(
                "CREATE TABLE counted.a (id bigint PRIMARY KEY, name text)",
                "CREATE TABLE counted.b (id bigint PRIMARY KEY, name text)",
                "INSERT INTO counted.a SELECT i, 'a' || i FROM generate_series(1, 2000) i",
                "INSERT INTO counted.b VALUES (1, 'b1'), (2, 'b2'), (3, 'b3')");
        assertThat(source(postgres, Map.of()).estimatedRowCount())
                .as("never analyzed: the progress goes by splits")
                .isEqualTo(-1);

        postgres.execute("ANALYZE counted.a", "ANALYZE counted.b");
        JdbcSource estimated = source(postgres, Map.of());
        assertThat(estimated.estimatedRowCount()).isEqualTo(2_003);
        assertThat(estimated.rowCountSource()).isEqualTo(RowCountSource.STATISTICS);

        JdbcSource counted = source(postgres, Map.of("pre-count", true));
        assertThat(counted.estimatedRowCount()).isEqualTo(2_003);
        assertThat(counted.rowCountSource()).isEqualTo(RowCountSource.PRECOUNT);
    }
}
