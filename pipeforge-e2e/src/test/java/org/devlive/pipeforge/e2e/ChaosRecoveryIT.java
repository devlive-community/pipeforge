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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.devlive.pipeforge.e2e.chaos.Chaos;
import org.devlive.pipeforge.e2e.chaos.ChaosJar;
import org.devlive.pipeforge.e2e.chaos.ChaosPlan;
import org.devlive.pipeforge.e2e.chaos.ChaosRecord;
import org.devlive.pipeforge.e2e.chaos.FaultyCheckpointStorageFactory;
import org.devlive.pipeforge.e2e.chaos.Injection;
import org.devlive.pipeforge.e2e.chaos.Target;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The batch recovery scenario of the chaos tests: two masters that elect their leader in a
 * PostgreSQL metastore, three workers and the server copy a large MySQL table into PostgreSQL twice
 * at the same time while a seeded plan, for {@code pipeforge.chaos.minutes} (20 by default, the
 * nightly run), kills and stops workers and the leading master, cuts, slows down and loses packets
 * on the links from the workers to the masters, from the masters to the workers and between the
 * workers, and makes the checkpoint storage fail, stall and keep half files. Every process and
 * link goes through the framework: the workers advertise the ports of proxies in front of theirs.
 *
 * <p>Afterwards both runs succeeded, every fault was injected and healed, and the targets are
 * reconciled with the source row for row: the job whose source and sink share a task keeps the
 * progress of its splits with its rows and must have written every row exactly once; the job whose
 * rows cross workers to a sink of another parallelism is delivered at least once, so it may have
 * written a row more than once, but every copy has the source's values and no row is lost.
 */
@DisabledOnOs(OS.WINDOWS)
class ChaosRecoveryIT {

    static final int ROWS = 1_000_000;

    /** How long the faults go on: {@code -Dpipeforge.chaos.minutes}, 20 by default. */
    static Duration length() {
        return Duration.ofMinutes(Long.getLong("pipeforge.chaos.minutes", 20));
    }

    /**
     * The gaps and faults of a run of {@code length}: a fault every 1 to 3 minutes, each 10 to 60
     * seconds, for 20 minutes; shorter runs scale the gaps down, never below 10 seconds.
     */
    static ChaosPlan.Settings settings(Duration length) {
        if (length.equals(ChaosPlan.NIGHTLY.length())) {
            return ChaosPlan.NIGHTLY;
        }
        Duration gap = max(Duration.ofSeconds(10), length.dividedBy(20));
        return new ChaosPlan.Settings(
                length,
                gap,
                gap.multipliedBy(3),
                Duration.ofSeconds(10),
                min(Duration.ofSeconds(60), max(Duration.ofSeconds(20), length.dividedBy(20))));
    }

    /** What every run covers: one fault of each kind of target at least. */
    static final List<String> CATEGORIES =
            List.of("worker", "leader", "worker->master", "master->worker", "worker<->worker", "storage");

    /** The kind of a target, by its name. */
    static String category(String target) {
        if (target.equals("leader")) {
            return "leader";
        }
        if (target.equals("checkpoints")) {
            return "storage";
        }
        if (target.startsWith("masters->")) {
            return "master->worker";
        }
        if (target.startsWith("workers->")) {
            return "worker<->worker";
        }
        return target.contains("->master") ? "worker->master" : "worker";
    }

    /**
     * The plan of the first seed from {@code seed} on whose faults cover every category: the run of
     * one seed is the same every time, so {@code -Dpipeforge.chaos.seed} replays it.
     */
    static ChaosPlan covering(long seed, ChaosPlan.Settings settings, List<Target> targets) {
        for (long next = seed; next < seed + 10_000; next++) {
            ChaosPlan plan = ChaosPlan.of(next, settings, targets);
            Set<String> covered = new LinkedHashSet<>();
            plan.injections().forEach(i -> covered.add(category(i.target())));
            if (covered.containsAll(CATEGORIES)) {
                return plan;
            }
        }
        throw new IllegalStateException(
                "no plan from seed " + seed + " covers " + CATEGORIES + "; make the run longer");
    }

    MySQLContainer mysql;
    PostgreSQLContainer postgres;

    @Test
    void twoCopiesOfALargeTableSurviveTheFaultsRowForRow() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is needed for MySQL and PostgreSQL");
        mysql = new MySQLContainer(DockerImageName.parse("mysql:8.4")).withDatabaseName("shop");
        postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16"));
        try {
            mysql.start();
            postgres.start();
            run();
        } finally {
            mysql.stop();
            postgres.stop();
        }
    }

    private void run() throws Exception {
        loadSource();
        String metastore = createDatabases();

        Path dist = Path.of(System.getProperty("pipeforge.dist"));
        Path dir = dist.getParent().getParent().resolve("chaos-recovery");
        Support.deleteTree(dir);
        Files.createDirectories(dir);
        long seed = ChaosPlan.runSeed();
        Path control = dir.resolve("storage.control");
        Path checkpoints = Files.createDirectories(dir.resolve("checkpoints"));
        String storage = FaultyCheckpointStorageFactory.location(checkpoints, control);
        Duration length = length();

        try (Cluster cluster = new Cluster(dist, dir);
                ClusterFaults faults = new ClusterFaults(cluster, control, seed)) {
            cluster.addJar(ChaosJar.write(dir.resolve("pipeforge-chaos.jar")));

            cluster.onEveryHome(home -> Support.installDriverPlugin(home.resolve("plugins")));

            // the server first: it creates the tables the masters elect their leader in
            int[] masterPorts = Cluster.freePorts(2);
            Path serverHome = cluster.home("server");
            cluster.startServer(
                    serverHome,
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
                            storage));

            // every link of every worker goes through a proxy of the framework
            List<Target> targets = new ArrayList<>();
            for (int n = 1; n <= 3; n++) {
                String worker = "worker-" + n;
                int[] ports = Cluster.freePorts(2);
                String rpc = faults.link("masters->" + worker, new InetSocketAddress("localhost", ports[0]));
                String data = faults.link("workers->" + worker, new InetSocketAddress("localhost", ports[1]));
                List<String> toMasters = new ArrayList<>();
                for (Map.Entry<String, Integer> master : cluster.masters().entrySet()) {
                    String link = worker + "->" + master.getKey();
                    toMasters.add(faults.link(link, new InetSocketAddress("localhost", master.getValue())));
                    targets.add(faults.linkTarget(link));
                }
                Map<String, String> settings = new LinkedHashMap<>();
                settings.put("PIPEFORGE_CHECKPOINT_DIR", storage);
                settings.put("PIPEFORGE_WORKER_RPC_ADVERTISED_PORT", port(rpc));
                settings.put("PIPEFORGE_WORKER_DATA_ADVERTISED_PORT", port(data));
                cluster.startWorker(worker, 4, "zone=" + worker, String.join(",", toMasters), settings, ports);
                targets.add(Target.process(worker));
                targets.add(faults.linkTarget("masters->" + worker));
                targets.add(faults.linkTarget("workers->" + worker));
            }
            Target leader = faults.alias("leader", () -> leader(cluster));
            Target storageTarget = Target.storage("checkpoints");
            // the leader and the storage are one target each among many: they count three times
            for (int i = 0; i < 3; i++) {
                targets.add(leader);
                targets.add(storageTarget);
            }
            cluster.await(
                    "/api/v1/cluster",
                    c -> c.path("workers").size() == 3
                            && !c.path("leadership").isMissingNode()
                            && !c.path("leadership").isNull(),
                    Duration.ofMinutes(3));

            ChaosPlan plan = covering(seed, settings(length), targets);
            Chaos chaos = new Chaos(
                    "recovery", plan, faults, dist.getParent().getParent().resolve("chaos"));
            List<String> runs = new ArrayList<>();
            try {
                // throttled to last about as long as the faults without them
                long rate = Math.max(500, ROWS / Math.max(1, length.toSeconds()));
                // exactly once needs the progress of the splits with the rows: without it the task fails
                runs.add(submit(cluster, job("orders-exactly", "orders", rate, "    resume.progress-table: \"on\"\n")));
                runs.add(submit(cluster, job("orders-shuffled", "orders_shuffled", rate, "    parallelism: 2\n")));
                for (String run : runs) {
                    cluster.await(
                            "/api/v1/runs/" + run,
                            d -> "RUNNING".equals(d.path("run").path("status").asText()),
                            Duration.ofMinutes(3));
                }
                chaos.start().awaitEnd(length.plusMinutes(10));

                List<ChaosRecord.Event> events = chaos.record().events();
                assertThat(events).hasSize(2 * plan.injections().size());
                assertThat(events)
                        .allSatisfy(e -> assertThat(e.error()).as(e.toString()).isNull());

                // both runs come through, however often they restarted, retried or moved
                for (String run : runs) {
                    JsonNode detail = cluster.await("/api/v1/runs/" + run, Support::ended, length.plusMinutes(30));
                    assertThat(detail.path("run").path("status").asText())
                            .as("run %s: %s", run, detail)
                            .isEqualTo("SUCCESS");
                }
                reconcile();

                // the cluster is whole again: three workers and two masters, one leading
                JsonNode whole = cluster.await(
                        "/api/v1/cluster",
                        c -> c.path("workers").size() == 3
                                && c.path("masters").findValuesAsText("role").stream()
                                        .sorted()
                                        .toList()
                                        .equals(List.of("LEADER", "STANDBY")),
                        Duration.ofMinutes(3));
                assertThat(whole.path("leadership").path("epoch").asLong())
                        .as("a leader was killed or stopped at least once")
                        .isGreaterThan(1);
            } catch (AssertionError | Exception e) {
                Map<String, String> extra = new LinkedHashMap<>();
                extra.put("cluster.json", text(() -> cluster.get("/api/v1/cluster")));
                for (String run : runs) {
                    extra.put("run-" + run + ".json", text(() -> cluster.get("/api/v1/runs/" + run)));
                    extra.put(
                            "attempts-" + run + ".json", text(() -> cluster.get("/api/v1/runs/" + run + "/attempts")));
                }
                keepProcessLogs(dir);
                chaos.keep(dir.resolve("logs"), checkpoints, extra);
                throw new AssertionError("seed " + plan.seed() + ": " + e.getMessage(), e);
            } finally {
                chaos.close();
            }
        }
    }

    /**
     * Copies the log files each process wrote in its own copy of the distribution ({@code
     * <name>/logs}) next to their output in {@code logs/<name>/}, so that a failure keeps them.
     */
    private static void keepProcessLogs(Path dir) {
        try (var homes = Files.list(dir)) {
            for (Path home : homes.toList()) {
                Path logs = home.resolve("logs");
                if (!Files.isDirectory(logs) || home.getFileName().toString().equals("logs")) {
                    continue;
                }
                Path into = dir.resolve("logs").resolve(home.getFileName().toString());
                try (var files = Files.walk(logs)) {
                    for (Path file : files.filter(Files::isRegularFile).toList()) {
                        Path target = into.resolve(logs.relativize(file).toString());
                        Files.createDirectories(target.getParent());
                        Files.copy(file, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        } catch (java.io.IOException e) {
            // the output of the processes is kept anyway
        }
    }

    /** The master that leads now, by the lease the server reads; the first master before there is one. */
    private static String leader(Cluster cluster) throws Exception {
        JsonNode view = cluster.get("/api/v1/cluster");
        String address = view.path("leadership").path("address").asText("");
        return address.isEmpty() ? "master-1" : cluster.masterAt(address);
    }

    private interface Read {
        JsonNode get() throws Exception;
    }

    private static String text(Read read) {
        try {
            return String.valueOf(read.get());
        } catch (Exception unreachable) {
            return "the server did not answer: " + unreachable.getMessage();
        }
    }

    private static String port(String address) {
        return address.substring(address.lastIndexOf(':') + 1);
    }

    private static String submit(Cluster cluster, String definition) throws Exception {
        return cluster.post("/api/v1/runs", Map.of("definition", definition))
                .path("id")
                .asText();
    }

    /**
     * A copy of the orders: checkpoints every 10 seconds, restarts that do not give up while the
     * faults go on, and retries of the run when a failure is not one the restarts take.
     */
    String job(String name, String target, long rate, String sinkSettings) {
        return """
                version: 1
                name: %s
                env:
                  parallelism: 3
                  limit.rows-per-second: %d
                  checkpoint.interval: 10s
                  checkpoint.tolerable-failures: 100
                  restart.strategy: fixed-delay
                  restart.attempts: 1000
                  restart.delay: 3s
                  retry.attempts: 10
                  retry.backoff.initial: 5s
                source:
                  - id: orders
                    type: jdbc-mysql
                    url: %s
                    username: %s
                    password: %s
                    table: shop.orders
                    split.count: 24
                sink:
                  - id: warehouse
                    type: jdbc-postgres
                %s    url: %s
                    username: %s
                    password: %s
                    table: public.%s
                """
                .formatted(
                        name,
                        rate,
                        mysql.getJdbcUrl(),
                        mysql.getUsername(),
                        mysql.getPassword(),
                        sinkSettings,
                        postgres.getJdbcUrl(),
                        postgres.getUsername(),
                        postgres.getPassword(),
                        target);
    }

    private static final String COLUMNS = "id, customer, amount, status, created_at, note";

    /** Both copies against the source, row for row. */
    void reconcile() throws Exception {
        Reconcile.Result exactly = Reconcile.compare(
                mysql(),
                "SELECT " + COLUMNS + " FROM shop.orders ORDER BY id",
                postgres(),
                "SELECT " + COLUMNS + " FROM public.orders ORDER BY id");
        assertThat(exactly.same()).as("exactly once: %s", exactly).isTrue();
        assertThat(exactly.rows()).isEqualTo(ROWS);

        // at least once: duplicates are allowed, as long as each is a true copy of its row
        Reconcile.Result once = Reconcile.compare(
                mysql(),
                "SELECT " + COLUMNS + " FROM shop.orders ORDER BY id",
                postgres(),
                "SELECT DISTINCT " + COLUMNS + " FROM public.orders_shuffled ORDER BY id");
        assertThat(once.same()).as("at least once: %s", once).isTrue();
        assertThat(once.rows()).isEqualTo(ROWS);
    }

    Connection mysql() throws Exception {
        return DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
    }

    Connection postgres() throws Exception {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    /** A million orders, made in MySQL as in {@link ClusterIT}. */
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
                    + " shop.digits g) numbers");
        }
    }

    /**
     * The targets, the one copied exactly once with a primary key and the one copied at least once
     * without, and the metastore's database; returns the metastore's URL.
     */
    String createDatabases() throws Exception {
        try (Connection connection = postgres();
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE public.orders (id BIGINT PRIMARY KEY, customer VARCHAR(40) NOT NULL,"
                    + " amount NUMERIC(12, 2) NOT NULL, status VARCHAR(10), created_at TIMESTAMP(3) NOT NULL,"
                    + " note TEXT)");
            statement.execute("CREATE TABLE public.orders_shuffled (id BIGINT NOT NULL, customer VARCHAR(40) NOT NULL,"
                    + " amount NUMERIC(12, 2) NOT NULL, status VARCHAR(10), created_at TIMESTAMP(3) NOT NULL,"
                    + " note TEXT)");
            statement.execute("CREATE DATABASE metastore");
        }
        String url = postgres.getJdbcUrl();
        return url.substring(0, url.lastIndexOf('/') + 1) + "metastore";
    }

    private static Duration max(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    /** The injections of a plan, for messages. */
    static String describe(List<Injection> injections) {
        return String.join("\n", injections.stream().map(Injection::describe).toList());
    }
}
