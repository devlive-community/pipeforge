/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.mysql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.BatchUpdateException;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.type.DataType;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.connector.jdbc.JdbcColumn;
import org.devlive.pipeforge.connector.jdbc.JdbcConnectionConfig;
import org.devlive.pipeforge.connector.jdbc.JdbcErrorKind;
import org.devlive.pipeforge.connector.jdbc.JdbcTypeSettings;
import org.junit.jupiter.api.Test;

class MySqlDialectTest {

    private static final MySqlDialect DIALECT = new MySqlDialect();

    private static DataType type(String name, int sqlType, int size, int scale) {
        return logicalOf(DIALECT, new JdbcColumn("c", sqlType, name, size, scale, true));
    }

    @Test
    void quotesWithBackticksAndTakesTheDatabaseAsCatalog() {
        assertThat(DIALECT.quote("order")).isEqualTo("`order`");
        assertThat(DIALECT.quote("a`b")).isEqualTo("`a``b`");
        assertThat(DIALECT.quote(TableId.parse("shop.orders"))).isEqualTo("`shop`.`orders`");
        assertThat(DIALECT.quote(TableId.of("orders"))).isEqualTo("`orders`");
        assertThat(DIALECT.catalogAndSchema(TableId.parse("shop.orders"))).containsExactly("shop", null);
        assertThat(DIALECT.insertStatement(TableId.parse("shop.orders"), List.of("id", "name")))
                .isEqualTo("INSERT INTO `shop`.`orders` (`id`, `name`) VALUES (?, ?)");
        assertThat(DIALECT.minMaxQuery(TableId.parse("shop.orders"), "id"))
                .isEqualTo("SELECT MIN(`id`), MAX(`id`) FROM `shop`.`orders`");
    }

    @Test
    void widensUnsignedIntegersAndMapsMySqlTypes() {
        assertThat(type("TINYINT UNSIGNED", Types.TINYINT, 3, 0)).isEqualTo(DataTypes.INT16());
        assertThat(type("SMALLINT UNSIGNED", Types.SMALLINT, 5, 0)).isEqualTo(DataTypes.INT32());
        assertThat(type("MEDIUMINT", Types.INTEGER, 7, 0)).isEqualTo(DataTypes.INT32());
        assertThat(type("MEDIUMINT UNSIGNED", Types.INTEGER, 8, 0)).isEqualTo(DataTypes.INT32());
        assertThat(type("INT UNSIGNED", Types.INTEGER, 10, 0)).isEqualTo(DataTypes.INT64());
        assertThat(type("BIGINT UNSIGNED", Types.BIGINT, 20, 0)).isEqualTo(DataTypes.DECIMAL(20, 0));
        assertThat(type("YEAR", Types.DATE, 4, 0)).isEqualTo(DataTypes.INT16());
        assertThat(type("BIT", Types.BIT, 1, 0)).as("one bit").isEqualTo(DataTypes.BOOLEAN());
        assertThat(type("BIT", Types.BIT, 8, 0)).isEqualTo(DataTypes.BYTES());
        assertThat(type("JSON", Types.LONGVARCHAR, 1_073_741_824, 0)).isEqualTo(DataTypes.JSON());
        assertThat(type("TIMESTAMP", Types.TIMESTAMP, 23, 3)).isEqualTo(DataTypes.TIMESTAMP_LTZ(3));
        assertThat(type("DATETIME", Types.TIMESTAMP, 26, 6)).isEqualTo(DataTypes.TIMESTAMP(6));
        assertThat(type("TIME", Types.TIME, 12, 3)).isEqualTo(DataTypes.TIME(3));
        assertThat(type("TIME", Types.TIME, 15, 0)).as("from the display size").isEqualTo(DataTypes.TIME(6));
        assertThat(type("TIME", Types.TIME, 8, 0)).isEqualTo(DataTypes.TIME(0));
        assertThat(type("DATETIME", Types.TIMESTAMP, 26, 0)).isEqualTo(DataTypes.TIMESTAMP(6));
        assertThat(type("TIMESTAMP", Types.TIMESTAMP, 19, 0)).isEqualTo(DataTypes.TIMESTAMP_LTZ(0));
        assertThat(type("INT", Types.INTEGER, 10, 0)).as("the rest is ANSI").isEqualTo(DataTypes.INT32());
        assertThat(logicalOf(DIALECT, new JdbcColumn("c", Types.INTEGER, "INT UNSIGNED", 10, 0, false)))
                .isEqualTo(DataTypes.INT64().notNull());
        org.devlive.pipeforge.api.table.Column unknown = DIALECT.types(JdbcTypeSettings.DEFAULT)
                .toLogical(new JdbcColumn("c", Types.BINARY + 1000, "GEOMETRY", 0, 0, true));
        assertThat(unknown.type())
                .as("a type the dialect does not know is read as its text")
                .isEqualTo(DataTypes.STRING());
        assertThat(org.devlive.pipeforge.api.type.NativeTypes.isUnsupported(unknown))
                .isTrue();
    }

    @Test
    void classifiesByMySqlErrorCodes() {
        assertThat(DIALECT.classify(new SQLException("lock wait", "HY000", 1205)))
                .isEqualTo(JdbcErrorKind.TRANSIENT);
        assertThat(DIALECT.classify(new SQLException("deadlock", "40001", 1213)))
                .isEqualTo(JdbcErrorKind.TRANSIENT);
        assertThat(DIALECT.classify(new SQLException("gone away", "HY000", 2006)))
                .isEqualTo(JdbcErrorKind.CONNECTION);
        assertThat(DIALECT.classify(new SQLException("denied", "28000", 1045))).isEqualTo(JdbcErrorKind.AUTH);
        assertThat(DIALECT.classify(new SQLException("no table", "42S02", 1146)))
                .isEqualTo(JdbcErrorKind.NOT_FOUND);
        assertThat(DIALECT.classify(new SQLException("incorrect value", "HY000", 1366)))
                .isEqualTo(JdbcErrorKind.DATA);
        assertThat(DIALECT.classify(new SQLException("duplicate", "23000", 1062)))
                .isEqualTo(JdbcErrorKind.DATA);
        assertThat(DIALECT.classify(new SQLException("syntax", "42000", 1064))).isEqualTo(JdbcErrorKind.OTHER);
        assertThat(DIALECT.classify(new SQLException("comms", "08S01", 0)))
                .as("by SQLState")
                .isEqualTo(JdbcErrorKind.CONNECTION);
        BatchUpdateException batch = new BatchUpdateException("batch", "HY000", 0, new int[0]);
        batch.setNextException(new SQLException("too long", "22001", 1406));
        assertThat(DIALECT.classify(batch)).isEqualTo(JdbcErrorKind.DATA);
    }

    @Test
    void setsDriverDefaultsAndRefusesUnsafeProperties() {
        JdbcConnectionConfig config = JdbcConnectionConfig.of(
                ReadonlyConfig.of(Map.of("url", "jdbc:mysql://db/shop", "jdbc.properties.characterEncoding", "GBK")),
                DIALECT,
                "src");
        assertThat(config.properties())
                .containsEntry("rewriteBatchedStatements", "true")
                .containsEntry("yearIsDateType", "false")
                .containsEntry("connectionTimeZone", "UTC")
                .as("the user wins")
                .containsEntry("characterEncoding", "GBK");
        for (String key : List.of("allowLoadLocalInfile", "allowUrlInLocalInfile", "autoReconnect")) {
            assertThatThrownBy(() -> JdbcConnectionConfig.of(
                            ReadonlyConfig.of(Map.of("url", "jdbc:mysql://db/shop", "jdbc.properties." + key, "true")),
                            DIALECT,
                            "src"))
                    .isInstanceOfSatisfying(PipeForgeException.class, e -> assertThat(e.code())
                            .isEqualTo(ErrorCode.NATIVE_KEY_CONTROLLED));
        }
    }

    @Test
    void theSourceReadsOverTheBinaryProtocol() {
        Map<String, String> reading = JdbcConnectionConfig.of(
                        ReadonlyConfig.of(Map.of("url", "jdbc:mysql://db/shop")), MySqlDialect.forReading(), "src")
                .properties();
        assertThat(reading).containsEntry("useServerPrepStmts", "true").containsEntry("connectionTimeZone", "UTC");
        assertThat(DIALECT.defaultProperties()).doesNotContainKey("useServerPrepStmts");
        assertThat(JdbcConnectionConfig.of(
                                ReadonlyConfig.of(Map.of(
                                        "url", "jdbc:mysql://db/shop", "jdbc.properties.useServerPrepStmts", "false")),
                                MySqlDialect.forReading(),
                                "src")
                        .properties())
                .as("the user wins")
                .containsEntry("useServerPrepStmts", "false");
        assertThat(new MySqlSourceFactory().identifier()).isEqualTo("jdbc-mysql");
    }

    @Test
    void namesTablesByDatabaseAndLeavesOutTheSystemDatabases() {
        assertThat(DIALECT.tableId("shop", null, "orders")).isEqualTo(TableId.of("shop", "orders"));
        assertThat(DIALECT.tableId(null, null, "orders")).isEqualTo(TableId.of("orders"));
        assertThat(DIALECT.systemSchemas())
                .containsExactlyInAnyOrder("INFORMATION_SCHEMA", "MYSQL", "PERFORMANCE_SCHEMA", "SYS");
    }

    static DataType logicalOf(org.devlive.pipeforge.connector.jdbc.JdbcDialect dialect, JdbcColumn column) {
        return dialect.types(JdbcTypeSettings.DEFAULT).toLogical(column).type();
    }

    @org.junit.jupiter.api.Test
    void doesWhatItsTypeMappingTableSays() {
        org.devlive.pipeforge.api.type.TypeMappingTable table =
                org.devlive.pipeforge.connector.jdbc.JdbcTypeMappings.load(MySqlDialectTest.class.getClassLoader());
        assertThat(table.dialect()).isEqualTo(DIALECT.name());
        assertThat(table.read()).hasSizeGreaterThan(10);
        assertThat(table.write()).hasSizeGreaterThan(10);
        assertThat(org.devlive.pipeforge.connector.jdbc.JdbcTypeMappings.mismatches(DIALECT, table))
                .isEmpty();
    }

    @Test
    void createsTablesWithCommentsUtf8mb4AndTheTableOptionsGiven() {
        var table = new org.devlive.pipeforge.connector.jdbc.JdbcTableDefinition(
                org.devlive.pipeforge.api.row.TableId.of("shop", "orders"),
                java.util.List.of(
                        new org.devlive.pipeforge.connector.jdbc.JdbcTableDefinition.ColumnDefinition(
                                "id", "BIGINT", false, "the order's id"),
                        new org.devlive.pipeforge.connector.jdbc.JdbcTableDefinition.ColumnDefinition(
                                "paid_at", "TIMESTAMP(6)", true, null),
                        new org.devlive.pipeforge.connector.jdbc.JdbcTableDefinition.ColumnDefinition(
                                "note", "VARCHAR(255)", true, "a \\ b")),
                java.util.List.of("id"),
                "orders, 2026",
                java.util.Map.of("row_format", "DYNAMIC", "collate", "utf8mb4_bin", "engine", "MyISAM"));
        assertThat(DIALECT.createTable(table))
                .containsExactly("CREATE TABLE `shop`.`orders` (\n"
                        + "  `id` BIGINT NOT NULL COMMENT 'the order''s id',\n"
                        + "  `paid_at` TIMESTAMP(6) NULL,\n"
                        + "  `note` VARCHAR(255) COMMENT 'a \\\\ b',\n"
                        + "  PRIMARY KEY (`id`)\n"
                        + ") ENGINE=MyISAM DEFAULT CHARSET=utf8mb4 DEFAULT COLLATE=utf8mb4_bin ROW_FORMAT=DYNAMIC"
                        + " COMMENT='orders, 2026'");
        assertThat(DIALECT.checkTableOptions(java.util.Map.of("engine", "InnoDB")))
                .isNull();
        assertThat(DIALECT.checkTableOptions(java.util.Map.of("comment", "x"))).contains("comment");
        assertThat(DIALECT.checkTableOptions(java.util.Map.of("engine; DROP", "x")))
                .contains("not the name");
        assertThat(DIALECT.literal("it's \\")).isEqualTo("'it''s \\\\'");
    }
}
