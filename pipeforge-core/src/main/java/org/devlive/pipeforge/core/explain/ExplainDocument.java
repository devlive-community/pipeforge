/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.explain;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The structured explanation of a plan: the JSON output of {@code explain} and the response of
 * the server's explain endpoint. Sensitive option values are already masked.
 *
 * @param job the job settings
 * @param variables the resolved job variables
 * @param nodes the nodes in topological order
 * @param edges the links between nodes with their partitioning, in the order of the nodes and their
 *     inputs
 * @param warnings problems that do not stop the job
 */
public record ExplainDocument(
        Job job, Map<String, String> variables, List<Node> nodes, List<Edge> edges, List<String> warnings) {

    public ExplainDocument {
        variables = Collections.unmodifiableMap(new LinkedHashMap<>(variables));
        nodes = List.copyOf(nodes);
        edges = List.copyOf(edges);
        warnings = List.copyOf(warnings);
    }

    /**
     * A link from node {@code from} to node {@code to}.
     *
     * @param partition how its rows are spread: {@code forward}, {@code rebalance}, {@code
     *     hash(a, b)}, {@code hash} (by table and primary key), {@code table} or {@code broadcast}
     * @param specified whether the job wrote it; otherwise the planner chose it
     */
    public record Edge(String from, String to, String partition, boolean specified) {}

    /** The job settings. */
    public record Job(
            String name,
            @Nullable String description,
            String engine,
            String mode,
            boolean modeDerived,
            String delivery,
            int parallelism,
            String timezone) {}

    /**
     * One node of the logical plan; {@code chain} is false when the job keeps it out of chains.
     * {@code saveModes} is what a sink with save modes runs before its first write, left out for
     * other nodes.
     */
    public record Node(
            String id,
            String kind,
            String type,
            String plugin,
            List<String> inputs,
            boolean inputsImplied,
            int parallelism,
            @Nullable String boundedness,
            List<Option> options,
            List<Table> inputTables,
            List<Table> outputTables,
            boolean chain,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<SaveMode> saveModes,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable Rollback rollback,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<PushedFilter> pushedFilters) {

        public Node {
            pushedFilters = List.copyOf(pushedFilters);
            inputs = List.copyOf(inputs);
            options = List.copyOf(options);
            inputTables = List.copyOf(inputTables);
            outputTables = List.copyOf(outputTables);
            saveModes = List.copyOf(saveModes);
        }
    }

    /**
     * The parts of the condition of a filter that a source applies to a table.
     *
     * @param table the qualified table name
     * @param conditions the parts, in the syntax of the expression language
     */
    public record PushedFilter(String table, List<String> conditions) {
        public PushedFilter {
            conditions = List.copyOf(conditions);
        }
    }

    /**
     * How a sink takes back what a failed run wrote ({@code on-failure: rollback}).
     *
     * @param strategy the rollback strategy, e.g. {@code staging-swap}
     * @param keepStaging how long what a failed run staged is kept, e.g. {@code PT24H}
     */
    public record Rollback(String strategy, String keepStaging) {}

    /**
     * How a sink prepares one target table: the modes, whether the table exists while planning, the
     * statements it runs when a run starts for the first time and its warnings.
     */
    public record SaveMode(
            String table,
            String saveMode,
            String dataSaveMode,
            boolean exists,
            List<Statement> statements,
            List<String> warnings,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Mapping> columns) {

        public SaveMode {
            statements = List.copyOf(statements);
            warnings = List.copyOf(warnings);
            columns = List.copyOf(columns);
        }
    }

    /**
     * How a column of the input of a sink with save modes is written: its target column, the native
     * type and the rule that chose it, such as {@code mapping table} or a type hint.
     */
    public record Mapping(String column, String target, String nativeType, String rule) {}

    /** A statement of a save mode: {@code create}, {@code drop} or {@code truncate}, and its text. */
    public record Statement(String action, String text) {}

    /** The effective value of a node option and where it comes from: node, env, cluster or default. */
    public record Option(String key, @Nullable Object value, String origin, boolean sensitive) {}

    /** A table on an edge of the plan. */
    public record Table(String id, List<Column> columns, List<String> primaryKey, List<String> partitionKeys) {

        public Table {
            columns = List.copyOf(columns);
            primaryKey = List.copyOf(primaryKey);
            partitionKeys = List.copyOf(partitionKeys);
        }
    }

    /**
     * A column with its logical type (without nullability) and whether it is nullable.
     *
     * @param mergedFrom for a column the merge of several inputs changed, every input with its type
     *     or {@code none}: {@code history: INT64 NOT NULL; live: INT32 NOT NULL}
     * @param mappedFrom for an output column of a transform, the input column it was renamed from
     * @param mappedBy for an output column of a transform, what made it, e.g. the rule it matched
     */
    public record Column(
            String name,
            String type,
            boolean nullable,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String comment,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String mergedFrom,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String mappedFrom,
            @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String mappedBy) {

        /** A column no merge changed. */
        public Column(String name, String type, boolean nullable, @Nullable String comment) {
            this(name, type, nullable, comment, null);
        }

        /** A column no transform says anything about. */
        public Column(
                String name, String type, boolean nullable, @Nullable String comment, @Nullable String mergedFrom) {
            this(name, type, nullable, comment, mergedFrom, null, null);
        }
    }
}
