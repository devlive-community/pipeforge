/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.master.checkpoint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.devlive.pipeforge.engine.api.checkpoint.FileSystemCheckpointStorage;
import org.devlive.pipeforge.engine.rpc.CheckpointFiles;
import org.devlive.pipeforge.engine.rpc.checkpoint.proto.CheckpointMetadata;
import org.devlive.pipeforge.engine.rpc.checkpoint.proto.SchemaRegistrySnapshot;
import org.devlive.pipeforge.engine.rpc.checkpoint.proto.TableSchemaVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Fingerprints, versions and the schema check of a restore point. */
class SchemaRegistryTest {

    static final TableId ORDERS = TableId.of("shop", "orders");

    static CatalogTable orders() {
        return CatalogTable.of(
                        ORDERS,
                        List.of(
                                Column.of("id", DataTypes.INT64().notNull()),
                                Column.of("amount", DataTypes.DECIMAL(10, 2))))
                .withPrimaryKey("id");
    }

    @Test
    void theFingerprintIsTheStructureWithoutNamesCommentsAndOptions() {
        String fingerprint = TableSchemas.fingerprint(orders());
        assertThat(fingerprint).hasSize(64).matches("[0-9a-f]+");

        CatalogTable described = new CatalogTable(
                TableId.of("archive", "orders_2025"),
                List.of(
                        Column.of("id", DataTypes.INT64().notNull()).withComment("the order"),
                        Column.of("amount", DataTypes.DECIMAL(10, 2))),
                List.of("id"),
                List.of("id"),
                Map.of("native-type", "x"),
                "orders");
        assertThat(TableSchemas.fingerprint(described))
                .as("names, comments, options and partition keys are left out")
                .isEqualTo(fingerprint);

        assertThat(List.of(
                        orders().withColumns(List.of(
                                Column.of("id", DataTypes.INT64().notNull()),
                                Column.of("amount", DataTypes.DECIMAL(12, 2)))),
                        orders().withColumns(List.of(
                                Column.of("id", DataTypes.INT64()), Column.of("amount", DataTypes.DECIMAL(10, 2)))),
                        orders().withColumns(List.of(
                                Column.of("amount", DataTypes.DECIMAL(10, 2)),
                                Column.of("id", DataTypes.INT64().notNull()))),
                        CatalogTable.of(ORDERS, orders().columns()),
                        orders().withColumns(List.of(
                                Column.of("id", DataTypes.INT64().notNull()),
                                Column.of("total", DataTypes.DECIMAL(10, 2))))))
                .as("a type, its nullability, the column order, the primary key, a name")
                .extracting(TableSchemas::fingerprint)
                .doesNotContain(fingerprint)
                .doesNotHaveDuplicates();
    }

    @Test
    void theRegistryKeepsTheStructureAsJson() {
        assertThat(TableSchemas.json(orders()))
                .isEqualTo("{\"table\":\"shop.orders\",\"columns\":["
                        + "{\"name\":\"id\",\"type\":\"INT64\",\"nullable\":false,\"comment\":null},"
                        + "{\"name\":\"amount\",\"type\":\"DECIMAL(10, 2)\",\"nullable\":true,\"comment\":null}],"
                        + "\"primaryKey\":[\"id\"],\"partitionKeys\":[],\"comment\":null}");
        assertThat(TableSchemas.key("job", "src", SchemaRegistry.Side.SOURCE, "shop.orders"))
                .isEqualTo(TableSchemas.key("job", "src", SchemaRegistry.Side.SOURCE, "shop.orders"))
                .isNotEqualTo(TableSchemas.key("job", "src", SchemaRegistry.Side.SINK, "shop.orders"))
                .isNotEqualTo(TableSchemas.key("job", "src2", SchemaRegistry.Side.SOURCE, "shop.orders"));
    }

    @Test
    void aTableGetsANewVersionOnlyWhenItChanged() {
        SchemaRegistry registry = SchemaRegistry.inMemory();
        var source = new SchemaRegistry.Entry("src", SchemaRegistry.Side.SOURCE, orders());
        var sink = new SchemaRegistry.Entry("out", SchemaRegistry.Side.SINK, orders());
        Instant at = Instant.EPOCH;

        assertThat(registry.register("job", "r1", List.of(source, sink), at))
                .extracting(
                        SchemaRegistry.Version::side, SchemaRegistry.Version::table, SchemaRegistry.Version::version)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(SchemaRegistry.Side.SOURCE, "shop.orders", 1),
                        org.assertj.core.groups.Tuple.tuple(SchemaRegistry.Side.SINK, "shop.orders", 1));
        assertThat(registry.register("job", "r2", List.of(source), at))
                .singleElement()
                .extracting(SchemaRegistry.Version::version)
                .isEqualTo(1);

        var changed = new SchemaRegistry.Entry(
                "src",
                SchemaRegistry.Side.SOURCE,
                orders().withColumns(List.of(Column.of("id", DataTypes.INT64().notNull()))));
        assertThat(registry.register("job", "r3", List.of(changed, sink), at))
                .extracting(SchemaRegistry.Version::version)
                .containsExactly(2, 1);
        assertThat(registry.register("other", "r4", List.of(changed), at))
                .as("every job has its own registry")
                .extracting(SchemaRegistry.Version::version)
                .containsExactly(1);
    }

    @Test
    void aRestorePointRefusesSourceTablesThatChanged(@TempDir Path dir) throws Exception {
        var storage = new FileSystemCheckpointStorage(dir);
        String fingerprint = TableSchemas.fingerprint(orders());
        CheckpointMetadata metadata = CheckpointMetadata.newBuilder()
                .setCheckpointId(4)
                .setJobName("job")
                .setSchemaRegistrySnapshot(SchemaRegistrySnapshot.newBuilder()
                        .addTables(table("src", "source", "shop.orders", 1, fingerprint))
                        .addTables(table("src", "source", "shop.items", 3, fingerprint))
                        .addTables(table("out", "sink", "dw.orders", 1, fingerprint))
                        .addTables(table("gone", "source", "shop.old", 1, fingerprint)))
                .build();
        storage.complete("r1/chk-4/", CheckpointFiles.writeMetadata(metadata));
        RestorePoint point = RestorePoint.read(storage, "r1/chk-4");
        assertThat(point.schemas())
                .extracting(
                        SchemaRegistry.Version::nodeId, SchemaRegistry.Version::side, SchemaRegistry.Version::version)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("src", SchemaRegistry.Side.SOURCE, 1),
                        org.assertj.core.groups.Tuple.tuple("src", SchemaRegistry.Side.SOURCE, 3),
                        org.assertj.core.groups.Tuple.tuple("out", SchemaRegistry.Side.SINK, 1),
                        org.assertj.core.groups.Tuple.tuple("gone", SchemaRegistry.Side.SOURCE, 1));

        String other = TableSchemas.fingerprint(CatalogTable.of(ORDERS, List.of(Column.of("x", DataTypes.INT32()))));
        var orders = new SchemaRegistry.Version("src", SchemaRegistry.Side.SOURCE, "shop.orders", 1, fingerprint);
        var items = new SchemaRegistry.Version("src", SchemaRegistry.Side.SOURCE, "shop.items", 3, fingerprint);
        // the sink table changed, and node gone is no longer in the job: neither is checked
        point.checkSchemas(List.of(
                orders, items, new SchemaRegistry.Version("out", SchemaRegistry.Side.SINK, "dw.orders", 2, other)));

        assertThatThrownBy(() -> point.checkSchemas(List.of(
                        new SchemaRegistry.Version("src", SchemaRegistry.Side.SOURCE, "shop.orders", 2, other), items)))
                .isInstanceOfSatisfying(
                        PipeForgeException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.SCHEMA_CHANGED))
                .hasMessageContaining("PF-SCHEMA-0001")
                .hasMessageContaining("Table shop.orders of node 'src' changed since checkpoint r1/chk-4/")
                .hasMessageContaining("differ from version 1 of the schema registry")
                .hasMessageContaining("now version 2");
        assertThatThrownBy(() -> point.checkSchemas(List.of(orders)))
                .hasMessageContaining("Table shop.items of node 'src'")
                .hasMessageContaining("the source no longer reads it");
    }

    @Test
    void aRestorePointWrittenBeforeTheRegistryIsNotChecked(@TempDir Path dir) throws Exception {
        var storage = new FileSystemCheckpointStorage(dir);
        storage.complete(
                "r1/chk-1/",
                CheckpointFiles.writeMetadata(CheckpointMetadata.newBuilder()
                        .setCheckpointId(1)
                        .setJobName("job")
                        .build()));
        RestorePoint point = RestorePoint.read(storage, "r1/chk-1");
        assertThat(point.schemas()).isNull();
        point.checkSchemas(List.of(new SchemaRegistry.Version("src", SchemaRegistry.Side.SOURCE, "t", 1, "x")));
    }

    static TableSchemaVersion table(String node, String side, String table, int version, String fingerprint) {
        return TableSchemaVersion.newBuilder()
                .setNodeId(node)
                .setSide(side)
                .setTable(table)
                .setVersion(version)
                .setFingerprint(fingerprint)
                .build();
    }
}
