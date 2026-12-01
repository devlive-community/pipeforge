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
 * The PostgreSQL sink writing many tables into {@code ods.${schema}_${table}}: each target created
 * from its input on the first run, and a table the role may not insert into left out under {@code
 * skip}.
 */
@ExtendWith(TestkitExtension.class)
class PostgresSinkManyTablesTest {

    static final List<TestTable> TABLES = TestData.multiTables();

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    /** {@code testkit.items_orders} goes into {@code ods.testkit_items_orders}. */
    static TableId ods(TestTable table) {
        TableId input = table.table().id();
        return TableId.of("ods", input.database() + "_" + input.table());
    }

    static TestRun write(TestkitEngine engine, Postgres postgres, Map<String, Object> extra) {
        Map<String, Object> options = new HashMap<>(postgres.options(TableId.of("ods", "${schema}_${table}")));
        options.putAll(extra);
        List<String> inputs = TABLES.stream().map(Datasets::input).toList();
        try {
            return engine.run(TestJob.named("ods")
                    .source(TestkitConnectors.rows(), Map.of("dataset", String.join(",", inputs), "splits", 4))
                    .sink(new PostgresSinkFactory(), options)
                    .parallelism(2));
        } finally {
            inputs.forEach(Datasets::release);
        }
    }

    @ParameterizedTest(name = "PostgreSQL {0}")
    @ValueSource(strings = {"14", "16", "17"})
    void createsEachTargetAndWritesItsRows(String version, TestkitEngine engine) throws Exception {
        Postgres postgres = new Postgres(version);
        for (TestTable table : TABLES) {
            postgres.drop(ods(table));
        }
        TestRun run = write(engine, postgres, Map.of("max-open-tables", 1, "batch-size", 16))
                .requireSuccess()
                .requireReconciled();
        for (TestTable table : TABLES) {
            assertThat(postgres.columnTypes(ods(table)))
                    .as("created from %s", table.table().id())
                    .containsOnlyKeys(table.table().columnNames());
            assertThat(postgres.rows(table.table().withId(ods(table))))
                    .hasSize(table.rows().size());
            assertThat(run.metrics().table("out", table.table().id().toQualifiedName()))
                    .hasValueSatisfying(t -> {
                        assertThat(t.rows()).isEqualTo(table.rows().size());
                        assertThat(t.state()).isEqualTo(TableMetrics.State.FINISHED);
                    });
        }
    }

    @ParameterizedTest(name = "PostgreSQL {0}")
    @ValueSource(strings = {"14", "16", "17"})
    void underSkipATableTheRoleMayNotWriteIsLeftOut(String version, TestkitEngine engine) throws Exception {
        Postgres postgres = new Postgres(version);
        for (TestTable table : TABLES) {
            postgres.drop(ods(table));
            postgres.create(table.table().withId(ods(table)), List.of());
        }
        TestTable refused = TABLES.get(0);
        TestTable people = TABLES.get(1);
        postgres.execute(
                "DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'writer') THEN"
                        + " CREATE ROLE writer LOGIN PASSWORD 'wr1ter'; END IF; END $$",
                "GRANT USAGE ON SCHEMA ods TO writer",
                "GRANT SELECT ON ALL TABLES IN SCHEMA ods TO writer",
                "REVOKE INSERT ON ALL TABLES IN SCHEMA ods FROM writer",
                "GRANT INSERT ON " + PostgresSinkFactory.DIALECT.quote(ods(people)) + ", "
                        + PostgresSinkFactory.DIALECT.quote(ods(TABLES.get(2))) + " TO writer");
        Map<String, Object> writer = Map.of("username", "writer", "password", "wr1ter");

        Map<String, Object> skipping = new HashMap<>(writer);
        skipping.put("table.failure-policy", "skip");
        TestRun run = write(engine, postgres, skipping).requireSuccess();
        assertThat(postgres.rows(refused.table().withId(ods(refused)))).isEmpty();
        assertThat(postgres.rows(people.table().withId(ods(people))))
                .hasSize(people.rows().size());
        assertThat(run.metrics().table("out", refused.table().id().toQualifiedName()))
                .hasValueSatisfying(t -> {
                    assertThat(t.state()).isEqualTo(TableMetrics.State.SKIPPED);
                    assertThat(t.errorMessage()).contains("permission denied");
                });

        assertThat(write(engine, postgres, writer).status())
                .as("table.failure-policy: fail by default")
                .isEqualTo(JobStatus.FAILED);
    }
}
