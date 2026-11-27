/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.run;

import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.devlive.pipeforge.engine.rpc.grpc.LeaderGate;
import org.devlive.pipeforge.engine.rpc.grpc.MasterChannel;
import org.devlive.pipeforge.engine.rpc.proto.ClusterRequest;
import org.devlive.pipeforge.engine.rpc.proto.ClusterStatus;
import org.devlive.pipeforge.engine.rpc.proto.DispatcherServiceGrpc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Which of the configured masters leads, stands by or does not answer, and the lease of the leader. */
class MasterRolesTest {

    final List<Server> servers = new ArrayList<>();

    @AfterEach
    void stop() {
        servers.forEach(Server::shutdownNow);
    }

    /** A master that answers GetCluster while it leads and refuses with NOT_LEADER otherwise. */
    String master(boolean leading, String leader) throws Exception {
        String name = "master-" + UUID.randomUUID();
        servers.add(InProcessServerBuilder.forName(name)
                .addService(io.grpc.ServerInterceptors.intercept(
                        new DispatcherServiceGrpc.DispatcherServiceImplBase() {
                            @Override
                            public void getCluster(ClusterRequest request, StreamObserver<ClusterStatus> answer) {
                                answer.onNext(ClusterStatus.newBuilder()
                                        .setEngineVersion("0.1.0")
                                        .setProtocolVersion("1.0")
                                        .setStartedMs(1)
                                        .build());
                                answer.onCompleted();
                            }
                        },
                        new LeaderGate(() -> leading, () -> leader, () -> name, Set.of())))
                .build()
                .start());
        return name;
    }

    @Test
    void tellsTheLeaderTheStandbysAndTheMastersThatDoNotAnswer() throws Exception {
        String standby = master(false, "");
        String leader = master(true, "");
        String gone = "master-" + UUID.randomUUID();
        MasterChannel channel =
                new MasterChannel(List.of(standby, leader, gone), address -> InProcessChannelBuilder.forName(address)
                        .build());
        try (GrpcMasterClient client = new GrpcMasterClient(channel)) {
            // the first call follows the standby's refusal to the next master
            ClusterView view;
            try {
                view = client.cluster();
            } catch (RuntimeException refused) {
                view = client.cluster();
            }
            assertThat(view.master().address()).isEqualTo(leader);
            assertThat(view.masters())
                    .extracting(ClusterView.MasterNode::address, ClusterView.MasterNode::role)
                    .containsExactly(
                            org.assertj.core.groups.Tuple.tuple(standby, ClusterView.MasterRole.STANDBY),
                            org.assertj.core.groups.Tuple.tuple(leader, ClusterView.MasterRole.LEADER),
                            org.assertj.core.groups.Tuple.tuple(gone, ClusterView.MasterRole.UNREACHABLE));
            assertThat(view.masters().get(2).problem()).startsWith("UNAVAILABLE");
            assertThat(view.leadership()).isNull();
        }
    }

    @Test
    void oneMasterIsTheLeader() throws Exception {
        String only = master(true, "");
        try (GrpcMasterClient client =
                new GrpcMasterClient(InProcessChannelBuilder.forName(only).build(), only)) {
            assertThat(client.cluster().masters())
                    .containsExactly(new ClusterView.MasterNode(only, ClusterView.MasterRole.LEADER, null));
        }
    }

    @Test
    void readsTheLeaseOfTheLeaderFromTheMetastore() {
        var data = new DriverManagerDataSource("jdbc:h2:mem:leases-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        var jdbc = org.springframework.jdbc.core.simple.JdbcClient.create(data);
        LeaderLeases leases = new LeaderLeases(data);
        // no leader table: the masters elect no leader
        assertThat(leases.of(List.of("m1:6123"))).isNull();

        jdbc.sql("CREATE TABLE leader (cluster_name VARCHAR(128) NOT NULL, holder VARCHAR(255) NOT NULL,"
                        + " address VARCHAR(255) NOT NULL, leader_epoch BIGINT NOT NULL, renewals BIGINT NOT NULL,"
                        + " acquired_at TIMESTAMP(3) NOT NULL, renewed_at TIMESTAMP(3) NOT NULL,"
                        + " PRIMARY KEY (cluster_name))")
                .update();
        assertThat(leases.of(List.of("m1:6123"))).isNull();
        Instant acquired = Instant.parse("2026-11-26T08:00:00Z");
        Instant renewed = Instant.parse("2026-11-26T09:30:00.250Z");
        insert(jdbc, "default", "holder-1", "m2:6123", 4, acquired, renewed);
        // the only lease, though the server knows the masters by other names
        assertThat(leases.of(List.of("10.0.0.1:6123")))
                .isEqualTo(new ClusterView.Leadership("m2:6123", 4, acquired, renewed, false));

        insert(jdbc, "other", "", "x:6123", 9, acquired, renewed.plusSeconds(5));
        assertThat(leases.of(List.of("m1:6123", "m2:6123")))
                .extracting(ClusterView.Leadership::epoch)
                .isEqualTo(4L);
        assertThat(leases.of(List.of("x:6123")))
                .extracting(ClusterView.Leadership::released)
                .isEqualTo(true);
        assertThat(leases.of(List.of("nowhere:1")))
                .as("two clusters, neither of these masters")
                .isNull();
    }

    private static void insert(
            org.springframework.jdbc.core.simple.JdbcClient jdbc,
            String cluster,
            String holder,
            String address,
            long epoch,
            Instant acquired,
            Instant renewed) {
        jdbc.sql("INSERT INTO leader VALUES (?, ?, ?, ?, 0, ?, ?)")
                .params(
                        cluster,
                        holder,
                        address,
                        epoch,
                        LocalDateTime.ofInstant(acquired, ZoneOffset.UTC),
                        LocalDateTime.ofInstant(renewed, ZoneOffset.UTC))
                .update();
    }
}
