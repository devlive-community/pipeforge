/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.mysql;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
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

/** The rows of MySQL tables: InnoDB's estimate in information_schema, or counted with pre-count. */
class MySqlRowCountTest {

    static final TableId A = TableId.of("counted", "a");
    static final TableId B = TableId.of("counted", "b");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    static JdbcSource source(MySql mysql, Map<String, Object> extra) {
        Map<String, Object> options = new HashMap<>(mysql.options(A));
        options.remove("table");
        options.put("tables.include", List.of("counted\\..*"));
        options.putAll(extra);
        MySqlDialect dialect = MySqlSourceFactory.DIALECT;
        return new JdbcSource(JdbcSourceConfig.of(ReadonlyConfig.of(options), dialect, "src"), dialect);
    }

    @ParameterizedTest(name = "MySQL {0}")
    @ValueSource(strings = {"8.0", "8.4"})
    void estimatesFromTheStatisticsAndCountsWithPreCount(String version) throws Exception {
        MySql mysql = new MySql(version);
        mysql.drop(A);
        mysql.drop(B);
        mysql.execute(
                "CREATE TABLE counted.a (id BIGINT PRIMARY KEY, name VARCHAR(100))",
                "CREATE TABLE counted.b (id BIGINT PRIMARY KEY, name VARCHAR(100))",
                "SET SESSION cte_max_recursion_depth = 10000",
                "INSERT INTO counted.a WITH RECURSIVE n (i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 2000)"
                        + " SELECT i, REPEAT('a', 40) FROM n",
                "INSERT INTO counted.b VALUES (1, 'b1'), (2, 'b2'), (3, 'b3')",
                "ANALYZE TABLE counted.a, counted.b");
        try (Connection connection = mysql.connect()) {
            assertThat(MySqlSourceFactory.DIALECT.estimatedRows(connection, A).orElseThrow())
                    .as("InnoDB samples pages: an estimate")
                    .isBetween(1_000L, 4_000L);
        }
        JdbcSource estimated = source(mysql, Map.of());
        assertThat(estimated.estimatedRowCount()).isBetween(1_000L, 4_000L);
        assertThat(estimated.rowCountSource()).isEqualTo(RowCountSource.STATISTICS);

        JdbcSource counted = source(mysql, Map.of("pre-count", true));
        assertThat(counted.estimatedRowCount()).isEqualTo(2_003);
        assertThat(counted.rowCountSource()).isEqualTo(RowCountSource.PRECOUNT);
    }
}
