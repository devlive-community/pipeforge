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
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.core.plan.JobPlan;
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

/** Tables the MySQL sink creates: key, NOT NULL, comments, utf8mb4, table options and type hints. */
class MySqlTableCreationTest {

    static final TableId ORDERS = TableId.of("shop", "orders");

    @BeforeAll
    static void docker() {
        Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");
    }

    static CatalogTable orders() {
        return new CatalogTable(
                ORDERS,
                List.of(
                        Column.of("id", DataTypes.INT64().notNull()).withComment("the order's id"),
                        Column.of("customer", DataTypes.STRING(40).notNull()),
                        Column.of("amount", DataTypes.DECIMAL(12, 2)),
                        Column.of("note", DataTypes.STRING()).withComment("free text, 😀 too")),
                List.of("id"),
                List.of(),
                Map.of(),
                "orders of the shop");
    }

    static TestJob job(MySql mysql, String in, Map<String, Object> extra) {
        Map<String, Object> options = new HashMap<>(mysql.options(ORDERS));
        options.putAll(extra);
        return TestJob.named("create-orders")
                .source(TestkitConnectors.rows(), Map.of("dataset", in))
                .sink(new MySqlSinkFactory(), options);
    }

    static String showCreate(MySql mysql) throws Exception {
        try (Connection connection = mysql.connect();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SHOW CREATE TABLE `shop`.`orders`")) {
            rs.next();
            return rs.getString(2);
        }
    }

    @ParameterizedTest(name = "MySQL {0}")
    @ValueSource(strings = {"8.0", "8.4"})
    void createsAMissingTableWithItsKeyCommentsAndUtf8mb4(String version) throws Exception {
        MySql mysql = new MySql(version);
        mysql.drop(ORDERS);
        TestTable table = TestData.rows("orders", orders(), 50, 3);
        String in = Datasets.input(table);
        try (TestkitEngine engine = new TestkitEngine()) {
            TestJob job = job(mysql, in, Map.of("create-table-options", Map.of("row_format", "DYNAMIC")));
            var plan = job.plan().node("out").orElseThrow().saveModes().get(0);
            assertThat(plan.exists()).isFalse();
            assertThat(plan.statements().get(0).text())
                    .startsWith("CREATE TABLE `shop`.`orders` (\n  `id` BIGINT NOT NULL COMMENT 'the order''s id',")
                    .contains("`note` LONGTEXT COMMENT 'free text, 😀 too'")
                    .endsWith(
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 ROW_FORMAT=DYNAMIC COMMENT='orders of the shop'");
            engine.run(job).requireSuccess().requireReconciled();

            String created = showCreate(mysql);
            assertThat(created)
                    .contains("`id` bigint NOT NULL COMMENT 'the order''s id'")
                    .contains("`customer` varchar(40)")
                    .contains("`amount` decimal(12,2)")
                    .contains("`note` longtext")
                    .contains("PRIMARY KEY (`id`)")
                    .contains("CHARSET=utf8mb4")
                    .contains("ROW_FORMAT=DYNAMIC")
                    .contains("COMMENT='orders of the shop'");
            assertThat(mysql.rows(table.table())).hasSize(50);
            assertThat(job(mysql, in, Map.of())
                            .plan()
                            .node("out")
                            .orElseThrow()
                            .saveModes()
                            .get(0)
                            .statements())
                    .as("the next run keeps the table")
                    .isEmpty();
        } finally {
            Datasets.release(in);
            mysql.drop(ORDERS);
        }
    }

    @ParameterizedTest(name = "MySQL {0}")
    @ValueSource(strings = {"8.4"})
    void typeHintsChooseColumnTypesAndAnUnboundedKeyIsAWarning(String version) throws Exception {
        MySql mysql = new MySql(version);
        mysql.drop(ORDERS);
        CatalogTable byName = CatalogTable.of(
                        ORDERS,
                        List.of(Column.of("code", DataTypes.STRING().notNull()), Column.of("note", DataTypes.STRING())))
                .withPrimaryKey("code");
        String in = Datasets.input(TestData.rows("codes", byName, 5, 1));
        try {
            JobPlan unbounded = job(mysql, in, Map.of()).plan();
            assertThat(unbounded.warnings())
                    .anyMatch(w -> w.contains("key column 'code' would be created as LONGTEXT"));
            JobPlan hinted = job(
                            mysql,
                            in,
                            Map.of(
                                    "type-hints.columns",
                                    Map.of("shop.orders.code", "VARCHAR(64)"),
                                    "type.lossy",
                                    "warn"))
                    .plan();
            assertThat(hinted.warnings())
                    .noneMatch(w -> w.contains("key column"))
                    .anyMatch(w -> w.contains("'code'") && w.contains("STRING(64)"));
            assertThat(hinted.node("out")
                            .orElseThrow()
                            .saveModes()
                            .get(0)
                            .statements()
                            .get(0)
                            .text())
                    .contains("`code` VARCHAR(64) NOT NULL");
            try (TestkitEngine engine = new TestkitEngine()) {
                engine.run(job(
                                mysql,
                                in,
                                Map.of(
                                        "type-hints.columns",
                                        Map.of("shop.orders.code", "VARCHAR(64)"),
                                        "type.lossy",
                                        "warn")))
                        .requireSuccess();
            }
            assertThat(showCreate(mysql)).contains("`code` varchar(64) NOT NULL");
        } finally {
            Datasets.release(in);
            mysql.drop(ORDERS);
        }
    }
}
