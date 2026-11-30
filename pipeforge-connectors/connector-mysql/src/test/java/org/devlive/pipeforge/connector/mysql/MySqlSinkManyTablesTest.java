/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.mysql;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.engine.api.JobStatus;
import org.devlive.pipeforge.engine.api.TableMetrics;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestRun;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.TestkitExtension;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.devlive.pipeforge.testkit.data.TestData;
import org.devlive.pipeforge.testkit.data.TestTable;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.DockerClientFactory;

/**
 * The MySQL sink writing many tables into {@code ods.${table}}: each target created from its input
 * on the first run, and a table the user may not insert into left out under {@code skip}.
 */
@ExtendWith(TestkitExtension.class)
class MySqlSinkManyTablesTest {

    static final List<TestTable> TABLES = TestData.multiTables();

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    static TableId ods(TestTable table) {
        return TableId.of("ods", table.table().id().table());
    }

    static TestRun write(TestkitEngine engine, MySql mysql, Map<String, Object> extra) {
        Map<String, Object> options = new HashMap<>(mysql.options(TableId.of("ods", "${table}")));
        options.putAll(extra);
        List<String> inputs = TABLES.stream().map(Datasets::input).toList();
        try {
            return engine.run(TestJob.named("ods")
                    .source(TestkitConnectors.rows(), Map.of("dataset", String.join(",", inputs), "splits", 4))
                    .sink(new MySqlSinkFactory(), options)
                    .parallelism(2));
        } finally {
            inputs.forEach(Datasets::release);
        }
    }

    @ParameterizedTest(name = "MySQL {0}")
    @ValueSource(strings = {"8.0", "8.4"})
    void createsEachTargetAndWritesItsRows(String version, TestkitEngine engine) throws Exception {
        MySql mysql = new MySql(version);
        for (TestTable table : TABLES) {
            mysql.drop(ods(table));
        }
        TestRun run = write(engine, mysql, Map.of("max-open-tables", 1, "batch-size", 16))
                .requireSuccess()
                .requireReconciled();
        for (TestTable table : TABLES) {
            assertThat(mysql.columnTypes(ods(table)))
                    .as("created from %s", table.table().id())
                    .containsOnlyKeys(table.table().columnNames());
            assertThat(mysql.rows(table.table().withId(ods(table))))
                    .hasSize(table.rows().size());
            assertThat(run.metrics().table("out", table.table().id().toQualifiedName()))
                    .hasValueSatisfying(t -> {
                        assertThat(t.rows()).isEqualTo(table.rows().size());
                        assertThat(t.state()).isEqualTo(TableMetrics.State.FINISHED);
                    });
        }
    }

    @ParameterizedTest(name = "MySQL {0}")
    @ValueSource(strings = {"8.0", "8.4"})
    void underSkipATableTheUserMayNotWriteIsLeftOut(String version, TestkitEngine engine) throws Exception {
        MySql mysql = new MySql(version);
        for (TestTable table : TABLES) {
            mysql.drop(ods(table));
            mysql.create(table.table().withId(ods(table)), List.of());
        }
        TestTable refused = TABLES.get(0);
        mysql.execute(
                "DROP USER IF EXISTS 'writer'@'%'",
                "CREATE USER 'writer'@'%' IDENTIFIED BY 'wr1ter'",
                "GRANT SELECT ON ods.* TO 'writer'@'%'",
                "GRANT SELECT ON shop.* TO 'writer'@'%'",
                "GRANT INSERT ON ods.items_people TO 'writer'@'%'",
                "GRANT INSERT ON ods.items_empty TO 'writer'@'%'");
        Map<String, Object> writer = Map.of("username", "writer", "password", "wr1ter");

        Map<String, Object> skipping = new HashMap<>(writer);
        skipping.put("table.failure-policy", "skip");
        TestRun run = write(engine, mysql, skipping).requireSuccess();
        assertThat(mysql.rows(refused.table().withId(ods(refused)))).isEmpty();
        TestTable people = TABLES.get(1);
        assertThat(mysql.rows(people.table().withId(ods(people))))
                .hasSize(people.rows().size());
        assertThat(run.metrics().table("out", refused.table().id().toQualifiedName()))
                .hasValueSatisfying(t -> {
                    assertThat(t.state()).isEqualTo(TableMetrics.State.SKIPPED);
                    assertThat(t.errorMessage()).containsIgnoringCase("denied");
                });

        assertThat(write(engine, mysql, writer).status())
                .as("table.failure-policy: fail by default")
                .isEqualTo(JobStatus.FAILED);
    }
}
