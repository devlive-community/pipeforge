/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.sink;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.serialization.VersionedSerializer;
import org.jspecify.annotations.Nullable;

/** Writes table IDs and nested versioned values in the formats of the multi-table serializers. */
final class TableIds {

    private TableIds() {}

    static void write(DataOutputStream out, TableId table) throws IOException {
        writeNullable(out, table.catalog());
        writeNullable(out, table.database());
        writeNullable(out, table.schema());
        out.writeUTF(table.table());
    }

    static TableId read(DataInputStream in) throws IOException {
        String catalog = readNullable(in);
        String database = readNullable(in);
        String schema = readNullable(in);
        return new TableId(catalog, database, schema, in.readUTF());
    }

    static <T> void writeVersioned(DataOutputStream out, VersionedSerializer<T> serializer, T value)
            throws IOException {
        byte[] bytes = serializer.serialize(value);
        out.writeInt(serializer.version());
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    static <T> T readVersioned(DataInputStream in, VersionedSerializer<T> serializer) throws IOException {
        int version = in.readInt();
        byte[] bytes = new byte[in.readInt()];
        in.readFully(bytes);
        return serializer.deserialize(version, bytes);
    }

    private static void writeNullable(DataOutputStream out, @Nullable String value) throws IOException {
        out.writeBoolean(value != null);
        if (value != null) {
            out.writeUTF(value);
        }
    }

    private static @Nullable String readNullable(DataInputStream in) throws IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }
}
