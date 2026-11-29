/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.job;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * How the rows of an input are spread over the parallel instances of the node that reads it:
 * written as {@code forward}, {@code rebalance}, {@code hash(a, b)}, {@code hash} (by table and
 * its primary key), {@code table} or {@code broadcast}.
 *
 * @param kind the strategy
 * @param keys the key columns of {@link Kind#HASH}; empty means by table and its primary key
 */
public record InputPartition(Kind kind, List<String> keys) {

    /** The strategies (native engine design, section 4). */
    public enum Kind {
        /** Instance i to instance i; needs the same parallelism on both sides. */
        FORWARD,
        /** Round robin. */
        REBALANCE,
        /** By key, so that the rows of one key reach one instance in order. */
        HASH,
        /** By table, so that a table always reaches the same instance. */
        TABLE,
        /** Every row to every instance. */
        BROADCAST;

        public String id() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public static final InputPartition FORWARD = new InputPartition(Kind.FORWARD, List.of());
    public static final InputPartition REBALANCE = new InputPartition(Kind.REBALANCE, List.of());

    private static final Pattern HASH = Pattern.compile("hash\\s*(?:\\((.*)\\))?", Pattern.DOTALL);
    private static final Pattern COLUMN = Pattern.compile("[^\\s,()]+");

    public InputPartition {
        Objects.requireNonNull(kind, "kind");
        keys = List.copyOf(keys);
        if (kind != Kind.HASH && !keys.isEmpty()) {
            throw new IllegalArgumentException("Only hash partitioning has keys, not " + kind.id());
        }
    }

    public static InputPartition hash(List<String> keys) {
        return new InputPartition(Kind.HASH, keys);
    }

    /** The partitioning written as {@code text}, or {@code null} when it is not one. */
    public static @Nullable InputPartition parse(String text) {
        String value = text.trim();
        for (Kind kind : Kind.values()) {
            if (kind != Kind.HASH && kind.id().equals(value)) {
                return new InputPartition(kind, List.of());
            }
        }
        Matcher hash = HASH.matcher(value);
        if (!hash.matches()) {
            return null;
        }
        if (hash.group(1) == null) {
            return hash(List.of());
        }
        List<String> keys = new ArrayList<>();
        for (String part : hash.group(1).split(",", -1)) {
            String key = part.trim();
            if (!COLUMN.matcher(key).matches() || keys.contains(key)) {
                return null;
            }
            keys.add(key);
        }
        return hash(keys);
    }

    /** The partitioning as written: {@code hash(a, b)}, {@code hash}, {@code forward}, ... */
    @Override
    public String toString() {
        return kind == Kind.HASH && !keys.isEmpty() ? "hash(" + String.join(", ", keys) + ")" : kind.id();
    }
}
