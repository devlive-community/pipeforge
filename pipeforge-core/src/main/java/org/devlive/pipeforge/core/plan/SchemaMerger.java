/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.plan;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.api.row.TableId;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.api.table.Column;
import org.devlive.pipeforge.api.type.DataType;
import org.devlive.pipeforge.api.type.DataTypes;
import org.devlive.pipeforge.api.type.TypeRoot;
import org.devlive.pipeforge.common.error.ErrorCode;
import org.devlive.pipeforge.common.error.PipeForgeException;
import org.jspecify.annotations.Nullable;

/**
 * Merges the tables a node receives from several inputs. Tables with different ids are kept side
 * by side; tables with the same id are merged column by column:
 *
 * <ul>
 *   <li>columns missing from some inputs are added and become nullable;
 *   <li>integers widen ({@code INT32} + {@code INT64} is {@code INT64}), {@code FLOAT32} widens to
 *       {@code FLOAT64}, integers and decimals become a decimal that holds both;
 *   <li>{@code DECIMAL(p1,s1)} + {@code DECIMAL(p2,s2)} is {@code DECIMAL(max(p1-s1,p2-s2) +
 *       max(s1,s2), max(s1,s2))};
 *   <li>strings and bytes take the longer length, times and timestamps the larger precision;
 *   <li>{@code TIMESTAMP} with {@code TIMESTAMP_LTZ} is an error;
 *   <li>anything else, and a decimal that would need more than 38 digits, is an error, or a
 *       {@code STRING} with a warning under {@link MergeConflict#TO_STRING}.
 * </ul>
 *
 * <p>A column the merge changed (its type, or nullable because some input lacks it) records where
 * it came from in its option {@value #MERGED_FROM}: every input with its type, or {@code none}. The
 * primary key and partition keys are kept when every input agrees on them.
 */
public final class SchemaMerger {

    /** The column option that says where a merged column came from: {@code a: INT64; b: none}. */
    public static final String MERGED_FROM = "merged-from";

    private SchemaMerger() {}

    /** Merges with {@link MergeConflict#FAIL} and no warnings. */
    static List<CatalogTable> merge(String node, Map<String, List<CatalogTable>> inputs) {
        return merge(node, inputs, MergeConflict.FAIL, new ArrayList<>());
    }

    /**
     * @param node the receiving node, for errors
     * @param inputs upstream node id to the tables it produces, in input order
     * @param conflict what to do with types that do not merge
     * @param warnings receives a warning for every column merged as {@code STRING}
     * @throws PipeForgeException {@link ErrorCode#SCHEMA_INCOMPATIBLE} when two schemas of a table cannot be merged
     */
    static List<CatalogTable> merge(
            String node, Map<String, List<CatalogTable>> inputs, MergeConflict conflict, List<String> warnings) {
        Map<TableId, List<Map.Entry<String, CatalogTable>>> byTable = new LinkedHashMap<>();
        inputs.forEach((upstream, tables) -> {
            for (CatalogTable table : tables) {
                byTable.computeIfAbsent(table.id(), id -> new ArrayList<>()).add(Map.entry(upstream, table));
            }
        });
        List<CatalogTable> merged = new ArrayList<>();
        for (List<Map.Entry<String, CatalogTable>> versions : byTable.values()) {
            CatalogTable result = versions.get(0).getValue();
            List<String> upstreams = new ArrayList<>(List.of(versions.get(0).getKey()));
            for (Map.Entry<String, CatalogTable> next : versions.subList(1, versions.size())) {
                result = mergeTables(
                        node, String.join(", ", upstreams), result, next.getKey(), next.getValue(), conflict, warnings);
                upstreams.add(next.getKey());
            }
            merged.add(versions.size() > 1 ? provenance(result, versions) : result);
        }
        return merged;
    }

    /** Records where every column the merge changed came from. */
    private static CatalogTable provenance(CatalogTable merged, List<Map.Entry<String, CatalogTable>> versions) {
        List<Column> columns = new ArrayList<>();
        for (Column column : merged.columns()) {
            List<String> parts = new ArrayList<>();
            boolean changed = false;
            for (Map.Entry<String, CatalogTable> version : versions) {
                Column original = version.getValue().column(column.name()).orElse(null);
                parts.add(version.getKey() + ": " + (original == null ? "none" : original.type()));
                changed |= original == null || !original.type().equals(column.type());
            }
            if (!changed) {
                columns.add(column);
                continue;
            }
            Map<String, String> options = new LinkedHashMap<>(column.options());
            options.put(MERGED_FROM, String.join("; ", parts));
            columns.add(new Column(column.name(), column.type(), column.comment(), column.defaultValue(), options));
        }
        return new CatalogTable(
                merged.id(), columns, merged.primaryKey(), merged.partitionKeys(), merged.options(), merged.comment());
    }

    private static CatalogTable mergeTables(
            String node,
            String leftUpstream,
            CatalogTable left,
            String rightUpstream,
            CatalogTable right,
            MergeConflict conflict,
            List<String> warnings) {
        if (left.equals(right)) {
            return left;
        }
        Map<String, Column> columns = new LinkedHashMap<>();
        for (Column column : left.columns()) {
            Column other = right.column(column.name()).orElse(null);
            if (other == null) {
                columns.put(column.name(), column.withType(column.type().nullable()));
                continue;
            }
            DataType type;
            try {
                type = mergeTypes(column.type(), other.type());
            } catch (Unmergeable e) {
                String where = "column '" + column.name() + "' of table " + left.id() + " is " + column.type() + " in '"
                        + leftUpstream + "' and " + other.type() + " in '" + rightUpstream + "'";
                if (conflict == MergeConflict.TO_STRING && e.convertible) {
                    type = DataTypes.STRING()
                            .withNullability(
                                    column.type().isNullable() || other.type().isNullable());
                    warnings.add("node '" + node + "' merges " + where + " as " + type + ": " + e.getMessage());
                } else {
                    throw PipeForgeException.of(ErrorCode.SCHEMA_INCOMPATIBLE)
                            .param("node", node)
                            .param("upstream", leftUpstream + ", " + rightUpstream)
                            .param(
                                    "reason",
                                    where + ": " + e.getMessage()
                                            + (e.convertible
                                                    ? "; convert one of them, or set env schema.merge-conflict:"
                                                            + " to-string to merge them as STRING"
                                                    : ""))
                            .build();
                }
            }
            columns.put(column.name(), column.withType(type));
        }
        for (Column column : right.columns()) {
            columns.putIfAbsent(column.name(), column.withType(column.type().nullable()));
        }
        List<String> primaryKey = left.primaryKey().equals(right.primaryKey()) ? left.primaryKey() : List.of();
        List<String> partitions = left.partitionKeys().equals(right.partitionKeys()) ? left.partitionKeys() : List.of();
        return new CatalogTable(
                left.id(),
                List.copyOf(columns.values()),
                primaryKey,
                partitions,
                left.options(),
                left.comment() != null ? left.comment() : right.comment());
    }

    /**
     * Two types that do not merge.
     *
     * @param convertible whether {@link MergeConflict#TO_STRING} may merge them as a string
     */
    static final class Unmergeable extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        final boolean convertible;

        Unmergeable(String reason, boolean convertible) {
            super(reason);
            this.convertible = convertible;
        }
    }

    /** The type that holds the values of both, or {@link Unmergeable} with the reason. */
    static DataType mergeTypes(DataType a, DataType b) {
        boolean nullable = a.isNullable() || b.isNullable();
        if (a.equalsIgnoreNullability(b)) {
            return a.withNullability(nullable);
        }
        TypeRoot x = a.root();
        TypeRoot y = b.root();
        DataType merged;
        if (x.isIntegral() && y.isIntegral()) {
            merged = integerDigits(a) >= integerDigits(b) ? a : b;
        } else if (isFloat(x) && isFloat(y)) {
            merged = DataTypes.FLOAT64();
        } else if ((x == TypeRoot.DECIMAL || x.isIntegral()) && (y == TypeRoot.DECIMAL || y.isIntegral())) {
            int scale = Math.max(scale(a), scale(b));
            int digits = Math.max(integerDigits(a), integerDigits(b)) + scale;
            if (digits > DataTypes.MAX_DECIMAL_PRECISION) {
                throw new Unmergeable(
                        "the merged decimal would need " + digits + " digits, more than "
                                + DataTypes.MAX_DECIMAL_PRECISION,
                        true);
            }
            merged = DataTypes.DECIMAL(digits, scale);
        } else if (x == y && (x == TypeRoot.STRING || x == TypeRoot.BYTES)) {
            merged = longer(a, b);
        } else if (x == y && (x == TypeRoot.TIME || x == TypeRoot.TIMESTAMP || x == TypeRoot.TIMESTAMP_LTZ)) {
            merged = a.precision() >= b.precision() ? a : b;
        } else if ((x == TypeRoot.TIMESTAMP && y == TypeRoot.TIMESTAMP_LTZ)
                || (x == TypeRoot.TIMESTAMP_LTZ && y == TypeRoot.TIMESTAMP)) {
            throw new Unmergeable(
                    "TIMESTAMP and TIMESTAMP_LTZ mean different things; convert one of them explicitly", false);
        } else {
            throw new Unmergeable("the types cannot be merged", true);
        }
        return merged.withNullability(nullable);
    }

    private static boolean isFloat(TypeRoot root) {
        return root == TypeRoot.FLOAT32 || root == TypeRoot.FLOAT64;
    }

    private static int scale(DataType type) {
        return type.root() == TypeRoot.DECIMAL ? type.scale() : 0;
    }

    private static int integerDigits(DataType type) {
        return switch (type.root()) {
            case INT8 -> 3;
            case INT16 -> 5;
            case INT32 -> 10;
            case INT64 -> 19;
            default -> type.precision() - type.scale();
        };
    }

    private static DataType longer(DataType a, DataType b) {
        @Nullable Integer x = a.length();
        @Nullable Integer y = b.length();
        if (x == null) {
            return a;
        }
        if (y == null) {
            return b;
        }
        return x >= y ? a : b;
    }
}
