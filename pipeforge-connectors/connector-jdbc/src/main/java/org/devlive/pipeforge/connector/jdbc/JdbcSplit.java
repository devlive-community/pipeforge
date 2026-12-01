/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.connector.jdbc;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.serialization.VersionedSerializer;
import org.devlive.pipeforge.api.source.SourceSplit;
import org.jspecify.annotations.Nullable;

/**
 * A part of a table to read: a range of the split column, its NULLs, or everything.
 *
 * @param splitId unique within the source
 * @param table the table the split reads, or {@code null} for a query
 * @param kind which part
 * @param column the split column of {@link Kind#RANGE} and {@link Kind#NULLS}; {@code null} for {@link
 *     Kind#ALL}
 * @param lower with {@link Kind#RANGE} and {@link Kind#TEXT_RANGE}: the smallest value, inclusive, a
 *     {@code Long} or for a text range a {@code String}; {@code null} for no bound
 * @param upper the bound, exclusive, of the same type; {@code null} for no bound
 * @param watermark with {@link Kind#RANGE}: the split column's value up to which every row was
 *     read; a resumed split reads only the rows above it, in the order of the column. {@code null}
 *     before the first row
 * @param keys with {@link Kind#CHUNK}: the primary key columns, whose values {@code lower} and
 *     {@code upper} hold as lists; empty for the other kinds
 * @param partition the native partition the split reads, as the dialect names it ({@link
 *     JdbcDialect#from}); {@code null} for the whole table
 * @param condition with {@link Kind#CUSTOM}: the WHERE condition the user wrote; {@code null} for
 *     the other kinds
 */
public record JdbcSplit(
        String splitId,
        @Nullable TableId table,
        Kind kind,
        @Nullable String column,
        @Nullable Object lower,
        @Nullable Object upper,
        @Nullable Long watermark,
        List<String> keys,
        @Nullable String partition,
        @Nullable String condition)
        implements SourceSplit {

    public JdbcSplit {
        keys = List.copyOf(keys);
        if ((kind == Kind.CUSTOM) != (condition != null)) {
            throw new IllegalArgumentException("A custom split, and only one, has a condition: " + splitId);
        }
        if (kind == Kind.CHUNK) {
            lower = tuple(lower, keys);
            upper = tuple(upper, keys);
        } else {
            Class<?> bound = kind == Kind.TEXT_RANGE ? String.class : Long.class;
            for (Object value : java.util.Arrays.asList(lower, upper)) {
                if (value != null && !bound.isInstance(value)) {
                    throw new IllegalArgumentException(
                            "A " + kind + " split has " + bound.getSimpleName() + " bounds, not " + value.getClass());
                }
            }
        }
    }

    /** A bound of a chunk: a value of each key, a {@code Long} or a {@code String}; kept as a copy. */
    private static @Nullable Object tuple(@Nullable Object value, List<String> keys) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> tuple)
                || tuple.size() != keys.size()
                || !tuple.stream().allMatch(v -> v instanceof Long || v instanceof String)) {
            throw new IllegalArgumentException(
                    "A chunk has a value of each of its keys " + keys + " as bounds, not " + value);
        }
        return List.copyOf(tuple);
    }

    /** A split of the whole table, not of a partition, and not custom. */
    public JdbcSplit(
            String splitId,
            @Nullable TableId table,
            Kind kind,
            @Nullable String column,
            @Nullable Object lower,
            @Nullable Object upper,
            @Nullable Long watermark,
            List<String> keys) {
        this(splitId, table, kind, column, lower, upper, watermark, keys, null, null);
    }

    /** A split of a kind without keys. */
    public JdbcSplit(
            String splitId,
            @Nullable TableId table,
            Kind kind,
            @Nullable String column,
            @Nullable Object lower,
            @Nullable Object upper,
            @Nullable Long watermark) {
        this(splitId, table, kind, column, lower, upper, watermark, List.of());
    }

    /**
     * Chunk {@code index} of {@code table}: the rows whose primary key {@code keys} is at least
     * {@code lower} and below {@code upper}, either open.
     */
    public static JdbcSplit chunk(
            TableId table, int index, List<String> keys, @Nullable List<Object> lower, @Nullable List<Object> upper) {
        return new JdbcSplit(
                table.toQualifiedName() + "/chunk-" + index, table, Kind.CHUNK, null, lower, upper, null, keys);
    }

    /** The number of a chunk, from its id. */
    int chunkIndex() {
        return Integer.parseInt(splitId.substring(splitId.lastIndexOf("chunk-") + "chunk-".length()));
    }

    /** A split that starts at its beginning. */
    public JdbcSplit(
            String splitId,
            @Nullable TableId table,
            Kind kind,
            @Nullable String column,
            @Nullable Object lower,
            @Nullable Object upper) {
        this(splitId, table, kind, column, lower, upper, null);
    }

    /**
     * Whether the split is read in the order of its column, so that it can resume after a
     * watermark: ranges of a table; whole tables, queries and NULLs resume from their start.
     */
    public boolean ordered() {
        return kind == Kind.RANGE && column != null && table != null;
    }

    /** The same split, read up to {@code value} of its column. */
    public JdbcSplit resumedAfter(long value) {
        if (!ordered()) {
            throw new IllegalStateException("Split " + splitId + " is not read in order");
        }
        return new JdbcSplit(splitId, table, kind, column, lower, upper, value, keys, partition, condition);
    }

    /**
     * The same split of partition {@code name}: its id names the partition, as in {@code
     * shop.orders/p2024/range-1}.
     */
    public JdbcSplit inPartition(String name) {
        String prefix = java.util.Objects.requireNonNull(table).toQualifiedName() + "/";
        String rest = splitId.startsWith(prefix) ? splitId.substring(prefix.length()) : splitId;
        return new JdbcSplit(
                prefix + "partition-" + name + "/" + rest,
                table,
                kind,
                column,
                lower,
                upper,
                watermark,
                keys,
                name,
                condition);
    }

    /** Split {@code index} of {@code table}: the rows that match {@code condition}, as the user wrote it. */
    public static JdbcSplit custom(TableId table, int index, String condition) {
        return new JdbcSplit(
                table.toQualifiedName() + "/custom-" + index,
                table,
                Kind.CUSTOM,
                null,
                null,
                null,
                null,
                List.of(),
                null,
                condition);
    }

    /** {@code ORDER BY} for an ordered split, or an empty string. */
    public String orderBy(JdbcDialect dialect) {
        return ordered() ? " ORDER BY " + dialect.quote(java.util.Objects.requireNonNull(column)) : "";
    }

    public enum Kind {
        /** The whole table, or the query. */
        ALL,
        /** Rows whose split column is in a range. */
        RANGE,
        /** Rows whose split column is NULL. */
        NULLS,
        /**
         * Rows whose string split column is in a range: the source compares the bounds in its
         * collation, so values it holds equal fall in the same split. Read from its start when resumed.
         */
        TEXT_RANGE,
        /**
         * Rows whose primary key, of one or more columns, is in a range: chunks of {@code
         * chunk-size} rows that the enumerator probes as readers ask for them. Read from its start
         * when resumed.
         */
        CHUNK,
        /** Rows that match a WHERE condition the user wrote. Read from its start when resumed. */
        CUSTOM
    }

    /** All of {@code table}, or of the query when it is {@code null}. */
    public static JdbcSplit all(@Nullable TableId table) {
        return new JdbcSplit(
                table == null ? "all" : table.toQualifiedName() + "/all", table, Kind.ALL, null, null, null);
    }

    /** The WHERE clause on the split column, with {@code ?} for the bounds; {@code null} for none. */
    public @Nullable String predicate(JdbcDialect dialect) {
        if (kind == Kind.CHUNK) {
            return chunkPredicate(dialect);
        }
        if (kind == Kind.CUSTOM) {
            return "(" + condition + ")";
        }
        if (kind == Kind.ALL || column == null) {
            return null;
        }
        String quoted = dialect.quote(column);
        if (kind == Kind.NULLS) {
            return quoted + " IS NULL";
        }
        String range;
        if (lower == null && upper == null) {
            range = quoted + " IS NOT NULL";
        } else if (lower == null) {
            range = quoted + " < ?";
        } else {
            range = upper == null ? quoted + " >= ?" : quoted + " >= ? AND " + quoted + " < ?";
        }
        return watermark == null ? range : range + " AND " + quoted + " > ?";
    }

    /** {@code (k1, k2) >= (?, ?) AND (k1, k2) < (?, ?)}, compared by the source; one key without parentheses. */
    private @Nullable String chunkPredicate(JdbcDialect dialect) {
        String key = keys.size() == 1
                ? dialect.quote(keys.get(0))
                : "(" + String.join(", ", keys.stream().map(dialect::quote).toList()) + ")";
        String marks =
                keys.size() == 1 ? "?" : "(" + String.join(", ", java.util.Collections.nCopies(keys.size(), "?")) + ")";
        List<String> parts = new ArrayList<>(2);
        if (lower != null) {
            parts.add(key + " >= " + marks);
        }
        if (upper != null) {
            parts.add(key + " < " + marks);
        }
        return parts.isEmpty() ? null : String.join(" AND ", parts);
    }

    /** The values of the {@code ?} of {@link #predicate}, in order: {@code Long}s, or {@code String}s. */
    public List<Object> parameters() {
        if (kind == Kind.CHUNK) {
            List<Object> values = new ArrayList<>();
            if (lower != null) {
                values.addAll((List<?>) lower);
            }
            if (upper != null) {
                values.addAll((List<?>) upper);
            }
            return values;
        }
        List<Object> values = new ArrayList<>(2);
        if (kind == Kind.RANGE || kind == Kind.TEXT_RANGE) {
            if (lower != null) {
                values.add(lower);
            }
            if (upper != null) {
                values.add(upper);
            }
            if (watermark != null) {
                values.add(watermark);
            }
        }
        return values;
    }

    /**
     * Writes splits; version 2 adds the table, 3 the watermark, 4 text bounds, 5 the keys of chunks,
     * 6 the partition and the condition of custom splits.
     */
    public static final class Serializer implements VersionedSerializer<JdbcSplit> {
        public static final Serializer INSTANCE = new Serializer();

        @Override
        public int version() {
            return 6;
        }

        @Override
        public byte[] serialize(JdbcSplit split) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                write(out, split);
            }
            return bytes.toByteArray();
        }

        @Override
        public JdbcSplit deserialize(int version, byte[] bytes) throws IOException {
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                return read(in, version);
            }
        }

        static void write(DataOutputStream out, JdbcSplit split) throws IOException {
            out.writeUTF(split.splitId());
            TableId table = split.table();
            out.writeBoolean(table != null);
            if (table != null) {
                writeName(out, table.catalog());
                writeName(out, table.database());
                writeName(out, table.schema());
                out.writeUTF(table.table());
            }
            out.writeUTF(split.kind().name());
            out.writeBoolean(split.column() != null);
            if (split.column() != null) {
                out.writeUTF(split.column());
            }
            writeValue(out, split.lower());
            writeValue(out, split.upper());
            writeBound(out, split.watermark());
            out.writeInt(split.keys().size());
            for (String key : split.keys()) {
                out.writeUTF(key);
            }
            writeName(out, split.partition());
            writeName(out, split.condition());
        }

        static JdbcSplit read(DataInputStream in, int version) throws IOException {
            String id = in.readUTF();
            TableId table = null;
            if (version >= 2 && in.readBoolean()) {
                table = new TableId(readName(in), readName(in), readName(in), in.readUTF());
            }
            Kind kind = Kind.valueOf(in.readUTF());
            String column = in.readBoolean() ? in.readUTF() : null;
            Object lower = version >= 4 ? readValue(in) : readBound(in);
            Object upper = version >= 4 ? readValue(in) : readBound(in);
            Long watermark = version >= 3 ? readBound(in) : null;
            List<String> keys = new ArrayList<>();
            if (version >= 5) {
                int count = in.readInt();
                for (int i = 0; i < count; i++) {
                    keys.add(in.readUTF());
                }
            }
            String partition = version >= 6 ? readName(in) : null;
            String condition = version >= 6 ? readName(in) : null;
            return new JdbcSplit(id, table, kind, column, lower, upper, watermark, keys, partition, condition);
        }

        private static void writeName(DataOutputStream out, @Nullable String name) throws IOException {
            out.writeBoolean(name != null);
            if (name != null) {
                out.writeUTF(name);
            }
        }

        private static @Nullable String readName(DataInputStream in) throws IOException {
            return in.readBoolean() ? in.readUTF() : null;
        }

        /** A bound: 0 none, 1 a long, 2 a string. */
        private static void writeValue(DataOutputStream out, @Nullable Object value) throws IOException {
            if (value == null) {
                out.writeByte(0);
            } else if (value instanceof Long number) {
                out.writeByte(1);
                out.writeLong(number);
            } else if (value instanceof List<?> tuple) {
                out.writeByte(3);
                out.writeInt(tuple.size());
                for (Object part : tuple) {
                    writeValue(out, part);
                }
            } else {
                out.writeByte(2);
                out.writeUTF((String) value);
            }
        }

        private static @Nullable Object readValue(DataInputStream in) throws IOException {
            return switch (in.readByte()) {
                case 0 -> null;
                case 1 -> in.readLong();
                case 2 -> in.readUTF();
                case 3 -> {
                    int count = in.readInt();
                    List<Object> tuple = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        tuple.add(readValue(in));
                    }
                    yield tuple;
                }
                default -> throw new IOException("bad bound");
            };
        }

        private static void writeBound(DataOutputStream out, @Nullable Long bound) throws IOException {
            out.writeBoolean(bound != null);
            if (bound != null) {
                out.writeLong(bound);
            }
        }

        private static @Nullable Long readBound(DataInputStream in) throws IOException {
            return in.readBoolean() ? in.readLong() : null;
        }
    }

    /** Writes the remaining splits of an enumerator, in the versions of {@link Serializer}. */
    public static final class ListSerializer implements VersionedSerializer<List<JdbcSplit>> {
        public static final ListSerializer INSTANCE = new ListSerializer();

        @Override
        public int version() {
            return 6;
        }

        @Override
        public byte[] serialize(List<JdbcSplit> splits) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeInt(splits.size());
                for (JdbcSplit split : splits) {
                    Serializer.write(out, split);
                }
            }
            return bytes.toByteArray();
        }

        @Override
        public List<JdbcSplit> deserialize(int version, byte[] bytes) throws IOException {
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
                int count = in.readInt();
                List<JdbcSplit> splits = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    splits.add(Serializer.read(in, version));
                }
                return splits;
            }
        }
    }
}
