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
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * The M1 acceptance benchmark: {@code rows} orders of 20 columns (about 300 bytes a row) copied
 * from MySQL to PostgreSQL by a cluster of the packaged distribution with three workers. It
 * reconciles both sides, follows the run's metrics on the server while it runs, and writes a
 * report in JSON and Markdown. Correctness checks fail the benchmark; the throughput target only
 * when {@code enforce-target} is set, since it holds for the benchmark environment of the
 * performance design, not for any machine.
 *
 * <p>Runs with {@code -Pbenchmark}; settings are system properties {@code pipeforge.benchmark.*},
 * see development/benchmarks in the documentation. Without external databases, MySQL and
 * PostgreSQL run in Docker.
 */
@DisabledOnOs(OS.WINDOWS)
class AcceptanceBenchmark {

    /** The throughput the performance design asks of MySQL → PostgreSQL on 8 slots, rows per second. */
    static final long TARGET_ROWS_PER_SECOND = 300_000;

    /** The most throughput checkpoints every minute may cost, as the performance design asks; percent. */
    static final double CHECKPOINT_COST_TARGET = 3.0;

    /** The database of the metastore the master records checkpoints in, on the PostgreSQL server. */
    static final String METASTORE = "pipeforge_bench_metastore";

    /** Rows per insert when the dataset is made; one statement per chunk keeps transactions small. */
    static final long CHUNK = 1_000_000;

    static String setting(String key, String fallback) {
        String value = System.getProperty("pipeforge.benchmark." + key, "");
        return value.isBlank() ? fallback : value;
    }

    final long rows = Long.parseLong(setting("rows", "100000000"));
    final int parallelism = Integer.parseInt(setting("parallelism", "8"));
    final int slots = Integer.parseInt(setting("slots-per-worker", "4"));
    final int splits = Integer.parseInt(setting("split-count", String.valueOf(parallelism * 4)));
    /** Seconds between checkpoints of the second run; 0 runs the job once, without checkpoints. */
    final int checkpointInterval = Integer.parseInt(setting("checkpoint-interval", "60"));

    final boolean enforceTarget = Boolean.parseBoolean(setting("enforce-target", "false"));
    final Path reports = Path.of(setting("report-dir", "target/benchmark"));

    String mysqlUrl;
    String mysqlUser;
    String mysqlPassword;
    String postgresUrl;
    String postgresUser;
    String postgresPassword;
    String mysqlVersion;
    String postgresVersion;

    @Test
    void copiesMySqlToPostgreSqlOnThreeWorkers() throws Exception {
        MySQLContainer mysql = null;
        PostgreSQLContainer postgres = null;
        Path dist = Path.of(System.getProperty("pipeforge.dist"));
        Path dir = dist.getParent().getParent().resolve("benchmark-run");
        try {
            mysqlUrl = setting("mysql.url", "");
            postgresUrl = setting("postgres.url", "");
            if (mysqlUrl.isEmpty() || postgresUrl.isEmpty()) {
                assumeTrue(
                        DockerClientFactory.instance().isDockerAvailable(),
                        "Docker, or pipeforge.benchmark.mysql.url and .postgres.url, is needed");
            }
            if (mysqlUrl.isEmpty()) {
                mysql = new MySQLContainer(DockerImageName.parse("mysql:8.4")).withDatabaseName("bench");
                mysql.start();
                mysqlUrl = mysql.getJdbcUrl();
                mysqlUser = mysql.getUsername();
                mysqlPassword = mysql.getPassword();
            } else {
                mysqlUser = setting("mysql.user", "root");
                mysqlPassword = setting("mysql.password", "");
            }
            if (postgresUrl.isEmpty()) {
                postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16"));
                postgres.start();
                postgresUrl = postgres.getJdbcUrl();
                postgresUser = postgres.getUsername();
                postgresPassword = postgres.getPassword();
            } else {
                postgresUser = setting("postgres.user", "postgres");
                postgresPassword = setting("postgres.password", "");
            }

            Instant loadStart = Instant.now();
            boolean reused = prepareSource();
            Duration load = Duration.between(loadStart, Instant.now());

            Support.deleteTree(dir);
            Files.createDirectories(dir);
            try (Cluster cluster = new Cluster(dist, dir)) {
                cluster.onEveryHome(home -> Support.installDriverPlugin(home.resolve("plugins")));
                if (checkpointInterval > 0) {
                    startWithCheckpoints(cluster, dir);
                } else {
                    Path master = cluster.startMaster(Duration.ofSeconds(30));
                    for (int i = 1; i <= 3; i++) {
                        cluster.startWorker("worker-" + i, slots, "zone=" + (char) ('a' + i - 1));
                    }
                    cluster.startServer(master);
                }
                cluster.await("/api/v1/cluster", c -> c.path("workers").size() == 3, Duration.ofMinutes(2));
                runAndReport(cluster, load, reused);
            }
        } finally {
            if (mysql != null) {
                mysql.stop();
            }
            if (postgres != null) {
                postgres.stop();
            }
        }
    }

    /**
     * The cluster for checkpoints: the server first, as it creates the metastore's tables in
     * PostgreSQL, then a master that records checkpoints there, and three workers; all keep their
     * checkpoints in one directory of this host.
     */
    void startWithCheckpoints(Cluster cluster, Path dir) throws Exception {
        try (Connection connection = postgres();
                Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + METASTORE);
            statement.execute("CREATE DATABASE " + METASTORE);
        }
        String metastore = withDatabase(postgresUrl, METASTORE);
        String storage = Files.createDirectories(dir.resolve("checkpoints")).toString();
        int[] port = Cluster.freePorts(1);
        cluster.startServer(
                cluster.home("server"),
                "localhost:" + port[0],
                List.of(
                        "--pipeforge.metastore.url=" + metastore,
                        "--pipeforge.metastore.username=" + postgresUser,
                        "--pipeforge.metastore.password=" + postgresPassword));
        cluster.await("/api/v1/version", v -> v.has("version"), Duration.ofMinutes(2));
        cluster.startMasters(
                port,
                Duration.ofSeconds(30),
                Map.of(
                        "PIPEFORGE_MASTER_METASTORE_URL",
                        metastore,
                        "PIPEFORGE_MASTER_METASTORE_USERNAME",
                        postgresUser,
                        "PIPEFORGE_MASTER_METASTORE_PASSWORD",
                        postgresPassword,
                        "PIPEFORGE_CHECKPOINT_DIR",
                        storage));
        for (int i = 1; i <= 3; i++) {
            cluster.startWorker(
                    "worker-" + i,
                    slots,
                    "zone=" + (char) ('a' + i - 1),
                    "localhost:" + port[0],
                    Map.of("PIPEFORGE_CHECKPOINT_DIR", storage));
        }
    }

    /** {@code url} of PostgreSQL with another database, its parameters kept. */
    static String withDatabase(String url, String database) {
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        return base.substring(0, base.lastIndexOf('/') + 1) + database + (query < 0 ? "" : url.substring(query));
    }

    /**
     * What one run of the job measured.
     *
     * @param checkpoints the run's checkpoints as the server listed them while it ran, newest first;
     *     empty without
     */
    record Measured(
            JsonNode run,
            JsonNode metrics,
            JsonNode analysis,
            ArrayNode timeline,
            double seconds,
            double throughput,
            JsonNode checkpoints) {}

    void runAndReport(Cluster cluster, Duration load, boolean reused) throws Exception {
        Measured plain = measure(cluster, 0);
        List<Check> checks = new ArrayList<>(correctness(plain, ""));
        checks.add(splitProgress(plain.timeline(), rows, parallelism));
        checks.add(rateAgreement(plain.timeline(), plain.throughput()));
        String kind = plain.analysis().path("bottleneck").path("kind").asText();
        checks.add(new Check(
                "the run analysis concludes a bottleneck",
                !kind.isEmpty() && !"UNKNOWN".equals(kind),
                kind
                        + (plain.analysis().path("bottleneck").path("node").isTextual()
                                ? " at "
                                        + plain.analysis()
                                                .path("bottleneck")
                                                .path("node")
                                                .asText()
                                : ""),
                false));
        checks.add(new Check(
                "throughput of at least " + TARGET_ROWS_PER_SECOND + " rows/s (benchmark environment)",
                plain.throughput() >= TARGET_ROWS_PER_SECOND,
                String.format(Locale.ROOT, "%.0f rows/s", plain.throughput()),
                !enforceTarget));

        Measured checkpointed = null;
        Measured again = null;
        if (checkpointInterval > 0) {
            // without checkpoints once more: the mean of both runs without cancels what the first run's
            // warm-up of the workers and the caches gives the later ones
            checkpointed = measure(cluster, checkpointInterval);
            again = measure(cluster, 0);
            checks.addAll(correctness(checkpointed, "with checkpoints: "));
            checks.add(checkpointsTaken(checkpointed.checkpoints(), checkpointed.seconds(), checkpointInterval));
            checks.addAll(correctness(again, "again without checkpoints: "));
            double without = (plain.throughput() + again.throughput()) / 2;
            double cost = cost(without, checkpointed.throughput());
            checks.add(new Check(
                    "checkpoints every " + checkpointInterval + " s cost at most " + (int) CHECKPOINT_COST_TARGET
                            + "% of the throughput (benchmark environment)",
                    cost <= CHECKPOINT_COST_TARGET,
                    String.format(
                            Locale.ROOT,
                            "%.0f rows/s with, %.0f rows/s without (%.0f before, %.0f after): %.1f%%",
                            checkpointed.throughput(),
                            without,
                            plain.throughput(),
                            again.throughput(),
                            cost),
                    !enforceTarget || checkpointInterval != 60));
        }

        ObjectNode report = report(load, reused, plain, checkpointed, again, checks);
        Path written = write(report);
        System.out.println("Benchmark report: " + written);
        assertThat(checks).as("checks of the benchmark; report %s", written).allSatisfy(check -> assertThat(
                        check.passed() || check.informational())
                .as("%s: %s", check.name(), check.detail())
                .isTrue());
    }

    /**
     * Copies the dataset into a new target table and follows the run as the Web UI does: its
     * metrics and split progress every few seconds.
     *
     * @param interval seconds between checkpoints; 0 turns them off
     */
    Measured measure(Cluster cluster, int interval) throws Exception {
        prepareTarget();
        String checkpointing = interval > 0
                ? "checkpoint.interval: " + interval + "s"
                // the cluster may keep checkpoints; this run takes none
                : "checkpoint.enabled: false";
        String job =
                """
                version: 1
                name: %s
                env:
                  parallelism: %d
                  %s
                source:
                  - id: orders
                    type: jdbc-mysql
                    url: %s
                    username: %s
                    password: %s
                    table: bench.orders
                    split.count: %d
                    fetch-size: 5000
                sink:
                  - id: warehouse
                    type: jdbc-postgres
                    url: %s
                    username: %s
                    password: %s
                    table: public.orders
                """
                        .formatted(
                                interval > 0 ? "m1-benchmark-checkpoints" : "m1-benchmark",
                                parallelism,
                                checkpointing,
                                mysqlUrl,
                                mysqlUser,
                                mysqlPassword,
                                splits,
                                postgresUrl,
                                postgresUser,
                                postgresPassword);
        String id = cluster.post("/api/v1/runs", Map.of("definition", job))
                .path("id")
                .asText();

        ArrayNode timeline = Cluster.JSON.createArrayNode();
        // a run that succeeds deletes its checkpoints, and one keeps only the latest while it runs:
        // each is kept as last seen
        java.util.TreeMap<Long, JsonNode> seen = new java.util.TreeMap<>(java.util.Comparator.reverseOrder());
        long started = System.nanoTime();
        JsonNode detail;
        for (; ; ) {
            detail = cluster.get("/api/v1/runs/" + id);
            if (Support.ended(detail)) {
                break;
            }
            if ("RUNNING".equals(detail.path("run").path("status").asText())) {
                JsonNode metrics = cluster.get("/api/v1/runs/" + id + "/metrics");
                ObjectNode sample = timeline.addObject();
                sample.put("seconds", (System.nanoTime() - started) / 1_000_000_000.0);
                sample.put("rowsRead", metrics.path("rowsRead").asLong());
                sample.put("rowsWritten", metrics.path("rowsWritten").asLong());
                sample.put(
                        "readRowsPerSecond", metrics.path("readRowsPerSecond").asDouble());
                sample.put(
                        "writeRowsPerSecond", metrics.path("writeRowsPerSecond").asDouble());
                sample.put("splitsFinished", metrics.path("splitsFinished").asInt());
                sample.put("splitsTotal", metrics.path("splitsTotal").asInt());
                if (interval > 0) {
                    for (JsonNode checkpoint : cluster.get("/api/v1/runs/" + id + "/checkpoints")) {
                        seen.put(checkpoint.path("id").asLong(), checkpoint);
                    }
                }
            }
            Thread.sleep(5_000);
        }
        JsonNode run = detail.path("run");
        double seconds = Duration.between(
                                Instant.parse(run.path("startedAt").asText()),
                                Instant.parse(run.path("endedAt").asText()))
                        .toMillis()
                / 1000.0;
        return new Measured(
                run,
                cluster.get("/api/v1/runs/" + id + "/metrics"),
                cluster.get("/api/v1/runs/" + id + "/analysis"),
                timeline,
                seconds,
                rows / Math.max(seconds, 0.001),
                Cluster.JSON.createArrayNode().addAll(seen.values()));
    }

    /** The run succeeded, PostgreSQL has what MySQL has, and every row and split was counted. */
    List<Check> correctness(Measured measured, String prefix) throws Exception {
        String summary =
                "SELECT COUNT(*), SUM(id), SUM(amount), SUM(quantity), COUNT(note), MAX(updated_at)" + " FROM ";
        List<List<String>> source = Support.rows(mysql(), summary + "bench.orders");
        List<List<String>> target = Support.rows(postgres(), summary + "public.orders");
        JsonNode run = measured.run();
        JsonNode metrics = measured.metrics();
        List<Check> checks = new ArrayList<>();
        checks.add(new Check(
                prefix + "the run succeeded",
                "SUCCESS".equals(run.path("status").asText()),
                run.path("status").asText()
                        + (run.path("error").isMissingNode()
                                        || run.path("error").isNull()
                                ? ""
                                : " " + run.path("error")),
                false));
        checks.add(new Check(
                prefix + "PostgreSQL has every row of MySQL, the same sums and NULL counts",
                source.equals(target),
                "MySQL " + source + ", PostgreSQL " + target,
                false));
        checks.add(new Check(
                prefix + "the server counts every row read and written",
                metrics.path("rowsRead").asLong() == rows
                        && metrics.path("rowsWritten").asLong() == rows,
                metrics.path("rowsRead").asLong() + " read, "
                        + metrics.path("rowsWritten").asLong() + " written",
                false));
        checks.add(new Check(
                prefix + "every split was read",
                metrics.path("splitsTotal").asInt() >= splits
                        && metrics.path("splitsFinished").asInt()
                                == metrics.path("splitsTotal").asInt(),
                metrics.path("splitsFinished").asInt() + " of "
                        + metrics.path("splitsTotal").asInt(),
                false));
        return checks;
    }

    /** How much of the throughput without checkpoints the run with them lost, percent; negative when it gained. */
    static double cost(double without, double with) {
        return (without - with) / without * 100;
    }

    /** The periodic checkpoints of a run, as the server lists them. */
    static List<JsonNode> periodic(JsonNode checkpoints) {
        List<JsonNode> periodic = new ArrayList<>();
        for (JsonNode checkpoint : checkpoints) {
            if ("PERIODIC".equals(checkpoint.path("reason").asText())) {
                periodic.add(checkpoint);
            }
        }
        return periodic;
    }

    /** How long a checkpoint took, from its trigger to its completion; -1 while it did not complete. */
    static long durationMs(JsonNode checkpoint) {
        if (!checkpoint.path("completedAt").isTextual()) {
            return -1;
        }
        return Duration.between(
                        Instant.parse(checkpoint.path("triggeredAt").asText()),
                        Instant.parse(checkpoint.path("completedAt").asText()))
                .toMillis();
    }

    /**
     * Checkpoints came at the interval and none failed: a run of {@code seconds} completes at least
     * one fewer than fit into it, as the first comes an interval after the start and the last may
     * meet the end of the run.
     */
    static Check checkpointsTaken(JsonNode checkpoints, double seconds, int interval) {
        List<JsonNode> periodic = periodic(checkpoints);
        long completed = periodic.stream()
                .filter(c -> "COMPLETED".equals(c.path("status").asText()))
                .count();
        long failed = periodic.stream()
                .filter(c -> "FAILED".equals(c.path("status").asText()))
                .count();
        long expected = Math.max(0, (long) (seconds / interval) - 1);
        String detail = String.format(
                Locale.ROOT, "%d completed, %d failed in %.0f s at %d s", completed, failed, seconds, interval);
        if (seconds < interval) {
            return new Check(
                    "checkpoints come at the interval and none fails",
                    failed == 0,
                    detail + ": the run is shorter than the interval",
                    true);
        }
        return new Check(
                "checkpoints come at the interval and none fails", failed == 0 && completed >= expected, detail, false);
    }

    /**
     * A check of the report.
     *
     * @param informational reported, but does not fail the benchmark
     */
    record Check(String name, boolean passed, String detail, boolean informational) {}

    /**
     * Split progress matches the run: the total is known from the first sample, the splits read
     * only grow, and their share stays with the share of rows read. The source splits on ranges of
     * equal size, so at most one split per reader is being read: the share of splits read lies
     * between the share of rows read less (parallelism + 1) splits and that share plus one split.
     */
    static Check splitProgress(ArrayNode timeline, long rows, int parallelism) {
        int last = -1;
        int total = -1;
        List<String> problems = new ArrayList<>();
        for (JsonNode sample : timeline) {
            int finished = sample.path("splitsFinished").asInt();
            int splits = sample.path("splitsTotal").asInt();
            double seconds = sample.path("seconds").asDouble();
            if (total < 0) {
                total = splits;
            } else if (splits != total) {
                problems.add(String.format(Locale.ROOT, "%.0f s: total %d, first %d", seconds, splits, total));
            }
            if (finished < last) {
                problems.add(String.format(Locale.ROOT, "%.0f s: %d read after %d", seconds, finished, last));
            }
            last = finished;
            if (splits > 0) {
                double share = (double) finished / splits;
                double read = (double) sample.path("rowsRead").asLong() / rows;
                if (share > read + 1.0 / splits || share < read - (parallelism + 1.0) / splits) {
                    problems.add(String.format(
                            Locale.ROOT,
                            "%.0f s: %d of %d splits read with %.0f%% of the rows",
                            seconds,
                            finished,
                            splits,
                            read * 100));
                }
            }
        }
        return new Check(
                "split progress follows the rows read",
                problems.isEmpty(),
                problems.isEmpty()
                        ? timeline.size() + " sample(s), " + total + " split(s) from the first"
                        : String.join("; ", problems),
                false);
    }

    /**
     * The read rates the server reported while the run ran agree with the measured throughput, within
     * 30%; the first and last samples, when readers start and finish, are left out.
     */
    static Check rateAgreement(ArrayNode timeline, double throughput) {
        List<Double> rates = new ArrayList<>();
        for (int i = 1; i < timeline.size() - 1; i++) {
            rates.add(timeline.get(i).path("readRowsPerSecond").asDouble());
        }
        if (rates.size() < 3) {
            return new Check(
                    "reported rates agree with the measured throughput",
                    true,
                    "too short to compare: " + timeline.size() + " sample(s)",
                    true);
        }
        double mean = rates.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double deviation = Math.abs(mean - throughput) / throughput;
        return new Check(
                "reported rates agree with the measured throughput",
                deviation <= 0.3,
                String.format(
                        Locale.ROOT,
                        "mean reported %.0f rows/s, measured %.0f rows/s (%.0f%% apart)",
                        mean,
                        throughput,
                        deviation * 100),
                false);
    }

    Connection mysql() throws Exception {
        return DriverManager.getConnection(mysqlUrl, mysqlUser, mysqlPassword);
    }

    Connection postgres() throws Exception {
        return DriverManager.getConnection(postgresUrl, postgresUser, postgresPassword);
    }

    /**
     * Makes {@code bench.orders} with {@code rows} rows, or keeps it when it has them already, since
     * making a hundred million rows takes a while. Returns whether it was kept.
     */
    boolean prepareSource() throws Exception {
        try (Connection connection = mysql();
                Statement statement = connection.createStatement()) {
            mysqlVersion = connection.getMetaData().getDatabaseProductVersion();
            statement.execute("CREATE DATABASE IF NOT EXISTS bench");
            try (ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM information_schema.tables"
                    + " WHERE table_schema = 'bench' AND table_name = 'orders'")) {
                result.next();
                if (result.getLong(1) == 1) {
                    try (ResultSet count = statement.executeQuery("SELECT COUNT(*) FROM bench.orders")) {
                        count.next();
                        if (count.getLong(1) == rows) {
                            return true;
                        }
                    }
                }
            }
            statement.execute("DROP TABLE IF EXISTS bench.orders");
            statement.execute("DROP TABLE IF EXISTS bench.digits");
            statement.execute("CREATE TABLE bench.digits (d INT PRIMARY KEY)");
            statement.execute("INSERT INTO bench.digits VALUES (0), (1), (2), (3), (4), (5), (6), (7), (8), (9)");
            statement.execute("CREATE TABLE bench.orders (" + COLUMNS_MYSQL + ")");
            for (long base = 0; base < rows; base += CHUNK) {
                long size = Math.min(CHUNK, rows - base);
                statement.execute("INSERT INTO bench.orders SELECT " + GENERATED.replace("{n}", "(" + base + " + n)")
                        + " FROM (SELECT a.d + b.d * 10 + c.d * 100 + e.d * 1000 + f.d * 10000 + g.d * 100000 AS n"
                        + " FROM bench.digits a, bench.digits b, bench.digits c, bench.digits e,"
                        + " bench.digits f, bench.digits g) numbers WHERE n < " + size);
            }
            return false;
        }
    }

    void prepareTarget() throws Exception {
        try (Connection connection = postgres();
                Statement statement = connection.createStatement()) {
            postgresVersion = connection.getMetaData().getDatabaseProductVersion();
            statement.execute("DROP TABLE IF EXISTS public.orders");
            statement.execute("CREATE TABLE public.orders (" + COLUMNS_POSTGRES + ")");
        }
    }

    /** Twenty columns of an order; with the generated values a row is about 300 bytes. */
    static final String COLUMNS_MYSQL = "id BIGINT PRIMARY KEY, order_no VARCHAR(32) NOT NULL,"
            + " customer_id BIGINT NOT NULL, customer_name VARCHAR(64) NOT NULL, email VARCHAR(80) NOT NULL,"
            + " phone VARCHAR(20), country CHAR(2) NOT NULL, city VARCHAR(40) NOT NULL,"
            + " address VARCHAR(120) NOT NULL, status VARCHAR(12) NOT NULL, currency CHAR(3) NOT NULL,"
            + " amount DECIMAL(14, 2) NOT NULL, discount DECIMAL(5, 2), quantity INT NOT NULL, weight DOUBLE,"
            + " gift TINYINT NOT NULL, created_at DATETIME(3) NOT NULL, updated_at DATETIME(3) NOT NULL,"
            + " ship_date DATE, note VARCHAR(255)";

    static final String COLUMNS_POSTGRES = "id BIGINT PRIMARY KEY, order_no VARCHAR(32) NOT NULL,"
            + " customer_id BIGINT NOT NULL, customer_name VARCHAR(64) NOT NULL, email VARCHAR(80) NOT NULL,"
            + " phone VARCHAR(20), country CHAR(2) NOT NULL, city VARCHAR(40) NOT NULL,"
            + " address VARCHAR(120) NOT NULL, status VARCHAR(12) NOT NULL, currency CHAR(3) NOT NULL,"
            + " amount NUMERIC(14, 2) NOT NULL, discount NUMERIC(5, 2), quantity INT NOT NULL,"
            + " weight DOUBLE PRECISION, gift SMALLINT NOT NULL, created_at TIMESTAMP(3) NOT NULL,"
            + " updated_at TIMESTAMP(3) NOT NULL, ship_date DATE, note VARCHAR(255)";

    /** The values of row {@code {n}}, from 0: deterministic, with NULLs, so runs compare. */
    static final String GENERATED = "{n} + 1, CONCAT('ORD-', LPAD({n}, 12, '0')), {n} % 2000003,"
            + " CONCAT('Customer ', {n} % 2000003), CONCAT('customer', {n} % 2000003, '@example.com'),"
            + " CASE WHEN {n} % 5 = 0 THEN NULL ELSE CONCAT('+1-555-', LPAD({n} % 10000000, 7, '0')) END,"
            + " ELT(1 + {n} % 6, 'US', 'CN', 'DE', 'JP', 'BR', 'FR'),"
            + " ELT(1 + {n} % 6, 'New York', 'Shanghai', 'Berlin', 'Tokyo', 'São Paulo', 'Paris'),"
            + " CONCAT({n} % 9999 + 1, ' Market Street, Building ', {n} % 97, ', Floor ', {n} % 30),"
            + " ELT(1 + {n} % 4, 'NEW', 'PAID', 'SHIPPED', 'DELIVERED'), ELT(1 + {n} % 3, 'USD', 'CNY', 'EUR'),"
            + " ({n} % 1000000) / 100 + 0.99, CASE WHEN {n} % 3 = 0 THEN NULL ELSE ({n} % 50) / 2 END,"
            + " 1 + {n} % 20, CASE WHEN {n} % 7 = 0 THEN NULL ELSE ({n} % 10000) / 8 END, {n} % 2,"
            + " TIMESTAMP('2026-01-01 00:00:00.000') + INTERVAL {n} * 31000 MICROSECOND,"
            + " TIMESTAMP('2026-01-01 00:00:00.000') + INTERVAL {n} * 37000 MICROSECOND,"
            + " CASE WHEN {n} % 4 = 0 THEN NULL ELSE DATE('2026-01-01') + INTERVAL {n} % 365 DAY END,"
            + " CASE WHEN {n} % 3 = 0 THEN NULL ELSE CONCAT('Leave at the front desk; order ', {n},"
            + " ' – call before delivery') END";

    ObjectNode report(
            Duration load,
            boolean reused,
            Measured plain,
            @Nullable Measured checkpointed,
            @Nullable Measured again,
            List<Check> checks) {
        ObjectNode report = Cluster.JSON.createObjectNode();
        report.put("benchmark", "m1-mysql-to-postgresql");
        report.put("schemaVersion", "2");
        report.put("at", Instant.now().toString());
        report.put("passed", checks.stream().allMatch(c -> c.passed() || c.informational()));
        ObjectNode environment = report.putObject("environment");
        environment.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
        environment.put("cpus", Runtime.getRuntime().availableProcessors());
        environment.put(
                "memoryBytes",
                ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean())
                        .getTotalMemorySize());
        environment.put("java", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
        environment.put("commit", setting("commit", "unknown"));
        environment.put("mysql", mysqlVersion);
        environment.put("postgresql", postgresVersion);
        environment.put("databases", setting("mysql.url", "").isEmpty() ? "docker on this host" : "external");
        ObjectNode settings = report.putObject("settings");
        settings.put("rows", rows);
        settings.put("columns", 20);
        settings.put("workers", 3);
        settings.put("slotsPerWorker", slots);
        settings.put("parallelism", parallelism);
        settings.put("splits", splits);
        settings.put("checkpointIntervalSeconds", checkpointInterval);
        ObjectNode result = report.putObject("result");
        result.put("datasetLoadSeconds", load.toMillis() / 1000.0);
        result.put("datasetReused", reused);
        result.put("runSeconds", plain.seconds());
        result.put("rowsPerSecond", plain.throughput());
        result.put("rowsPerSecondPerSlot", plain.throughput() / parallelism);
        result.set("metrics", plain.metrics());
        result.set("bottleneck", plain.analysis().path("bottleneck"));
        if (checkpointed != null && again != null) {
            report.set("checkpoints", checkpointReport(plain, checkpointed, again));
        }
        report.set("timeline", plain.timeline());
        ArrayNode list = report.putArray("checks");
        for (Check check : checks) {
            ObjectNode node = list.addObject();
            node.put("name", check.name());
            node.put("passed", check.passed());
            node.put("informational", check.informational());
            node.put("detail", check.detail());
        }
        return report;
    }

    /**
     * The run with checkpoints: its throughput and what it cost against the mean of the runs without
     * before and after it, and the time, size and task parts of its periodic checkpoints.
     */
    static ObjectNode checkpointReport(Measured plain, Measured checkpointed, Measured again) {
        ObjectNode node = Cluster.JSON.createObjectNode();
        double without = (plain.throughput() + again.throughput()) / 2;
        node.put("runSeconds", checkpointed.seconds());
        node.put("rowsPerSecond", checkpointed.throughput());
        node.put("rowsPerSecondWithout", without);
        node.put("rowsPerSecondBefore", plain.throughput());
        node.put("rowsPerSecondAfter", again.throughput());
        node.put("costPercent", cost(without, checkpointed.throughput()));
        List<JsonNode> periodic = periodic(checkpointed.checkpoints());
        List<Long> durations = new ArrayList<>();
        List<Long> sizes = new ArrayList<>();
        long sync = 0;
        long async = 0;
        long alignment = 0;
        long failed = 0;
        ArrayNode list = Cluster.JSON.createArrayNode();
        // the server lists the newest first
        for (int i = periodic.size() - 1; i >= 0; i--) {
            JsonNode checkpoint = periodic.get(i);
            ObjectNode item = list.addObject();
            item.put("id", checkpoint.path("id").asLong());
            item.put("status", checkpoint.path("status").asText());
            long took = durationMs(checkpoint);
            if ("COMPLETED".equals(checkpoint.path("status").asText())) {
                durations.add(took);
                sizes.add(checkpoint.path("sizeBytes").asLong());
                item.put("durationMs", took);
                item.put("sizeBytes", checkpoint.path("sizeBytes").asLong());
                for (JsonNode task : checkpoint.path("tasks")) {
                    sync = Math.max(sync, task.path("syncMs").asLong());
                    async = Math.max(async, task.path("asyncMs").asLong());
                    alignment = Math.max(alignment, task.path("alignmentMs").asLong());
                }
            } else if ("FAILED".equals(checkpoint.path("status").asText())) {
                failed++;
            }
        }
        node.put("completed", durations.size());
        node.put("failed", failed);
        node.put(
                "meanDurationMs",
                Math.round(
                        durations.stream().mapToLong(Long::longValue).average().orElse(0)));
        node.put(
                "maxDurationMs",
                durations.stream().mapToLong(Long::longValue).max().orElse(0));
        node.put(
                "meanSizeBytes",
                Math.round(sizes.stream().mapToLong(Long::longValue).average().orElse(0)));
        node.put("maxSizeBytes", sizes.stream().mapToLong(Long::longValue).max().orElse(0));
        node.put("maxTaskSyncMs", sync);
        node.put("maxTaskAsyncMs", async);
        node.put("maxTaskAlignmentMs", alignment);
        node.set("list", list);
        node.set("metrics", checkpointed.metrics());
        node.set("timeline", checkpointed.timeline());
        return node;
    }

    /** Writes the report as JSON and Markdown, named after the time, and as latest.json and latest.md. */
    Path write(ObjectNode report) throws Exception {
        Files.createDirectories(reports);
        String name = "m1-"
                + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                        .withZone(ZoneOffset.UTC)
                        .format(Instant.parse(report.path("at").asText()));
        String json =
                Cluster.JSON.copy().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(report) + "\n";
        String markdown = BenchmarkReport.markdown(report);
        Files.writeString(reports.resolve(name + ".json"), json, StandardCharsets.UTF_8);
        Files.writeString(reports.resolve(name + ".md"), markdown, StandardCharsets.UTF_8);
        Files.writeString(reports.resolve("latest.json"), json, StandardCharsets.UTF_8);
        Files.writeString(reports.resolve("latest.md"), markdown, StandardCharsets.UTF_8);
        return reports.resolve(name + ".md").toAbsolutePath();
    }
}
