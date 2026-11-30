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
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.testkit.TestJob;
import org.devlive.pipeforge.testkit.TestkitEngine;
import org.devlive.pipeforge.testkit.connector.Datasets;
import org.devlive.pipeforge.testkit.connector.TestkitConnectors;
import org.devlive.pipeforge.testkit.data.TestData;
import org.devlive.pipeforge.testkit.data.TestTable;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.DockerClientFactory;

/**
 * Tables the PostgreSQL sink creates: text or varchar(n), timestamptz, arrays, names in the case the
 * input has them, comments and storage parameters.
 */
class PostgresTableCreationTest {

    static final TableId ORDERS = TableId.of("dw", "Orders");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    static CatalogTable orders() {
        return new CatalogTable(
                ORDERS,
                List.of(
                        Column.of("id", DataTypes.INT64().notNull()).withComment("the order's id"),
                        Column.of("CustomerName", DataTypes.STRING(40)),
                        Column.of("note", DataTypes.STRING()).withComment("free text, 😀 too"),
                        Column.of("paid_at", DataTypes.TIMESTAMP_LTZ(6)),
                        Column.of("tags", DataTypes.ARRAY(DataTypes.INT32()))),
                List.of("id"),
                List.of(),
                Map.of(),
                "orders of the shop");
    }

    static String one(Postgres postgres, String query) throws Exception {
        try (Connection connection = postgres.connect();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(query)) {
            rs.next();
            return rs.getString(1);
        }
    }

    @ParameterizedTest(name = "PostgreSQL {0}")
    @ValueSource(strings = {"14", "16", "17"})
    void createsAMissingTableWithItsTypesCaseCommentsAndStorageParameters(String version) throws Exception {
        Postgres postgres = new Postgres(version);
        postgres.drop(ORDERS);
        TestTable table = TestData.rows("orders", orders(), 40, 5);
        String in = Datasets.input(table);
        Map<String, Object> options = new HashMap<>(postgres.options(ORDERS));
        options.put("create-table-options", Map.of("fillfactor", "70"));
        try (TestkitEngine engine = new TestkitEngine()) {
            TestJob job = TestJob.named("create-orders")
                    .source(TestkitConnectors.rows(), Map.of("dataset", in))
                    .sink(new PostgresSinkFactory(), options);
            var plan = job.plan().node("out").orElseThrow().saveModes().get(0);
            assertThat(plan.statements()).hasSize(4);
            assertThat(plan.statements().get(0).text())
                    .startsWith("CREATE TABLE \"dw\".\"Orders\" (\n  \"id\" bigint NOT NULL,\n"
                            + "  \"CustomerName\" varchar(40),\n  \"note\" text,\n  \"paid_at\" timestamptz(6),\n"
                            + "  \"tags\" int4[],\n  PRIMARY KEY (\"id\")\n)")
                    .endsWith("WITH (fillfactor = 70)");
            engine.run(job).requireSuccess().requireReconciled();

            assertThat(postgres.columnTypes(ORDERS))
                    .containsExactly(
                            Map.entry("id", "bigint"),
                            Map.entry("CustomerName", "varchar(40)"),
                            Map.entry("note", "text"),
                            Map.entry("paid_at", "timestamptz(6)"),
                            Map.entry("tags", "int4[]"));
            assertThat(one(postgres, "SELECT obj_description('\"dw\".\"Orders\"'::regclass, 'pg_class')"))
                    .isEqualTo("orders of the shop");
            assertThat(one(postgres, "SELECT col_description('\"dw\".\"Orders\"'::regclass, 3)"))
                    .isEqualTo("free text, 😀 too");
            assertThat(one(
                            postgres,
                            "SELECT array_to_string(reloptions, ',') FROM pg_class WHERE oid ="
                                    + " '\"dw\".\"Orders\"'::regclass"))
                    .isEqualTo("fillfactor=70");
            assertThat(one(postgres, "SELECT count(*) FROM \"dw\".\"Orders\"")).isEqualTo("40");
            assertThat(job.plan().node("out").orElseThrow().saveModes().get(0).statements())
                    .as("the next run keeps the table, found in the case it was created in")
                    .isEmpty();
        } finally {
            Datasets.release(in);
            postgres.drop(ORDERS);
        }
    }
}
