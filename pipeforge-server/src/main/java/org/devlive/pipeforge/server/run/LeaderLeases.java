/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.run;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The leases of the leading masters in the metastore's {@code leader} table, which the masters of a
 * cluster with standbys compete for. The server only reads them, to show who leads since when.
 */
@Repository
public class LeaderLeases {

    private static final Logger LOG = LoggerFactory.getLogger(LeaderLeases.class);

    private final JdbcClient jdbc;

    public LeaderLeases(DataSource metastoreDataSource) {
        this.jdbc = JdbcClient.create(metastoreDataSource);
    }

    /**
     * The lease of the cluster whose masters are {@code masters}: the one held at one of them, or the
     * only lease there is; {@code null} when the masters elect no leader, or the lease cannot be read.
     */
    public ClusterView.@Nullable Leadership of(Collection<String> masters) {
        List<ClusterView.Leadership> leases;
        try {
            leases = jdbc.sql("SELECT holder, address, leader_epoch, acquired_at, renewed_at FROM leader"
                            + " ORDER BY renewed_at DESC")
                    .query((rs, row) -> new ClusterView.Leadership(
                            rs.getString("address"),
                            rs.getLong("leader_epoch"),
                            rs.getObject("acquired_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                            rs.getObject("renewed_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                            rs.getString("holder").isEmpty()))
                    .list();
        } catch (RuntimeException e) {
            LOG.debug("The leader leases cannot be read", e);
            return null;
        }
        return leases.stream()
                .filter(lease -> masters.contains(lease.address()))
                .findFirst()
                .orElse(leases.size() == 1 ? leases.get(0) : null);
    }
}
