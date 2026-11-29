/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.master.graph;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import org.devlive.pipeforge.core.job.InputPartition;
import org.devlive.pipeforge.core.plan.Edges;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.core.plan.PlannedNode;
import org.devlive.pipeforge.engine.rpc.Partitioning;

/**
 * A plan with its operators chained into vertices (native engine design, section 4): a node joins
 * the vertex of its upstream node by the rule of {@link Edges#chained}. The edges between vertices
 * carry the partitioning that the job wrote or that {@link Edges} chose.
 *
 * @param vertices in topological order of their first node
 * @param edges between vertices
 */
public record JobGraph(String job, List<Vertex> vertices, List<Edge> edges) {

    /**
     * A chain of nodes that runs in one task per parallel instance.
     *
     * @param id the ID of its first node
     */
    public record Vertex(String id, List<PlannedNode> nodes, int parallelism) {
        public Vertex {
            nodes = List.copyOf(nodes);
        }

        public PlannedNode head() {
            return nodes.get(0);
        }

        public PlannedNode tail() {
            return nodes.get(nodes.size() - 1);
        }
    }

    /**
     * Rows from the last node of {@code source} to the first node of {@code target}.
     *
     * @param input the position of the source among the inputs of the target's first node
     */
    public record Edge(String source, String target, Partitioning partitioning, int input) {}

    public JobGraph {
        vertices = List.copyOf(vertices);
        edges = List.copyOf(edges);
    }

    public Optional<Vertex> vertex(String id) {
        return vertices.stream().filter(v -> v.id().equals(id)).findFirst();
    }

    /** The edges into {@code vertex}, by input position. */
    public List<Edge> inputs(String vertex) {
        return edges.stream()
                .filter(e -> e.target().equals(vertex))
                .sorted(java.util.Comparator.comparingInt(Edge::input))
                .toList();
    }

    /** The edges out of {@code vertex}. */
    public List<Edge> outputs(String vertex) {
        return edges.stream().filter(e -> e.source().equals(vertex)).toList();
    }

    /** The graph of {@code plan}, with nodes that may emit updates or deletes found by {@link #mayChange}. */
    public static JobGraph of(JobPlan plan) {
        return of(plan, mayChange(plan));
    }

    /**
     * The graph of {@code plan}.
     *
     * @param changes whether a node's output may contain updates or deletes
     */
    public static JobGraph of(JobPlan plan, Predicate<PlannedNode> changes) {
        Map<String, PlannedNode> nodes = new LinkedHashMap<>();
        plan.nodes().forEach(n -> nodes.put(n.id(), n));
        Map<String, Integer> consumers = Edges.consumers(plan.nodes());

        // the partitioning of every node-to-node link
        Map<String, Edges.Link> links = new HashMap<>();
        for (Edges.Link link : Edges.of(plan.nodes(), changes)) {
            links.put(link.from() + "->" + link.to(), link);
        }

        // chains: follow single chained links from every node that starts a vertex
        Map<String, String> vertexOf = new HashMap<>();
        List<List<PlannedNode>> chains = new ArrayList<>();
        for (PlannedNode node : plan.nodes()) {
            if (vertexOf.containsKey(node.id()) || chainsInto(nodes, consumers, links, node)) {
                continue;
            }
            List<PlannedNode> chain = new ArrayList<>(List.of(node));
            PlannedNode current = node;
            while (true) {
                List<String> downstream = plan.downstream(current.id());
                if (downstream.size() != 1) {
                    break;
                }
                PlannedNode next = nodes.get(downstream.get(0));
                if (!chainsInto(nodes, consumers, links, next)) {
                    break;
                }
                chain.add(next);
                current = next;
            }
            chain.forEach(n -> vertexOf.put(n.id(), node.id()));
            chains.add(chain);
        }

        List<Vertex> vertices = new ArrayList<>();
        for (List<PlannedNode> chain : chains) {
            vertices.add(new Vertex(chain.get(0).id(), chain, chain.get(0).parallelism()));
        }
        List<Edge> edges = new ArrayList<>();
        for (Vertex vertex : vertices) {
            PlannedNode head = vertex.head();
            for (int i = 0; i < head.inputs().size(); i++) {
                String input = head.inputs().get(i);
                Edges.Link link = links.get(input + "->" + head.id());
                edges.add(new Edge(vertexOf.get(input), vertex.id(), partitioning(link.partition()), i));
            }
        }
        return new JobGraph(plan.name(), vertices, edges);
    }

    /** Whether {@code node} joins the vertex of its only input. */
    private static boolean chainsInto(
            Map<String, PlannedNode> nodes,
            Map<String, Integer> consumers,
            Map<String, Edges.Link> links,
            PlannedNode node) {
        if (node.inputs().size() != 1) {
            return false;
        }
        String input = node.inputs().get(0);
        return Edges.chained(
                nodes.get(input), node, links.get(input + "->" + node.id()), consumers.getOrDefault(input, 0));
    }

    /** The engine's form of a partitioning. */
    static Partitioning partitioning(InputPartition partition) {
        return new Partitioning(Partitioning.Kind.valueOf(partition.kind().name()), partition.keys());
    }

    /** Which nodes may emit updates or deletes: see {@link Edges#mayChange}. */
    public static Predicate<PlannedNode> mayChange(JobPlan plan) {
        return Edges.mayChange(plan.nodes());
    }
}
