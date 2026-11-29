/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.master.checkpoint;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.engine.rpc.proto.ColumnEntry;
import org.devlive.pipeforge.engine.rpc.proto.TableEntry;

/**
 * How the schema registry identifies a table's structure (protocol specification, section 5.1):
 * the fingerprint is the SHA-256 of the normalized {@link TableEntry}, with the column names,
 * types (with their nullability) and the primary key, and without the table's name, comments,
 * options, defaults and partition keys; and the JSON the registry keeps of a table.
 */
public final class TableSchemas {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TableSchemas() {}

    /** The SHA-256 of the normalized structure of {@code table}, in hex. */
    public static String fingerprint(CatalogTable table) {
        TableEntry.Builder entry = TableEntry.newBuilder().addAllPrimaryKey(table.primaryKey());
        for (Column column : table.columns()) {
            entry.addColumns(ColumnEntry.newBuilder()
                    .setName(column.name())
                    .setType(column.type().toString()));
        }
        return sha256(entry.build().toByteArray());
    }

    /** The key of a table in the registry: the SHA-256 of the job, node, side and table, in hex. */
    public static String key(String jobName, String nodeId, SchemaRegistry.Side side, String table) {
        return sha256(String.join("\0", jobName, nodeId, side.wire(), table).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The table as the registry keeps it: {@code table}, {@code columns} (each with {@code name},
     * {@code type}, {@code nullable} and {@code comment}), {@code primaryKey}, {@code partitionKeys}
     * and {@code comment}.
     */
    public static String json(CatalogTable table) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("table", table.id().toQualifiedName());
        List<Map<String, Object>> columns = new ArrayList<>();
        for (Column column : table.columns()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", column.name());
            entry.put("type", column.type().withNullability(true).toString());
            entry.put("nullable", column.type().isNullable());
            entry.put("comment", column.comment());
            columns.add(entry);
        }
        schema.put("columns", columns);
        schema.put("primaryKey", table.primaryKey());
        schema.put("partitionKeys", table.partitionKeys());
        schema.put("comment", table.comment());
        try {
            return JSON.writeValueAsString(schema);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("The schema of " + table.id() + " cannot be written as JSON", e);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("The JVM has no SHA-256", e);
        }
    }
}
