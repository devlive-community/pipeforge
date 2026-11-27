/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.client;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The cluster as the master sees it.
 *
 * @param master the leading master
 * @param masters every master the server is configured with, and whether it leads, stands by or does
 *     not answer
 * @param leadership the lease of the leader in the metastore; {@code null} when the masters elect no
 *     leader
 * @param slots slots in all
 * @param slotsUsed slots runs hold
 * @param usage slotsUsed / slots, from 0 to 1
 * @param workers the workers
 */
public record ClusterView(
        Master master,
        List<MasterNode> masters,
        @Nullable Leadership leadership,
        int slots,
        int slotsUsed,
        double usage,
        List<Worker> workers) {

    public ClusterView {
        masters = masters == null ? List.of() : List.copyOf(masters);
        workers = workers == null ? List.of() : List.copyOf(workers);
    }

    /**
     * A master of the cluster.
     *
     * @param role {@code LEADER}, {@code STANDBY} or {@code UNREACHABLE}
     * @param problem why it does not answer, for an unreachable one
     */
    public record MasterNode(String address, String role, @Nullable String problem) {}

    /**
     * The lease of the leading master.
     *
     * @param address where the leader is, as it registered
     * @param epoch one more with every new leader
     * @param acquiredAt when the leader took the lease: the last failover
     * @param renewedAt when the leader last renewed it
     * @param released whether the leader gave it up and no standby took it over yet
     */
    public record Leadership(String address, long epoch, Instant acquiredAt, Instant renewedAt, boolean released) {}
}
