/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.core.plan;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.devlive.pipeforge.api.source.Boundedness;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.core.job.InputPartition;
import org.devlive.pipeforge.core.job.NodeKind;

/**
 * The partitioning of every link between two nodes of a plan, and which links are chained (native
 * engine design, section 4). A link takes the partitioning written for it; otherwise the rules
 * choose:
 *
 * <ul>
 *   <li>{@code hash} into a sink with a parallelism above 1 whose input may contain updates or
 *       deletes, so that the changes of one key reach one writer in order;
 *   <li>{@code rebalance} where the parallelism changes;
 *   <li>{@code forward} otherwise.
 * </ul>
 *
 * <p>A node joins the task of its upstream node when it is the only consumer of that node, reads
 * from nothing else, has the same parallelism, receives its rows by {@code forward} and neither
 * of them says {@code chain: false}.
 */
public final class Edges {

    private Edges() {}

    /**
     * A link from node {@code from} to node {@code to}.
     *
     * @param input the position of {@code from} among the inputs of {@code to}
     * @param specified whether the job wrote the partitioning; otherwise the rules chose it
     */
    public record Link(String from, String to, int input, InputPartition partition, boolean specified) {}

    /** The links of {@code nodes} (in topological order), with {@link #mayChange} for the rules. */
    public static List<Link> of(List<PlannedNode> nodes) {
        return of(nodes, mayChange(nodes));
    }

    /**
     * The links of {@code nodes} (in topological order), in the order of the nodes and their inputs.
     *
     * @param changes whether a node's output may contain updates or deletes
     */
    public static List<Link> of(List<PlannedNode> nodes, Predicate<PlannedNode> changes) {
        Map<String, PlannedNode> byId = new HashMap<>();
        nodes.forEach(n -> byId.put(n.id(), n));
        List<Link> links = new ArrayList<>();
        for (PlannedNode node : nodes) {
            for (int i = 0; i < node.inputs().size(); i++) {
                String input = node.inputs().get(i);
                InputPartition written = node.partitions().get(input);
                links.add(
                        written != null
                                ? new Link(input, node.id(), i, written, true)
                                : new Link(input, node.id(), i, choose(byId.get(input), node, changes), false));
            }
        }
        return links;
    }

    /** The partitioning the rules choose for the link from {@code upstream} to {@code downstream}. */
    public static InputPartition choose(PlannedNode upstream, PlannedNode downstream, Predicate<PlannedNode> changes) {
        if (downstream.kind() == NodeKind.SINK && downstream.parallelism() > 1 && changes.test(upstream)) {
            return InputPartition.hash(keys(downstream.inputTables()));
        }
        return upstream.parallelism() == downstream.parallelism() ? InputPartition.FORWARD : InputPartition.REBALANCE;
    }

    /** The primary key of the only table, or none to hash by table and primary key. */
    private static List<String> keys(List<CatalogTable> tables) {
        return tables.size() == 1 ? tables.get(0).primaryKey() : List.of();
    }

    /**
     * Whether {@code downstream} runs in the task of {@code upstream}.
     *
     * @param consumers how many nodes read {@code upstream}
     */
    public static boolean chained(PlannedNode upstream, PlannedNode downstream, Link link, int consumers) {
        return downstream.inputs().size() == 1
                && consumers == 1
                && upstream.parallelism() == downstream.parallelism()
                && link.partition().kind() == InputPartition.Kind.FORWARD
                && upstream.chain()
                && downstream.chain();
    }

    /** How many nodes read each node. */
    public static Map<String, Integer> consumers(Collection<PlannedNode> nodes) {
        Map<String, Integer> consumers = new HashMap<>();
        nodes.forEach(n -> n.inputs().forEach(i -> consumers.merge(i, 1, Integer::sum)));
        return consumers;
    }

    /**
     * Which nodes may emit updates or deletes, until the planner derives change modes (stateful
     * processing design): an unbounded source may, a bounded one does not, and other nodes may when
     * one of their inputs may. A {@code hash} that is not needed costs throughput, a missing one
     * would reorder the changes of a key, so this errs towards {@code hash}.
     */
    public static Predicate<PlannedNode> mayChange(Collection<PlannedNode> nodes) {
        Set<String> changing = new HashSet<>();
        for (PlannedNode node : nodes) {
            boolean value = node.kind() == NodeKind.SOURCE
                    ? node.boundedness() != Boundedness.BOUNDED
                    : node.inputs().stream().anyMatch(changing::contains);
            if (value) {
                changing.add(node.id());
            }
        }
        return node -> changing.contains(node.id());
    }
}
