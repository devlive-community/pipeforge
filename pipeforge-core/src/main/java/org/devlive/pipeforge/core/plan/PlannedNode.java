/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.plan;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.devlive.pipeforge.api.capability.SupportsSaveMode;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.source.Boundedness;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.core.job.InputPartition;
import org.devlive.pipeforge.core.job.NodeKind;
import org.jspecify.annotations.Nullable;

/**
 * A node of the logical plan.
 *
 * @param id the node id
 * @param kind source, transform or sink
 * @param type the component identifier
 * @param plugin {@code id@version} of the plugin that provides the component
 * @param inputs the upstream node ids
 * @param inputsImplied whether the inputs were taken from the preceding node
 * @param parallelism the parallelism of the node
 * @param boundedness whether a source ends; {@code null} for other nodes
 * @param config the effective options, as passed to the factory
 * @param options the effective options with their origin, for explain
 * @param inputTables the tables the node receives, merged across its inputs
 * @param outputTables the tables the node produces; empty for sinks
 * @param component the resolved component, used to create the runtime instances
 * @param partitions the partitioning written for some of the inputs, by input id; {@link Edges}
 *     chooses it for the others
 * @param chain whether the node may run in one task with its neighbours
 * @param saveModes what a sink with save modes runs before its first write, one plan per target
 *     table; empty for other nodes
 * @param rollback how a sink takes back what a failed run wrote, or {@code null} when it keeps it
 * @param pushedFilters the conditions of the filter after a source that the source applies, by
 *     table; empty for other nodes
 */
public record PlannedNode(
        String id,
        NodeKind kind,
        String type,
        String plugin,
        List<String> inputs,
        boolean inputsImplied,
        int parallelism,
        @Nullable Boundedness boundedness,
        ReadonlyConfig config,
        List<PlannedOption> options,
        List<CatalogTable> inputTables,
        List<CatalogTable> outputTables,
        Component component,
        Map<String, InputPartition> partitions,
        boolean chain,
        List<SupportsSaveMode.Plan> saveModes,
        @Nullable SinkRollback rollback,
        Map<org.devlive.pipeforge.api.row.TableId, PushedFilter> pushedFilters) {

    public PlannedNode {
        Objects.requireNonNull(id, "id");
        inputs = List.copyOf(inputs);
        options = List.copyOf(options);
        inputTables = List.copyOf(inputTables);
        outputTables = List.copyOf(outputTables);
        partitions = Collections.unmodifiableMap(new LinkedHashMap<>(partitions));
        saveModes = List.copyOf(saveModes);
        pushedFilters = Collections.unmodifiableMap(new LinkedHashMap<>(pushedFilters));
    }

    /** A node whose source applies no condition of a filter. */
    public PlannedNode(
            String id,
            NodeKind kind,
            String type,
            String plugin,
            List<String> inputs,
            boolean inputsImplied,
            int parallelism,
            @Nullable Boundedness boundedness,
            ReadonlyConfig config,
            List<PlannedOption> options,
            List<CatalogTable> inputTables,
            List<CatalogTable> outputTables,
            Component component,
            Map<String, InputPartition> partitions,
            boolean chain,
            List<SupportsSaveMode.Plan> saveModes,
            @Nullable SinkRollback rollback) {
        this(
                id,
                kind,
                type,
                plugin,
                inputs,
                inputsImplied,
                parallelism,
                boundedness,
                config,
                options,
                inputTables,
                outputTables,
                component,
                partitions,
                chain,
                saveModes,
                rollback,
                Map.of());
    }

    /** This node with the conditions its source applies. */
    public PlannedNode withPushedFilters(Map<org.devlive.pipeforge.api.row.TableId, PushedFilter> filters) {
        return new PlannedNode(
                id,
                kind,
                type,
                plugin,
                inputs,
                inputsImplied,
                parallelism,
                boundedness,
                config,
                options,
                inputTables,
                outputTables,
                component,
                partitions,
                chain,
                saveModes,
                rollback,
                filters);
    }

    /** A node that keeps what it wrote when its run fails. */
    public PlannedNode(
            String id,
            NodeKind kind,
            String type,
            String plugin,
            List<String> inputs,
            boolean inputsImplied,
            int parallelism,
            @Nullable Boundedness boundedness,
            ReadonlyConfig config,
            List<PlannedOption> options,
            List<CatalogTable> inputTables,
            List<CatalogTable> outputTables,
            Component component,
            Map<String, InputPartition> partitions,
            boolean chain,
            List<SupportsSaveMode.Plan> saveModes) {
        this(
                id,
                kind,
                type,
                plugin,
                inputs,
                inputsImplied,
                parallelism,
                boundedness,
                config,
                options,
                inputTables,
                outputTables,
                component,
                partitions,
                chain,
                saveModes,
                null);
    }

    /** A node without save modes. */
    public PlannedNode(
            String id,
            NodeKind kind,
            String type,
            String plugin,
            List<String> inputs,
            boolean inputsImplied,
            int parallelism,
            @Nullable Boundedness boundedness,
            ReadonlyConfig config,
            List<PlannedOption> options,
            List<CatalogTable> inputTables,
            List<CatalogTable> outputTables,
            Component component,
            Map<String, InputPartition> partitions,
            boolean chain) {
        this(
                id,
                kind,
                type,
                plugin,
                inputs,
                inputsImplied,
                parallelism,
                boundedness,
                config,
                options,
                inputTables,
                outputTables,
                component,
                partitions,
                chain,
                List.of());
    }

    /** A node whose inputs are partitioned by {@link Edges} and that may be chained. */
    public PlannedNode(
            String id,
            NodeKind kind,
            String type,
            String plugin,
            List<String> inputs,
            boolean inputsImplied,
            int parallelism,
            @Nullable Boundedness boundedness,
            ReadonlyConfig config,
            List<PlannedOption> options,
            List<CatalogTable> inputTables,
            List<CatalogTable> outputTables,
            Component component) {
        this(
                id,
                kind,
                type,
                plugin,
                inputs,
                inputsImplied,
                parallelism,
                boundedness,
                config,
                options,
                inputTables,
                outputTables,
                component,
                Map.of(),
                true);
    }
}
