/*
 * Copyright (c) 2026 devlive-community/pipeforge
 *
 * Licensed under the MIT License. See the LICENSE file in the
 * project root for full license text.
 */
package org.devlive.pipeforge.server.run;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.devlive.pipeforge.api.capability.SupportsRollback;
import org.devlive.pipeforge.api.factory.FactoryContext;
import org.devlive.pipeforge.api.factory.JobContext;
import org.devlive.pipeforge.api.factory.SinkFactory;
import org.devlive.pipeforge.api.option.ReadonlyConfig;
import org.devlive.pipeforge.api.table.CatalogTable;
import org.devlive.pipeforge.core.job.JobDefinition;
import org.devlive.pipeforge.core.job.NodeKind;
import org.devlive.pipeforge.core.plan.ComponentProvider;
import org.devlive.pipeforge.core.plan.JobPlan;
import org.devlive.pipeforge.core.plan.PlannedNode;
import org.devlive.pipeforge.core.plan.PluginComponents;
import org.devlive.pipeforge.server.config.JobPlanning;
import org.devlive.pipeforge.server.config.ServerProperties;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Cleans up what runs left on the targets of sinks with {@code on-failure: rollback} (failure
 * handling design, section 4.5): staging tables and rows of runs whose master went away or whose
 * rollback failed. It plans the runs that ended within {@code pipeforge.rollback.lookback} to find
 * their sinks, asks each sink what runs it holds, and cleans up those of a run that ended longer
 * than its {@code rollback.keep-staging} ago: a run that succeeded is finalized, any other is rolled
 * back. Each cleanup is logged and noted in the run's history.
 */
@Component
public class LeftoverSweeper implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(LeftoverSweeper.class);

    /** Where a leftover stands. */
    public enum State {
        /** Its run ended less than {@code keep-staging} ago: it is kept for a look. */
        KEPT,
        /** Cleaned up by this sweep. */
        CLEANED,
        /** Cleaning it up failed; the next sweep tries again. */
        FAILED,
        /** Its run is not one this server knows: it is left alone. */
        UNKNOWN_RUN
    }

    /**
     * What a run left on the targets of a sink.
     *
     * @param runId the run
     * @param job the run's job; {@code null} when the server does not know the run
     * @param node the sink
     * @param mode the rollback strategy, as the job writes it
     * @param objects what the run left, such as staging tables
     * @param cleanAfter when it is cleaned up; {@code null} for a run the server does not know
     * @param error why cleaning it up failed
     */
    public record Leftover(
            String runId,
            @Nullable String job,
            String node,
            String mode,
            List<String> objects,
            State state,
            @Nullable Instant cleanAfter,
            @Nullable String error) {}

    /**
     * A sweep.
     *
     * @param at when it ran
     * @param orphanStagingObjects the objects left that wait to be cleaned up: those kept, those
     *     whose cleanup failed and those of runs the server does not know
     * @param leftovers what runs left, found by the sweep
     */
    public record Sweep(Instant at, int orphanStagingObjects, List<Leftover> leftovers) {}

    private final RunRepository runs;
    private final JobPlanning planning;
    private final Function<String, ComponentProvider> components;
    private final Clock clock;
    private final Duration interval;
    private final Duration lookback;
    private final tools.jackson.databind.json.JsonMapper json;
    private volatile @Nullable Sweep last;
    /** One sweep at a time; apart from the lock of the timer, so that stopping does not wait for one. */
    private final Object sweeping = new Object();

    private @Nullable ScheduledExecutorService timer;

    @Autowired
    public LeftoverSweeper(
            RunRepository runs,
            JobPlanning planning,
            Clock clock,
            ServerProperties properties,
            tools.jackson.databind.json.JsonMapper json) {
        this(
                runs,
                planning,
                owner -> new PluginComponents(planning.plugins(), owner),
                clock,
                properties.rollback(),
                json);
    }

    LeftoverSweeper(
            RunRepository runs,
            JobPlanning planning,
            Function<String, ComponentProvider> components,
            Clock clock,
            ServerProperties.Rollback settings,
            tools.jackson.databind.json.JsonMapper json) {
        this.runs = runs;
        this.planning = planning;
        this.components = components;
        this.clock = clock;
        this.interval = settings.sweepInterval();
        this.lookback = settings.lookback();
        this.json = json;
    }

    /** The last sweep; empty before the first. */
    public Optional<Sweep> last() {
        return Optional.ofNullable(last);
    }

    /** Looks for what runs left and cleans up what is due. */
    public Sweep sweep() {
        synchronized (sweeping) {
            return sweepNow();
        }
    }

    private Sweep sweepNow() {
        Instant now = clock.instant();
        List<Leftover> found = new ArrayList<>();
        // the sinks of the runs that ended lately, each sink once: runs of one job often share it;
        // and how long each run keeps what it left on each sink
        Map<String, Swept> sinks = new LinkedHashMap<>();
        Map<String, Duration> keeps = new java.util.HashMap<>();
        List<ComponentProvider> providers = new ArrayList<>();
        try {
            for (Runs.Run run : runs.endedSince(now.minus(lookback))) {
                Optional<RunRetries.Resubmission> submission = runs.submission(run.id())
                        .map(text -> json.readValue(text, RunRetries.Resubmission.class))
                        .filter(RunRetries.Resubmission::rollsBack);
                if (submission.isEmpty()) {
                    continue;
                }
                ComponentProvider provider = components.apply("leftovers:" + run.job());
                providers.add(provider);
                try {
                    JobDefinition job = planning.parse(
                            runs.detail(run.id()).definition(),
                            submission.get().variables(),
                            Instant.ofEpochMilli(submission.get().scheduledMs()));
                    JobPlan plan = planning.plan(job, provider);
                    for (PlannedNode node : plan.nodes()) {
                        if (node.kind() != NodeKind.SINK || node.rollback() == null) {
                            continue;
                        }
                        String key = node.plugin() + "/" + node.type() + "/"
                                + node.rollback().mode() + "/" + node.config().toMap();
                        sinks.putIfAbsent(key, new Swept(plan, node));
                        keeps.put(run.id() + "/" + node.id(), node.rollback().keepStaging());
                    }
                } catch (RuntimeException e) {
                    LOG.warn("The sinks of run {} cannot be swept: {}", run.id(), e.getMessage());
                }
            }
            for (Swept sink : sinks.values()) {
                found.addAll(sweep(sink.plan(), sink.node(), keeps, now));
            }
        } finally {
            providers.forEach(ComponentProvider::close);
        }
        int waiting = found.stream()
                .filter(l -> l.state() != State.CLEANED)
                .mapToInt(l -> l.objects().size())
                .sum();
        Sweep sweep = new Sweep(now, waiting, List.copyOf(found));
        last = sweep;
        if (waiting > 0) {
            LOG.info("{} objects that runs left wait to be cleaned up", waiting);
        }
        return sweep;
    }

    /** A sink to sweep, as a run planned it. */
    private record Swept(JobPlan plan, PlannedNode node) {}

    /**
     * Sweeps the targets of sink {@code node}.
     *
     * @param keeps how long each run keeps what it left on each sink, by {@code <run>/<node>}; the
     *     node's own for runs not in it
     */
    private List<Leftover> sweep(JobPlan plan, PlannedNode node, Map<String, Duration> keeps, Instant now) {
        var rollback = java.util.Objects.requireNonNull(node.rollback());
        String mode = rollback.mode().name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
        Thread current = Thread.currentThread();
        ClassLoader previous = current.getContextClassLoader();
        current.setContextClassLoader(node.component().classLoader());
        List<Leftover> found = new ArrayList<>();
        try {
            SinkFactory factory = (SinkFactory) node.component().factory();
            Object created = factory.createSink(new Context(
                    node.id(),
                    node.config(),
                    new JobContext(plan.name(), plan.parallelism(), plan.timeZone()),
                    node.inputTables(),
                    node.component().classLoader()));
            if (!(created instanceof SupportsRollback sink)) {
                return found;
            }
            for (SupportsRollback.Leftover left : sink.leftovers(rollback.mode())) {
                Optional<Runs.Run> run = runs.find(left.runId());
                if (run.isEmpty()) {
                    found.add(new Leftover(
                            left.runId(), null, node.id(), mode, left.objects(), State.UNKNOWN_RUN, null, null));
                    continue;
                }
                Runs.Run ended = run.get();
                if (!ended.status().isTerminal() || ended.endedAt() == null) {
                    // it still runs, or rolls back: what it holds is its own
                    continue;
                }
                Instant due =
                        ended.endedAt().plus(keeps.getOrDefault(ended.id() + "/" + node.id(), rollback.keepStaging()));
                if (due.isAfter(now)) {
                    found.add(new Leftover(
                            left.runId(), ended.job(), node.id(), mode, left.objects(), State.KEPT, due, null));
                    continue;
                }
                found.add(clean(sink, rollback.mode(), ended, node.id(), mode, left.objects(), due, now));
            }
        } catch (Exception e) {
            LOG.warn("The targets of sink {} of job {} cannot be swept: {}", node.id(), plan.name(), e.getMessage());
        } finally {
            current.setContextClassLoader(previous);
        }
        return found;
    }

    /** Cleans up what {@code run} left: finalizes a run that succeeded, rolls back any other. */
    private Leftover clean(
            SupportsRollback sink,
            SupportsRollback.Mode strategy,
            Runs.Run run,
            String node,
            String mode,
            List<String> objects,
            Instant due,
            Instant now) {
        boolean succeeded = run.status() == RunState.SUCCESS;
        try {
            if (succeeded) {
                sink.finalizeSuccess(strategy, run.id());
            } else {
                sink.rollback(strategy, run.id());
            }
        } catch (Exception e) {
            LOG.warn("Cleaning up what run {} left on sink {} failed: {}", run.id(), node, e.getMessage());
            return new Leftover(
                    run.id(), run.job(), node, mode, objects, State.FAILED, due, String.valueOf(e.getMessage()));
        }
        String what = (succeeded ? "finalized" : "rolled back") + " what the run left on sink " + node + ": "
                + String.join(", ", objects);
        LOG.info("Run {} of job {}: {}", run.id(), run.job(), what);
        runs.note(run.id(), now, what);
        return new Leftover(run.id(), run.job(), node, mode, objects, State.CLEANED, due, null);
    }

    /** The factory context of a sink created to sweep its targets. */
    private record Context(
            String nodeName,
            ReadonlyConfig options,
            JobContext job,
            List<CatalogTable> inputTables,
            ClassLoader classLoader)
            implements FactoryContext {}

    // ------------------------------------------------------------------ lifecycle

    @Override
    @SuppressWarnings("FutureReturnValueIgnored") // the task runs until stop() shuts the timer down
    public synchronized void start() {
        if (timer != null || interval.isZero() || interval.isNegative()) {
            return;
        }
        ScheduledExecutorService started = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "leftover-sweeper");
            thread.setDaemon(true);
            return thread;
        });
        started.scheduleWithFixedDelay(
                () -> {
                    try {
                        sweep();
                    } catch (RuntimeException e) {
                        LOG.warn("Sweeping what runs left failed", e);
                    }
                },
                interval.toMillis(),
                interval.toMillis(),
                TimeUnit.MILLISECONDS);
        timer = started;
    }

    @Override
    public synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
            timer = null;
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return timer != null;
    }
}
