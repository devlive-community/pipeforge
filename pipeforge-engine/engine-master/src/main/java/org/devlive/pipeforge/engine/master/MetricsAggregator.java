/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.master;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.core.plan.PlannedNode;
import org.devlive.pipeforge.engine.api.EdgeMetrics;
import org.devlive.pipeforge.engine.api.JobMetrics;
import org.devlive.pipeforge.engine.api.NodeMetrics;
import org.devlive.pipeforge.engine.api.Rate;
import org.devlive.pipeforge.engine.api.SubtaskMetrics;
import org.devlive.pipeforge.engine.api.TableMetrics;
import org.devlive.pipeforge.engine.master.graph.JobGraph;
import org.devlive.pipeforge.engine.rpc.OperatorSnapshot;
import org.devlive.pipeforge.engine.rpc.OutputSnapshot;
import org.devlive.pipeforge.engine.rpc.TableSnapshot;
import org.devlive.pipeforge.engine.rpc.TaskMetricsSnapshot;

/**
 * Sums the metrics the tasks report into job and node metrics, and derives the rates from samples
 * taken once per second. Used only on the job master thread.
 */
final class MetricsAggregator {

    /** How the job stands when the metrics are computed. */
    enum Phase {
        RUNNING,
        SUCCEEDED,
        /** Failed or cancelled: rows that did not reach the target count as failed. */
        STOPPED
    }

    private static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(5);

    private record Sample(long nanos, long read, long written) {}

    /** The nodes of every vertex in order: a pipeline from the source to the sink. */
    private final List<PlannedNode> nodes = new ArrayList<>();
    /** Where the nodes of each vertex start in {@link #nodes}. */
    private final Map<String, Integer> offsets = new HashMap<>();

    private final int parallelism;
    private final long started;
    private final Map<String, TaskMetricsSnapshot> tasks = new HashMap<>();
    private final Deque<Sample> window = new ArrayDeque<>();
    private double peakRead;
    private double peakWritten;
    /** The tables each task reported last, by task and by node and table. */
    private final Map<String, Map<String, TableSnapshot>> taskTables = new HashMap<>();
    /** The samples of each table's rows in the rate window: the time in nanoseconds and the rows. */
    private final Map<String, Deque<long[]>> tableWindow = new HashMap<>();
    /** The tables enumerators left out, by node and table, with the reason. */
    private final Map<String, String> enumeratorSkips = new HashMap<>();
    /** Where the nodes of each vertex end in {@link #nodes}. */
    private final Map<String, Integer> tails = new HashMap<>();

    private int splitsAssigned;
    private int splitsFinished;
    private boolean twoPhase;
    private boolean committed;

    private final JobGraph graph;
    /** The worker of every task that reported, by task. */
    private final Map<String, String> workers = new HashMap<>();

    MetricsAggregator(JobGraph graph, long startedNanos) {
        this.graph = graph;
        int tasksTotal = 0;
        for (JobGraph.Vertex vertex : graph.vertices()) {
            offsets.put(vertex.id(), nodes.size());
            nodes.addAll(vertex.nodes());
            tails.put(vertex.id(), nodes.size() - 1);
            tasksTotal += vertex.parallelism();
        }
        this.parallelism = tasksTotal;
        this.started = startedNanos;
    }

    void update(String vertex, int subtask, TaskMetricsSnapshot metrics) {
        update(vertex, subtask, "local", metrics);
    }

    /** The latest report of a task, from the worker it runs on. */
    void update(String vertex, int subtask, String worker, TaskMetricsSnapshot metrics) {
        String key = vertex + "/" + subtask;
        TaskMetricsSnapshot before = tasks.put(key, metrics);
        workers.put(key, worker);
        Map<String, TableSnapshot> known = taskTables.computeIfAbsent(key, k -> new HashMap<>());
        if (before != null && metrics.runningNanos() < before.runningNanos()) {
            // a new attempt of the task counts from 0 again
            known.clear();
        }
        // a periodic report holds only the tables that changed; the values are cumulative
        for (TableSnapshot table : metrics.tables()) {
            known.put(table.node() + "\0" + table.table(), table);
        }
    }

    /** The plugin's enumerator left {@code table} of source {@code node} out. */
    void skipped(String node, String table, String reason) {
        enumeratorSkips.put(node + "\0" + table, reason);
    }

    /**
     * The metrics of every table of every source and sink, by node in the order of the plan and by
     * table: those the plan knows, as {@code WAITING} until a task reports them, and those the tasks
     * report. At most {@link JobMetrics#MAX_TABLES}, those with the most rows; the flag says whether
     * some were left out.
     */
    Map.Entry<List<TableMetrics>, Boolean> tables(long now, Phase phase) {
        Map<String, long[]> counts = new LinkedHashMap<>();
        Map<String, String[]> errors = new HashMap<>();
        Set<String> skipped = new HashSet<>(enumeratorSkips.keySet());
        enumeratorSkips.forEach((key, reason) -> errors.putIfAbsent(key, new String[] {null, reason}));
        for (PlannedNode node : nodes) {
            List<CatalogTable> planned =
                    switch (node.kind()) {
                        case SOURCE -> node.outputTables();
                        case SINK -> node.inputTables();
                        default -> List.of();
                    };
            for (var table : planned) {
                counts.putIfAbsent(node.id() + "\0" + table.id().toQualifiedName(), new long[2]);
            }
        }
        // a table the enumerator left out before any task read it is listed too
        enumeratorSkips.keySet().forEach(key -> counts.putIfAbsent(key, new long[2]));
        for (Map<String, TableSnapshot> known : taskTables.values()) {
            for (var entry : known.entrySet()) {
                var table = entry.getValue();
                long[] count = counts.computeIfAbsent(entry.getKey(), k -> new long[2]);
                count[0] += table.rows();
                count[1] += table.failedBatches();
                if (table.errorCode() != null || table.errorMessage() != null) {
                    errors.put(entry.getKey(), new String[] {table.errorCode(), table.errorMessage()});
                }
                if (table.skipped()) {
                    skipped.add(entry.getKey());
                }
            }
        }
        List<TableMetrics> tables = new ArrayList<>();
        for (var entry : counts.entrySet()) {
            String[] parts = entry.getKey().split("\0", 2);
            String[] error = errors.get(entry.getKey());
            long rows = entry.getValue()[0];
            // the rate over the window, as for the job: from the oldest sample kept to now
            Deque<long[]> samples = tableWindow.computeIfAbsent(entry.getKey(), k -> {
                Deque<long[]> first = new ArrayDeque<>();
                first.add(new long[] {started, 0});
                return first;
            });
            samples.addLast(new long[] {now, rows});
            while (samples.size() > 2 && now - samples.peekFirst()[0] > WINDOW_NANOS) {
                samples.removeFirst();
            }
            long[] start = samples.peekFirst();
            double span = (now - start[0]) / 1e9;
            double rate = phase == Phase.RUNNING && span > 0 ? Math.max(0, rows - start[1]) / span : 0;
            TableMetrics.State state = skipped.contains(entry.getKey())
                    ? TableMetrics.State.SKIPPED
                    : switch (phase) {
                        case SUCCEEDED -> TableMetrics.State.FINISHED;
                        case STOPPED -> TableMetrics.State.FAILED;
                        case RUNNING -> rows > 0 ? TableMetrics.State.RUNNING : TableMetrics.State.WAITING;
                    };
            tables.add(new TableMetrics(
                    parts[0],
                    parts[1],
                    rows,
                    rate,
                    entry.getValue()[1],
                    error == null ? null : error[0],
                    error == null ? null : error[1],
                    state));
        }
        boolean truncated = tables.size() > JobMetrics.MAX_TABLES;
        if (truncated) {
            Set<TableMetrics> kept = new HashSet<>(tables.stream()
                    .sorted(Comparator.comparingLong(TableMetrics::rows).reversed())
                    .limit(JobMetrics.MAX_TABLES)
                    .toList());
            tables.removeIf(t -> !kept.contains(t));
        }
        return Map.entry(tables, truncated);
    }

    /** The tasks that reported, by vertex in the order of the graph and by subtask. */
    List<SubtaskMetrics> subtasks() {
        List<SubtaskMetrics> subtasks = new ArrayList<>();
        for (JobGraph.Vertex vertex : graph.vertices()) {
            for (int i = 0; i < vertex.parallelism(); i++) {
                String key = vertex.id() + "/" + i;
                TaskMetricsSnapshot task = tasks.get(key);
                if (task == null) {
                    continue;
                }
                List<OperatorSnapshot> operators = task.operators();
                long in = operators.isEmpty() ? 0 : operators.get(0).rowsIn();
                long out = operators.isEmpty()
                        ? 0
                        : operators.get(operators.size() - 1).rowsOut();
                subtasks.add(new SubtaskMetrics(
                        vertex.id(),
                        i,
                        workers.getOrDefault(key, "local"),
                        in,
                        out,
                        TimeUnit.NANOSECONDS.toMillis(task.runningNanos()),
                        TimeUnit.NANOSECONDS.toMillis(task.idleNanos()),
                        TimeUnit.NANOSECONDS.toMillis(task.backpressuredNanos())));
            }
        }
        return subtasks;
    }

    /**
     * The edges between vertices, summed over the tasks of their source: output {@code i} of a
     * task is the {@code i}-th edge that leaves its vertex.
     */
    List<EdgeMetrics> edges() {
        List<EdgeMetrics> edges = new ArrayList<>();
        for (JobGraph.Edge edge : graph.edges()) {
            int index = graph.outputs(edge.source()).indexOf(edge);
            int parallelism = graph.vertex(edge.source()).orElseThrow().parallelism();
            long local = 0;
            long remote = 0;
            long wait = 0;
            int queued = 0;
            for (int i = 0; i < parallelism; i++) {
                TaskMetricsSnapshot task = tasks.get(edge.source() + "/" + i);
                if (task == null) {
                    continue;
                }
                for (OutputSnapshot output : task.outputs()) {
                    if (output.index() == index) {
                        local += output.localBytes();
                        remote += output.remoteBytes();
                        wait += output.creditWaitNanos();
                        queued += output.queuedBuffers();
                    }
                }
            }
            edges.add(new EdgeMetrics(
                    edge.source(), edge.target(), local, remote, TimeUnit.NANOSECONDS.toMillis(wait), queued));
        }
        return edges;
    }

    /** The latest report of a task, or {@code null} before its first. */
    @org.jspecify.annotations.Nullable
    TaskMetricsSnapshot latest(String vertex, int subtask) {
        return tasks.get(vertex + "/" + subtask);
    }

    /** The bad rows the tasks skipped, from their latest reports. */
    long rowsDirty() {
        long total = 0;
        for (TaskMetricsSnapshot task : tasks.values()) {
            for (OperatorSnapshot operator : task.operators()) {
                total += operator.rowsDirty();
            }
        }
        return total;
    }

    /** The splits the enumerator assigned, and those of readers that have finished. */
    void splits(int assigned, int finished) {
        splitsAssigned = assigned;
        splitsFinished = finished;
    }

    /** The sink prepared committables: its rows count as written once they are committed. */
    void twoPhase() {
        twoPhase = true;
    }

    void committed() {
        committed = true;
    }

    /** Takes a rate sample and returns the metrics as of {@code now}. */
    JobMetrics sample(long now, int tasksRunning, Phase phase) {
        long[] in = new long[nodes.size()];
        long[] out = new long[nodes.size()];
        long[] filtered = new long[nodes.size()];
        long[] expanded = new long[nodes.size()];
        long[] self = new long[nodes.size()];
        long[] bytesIn = new long[nodes.size()];
        long[] dirty = new long[nodes.size()];
        List<java.util.Map<String, Long>> counters = new ArrayList<>(nodes.size());
        for (int i = 0; i < nodes.size(); i++) {
            counters.add(new java.util.HashMap<>());
        }
        List<org.devlive.pipeforge.core.dirty.DirtySample> samples = new ArrayList<>();
        long[] bytesOut = new long[nodes.size()];
        long running = 0;
        long readerWait = 0;
        long writerWait = 0;
        long backpressured = 0;
        long exchanged = 0;
        int queueDepth = 0;
        int queueCapacity = 0;
        long memory = 0;
        long throttled = 0;
        for (Map.Entry<String, TaskMetricsSnapshot> entry : tasks.entrySet()) {
            TaskMetricsSnapshot task = entry.getValue();
            String vertex = entry.getKey().substring(0, entry.getKey().lastIndexOf('/'));
            int offset = offsets.getOrDefault(vertex, 0);
            running += task.runningNanos();
            readerWait += task.readerWaitNanos();
            writerWait += task.writerWaitNanos();
            backpressured += task.backpressuredNanos();
            exchanged += task.bytesSent();
            queueDepth += task.queueDepth();
            queueCapacity += task.queueCapacity();
            memory += task.memoryBytes();
            throttled += task.throttleWaitNanos();
            samples.addAll(task.dirtySamples());
            if (offset < nodes.size()) {
                bytesIn[offset] += task.bytesReceived();
            }
            Integer tail = tails.get(vertex);
            if (tail != null) {
                bytesOut[tail] += task.bytesSent();
            }
            List<OperatorSnapshot> operators = task.operators();
            for (int i = 0; i < operators.size() && offset + i < nodes.size(); i++) {
                OperatorSnapshot operator = operators.get(i);
                int node = offset + i;
                in[node] += operator.rowsIn();
                out[node] += operator.rowsOut();
                filtered[node] += operator.rowsFiltered();
                expanded[node] += operator.rowsExpanded();
                self[node] += operator.selfTimeNanos();
                dirty[node] += operator.rowsDirty();
                operator.counters().forEach((name, count) -> counters.get(node).merge(name, count, Long::sum));
            }
        }
        int sink = nodes.size() - 1;
        // a source counts what it read as input, also rows it could not pass on
        long read = in[0];
        long totalDirty = 0;
        for (long d : dirty) {
            totalDirty += d;
        }
        long accepted = out[sink];
        long written = twoPhase && !committed && phase != Phase.RUNNING ? 0 : accepted;
        long totalFiltered = 0;
        long totalExpanded = 0;
        for (int i = 1; i < sink; i++) {
            totalFiltered += filtered[i];
            totalExpanded += expanded[i];
        }
        long inFlight = 0;
        long failed = 0;
        switch (phase) {
                // Everything read and not yet accepted by the sink, wherever it is: the identity holds for
                // a snapshot taken while the task moves rows (see OperatorChain.snapshot).
            case RUNNING -> inFlight = read + totalExpanded - totalFiltered - totalDirty - accepted;
            case SUCCEEDED -> inFlight = in[sink] - dirty[sink] - written;
            case STOPPED -> failed = Math.max(0, read + totalExpanded - totalFiltered - totalDirty - written);
        }

        List<NodeMetrics> nodeMetrics = new ArrayList<>(nodes.size());
        for (int i = 0; i < nodes.size(); i++) {
            PlannedNode node = nodes.get(i);
            double ratio = running == 0 ? -1 : Math.min(1.0, (double) self[i] / running);
            long nodeOut = i == sink ? written : out[i];
            nodeMetrics.add(new NodeMetrics(
                    node.id(),
                    node.kind().id(),
                    in[i],
                    nodeOut,
                    filtered[i],
                    expanded[i],
                    ratio,
                    bytesIn[i],
                    bytesOut[i],
                    dirty[i],
                    counters.get(i)));
        }

        window.addLast(new Sample(now, read, written));
        Sample previous = window.size() > 1 ? secondToLast() : null;
        if (previous != null && now > previous.nanos()) {
            double seconds = (now - previous.nanos()) / 1e9;
            if (seconds >= 0.5) {
                peakRead = Math.max(peakRead, (read - previous.read()) / seconds);
                peakWritten = Math.max(peakWritten, (written - previous.written()) / seconds);
            }
        }
        while (window.size() > 2 && now - window.peekFirst().nanos() > WINDOW_NANOS) {
            window.removeFirst();
        }
        long elapsed = now - started;
        Sample first = window.peekFirst();
        double span = (now - first.nanos()) / 1e9;
        double currentRead = span > 0 ? (read - first.read()) / span : 0;
        double currentWritten = span > 0 ? (written - first.written()) / span : 0;
        double seconds = elapsed / 1e9;
        double averageRead = seconds > 0 ? read / seconds : 0;
        double averageWritten = seconds > 0 ? written / seconds : 0;
        // a job shorter than one sample still has a peak: its average
        peakRead = Math.max(peakRead, Math.max(currentRead, averageRead));
        peakWritten = Math.max(peakWritten, Math.max(currentWritten, averageWritten));
        if (phase != Phase.RUNNING) {
            currentRead = 0;
            currentWritten = 0;
        }

        Map.Entry<List<TableMetrics>, Boolean> tables = tables(now, phase);
        return new JobMetrics(
                        TimeUnit.NANOSECONDS.toMillis(elapsed),
                        read,
                        written,
                        totalFiltered,
                        totalExpanded,
                        failed,
                        inFlight,
                        new Rate(currentRead, averageRead, peakRead),
                        new Rate(currentWritten, averageWritten, peakWritten),
                        TimeUnit.NANOSECONDS.toMillis(readerWait),
                        TimeUnit.NANOSECONDS.toMillis(writerWait),
                        parallelism,
                        tasksRunning,
                        nodeMetrics,
                        exchanged,
                        TimeUnit.NANOSECONDS.toMillis(backpressured),
                        running == 0 ? -1 : Math.min(1.0, (double) backpressured / running),
                        queueDepth,
                        queueCapacity,
                        splitsAssigned,
                        splitsFinished,
                        TimeUnit.NANOSECONDS.toMillis(running),
                        memory,
                        totalDirty,
                        samples.stream()
                                .sorted(Comparator.comparingLong(org.devlive.pipeforge.core.dirty.DirtySample::atMs))
                                .limit(org.devlive.pipeforge.core.dirty.DirtySample.MAX_SAMPLES)
                                .toList(),
                        TimeUnit.NANOSECONDS.toMillis(throttled))
                .withTasks(subtasks(), phase == Phase.RUNNING ? edges() : ended(edges()))
                .withTables(tables.getKey(), tables.getValue());
    }

    /** The edges of a job that ended: nothing waits on them any more. */
    private static List<EdgeMetrics> ended(List<EdgeMetrics> edges) {
        return edges.stream()
                .map(e -> new EdgeMetrics(e.source(), e.target(), e.localBytes(), e.remoteBytes(), e.creditWaitMs(), 0))
                .toList();
    }

    private Sample secondToLast() {
        Sample last = window.removeLast();
        Sample previous = window.peekLast();
        window.addLast(last);
        return previous;
    }
}
