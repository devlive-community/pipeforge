/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.api.sink;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Objects;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.serialization.VersionedSerializer;

/** A state of the writer of one table, as {@link MultiTableSinkWriter} keeps it in a checkpoint. */
@Evolving
public record TableState<StateT>(TableId table, StateT state) {

    public TableState {
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(state, "state");
    }

    /** A serializer of table states over the serializer of the states of the table writers. */
    public static <StateT> VersionedSerializer<TableState<StateT>> serializer(VersionedSerializer<StateT> inner) {
        return new VersionedSerializer<>() {
            @Override
            public int version() {
                return 1;
            }

            @Override
            public byte[] serialize(TableState<StateT> value) throws IOException {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (DataOutputStream out = new DataOutputStream(bytes)) {
                    TableIds.write(out, value.table());
                    TableIds.writeVersioned(out, inner, value.state());
                }
                return bytes.toByteArray();
            }

            @Override
            public TableState<StateT> deserialize(int version, byte[] bytes) throws IOException {
                try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                    TableId table = TableIds.read(in);
                    return new TableState<>(table, TableIds.readVersioned(in, inner));
                }
            }
        };
    }
}
