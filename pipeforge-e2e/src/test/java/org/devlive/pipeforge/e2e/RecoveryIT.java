/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.devlive.pipeforge.e2e.chaos.FaultProxy;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Recovery on a cluster of the distribution: two masters that elect their leader in a PostgreSQL
 * metastore, three workers and the server copy MySQL rows into PostgreSQL while one fault happens
 * at a time, chosen, not drawn: a worker is killed, the leading master is killed, a worker is cut
 * off from the masters, or the run is paused and resumed at another parallelism. Every run
 * succeeds on its own, and its target holds the rows of the source exactly once, compared row for
 * row. The cluster is whole again before the next one.
 */
@DisabledOnOs(OS.WINDOWS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RecoveryIT {

    static final int ROWS = 300_000;

    /** Rows per second: a run takes about 40 seconds without faults, long enough for one. */
    static final int RATE = 7_500;

    MySQLContainer mysql;
    PostgreSQLContainer postgres;
    Cluster cluster;
    ClusterFaults faults;
    Path dir;

    @BeforeAll
    void start() throws Exception {
        // the unit test phase has no distribution unpacked yet: -Dtest=RecoveryIT runs it in the e2e phase
        assumeTrue(System.getProperty("pipeforge.dist") != null, "the distribution is unpacked for the e2e phase");
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is needed for MySQL and PostgreSQL");
        mysql = new MySQLContainer(DockerImageName.parse("mysql:8.4")).withDatabaseName("shop");
        postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16"));
        mysql.start();
        postgres.start();
        loadSource();
        String metastore = createMetastore();

        Path dist = Path.of(System.getProperty("pipeforge.dist"));
        dir = dist.getParent().getParent().resolve("recovery-run");
        Support.deleteTree(dir);
        Files.createDirectories(dir);
        String checkpoints = Files.createDirectories(dir.resolve("checkpoints")).toString();
        cluster = new Cluster(dist, dir);
        faults = new ClusterFaults(cluster, dir.resolve("storage.control"), 38);
        cluster.onEveryHome(home -> Support.installDriverPlugin(home.resolve("plugins")));

        int[] masterPorts = Cluster.freePorts(2);
        cluster.startServer(
                cluster.home("server"),
                "localhost:" + masterPorts[0] + ",localhost:" + masterPorts[1],
                List.of(
                        "--pipeforge.metastore.url=" + metastore,
                        "--pipeforge.metastore.username=" + postgres.getUsername(),
                        "--pipeforge.metastore.password=" + postgres.getPassword()));
        cluster.await("/api/v1/version", v -> v.has("version"), Duration.ofMinutes(2));
        cluster.startMasters(
                masterPorts,
                Duration.ofSeconds(6),
                Map.of(
                        "PIPEFORGE_MASTER_METASTORE_URL",
                        metastore,
                        "PIPEFORGE_MASTER_METASTORE_USERNAME",
                        postgres.getUsername(),
                        "PIPEFORGE_MASTER_METASTORE_PASSWORD",
                        postgres.getPassword(),
                        "PIPEFORGE_MASTER_LEADER_LEASE",
                        "6s",
                        "PIPEFORGE_CHECKPOINT_DIR",
                        checkpoints));
        // the workers reach the masters through proxies, so that one can be cut off
        for (int n = 1; n <= 3; n++) {
            String worker = "worker-" + n;
            List<String> toMasters = new ArrayList<>();
            for (Map.Entry<String, Integer> master : cluster.masters().entrySet()) {
                toMasters.add(faults.link(
                        worker + "->" + master.getKey(), new InetSocketAddress("localhost", master.getValue())));
            }
            cluster.startWorker(
                    worker,
                    4,
                    "zone=" + worker,
                    String.join(",", toMasters),
                    Map.of("PIPEFORGE_CHECKPOINT_DIR", checkpoints));
        }
        whole();
    }

    @AfterAll
    void stop() throws Exception {
        if (faults != null) {
            faults.close();
        }
        if (cluster != null) {
            cluster.close();
        }
        if (mysql != null) {
            mysql.stop();
        }
        if (postgres != null) {
            postgres.stop();
        }
    }

    @Test
    @Order(1)
    void aKilledWorkerIsReplacedAndEveryRowArrivesOnce() throws Exception {
        String run = startCopying("kill-worker", 3);
        String victim = workerOf(run);
        cluster.kill(victim);
        // a supervisor starts it again later; by then its tasks run elsewhere
        Thread.sleep(10_000);
        cluster.restart(victim);
        assertCopied(run, "kill_worker");
    }

    @Test
    @Order(2)
    void theRunGoesOnWhenTheLeadingMasterIsKilled() throws Exception {
        String run = startCopying("kill-leader", 3);
        long epoch =
                cluster.get("/api/v1/cluster").path("leadership").path("epoch").asLong();
        String leader = leader();
        cluster.kill(leader);
        cluster.await(
                "/api/v1/cluster",
                c -> c.path("leadership").path("epoch").asLong() > epoch
                        && !c.path("leadership").path("released").asBoolean(),
                Duration.ofMinutes(2));
        // it comes back as a standby
        cluster.restart(leader);
        assertCopied(run, "kill_leader");
    }

    @Test
    @Order(3)
    void aWorkerCutOffFromTheMastersIsReplacedAndEveryRowArrivesOnce() throws Exception {
        String run = startCopying("cut-worker", 3);
        String victim = workerOf(run);
        List<FaultProxy> links = cluster.masters().keySet().stream()
                .map(master -> faults.proxy(victim + "->" + master))
                .toList();
        links.forEach(FaultProxy::partition);
        // longer than the heartbeat timeout: the master counts it lost, and it stops its tasks
        Thread.sleep(15_000);
        links.forEach(FaultProxy::heal);
        assertCopied(run, "cut_worker");
    }

    @Test
    @Order(4)
    void aRunPausedAtOneParallelismGoesOnAtAnother() throws Exception {
        String run = startCopying("rescale", 2);
        cluster.post("/api/v1/runs/" + run + "/pause", Map.of());
        cluster.await("/api/v1/runs/" + run, d -> "PAUSED".equals(status(d)), Duration.ofMinutes(2));
        long written = cluster.get("/api/v1/runs/" + run)
                .path("run")
                .path("rowsWritten")
                .asLong();
        assertThat(written).as("it paused midway").isBetween(1L, (long) ROWS - 1);

        cluster.post("/api/v1/runs/" + run + "/resume", Map.of("parallelism", 3));
        cluster.await("/api/v1/runs/" + run, d -> "RUNNING".equals(status(d)), Duration.ofMinutes(2));
        JsonNode tasks = cluster.get("/api/v1/runs/" + run + "/tasks");
        List<Integer> subtasks = new ArrayList<>();
        tasks.forEach(task -> subtasks.add(task.path("subtask").asInt()));
        assertThat(subtasks).as("three readers and writers now").contains(0, 1, 2);
        assertThat(cluster.get("/api/v1/runs/" + run).path("definition").asText())
                .contains("parallelism: 3");
        assertCopied(run, "rescale");
    }

    // ------------------------------------------------------------------ helpers

    /** Submits a copy into its own table and waits until it runs, wrote rows and took a checkpoint. */
    String startCopying(String name, int parallelism) throws Exception {
        String table = name.replace('-', '_');
        try (Connection connection = postgres();
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE public." + table + " (id BIGINT PRIMARY KEY, customer VARCHAR(40) NOT NULL,"
                    + " amount NUMERIC(12, 2) NOT NULL, status VARCHAR(10), created_at TIMESTAMP(3) NOT NULL,"
                    + " note TEXT)");
        }
        String run = cluster.post("/api/v1/runs", Map.of("definition", job(name, table, parallelism)))
                .path("id")
                .asText();
        cluster.await(
                "/api/v1/runs/" + run,
                d -> "RUNNING".equals(status(d))
                        && d.path("run").path("rowsWritten").asLong() > 0,
                Duration.ofMinutes(2));
        cluster.await(
                "/api/v1/runs/" + run + "/checkpoints",
                c -> c.findValuesAsText("status").contains("COMPLETED"),
                Duration.ofMinutes(1));
        return run;
    }

    /** The run succeeds and its target holds every row of the source once, with its values. */
    void assertCopied(String run, String table) throws Exception {
        JsonNode detail = cluster.await("/api/v1/runs/" + run, Support::ended, Duration.ofMinutes(6));
        assertThat(status(detail)).as("%s\n%s", detail, cluster.outputs()).isEqualTo("SUCCESS");
        String columns = "id, customer, amount, status, created_at, note";
        Reconcile.Result result = Reconcile.compare(
                mysql(),
                "SELECT " + columns + " FROM shop.orders ORDER BY id",
                postgres(),
                "SELECT " + columns + " FROM public." + table + " ORDER BY id");
        assertThat(result.same()).as("%s", result).isTrue();
        assertThat(result.rows()).isEqualTo(ROWS);
        whole();
    }

    /** Three workers and two masters, one leading: as before every test. */
    void whole() throws Exception {
        cluster.await(
                "/api/v1/cluster",
                c -> c.path("workers").size() == 3
                        && c.path("masters").findValuesAsText("role").stream()
                                .sorted()
                                .toList()
                                .equals(List.of("LEADER", "STANDBY")),
                Duration.ofMinutes(3));
    }

    /** The worker that runs the first task of a run. */
    String workerOf(String run) throws Exception {
        String id = cluster.get("/api/v1/runs/" + run + "/tasks")
                .get(0)
                .path("worker")
                .asText();
        for (JsonNode worker : cluster.get("/api/v1/cluster").path("workers")) {
            if (worker.path("id").asText().equals(id)) {
                return cluster.workerAt(worker.path("rpcAddress").asText());
            }
        }
        throw new AssertionError("no worker " + id);
    }

    /** The master that leads now. */
    String leader() throws Exception {
        return cluster.masterAt(cluster.get("/api/v1/cluster")
                .path("leadership")
                .path("address")
                .asText());
    }

    static String status(JsonNode detail) {
        return detail.path("run").path("status").asText();
    }

    /** A throttled copy that checkpoints often, restarts while faults last and keeps its progress. */
    String job(String name, String table, int parallelism) {
        return """
                version: 1
                name: %s
                env:
                  parallelism: %d
                  limit.rows-per-second: %d
                  checkpoint.interval: 5s
                  restart.strategy: fixed-delay
                  restart.attempts: 100
                  restart.delay: 2s
                source:
                  - id: orders
                    type: jdbc-mysql
                    url: %s
                    username: %s
                    password: %s
                    table: shop.orders
                    split.count: 12
                sink:
                  - id: warehouse
                    type: jdbc-postgres
                    url: %s
                    username: %s
                    password: %s
                    table: public.%s
                    resume.progress-table: "on"
                """
                .formatted(
                        name,
                        parallelism,
                        RATE,
                        mysql.getJdbcUrl(),
                        mysql.getUsername(),
                        mysql.getPassword(),
                        postgres.getJdbcUrl(),
                        postgres.getUsername(),
                        postgres.getPassword(),
                        table);
    }

    Connection mysql() throws Exception {
        return DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
    }

    Connection postgres() throws Exception {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    /** The orders of {@link ClusterIT}, the first {@link #ROWS} of them. */
    void loadSource() throws Exception {
        try (Connection connection = mysql();
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE shop.digits (d INT PRIMARY KEY)");
            statement.execute("INSERT INTO shop.digits VALUES (0), (1), (2), (3), (4), (5), (6), (7), (8), (9)");
            statement.execute("CREATE TABLE shop.orders (id BIGINT PRIMARY KEY, customer VARCHAR(40) NOT NULL,"
                    + " amount DECIMAL(12, 2) NOT NULL, status VARCHAR(10), created_at DATETIME(3) NOT NULL,"
                    + " note TEXT)");
            statement.execute("INSERT INTO shop.orders SELECT n + 1, CONCAT('customer-', n % 9973),"
                    + " (n % 100000) / 100 + 0.01,"
                    + " CASE WHEN n % 7 = 0 THEN NULL ELSE ELT(1 + n % 3, 'NEW', 'PAID', 'SHIPPED') END,"
                    + " TIMESTAMP('2026-01-01 00:00:00.000') + INTERVAL n * 1001000 MICROSECOND,"
                    + " CASE WHEN n % 11 = 0 THEN NULL ELSE CONCAT('note ', n, ' – ünïcödé') END"
                    + " FROM (SELECT a.d + b.d * 10 + c.d * 100 + e.d * 1000 + f.d * 10000 + g.d * 100000 AS n"
                    + " FROM shop.digits a, shop.digits b, shop.digits c, shop.digits e, shop.digits f,"
                    + " shop.digits g) numbers WHERE n < " + ROWS);
        }
    }

    /** The metastore's database next to the targets; returns its URL. */
    String createMetastore() throws Exception {
        try (Connection connection = postgres();
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE metastore");
        }
        String url = postgres.getJdbcUrl();
        return url.substring(0, url.lastIndexOf('/') + 1) + "metastore";
    }
}
