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
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.annotation.Evolving;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.serialization.VersionedSerializer;

/**
 * What a writer of many tables prepared for a checkpoint: the committables of each table, in the
 * order the tables were prepared. A table can have several, when its writer was closed and opened
 * again between two checkpoints.
 */
@Evolving
public record TableCommittables<CommT>(Map<TableId, List<CommT>> byTable) {

    public TableCommittables {
        Map<TableId, List<CommT>> copy = new LinkedHashMap<>();
        byTable.forEach((table, committables) -> copy.put(table, List.copyOf(committables)));
        byTable = Collections.unmodifiableMap(copy);
    }

    /** Every committable, table by table. */
    public List<CommT> all() {
        List<CommT> all = new ArrayList<>();
        byTable.values().forEach(all::addAll);
        return all;
    }

    /** A serializer over the serializer of the committables of the table writers. */
    public static <CommT> VersionedSerializer<TableCommittables<CommT>> serializer(VersionedSerializer<CommT> inner) {
        return new VersionedSerializer<>() {
            @Override
            public int version() {
                return 1;
            }

            @Override
            public byte[] serialize(TableCommittables<CommT> value) throws IOException {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (DataOutputStream out = new DataOutputStream(bytes)) {
                    out.writeInt(value.byTable().size());
                    for (Map.Entry<TableId, List<CommT>> entry : value.byTable().entrySet()) {
                        TableIds.write(out, entry.getKey());
                        out.writeInt(entry.getValue().size());
                        for (CommT committable : entry.getValue()) {
                            TableIds.writeVersioned(out, inner, committable);
                        }
                    }
                }
                return bytes.toByteArray();
            }

            @Override
            public TableCommittables<CommT> deserialize(int version, byte[] bytes) throws IOException {
                try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                    Map<TableId, List<CommT>> byTable = new LinkedHashMap<>();
                    int tables = in.readInt();
                    for (int t = 0; t < tables; t++) {
                        TableId table = TableIds.read(in);
                        int count = in.readInt();
                        List<CommT> committables = new ArrayList<>(count);
                        for (int c = 0; c < count; c++) {
                            committables.add(TableIds.readVersioned(in, inner));
                        }
                        byTable.put(table, committables);
                    }
                    return new TableCommittables<>(byTable);
                }
            }
        };
    }
}
