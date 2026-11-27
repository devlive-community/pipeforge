/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * A cluster made of the packaged distribution: a master, workers and the server, each a process in
 * its own copy of the distribution (hard links, so copies cost nothing), on free ports of this
 * host. The output of every process goes to a file whose end is shown when a step fails.
 */
final class Cluster implements AutoCloseable {

    static final ObjectMapper JSON = new ObjectMapper();

    private final Path dist;
    private final Path dir;
    private final String token = UUID.randomUUID().toString();
    private final Map<String, Process> processes = new LinkedHashMap<>();
    /** How every process was started, to start it again after a fault. */
    private final Map<String, Launch> launches = new LinkedHashMap<>();
    /** Jars every copy of the distribution gets in {@code lib}, such as the chaos framework's storage. */
    private final List<Path> extraJars = new ArrayList<>();
    /** What every copy of the distribution gets before its process starts, such as a driver plugin. */
    private final List<HomeSetup> setups = new ArrayList<>();

    /** Prepares a copy of the distribution. */
    @FunctionalInterface
    interface HomeSetup {
        void prepare(Path home) throws Exception;
    }

    private record Launch(Path home, List<String> command, Map<String, String> environment) {}

    private final Map<String, Integer> workerPorts = new LinkedHashMap<>();
    /** The RPC ports the workers advertise, when they differ from the ones they listen on. */
    private final Map<String, Integer> advertisedPorts = new LinkedHashMap<>();
    /** The masters of a cluster with standbys, by name, with their RPC ports. */
    private final Map<String, Integer> masterPorts = new LinkedHashMap<>();

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private int masterPort;
    private int serverPort;

    Cluster(Path dist, Path dir) {
        this.dist = dist;
        this.dir = dir;
    }

    /**
     * Where the ports of the processes come from: below the ephemeral ranges of macOS (49152 and
     * up) and Linux (32768 and up), from which the local ports of outgoing connections, such as
     * those to the database containers, are taken; a port picked there could be taken before the
     * process binds it.
     */
    static final int FIRST_PORT = 20_000;

    static final int LAST_PORT = 32_000;

    /** The next port to try; starts at random, so that test JVMs side by side rarely meet. */
    private static final java.util.concurrent.atomic.AtomicInteger NEXT = new java.util.concurrent.atomic.AtomicInteger(
            FIRST_PORT + java.util.concurrent.ThreadLocalRandom.current().nextInt(LAST_PORT - FIRST_PORT));

    /** Distinct free ports, none handed out before in this JVM. */
    static int[] freePorts(int count) throws IOException {
        int[] ports = new int[count];
        for (int i = 0; i < count; i++) {
            ports[i] = nextFreePort();
        }
        return ports;
    }

    private static int nextFreePort() throws IOException {
        for (int tries = 0; tries < LAST_PORT - FIRST_PORT; tries++) {
            int port = FIRST_PORT + Math.floorMod(NEXT.getAndIncrement() - FIRST_PORT, LAST_PORT - FIRST_PORT);
            try (ServerSocket socket = new ServerSocket()) {
                socket.setReuseAddress(false);
                socket.bind(new java.net.InetSocketAddress(port));
                return port;
            } catch (IOException e) {
                // taken: the next one
            }
        }
        throw new IOException("no free port between " + FIRST_PORT + " and " + LAST_PORT);
    }

    /** A copy of the distribution for one process; the scripts keep their modes. */
    Path home(String name) throws IOException {
        Path home = dir.resolve(name);
        try (Stream<Path> files = Files.walk(dist)) {
            for (Path file : files.toList()) {
                Path target = home.resolve(dist.relativize(file).toString());
                if (Files.isDirectory(file)) {
                    Files.createDirectories(target);
                } else {
                    try {
                        Files.createLink(target, file);
                    } catch (IOException | UnsupportedOperationException e) {
                        // another file system: copy, keeping the modes
                        Files.copy(file, target, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                    }
                }
            }
        }
        for (Path jar : extraJars) {
            Files.copy(
                    jar,
                    home.resolve("lib").resolve(jar.getFileName()),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        try (Stream<Path> scripts = Files.list(home.resolve("bin"))) {
            for (Path script : scripts.toList()) {
                script.toFile().setExecutable(true);
            }
        }
        for (HomeSetup setup : setups) {
            try {
                setup.prepare(home);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("preparing " + home + " failed", e);
            }
        }
        return home;
    }

    private Map<String, String> environment(String javaOpts) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("JAVA_HOME", System.getProperty("java.home"));
        environment.put("JAVA_OPTS", javaOpts);
        environment.put("PIPEFORGE_CLUSTER_TOKEN", token);
        return environment;
    }

    private Process launch(String name, Path home, List<String> command, Map<String, String> environment)
            throws IOException {
        Files.createDirectories(dir.resolve("logs"));
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(home.toFile())
                .redirectErrorStream(true)
                .redirectOutput(dir.resolve("logs/" + name + ".out").toFile());
        builder.environment().putAll(environment);
        Process process = builder.start();
        processes.put(name, process);
        launches.put(name, new Launch(home, List.copyOf(command), Map.copyOf(environment)));
        return process;
    }

    /** Prepares every copy of the distribution made from now on with {@code setup}. */
    void onEveryHome(HomeSetup setup) {
        setups.add(setup);
    }

    /** Puts {@code jar} into the {@code lib} of every copy of the distribution made from now on. */
    void addJar(Path jar) {
        extraJars.add(jar);
    }

    /** Whether the process runs. */
    boolean alive(String name) {
        Process process = processes.get(name);
        return process != null && process.isAlive();
    }

    /** Asks a process to stop (SIGTERM), as an operator or a supervisor does, and waits for it. */
    void terminate(String name) throws InterruptedException {
        Process process = processes.get(name);
        process.destroy();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor(30, TimeUnit.SECONDS);
        }
    }

    /**
     * Starts a process that ended again, as its supervisor would, from the same copy of the
     * distribution and with the same settings; its output goes on in the same file.
     */
    void restart(String name) throws IOException {
        if (alive(name)) {
            return;
        }
        Launch launch = launches.get(name);
        ProcessBuilder builder = new ProcessBuilder(launch.command())
                .directory(launch.home().toFile())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(
                        dir.resolve("logs/" + name + ".out").toFile()));
        builder.environment().putAll(launch.environment());
        processes.put(name, builder.start());
    }

    /** The port of the master's RPC. */
    int masterPort() {
        return masterPort;
    }

    /** Where the copies of the distribution and the output of the processes are. */
    Path dir() {
        return dir;
    }

    /** Starts the master with the plugins of its home; lost workers are noticed after {@code heartbeatTimeout}. */
    Path startMaster(Duration heartbeatTimeout) throws IOException {
        return startMaster(heartbeatTimeout, Map.of());
    }

    /** Starts the master with more {@code PIPEFORGE_*} settings, such as its checkpoint storage. */
    Path startMaster(Duration heartbeatTimeout, Map<String, String> settings) throws IOException {
        Path home = home("master");
        masterPort = freePorts(1)[0];
        Map<String, String> environment = environment("-Xms128m -Xmx768m");
        environment.putAll(settings);
        environment.put("PIPEFORGE_MASTER_RPC_PORT", String.valueOf(masterPort));
        environment.put("PIPEFORGE_MASTER_HEARTBEAT_INTERVAL", "1s");
        environment.put("PIPEFORGE_MASTER_HEARTBEAT_TIMEOUT", heartbeatTimeout.toSeconds() + "s");
        launch("master", home, List.of(home.resolve("bin/pipeforge-master.sh").toString(), "run"), environment);
        return home;
    }

    /**
     * Starts a master on each of {@code ports}, {@code master-1} and on, that elect their leader in the
     * metastore of {@code settings} (with {@code PIPEFORGE_MASTER_METASTORE_URL}); returns the home
     * of the first. Start the server on that metastore first: it creates the tables.
     */
    Path startMasters(int[] ports, Duration heartbeatTimeout, Map<String, String> settings) throws IOException {
        Path first = null;
        for (int i = 1; i <= ports.length; i++) {
            String name = "master-" + i;
            Path home = home(name);
            int port = ports[i - 1];
            Map<String, String> environment = environment("-Xms128m -Xmx768m");
            environment.putAll(settings);
            environment.put("PIPEFORGE_MASTER_HOST", "localhost");
            environment.put("PIPEFORGE_MASTER_RPC_PORT", String.valueOf(port));
            environment.put("PIPEFORGE_MASTER_HEARTBEAT_INTERVAL", "1s");
            environment.put("PIPEFORGE_MASTER_HEARTBEAT_TIMEOUT", heartbeatTimeout.toSeconds() + "s");
            launch(name, home, List.of(home.resolve("bin/pipeforge-master.sh").toString(), "run"), environment);
            masterPorts.put(name, port);
            if (first == null) {
                first = home;
                masterPort = port;
            }
        }
        return first;
    }

    /** The masters of the cluster by name, with their RPC ports. */
    Map<String, Integer> masters() {
        return Map.copyOf(masterPorts);
    }

    /** The name of the master at {@code address}, such as {@code localhost:20123}. */
    String masterAt(String address) {
        return masterPorts.entrySet().stream()
                .filter(e -> address.endsWith(":" + e.getValue()))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no master at " + address + " among " + masterPorts));
    }

    void startWorker(String name, int slots, String labels) throws IOException {
        startWorker(name, slots, labels, "localhost:" + masterPort, Map.of());
    }

    /**
     * Starts a worker that finds the master at {@code master}, for example through a proxy of the
     * chaos framework, with more {@code PIPEFORGE_*} settings.
     */
    void startWorker(String name, int slots, String labels, String master, Map<String, String> settings)
            throws IOException {
        startWorker(name, slots, labels, master, settings, freePorts(2));
    }

    /**
     * Starts a worker on the RPC and data {@code ports} given, for example ones the chaos
     * framework's proxies lead to while the worker advertises the proxies' ports.
     */
    void startWorker(String name, int slots, String labels, String master, Map<String, String> settings, int[] ports)
            throws IOException {
        Path home = home(name);
        Map<String, String> environment = environment("-Xms128m -Xmx768m");
        environment.putAll(settings);
        environment.put("PIPEFORGE_WORKER_MASTER_ADDRESS", master);
        environment.put("PIPEFORGE_WORKER_HOST", "localhost");
        environment.put("PIPEFORGE_WORKER_RPC_PORT", String.valueOf(ports[0]));
        environment.put("PIPEFORGE_WORKER_DATA_PORT", String.valueOf(ports[1]));
        environment.put("PIPEFORGE_WORKER_SLOTS", String.valueOf(slots));
        environment.put("PIPEFORGE_WORKER_LABELS", labels);
        launch(name, home, List.of(home.resolve("bin/pipeforge-worker.sh").toString(), "run"), environment);
        workerPorts.put(name, ports[0]);
        String advertised = settings.get("PIPEFORGE_WORKER_RPC_ADVERTISED_PORT");
        if (advertised != null) {
            advertisedPorts.put(name, Integer.parseInt(advertised));
        }
    }

    /** Starts the server of the distribution with the master's plugins, polling the master often. */
    void startServer(Path masterHome) throws IOException {
        startServer(
                masterHome,
                "localhost:" + masterPort,
                List.of("--pipeforge.metastore.url=jdbc:h2:file:" + dir.resolve("metastore/pipeforge")));
    }

    /**
     * Starts the server with the master's plugins on the masters at {@code masters} ({@code
     * host:port,host:port}), with the metastore settings {@code metastore} as command line options.
     */
    void startServer(Path masterHome, String masters, List<String> metastore) throws IOException {
        serverPort = freePorts(1)[0];
        Path jar;
        try (Stream<Path> jars = Files.list(masterHome.resolve("lib/server"))) {
            jar = jars.filter(p -> p.getFileName().toString().endsWith("-exec.jar"))
                    .findFirst()
                    .orElseThrow();
        }
        List<String> command = List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xms128m",
                "-Xmx768m",
                "-jar",
                jar.toString(),
                "--server.address=127.0.0.1",
                "--server.port=" + serverPort,
                "--pipeforge.plugin.paths=" + masterHome.resolve("plugins"),
                "--pipeforge.master.address=" + masters,
                "--pipeforge.master.token=" + token,
                "--pipeforge.master.poll-interval=500ms",
                "--pipeforge.master.metrics-interval=1s");
        command = new ArrayList<>(command);
        command.addAll(metastore);
        launch("server", masterHome, command, Map.of());
    }

    /** The server's address. */
    String serverUrl() {
        return "http://127.0.0.1:" + serverPort;
    }

    /** What a run of the pipeforge command printed and how it exited. */
    record Command(int exit, String out, String err) {}

    /** Runs the pipeforge command of {@code home} against the server, in English. */
    Command pipeforge(Path home, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(home.resolve("bin/pipeforge").toString());
        command.add("--server");
        command.add(serverUrl());
        command.addAll(List.of(args));
        Path out = Files.createTempFile(dir, "cli", ".out");
        Path err = Files.createTempFile(dir, "cli", ".err");
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(dir.toFile())
                .redirectOutput(out.toFile())
                .redirectError(err.toFile());
        builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
        builder.environment().put("PIPEFORGE_LANG", "en-US");
        Process process = builder.start();
        if (!process.waitFor(5, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new AssertionError("pipeforge " + String.join(" ", args) + " did not end");
        }
        return new Command(process.exitValue(), Files.readString(out), Files.readString(err));
    }

    /** The name of the worker whose RPC address, bound or advertised, is {@code address}. */
    String workerAt(String address) {
        return Stream.concat(advertisedPorts.entrySet().stream(), workerPorts.entrySet().stream())
                .filter(e -> address.endsWith(":" + e.getValue()))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElseThrow(() -> new AssertionError("no worker at " + address + " among " + workerPorts));
    }

    /** Ends a process at once, as a crash or a lost host would. */
    void kill(String name) throws InterruptedException {
        Process process = processes.get(name);
        process.destroyForcibly();
        process.waitFor(30, TimeUnit.SECONDS);
    }

    JsonNode get(String path) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder(uri(path)).GET());
    }

    JsonNode post(String path, Object body) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + serverPort + path);
    }

    private JsonNode send(HttpRequest.Builder request) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(
                request.timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode body = response.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(response.body());
        if (response.statusCode() >= 300) {
            throw new IOException(
                    "HTTP " + response.statusCode() + " for " + request.build().uri() + ": " + body);
        }
        return body;
    }

    /**
     * Asks {@code path} until the answer satisfies {@code done}; connection errors and error answers
     * count as not yet. Fails with the last answer and the end of every process's output.
     */
    JsonNode await(String path, Predicate<JsonNode> done, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        Object last = null;
        while (System.nanoTime() < deadline) {
            for (Map.Entry<String, Process> entry : processes.entrySet()) {
                if (!entry.getValue().isAlive() && entry.getKey().equals("server")) {
                    throw new AssertionError("the server ended\n" + outputs());
                }
            }
            try {
                JsonNode answer = get(path);
                if (done.test(answer)) {
                    return answer;
                }
                last = answer;
            } catch (IOException e) {
                last = e.getMessage();
            }
            Thread.sleep(500);
        }
        throw new AssertionError("waited " + timeout + " for " + path + "; last answer: " + last + "\n" + outputs());
    }

    /** The last lines of every process's output. */
    String outputs() {
        StringBuilder text = new StringBuilder();
        for (String name : processes.keySet()) {
            Path out = dir.resolve("logs/" + name + ".out");
            try {
                List<String> lines = Files.exists(out) ? Files.readAllLines(out) : List.of();
                text.append("--- ")
                        .append(name)
                        .append(" ---\n")
                        .append(String.join("\n", lines.subList(Math.max(0, lines.size() - 40), lines.size())))
                        .append('\n');
            } catch (IOException e) {
                text.append("--- ")
                        .append(name)
                        .append(": ")
                        .append(e.getMessage())
                        .append('\n');
            }
        }
        return text.toString();
    }

    @Override
    public void close() throws InterruptedException {
        List<String> names = new ArrayList<>(processes.keySet());
        java.util.Collections.reverse(names);
        for (String name : names) {
            Process process = processes.get(name);
            process.destroy();
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        }
    }
}
