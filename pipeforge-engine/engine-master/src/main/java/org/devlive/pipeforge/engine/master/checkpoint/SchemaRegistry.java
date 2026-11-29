/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.master.checkpoint;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.devlive.pipeforge.api.table.CatalogTable;

/**
 * Where the master records the schemas of the tables a run reads and writes (unified schema design,
 * section 6): the {@code schema_registry} table of the metastore. Every table of a job has
 * versions; a run that finds a table as its last version has it registers no new one.
 */
public interface SchemaRegistry {

    /** Source tables are read, sink tables written. */
    enum Side {
        SOURCE,
        SINK;

        /** How {@code _metadata} and the metastore write it: {@code source} or {@code sink}. */
        public String wire() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        public static Side ofWire(String value) {
            return valueOf(value.toUpperCase(java.util.Locale.ROOT));
        }
    }

    /** A table of a node as the run found it. */
    record Entry(String nodeId, Side side, CatalogTable table) {
        public Entry {
            Objects.requireNonNull(nodeId, "nodeId");
            Objects.requireNonNull(side, "side");
            Objects.requireNonNull(table, "table");
        }

        /** The qualified name of the table. */
        public String name() {
            return table.id().toQualifiedName();
        }

        public String fingerprint() {
            return TableSchemas.fingerprint(table);
        }
    }

    /**
     * The version of a table a run uses.
     *
     * @param table the qualified name of the table
     * @param fingerprint the SHA-256 of its normalized structure, in hex
     */
    record Version(String nodeId, Side side, String table, int version, String fingerprint) {}

    /**
     * Registers the tables of a run: each gets its last version when it has the same fingerprint,
     * and a new one otherwise.
     *
     * @return the version of each table, in the order given
     */
    List<Version> register(String jobName, String runId, List<Entry> tables, Instant at);

    /** A registry that keeps the versions in memory, for masters without a metastore and tests. */
    static SchemaRegistry inMemory() {
        return new SchemaRegistry() {
            private final Map<String, List<String>> versions = new HashMap<>();

            @Override
            public synchronized List<Version> register(String jobName, String runId, List<Entry> tables, Instant at) {
                List<Version> registered = new ArrayList<>();
                for (Entry entry : tables) {
                    String fingerprint = entry.fingerprint();
                    List<String> known = versions.computeIfAbsent(
                            TableSchemas.key(jobName, entry.nodeId(), entry.side(), entry.name()),
                            k -> new ArrayList<>());
                    if (known.isEmpty() || !known.get(known.size() - 1).equals(fingerprint)) {
                        known.add(fingerprint);
                    }
                    registered.add(new Version(entry.nodeId(), entry.side(), entry.name(), known.size(), fingerprint));
                }
                return registered;
            }
        };
    }
}
