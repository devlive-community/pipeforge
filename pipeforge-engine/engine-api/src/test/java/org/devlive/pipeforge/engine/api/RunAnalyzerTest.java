/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.engine.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

class RunAnalyzerTest {

    /** Three nodes; the source sends {@code bytes} to the other tasks. */
    private static List<NodeMetrics> nodes(long rows, double sourceBusy, double sinkBusy, long bytes) {
        return List.of(
                new NodeMetrics("src", "source", rows, rows, 0, 0, sourceBusy, 0, bytes),
                new NodeMetrics("map", "transform", rows, rows, 0, 0, 0.05, bytes, 0),
                new NodeMetrics("out", "sink", rows, rows, 0, 0, sinkBusy, 0, 0));
    }

    /** A sample: times in milliseconds, waits summed over the tasks. */
    private static JobMetrics sample(
            long elapsed,
            long running,
            long readerWait,
            long writerWait,
            long backpressured,
            long bytes,
            List<NodeMetrics> nodes) {
        long rows = nodes.isEmpty() ? 0 : nodes.get(0).rowsOut();
        return new JobMetrics(
                elapsed,
                rows,
                rows,
                0,
                0,
                0,
                0,
                Rate.ZERO,
                Rate.ZERO,
                readerWait,
                writerWait,
                4,
                4,
                nodes,
                bytes,
                backpressured,
                running == 0 ? -1 : (double) backpressured / running,
                0,
                0,
                0,
                0,
                running,
                0);
    }

    private record Case(
            String name, JobMetrics metrics, Bottleneck.Kind kind, @Nullable String node, String firstEvidence) {}

    @Test
    void concludesFromTheSharesOfTheWaits() {
        List<Case> cases = List.of(
                new Case(
                        "readers wait for the write queue",
                        sample(10_000, 40_000, 28_000, 0, 0, 0, nodes(1000, 0.1, 0.9, 0)),
                        Bottleneck.Kind.TARGET,
                        "out",
                        "readerWaitShare"),
                new Case(
                        "tasks wait for buffers of a busy sink",
                        sample(10_000, 40_000, 0, 0, 24_000, 9_000, nodes(1000, 0.1, 0.8, 9_000)),
                        Bottleneck.Kind.TARGET,
                        "out",
                        "backpressuredShare"),
                new Case(
                        "tasks wait for buffers of an idle sink",
                        sample(10_000, 40_000, 0, 0, 24_000, 9_000, nodes(1000, 0.1, 0.2, 9_000)),
                        Bottleneck.Kind.NETWORK,
                        "src",
                        "backpressuredShare"),
                new Case(
                        "no exchange, so waiting for buffers is no network limit",
                        sample(10_000, 40_000, 0, 0, 24_000, 0, nodes(1000, 0.1, 0.2, 0)),
                        Bottleneck.Kind.NONE,
                        null,
                        "readerWaitShare"),
                new Case(
                        "a sink in the chain of its source is just busy",
                        sample(10_000, 40_000, 1_000, 2_000, 0, 0, nodes(1000, 0.3, 0.8, 0)),
                        Bottleneck.Kind.TARGET,
                        "out",
                        "selfTimeRatio"),
                new Case(
                        "write threads wait for rows",
                        sample(10_000, 40_000, 0, 32_000, 0, 0, nodes(1000, 0.3, 0.1, 0)),
                        Bottleneck.Kind.SOURCE,
                        "src",
                        "writerWaitShare"),
                new Case(
                        "the busy source keeps everyone waiting a little",
                        sample(10_000, 40_000, 2_000, 0, 1_000, 0, nodes(1000, 0.9, 0.1, 0)),
                        Bottleneck.Kind.SOURCE,
                        "src",
                        "readerWaitShare"),
                new Case(
                        "nothing waits for long",
                        sample(10_000, 40_000, 4_000, 4_000, 4_000, 0, nodes(1000, 0.3, 0.3, 0)),
                        Bottleneck.Kind.NONE,
                        null,
                        "readerWaitShare"),
                new Case("no task ran yet", sample(500, 0, 0, 0, 0, 0, List.of()), Bottleneck.Kind.UNKNOWN, null, ""));
        for (Case c : cases) {
            Bottleneck bottleneck = RunAnalyzer.analyze("j", JobStatus.SUCCESS, List.of(c.metrics()))
                    .bottleneck();
            assertThat(bottleneck.kind()).as(c.name()).isEqualTo(c.kind());
            assertThat(bottleneck.node()).as(c.name()).isEqualTo(c.node());
            if (!c.firstEvidence().isEmpty()) {
                assertThat(bottleneck.evidence().get(0).metric()).as(c.name()).isEqualTo(c.firstEvidence());
            }
            assertThat(bottleneck.advice().isEmpty())
                    .as(c.name() + ": advice only with a limit")
                    .isEqualTo(c.kind() == Bottleneck.Kind.NONE || c.kind() == Bottleneck.Kind.UNKNOWN);
        }
    }

    /** {@code m} with {@code throttleWaitMs}. */
    private static JobMetrics throttled(JobMetrics m, long throttleWaitMs) {
        return new JobMetrics(
                m.elapsedMs(),
                m.rowsRead(),
                m.rowsWritten(),
                m.rowsFiltered(),
                m.rowsExpanded(),
                m.rowsFailed(),
                m.rowsInFlight(),
                m.readRowsPerSecond(),
                m.writeRowsPerSecond(),
                m.readerWaitMs(),
                m.writerWaitMs(),
                m.parallelism(),
                m.tasksRunning(),
                m.nodes(),
                m.exchangedBytes(),
                m.backpressuredMs(),
                m.backpressuredRatio(),
                m.queueDepth(),
                m.queueCapacity(),
                m.splitsAssigned(),
                m.splitsFinished(),
                m.runningMs(),
                m.memoryBytes(),
                m.rowsDirty(),
                m.dirtySamples(),
                throttleWaitMs);
    }

    @Test
    void aRateLimitThatHoldsTheReadersBackComesFirst() {
        // readers also wait for the write queue: the limit is still what decides the speed
        JobMetrics limited = throttled(sample(10_000, 40_000, 28_000, 0, 0, 0, nodes(1000, 0.1, 0.9, 0)), 12_000);
        Bottleneck bottleneck =
                RunAnalyzer.analyze("j", JobStatus.SUCCESS, List.of(limited)).bottleneck();
        assertThat(bottleneck.kind()).isEqualTo(Bottleneck.Kind.THROTTLE);
        assertThat(bottleneck.node()).isEqualTo("src");
        assertThat(bottleneck.evidence()).containsExactly(new Bottleneck.Evidence("throttleWaitShare", null, 0.3));
        assertThat(bottleneck.advice()).extracting(Bottleneck.Advice::code).containsExactly("rate-limit");
        assertThat(AnalyzeText.format("j", JobStatus.SUCCESS, limited))
                .contains("throttled 12.0s (rate limit)")
                .contains("Bottleneck  THROTTLE at src: readers waited 30% of their time for the rate limit");

        JobMetrics barely = throttled(sample(10_000, 40_000, 28_000, 0, 0, 0, nodes(1000, 0.1, 0.9, 0)), 8_000);
        assertThat(RunAnalyzer.analyze("j", JobStatus.SUCCESS, List.of(barely))
                        .bottleneck()
                        .kind())
                .as("a fifth is not more than a fifth")
                .isEqualTo(Bottleneck.Kind.TARGET);
    }

    @Test
    void theEvidenceAndAdviceNameTheValuesAndTheNode() {
        Bottleneck target = RunAnalyzer.analyze(
                        "j", JobStatus.SUCCESS, List.of(sample(10_000, 40_000, 28_000, 0, 0, 0, nodes(1, 0.1, 0.9, 0))))
                .bottleneck();
        assertThat(target.evidence())
                .containsExactly(
                        new Bottleneck.Evidence("readerWaitShare", null, 0.7),
                        new Bottleneck.Evidence("selfTimeRatio", "out", 0.9));
        assertThat(target.advice())
                .extracting(Bottleneck.Advice::code)
                .containsExactly("sink-parallelism", "check-target");
        assertThat(target.advice().get(0).text()).contains("of out (now 4)");
    }

    @Test
    void aRunningJobIsJudgedOnTheLastTenSecondsAndAnEndedOneOnTheWholeRun() {
        // 20 s in which readers wait for the target, then 10 s in which the writers wait for rows
        List<JobMetrics> samples = List.of(
                sample(10_000, 40_000, 36_000, 0, 0, 0, nodes(1_000, 0.2, 0.8, 0)),
                sample(20_000, 80_000, 72_000, 0, 0, 0, nodes(2_000, 0.2, 0.8, 0)),
                sample(25_000, 100_000, 72_000, 18_000, 0, 0, nodes(2_500, 0.2, 0.8, 0)),
                sample(30_000, 120_000, 72_000, 36_000, 0, 0, nodes(5_000, 0.2, 0.8, 0)));

        RunAnalysis running = RunAnalyzer.analyze("j", JobStatus.RUNNING, samples);
        assertThat(running.windowFromMs()).isEqualTo(20_000);
        assertThat(running.windowToMs()).isEqualTo(30_000);
        assertThat(running.bottleneck().kind()).isEqualTo(Bottleneck.Kind.SOURCE);
        assertThat(running.bottleneck().evidence().get(0).value()).isEqualTo(0.9);
        assertThat(running.rates())
                .contains(new RunAnalysis.NodeRate("out", 300, 300), new RunAnalysis.NodeRate("src", 300, 300));

        RunAnalysis ended = RunAnalyzer.analyze("j", JobStatus.SUCCESS, samples);
        assertThat(ended.windowFromMs()).isZero();
        assertThat(ended.bottleneck().kind()).isEqualTo(Bottleneck.Kind.TARGET);
        assertThat(ended.rates()).contains(new RunAnalysis.NodeRate("out", 5_000 / 30.0, 5_000 / 30.0));

        RunAnalysis young = RunAnalyzer.analyze("j", JobStatus.RUNNING, samples.subList(0, 1));
        assertThat(young.windowFromMs())
                .as("younger than a window: from the start")
                .isZero();
    }

    @Test
    void theJsonFormReadsBack() {
        RunAnalysis analysis = RunAnalyzer.analyze(
                "orders", JobStatus.RUNNING, List.of(sample(10_000, 40_000, 28_000, 0, 0, 0, nodes(10, 0.1, 0.9, 0))));
        String json = analysis.json();
        assertThat(json)
                .startsWith("{\"schemaVersion\":\"2\",\"job\":\"orders\",\"status\":\"RUNNING\"")
                .contains("\"bottleneck\":{\"kind\":\"TARGET\",\"node\":\"out\"")
                .contains("\"code\":\"sink-parallelism\"");
        assertThat(RunAnalysis.fromJson(json)).isEqualTo(analysis);
        assertThat(analysis.text()).contains("Bottleneck  TARGET at out: readers waited 70% of their time");
    }

    /** {@code m} with its tasks and edges. */
    static JobMetrics withTasks(JobMetrics m, List<SubtaskMetrics> subtasks, List<EdgeMetrics> edges) {
        return m.withTasks(subtasks, edges);
    }

    /** A task that ran 10 s, {@code busy} of them busy, after taking {@code rows}. */
    static SubtaskMetrics task(String vertex, int subtask, long rows, long busy) {
        return new SubtaskMetrics(vertex, subtask, "w" + subtask, rows, rows, 10_000, 10_000 - busy, 0);
    }

    static final Path GOLDEN = Path.of("src", "test", "resources", "analyze");

    static void golden(String name, String actual) throws java.io.IOException {
        Path path = GOLDEN.resolve(name);
        if (Boolean.getBoolean("golden.update")) {
            Files.createDirectories(GOLDEN);
            Files.writeString(path, actual, StandardCharsets.UTF_8);
        }
        assertThat(actual).as(name).isEqualTo(Files.readString(path, StandardCharsets.UTF_8));
    }

    @Test
    void oneTaskWithFarMoreRowsThanTheOthersOfItsChainIsSkew() throws Exception {
        // the sink waits for its queue too; the skew of the source explains it, so it comes first
        JobMetrics skewed = withTasks(
                sample(10_000, 40_000, 28_000, 0, 0, 0, nodes(12_000, 0.5, 0.9, 0)),
                List.of(
                        task("src", 0, 1_000, 2_000),
                        task("src", 1, 9_000, 9_000),
                        task("src", 2, 1_000, 2_000),
                        task("src", 3, 1_000, 2_000)),
                List.of());
        RunAnalysis analysis = RunAnalyzer.analyze("orders", JobStatus.SUCCESS, List.of(skewed));
        Bottleneck bottleneck = analysis.bottleneck();
        assertThat(bottleneck.kind()).isEqualTo(Bottleneck.Kind.SKEW);
        assertThat(bottleneck.node()).isEqualTo("src");
        assertThat(bottleneck.evidence())
                .containsExactly(
                        new Bottleneck.Evidence("subtaskRowsIn", "src", 9_000, 1, null),
                        new Bottleneck.Evidence("medianRowsIn", "src", 1_000),
                        new Bottleneck.Evidence("skewFactor", "src", 9));
        assertThat(bottleneck.advice())
                .as("a source is split unevenly")
                .extracting(Bottleneck.Advice::code)
                .containsExactly("split-evenly");
        golden("skew.txt", analysis.text());
        assertThat(RunAnalysis.fromJson(analysis.json())).isEqualTo(analysis);
    }

    @Test
    void aTaskBusyFarLongerThanTheOthersIsSkewToo() {
        JobMetrics slow = withTasks(
                sample(10_000, 30_000, 0, 0, 0, 0, nodes(3_000, 0.3, 0.3, 0)),
                List.of(task("out", 0, 1_000, 1_000), task("out", 1, 1_000, 9_500), task("out", 2, 1_000, 1_200)),
                List.of());
        Bottleneck bottleneck =
                RunAnalyzer.analyze("j", JobStatus.SUCCESS, List.of(slow)).bottleneck();
        assertThat(bottleneck.kind()).isEqualTo(Bottleneck.Kind.SKEW);
        assertThat(bottleneck.evidence().get(0))
                .isEqualTo(new Bottleneck.Evidence("subtaskBusyMs", "out", 9_500, 1, null));
        assertThat(bottleneck.advice())
                .as("not a source: its input is spread unevenly")
                .extracting(Bottleneck.Advice::code)
                .containsExactly("spread-input");
        assertThat(AnalyzeText.evidence(bottleneck.evidence().get(0))).isEqualTo("subtask 1 of out was busy 9.5s");
    }

    @Test
    void smallDifferencesAndSingleTasksAreNoSkew() {
        record Case(String name, List<SubtaskMetrics> tasks) {}
        List<Case> cases = List.of(
                new Case(
                        "twice the median is not more",
                        List.of(
                                task("src", 0, 2_000, 2_000),
                                task("src", 1, 4_000, 2_000),
                                task("src", 2, 2_000, 2_000))),
                new Case(
                        "a large factor of few rows",
                        List.of(task("src", 0, 10, 100), task("src", 1, 900, 100), task("src", 2, 10, 100))),
                new Case(
                        "a large factor of little time",
                        List.of(task("src", 0, 10, 100), task("src", 1, 10, 900), task("src", 2, 10, 100))),
                new Case("one task per chain", List.of(task("src", 0, 9_000, 9_000), task("out", 0, 10, 10))));
        for (Case c : cases) {
            JobMetrics metrics =
                    withTasks(sample(10_000, 40_000, 28_000, 0, 0, 0, nodes(1000, 0.1, 0.9, 0)), c.tasks(), List.of());
            assertThat(RunAnalyzer.analyze("j", JobStatus.SUCCESS, List.of(metrics))
                            .bottleneck()
                            .kind())
                    .as(c.name())
                    .isEqualTo(Bottleneck.Kind.TARGET);
        }
        assertThat(RunAnalyzer.median(List.of(3L, 1L, 2L))).isEqualTo(2);
        assertThat(RunAnalyzer.median(List.of(4L, 1L, 2L, 3L))).isEqualTo(2.5);
    }

    @Test
    void aRunningJobJudgesSkewOnTheWindow() {
        // task 1 took all rows in the first 20 s, then all tasks took the same
        List<SubtaskMetrics> early = List.of(task("src", 0, 0, 0), task("src", 1, 20_000, 0), task("src", 2, 0, 0));
        List<SubtaskMetrics> late =
                List.of(task("src", 0, 5_000, 0), task("src", 1, 25_000, 0), task("src", 2, 5_000, 0));
        List<JobMetrics> samples = List.of(
                withTasks(sample(20_000, 80_000, 0, 0, 0, 0, nodes(20_000, 0.3, 0.3, 0)), early, List.of()),
                withTasks(sample(30_000, 120_000, 0, 0, 0, 0, nodes(35_000, 0.3, 0.3, 0)), late, List.of()));
        assertThat(RunAnalyzer.analyze("j", JobStatus.RUNNING, samples)
                        .bottleneck()
                        .kind())
                .as("even in the last 10 s")
                .isNotEqualTo(Bottleneck.Kind.SKEW);
        assertThat(RunAnalyzer.analyze("j", JobStatus.SUCCESS, samples)
                        .bottleneck()
                        .kind())
                .as("skewed over the whole run")
                .isEqualTo(Bottleneck.Kind.SKEW);
    }

    @Test
    void aNetworkLimitNamesTheEdgeThatSentTheMostOverTheNetwork() throws Exception {
        JobMetrics network = withTasks(
                sample(10_000, 40_000, 0, 0, 24_000, 9_000, nodes(1000, 0.1, 0.2, 9_000)),
                List.of(),
                List.of(
                        new EdgeMetrics("src", "map", 3_000, 1_000, 200, 0),
                        new EdgeMetrics("src", "out", 0, 5_000, 6_400, 7)));
        RunAnalysis analysis = RunAnalyzer.analyze("orders", JobStatus.SUCCESS, List.of(network));
        Bottleneck bottleneck = analysis.bottleneck();
        assertThat(bottleneck.kind()).isEqualTo(Bottleneck.Kind.NETWORK);
        assertThat(bottleneck.evidence())
                .contains(
                        new Bottleneck.Evidence("remoteBytes", "src", 5_000, null, "out"),
                        new Bottleneck.Evidence("creditWaitMs", "src", 6_400, null, "out"));
        golden("network.txt", analysis.text());
    }

    @Test
    void analysesOfVersionOneReadBack() {
        RunAnalysis analysis = RunAnalyzer.analyze(
                "j", JobStatus.SUCCESS, List.of(sample(10_000, 40_000, 28_000, 0, 0, 0, nodes(10, 0.1, 0.9, 0))));
        String v1 = analysis.json()
                .replace("\"schemaVersion\":\"2\"", "\"schemaVersion\":\"1\"")
                .replace(",\"subtask\":null,\"target\":null", "")
                .replace(",\"subtasks\":[],\"edges\":[]", "");
        assertThat(v1).doesNotContain("subtask").doesNotContain("edges");
        RunAnalysis read = RunAnalysis.fromJson(v1);
        assertThat(read.bottleneck()).isEqualTo(analysis.bottleneck());
        assertThat(read.metrics().subtasks()).isEmpty();
    }
}
